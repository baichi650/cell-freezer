"""Server-side Chinese-to-English translation for dynamic display text.

WHY THE SERVER DOES THIS AT ALL
------------------------------
The web and desktop clients translate in the BROWSER with Transformers.js + a local ONNX
model (i18n/freezer-mt.js), and that model ships inside this package already
(`i18n/mt/models/Xenova/opus-mt-zh-en`). A native Android client cannot reuse a browser
worker, and shipping another 136 MB of runtime inside the APK is not acceptable, so the
same model runs here instead and the phone asks for the result over the LAN.

Nothing leaves the network: this reads the model that was already in the image, and the
API returns text only.

FOUR THINGS ABOUT THIS MODEL THAT COST REAL DEBUGGING TIME
----------------------------------------------------------
1. `tokenizer.json` contains `"precompiled_charsmap": null`. The Rust `tokenizers` crate
   PANICS on that (the JS build tolerates it). Dropping the normalizer is safe: that null
   charsmap WAS this model's entire normalizer.
2. The decoder file is the MERGED decoder. It must be primed with `use_cache_branch` as a
   length-1 boolean array, NOT a scalar.
3. When priming, the ENCODER past tensors must be zero-filled with shape
   `[1, heads, src_len, head_dim]` - a zero-length past makes ORT fail inside Reshape with
   "dimension with value zero exceeds the dimension size of the input tensor", which reads
   like a broken model but is a caller bug.
4. Feeding the KV cache back on later steps still crashes this quantised merged decoder from
   step 3 onwards (an If-branch bug in the exported graph), so decoding re-runs the full
   sequence every step. That is slower but correct, and these inputs are short labels.

The optional dependency is imported lazily and every failure degrades to "translation
unavailable" - a server without onnxruntime must keep working exactly as before.
"""
from __future__ import annotations

import json
import logging
import pathlib
import threading
from typing import Any, Dict, List, Optional, Tuple

LOGGER = logging.getLogger(__name__)

#: The model ships INSIDE the image at `i18n/mt/...` (the Dockerfile copies `docker/i18n` to
#: `./i18n`), while a checkout on disk keeps it under `docker/i18n/mt/...`. Both layouts are
#: searched so the same file works from a running container and from the repository.
_MODEL_RELATIVE = pathlib.Path("i18n") / "mt" / "models" / "Xenova" / "opus-mt-zh-en"
_PACKAGE_DIR = pathlib.Path(__file__).resolve().parent


def resolve_model_dir() -> pathlib.Path:
    """First existing candidate, else the image layout (so the error names the expected path)."""
    for base in (_PACKAGE_DIR, _PACKAGE_DIR / "docker"):
        candidate = base / _MODEL_RELATIVE
        if (candidate / "tokenizer.json").exists():
            return candidate
    return _PACKAGE_DIR / _MODEL_RELATIVE


DEFAULT_MODEL_DIR = resolve_model_dir()

EOS_TOKEN_ID = 0
DECODER_START_TOKEN_ID = 65000
LAYERS = 6
HEADS = 8
HEAD_DIM = 64

#: Guards against a pathological input; the model itself truncates at 512 subtokens.
MAX_CHARS = 240
MAX_NEW_TOKENS = 96

_CJK_RANGES = (
    (0x4E00, 0x9FFF),   # CJK Unified Ideographs
    (0x3400, 0x4DBF),   # Extension A
    (0xF900, 0xFAFF),   # Compatibility Ideographs
)


def contains_cjk(text: str) -> bool:
    for ch in text:
        code = ord(ch)
        for lo, hi in _CJK_RANGES:
            if lo <= code <= hi:
                return True
    return False


def _latin_ratio(text: str) -> float:
    letters = [c for c in text if c.isalpha()]
    if not letters:
        return 0.0
    latin = sum(1 for c in letters if ord(c) < 128)
    return latin / len(letters)


class TranslationUnavailable(RuntimeError):
    """Raised when the runtime or the model files are missing."""


