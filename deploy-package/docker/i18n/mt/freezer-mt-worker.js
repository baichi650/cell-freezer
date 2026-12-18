/* Freezer translation worker — runs Transformers.js on same-origin assets.
 *
 * Nothing leaves the device: the runtime (./vendor/transformers.min.js and the
 * ORT wasm files) and the model (./models/Xenova/opus-mt-zh-en) are packaged.
 * The worker only loads the packaged model and runtime.
 *
 * Asset layout, relative to this file (docker/i18n/mt/):
 *   vendor/transformers.min.js, vendor/ort-wasm-simd-threaded.jsep.{mjs,wasm}
 *   models/Xenova/opus-mt-zh-en/{config,tokenizer,…}.json
 *   models/Xenova/opus-mt-zh-en/onnx/{encoder,decoder_model_merged}_*_quantized.onnx
 * Transformers.js always resolves ONNX weights under `<subfolder>/`, default
 * `onnx`, so the weights live there and not next to config.json.
 *
 * Only one inference runs at a time. The main thread renders many short labels,
 * and parallel `generate()` calls on one session multiply memory without making
 * a label appear sooner.
 *
 * Protocol
 *   in : {type:'init'}
 *        {type:'translate', payload:{source, generation}}
 *   out: {type:'ready'} | {type:'boot-error', error}
 *        {type:'translated', source, text, generation, ok, error?}
 */
import { pipeline, env } from './vendor/transformers.min.js';

const MODEL_DTYPE = 'q8';
const MAX_NEW_TOKENS = 128;

let translator = null;
let booting = null;
const base = new URL('./', import.meta.url).href;
const modelId = 'Xenova/opus-mt-zh-en';

/* One inference at a time: a promise chain that every request joins. */
let inference = Promise.resolve();

/* Marian sometimes prefixes output with a bare dash (a sentence-initial marker
 * artefact). Only whitespace and that artefact are normalised; wording is left
 * alone so a label still reads as the laboratory wrote it. */
function clean(text) {
  return String(text || '')
    .replace(/^\s*[-–—]\s*/, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function configureOnnx() {
  // env.backends.onnx is created lazily by the ONNX backend module, so this can
  // only be called once the module has been reached (i.e. after a pipeline call
  // has started). Returning false just means "not materialised yet".
  if (!env.backends?.onnx?.wasm) return false;
  env.backends.onnx.wasm.wasmPaths = new URL('vendor/', base).href;
  env.backends.onnx.wasm.numThreads = 1; // NAS HTTP and WebView2 have no COOP/COEP
  env.backends.onnx.wasm.proxy = false;
  return true;
}

async function boot() {
  // In-browser defaults are remote-first; flip both so a NAS with no egress and
  // a WebView2 install resolve the packaged copy only.
  env.allowRemoteModels = false;
  env.allowLocalModels = true;
  env.localModelPath = new URL('models/', base).href;
  env.useBrowserCache = false;
  configureOnnx(); // best effort: usually a no-op until pipeline() runs
  if (!translator) {
    if (!booting) {
      booting = pipeline('translation', modelId, { dtype: MODEL_DTYPE })
        .then(pipe => {
          translator = pipe;
          booting = null;
          configureOnnx();
          return pipe;
        })
        .catch(error => {
          translator = null;
          booting = null;
          throw error;
        });
    }
    await booting;
  }
  configureOnnx();
  return translator;
}

async function translate(source) {
  const text = String(source || '').trim();
  if (!text) return '';
  const run = async () => {
    if (!translator) throw new Error('engineNotReady');
    const out = await translator(text, { max_new_tokens: MAX_NEW_TOKENS });
    const first = Array.isArray(out) ? out[0] : out;
    const value = clean(first?.translation_text ?? first?.generated_text ?? '');
    // A same-as-input answer means the model had nothing to translate; report a
    // miss so the caller keeps the Chinese original rather than echoing it.
    return value && value !== text ? value : '';
  };
  // Chain serially. A failure must not poison the chain for later labels, so the
  // stored tail always resolves.
  const result = inference.then(run, run);
  inference = result.then(() => undefined, () => undefined);
  return result;
}

self.addEventListener('message', async event => {
  const data = event.data || {};
  if (data.type === 'init') {
    try {
      await boot();
      self.postMessage({ type: 'ready' });
    } catch (error) {
      self.postMessage({
        type: 'boot-error',
        error: String(error && (error.message || error)),
      });
    }
    return;
  }
  if (data.type === 'translate') {
    const { source, generation } = data.payload || {};
    try {
      const text = await translate(source);
      self.postMessage({ type: 'translated', source, text, generation, ok: !!text });
    } catch (error) {
      self.postMessage({
        type: 'translated', source, generation, ok: false,
        error: String(error && (error.message || error)),
      });
    }
  }
});

self.addEventListener('error', error => {
  self.postMessage({ type: 'boot-error', error: String((error && error.message) || 'workerError') });
});

self.addEventListener('unhandledrejection', event => {
  const reason = event.reason;
  self.postMessage({
    type: 'boot-error',
    error: String((reason && (reason.message || reason)) || 'workerRejection'),
  });
});