class Translator:
    """Loads the ONNX model once and serialises inference.

    One inference at a time on purpose: ONNX Runtime allocates per-run buffers, and a phone
    asking for 20 labels at once would otherwise fork 20 sessions' worth of memory.
    """

    def __init__(self, model_dir: Optional[pathlib.Path] = None) -> None:
        self.model_dir = pathlib.Path(model_dir or DEFAULT_MODEL_DIR)
        self._lock = threading.Lock()
        self._load_lock = threading.Lock()
        self._tok = None
        self._enc = None
        self._dec = None
        self._error: Optional[str] = None

    # ------------------------------------------------------------------ loading

    def available(self) -> bool:
        try:
            self._ensure_loaded()
            return True
        except TranslationUnavailable:
            return False

    def status(self) -> Dict[str, Any]:
        ready = self.available()
        return {
            "available": ready,
            "model": self.model_dir.name,
            "error": self._error or "",
        }

    def _ensure_loaded(self) -> None:
        with self._load_lock:
            if self._enc is None:
                self._load()

    def _load(self) -> None:
        if self._error:
            raise TranslationUnavailable(self._error)
        try:
            import numpy as np  # noqa: F401  (imported for the side effect of validating)
            import onnxruntime as ort
            from tokenizers import Tokenizer
        except Exception as exc:  # pragma: no cover - depends on the host image
            self._error = f"翻译运行时未安装：{exc}"
            raise TranslationUnavailable(self._error) from exc

        tokenizer_file = self.model_dir / "tokenizer.json"
        encoder_file = self.model_dir / "onnx" / "encoder_model_quantized.onnx"
        decoder_file = self.model_dir / "onnx" / "decoder_model_merged_quantized.onnx"
        for path in (tokenizer_file, encoder_file, decoder_file):
            if not path.exists():
                self._error = f"缺少模型文件：{path}"
                raise TranslationUnavailable(self._error)

        try:
            # Pitfall 1: strip the null precompiled_charsmap before the Rust loader sees it.
            raw = json.loads(tokenizer_file.read_text(encoding="utf-8"))
            raw.pop("normalizer", None)
            self._tok = Tokenizer.from_str(json.dumps(raw))
            self._tok.enable_truncation(max_length=512)

            options = ort.SessionOptions()
            options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
            # Keep the log quiet: the per-step full-sequence path is intentional, and ORT's
            # verbose Reshape warnings would otherwise flood the server log.
            options.log_severity_level = 3
            options.intra_op_num_threads = 1
            encoder = ort.InferenceSession(str(encoder_file), options)
            decoder = ort.InferenceSession(str(decoder_file), options)
            self._enc, self._dec = encoder, decoder
        except TranslationUnavailable:
            raise
        except Exception as exc:  # pragma: no cover
            self._error = f"模型加载失败：{exc}"
            raise TranslationUnavailable(self._error) from exc

    # --------------------------------------------------------------- inference

    def translate(self, text: str, max_new: int = MAX_NEW_TOKENS) -> str:
        source = (text or "").strip()
        if not source:
            return ""
        if len(source) > MAX_CHARS:
            source = source[:MAX_CHARS]

        self._ensure_loaded()
        import numpy as np

        with self._lock:
            ids = self._tok.encode(source).ids
            if not ids:
                return ""
            input_ids = np.array([ids], dtype=np.int64)
            attention = np.ones_like(input_ids)
            hidden = self._enc.run(
                None, {"input_ids": input_ids, "attention_mask": attention}
            )[0]
            src_len = hidden.shape[1]

            past = {}
            for i in range(LAYERS):
                past[f"past_key_values.{i}.decoder.key"] = np.zeros((1, HEADS, 0, HEAD_DIM), np.float32)
                past[f"past_key_values.{i}.decoder.value"] = np.zeros((1, HEADS, 0, HEAD_DIM), np.float32)
                past[f"past_key_values.{i}.encoder.key"] = np.zeros((1, HEADS, src_len, HEAD_DIM), np.float32)
                past[f"past_key_values.{i}.encoder.value"] = np.zeros((1, HEADS, src_len, HEAD_DIM), np.float32)

            generated: List[int] = []
            sequence = [DECODER_START_TOKEN_ID]
            for _ in range(max_new):
                # Pitfall 4: full sequence + use_cache_branch=False every step. Reusing the
                # cache crashes this exported graph from step 3, so correctness wins over speed.
                feeds = {
                    "input_ids": np.array([sequence], dtype=np.int64),
                    "encoder_attention_mask": attention,
                    "encoder_hidden_states": hidden,
                    "use_cache_branch": np.array([False]),
                }
                feeds.update(past)
                logits = self._dec.run(None, feeds)[0]
                token = int(np.argmax(logits[0, -1, :]))
                if token == EOS_TOKEN_ID:
                    break
                generated.append(token)
                sequence.append(token)

            return self._tok.decode(generated).strip()


class TranslationService:
    """Direction handling on top of [Translator] plus a small result cache.

    The cache matters more than it looks: the clients re-render the same handful of folder and
    box names constantly, and each miss costs a full decoder run.
    """

    def __init__(self, model_dir: Optional[pathlib.Path] = None, cache_limit: int = 2000) -> None:
        self._translator = Translator(model_dir)
        self._cache: Dict[Tuple[str, str], str] = {}
        self._cache_limit = cache_limit
        self._cache_lock = threading.Lock()

    def status(self) -> Dict[str, Any]:
        return self._translator.status()

    def translate(self, text: str, target: str) -> Dict[str, Any]:
        """Translates [text] towards [target] (`en` or `zh`).

        Returns `{"ok", "text", "translated"}`. `translated` is False when the input was
        already in the target language, or when the model produced nothing usable - the client
        then keeps the original string, which is the safe outcome for a label.
        """
        source = (text or "").strip()
        if not source:
            return {"ok": True, "text": "", "translated": False}

        normalized_target = "en" if str(target).lower().startswith("en") else "zh"
        wants_english = normalized_target == "en"

        # The model is zh->en only, and it happily "translates" English into nonsense. Skip the
        # work when the text is already in the requested language.
        if wants_english and not contains_cjk(source):
            return {"ok": True, "text": source, "translated": False}
        if not wants_english and contains_cjk(source) and _latin_ratio(source) < 0.3:
            return {"ok": True, "text": source, "translated": False}
        if not wants_english:
            # No en->zh model is packaged; report honestly instead of returning garbage.
            return {
                "ok": False,
                "text": source,
                "translated": False,
                "message": "服务端只打包了中译英模型",
            }

        key = (source, normalized_target)
        with self._cache_lock:
            hit = self._cache.get(key)
        if hit is not None:
            return {"ok": True, "text": hit, "translated": True, "cached": True}

        try:
            result = self._translator.translate(source)
        except TranslationUnavailable as exc:
            return {"ok": False, "text": source, "translated": False, "message": str(exc)}

        result = (result or "").strip()
        if not result:
            return {"ok": True, "text": source, "translated": False}

        with self._cache_lock:
            if len(self._cache) >= self._cache_limit:
                # Cheap eviction: drop the oldest quarter. A real LRU is not worth the code
                # here because the working set is a few hundred short labels.
                for old_key in list(self._cache)[: self._cache_limit // 4]:
                    self._cache.pop(old_key, None)
            self._cache[key] = result
        return {"ok": True, "text": result, "translated": True}
