// Native-shell detection (Capacitor WebView). The web build never imports the
// Capacitor runtime; inside the APK the bridge is injected and window.Capacitor
// exists, which is all we need to feature-detect.
export function isNativeShell() {
  try {
    return Boolean(window.Capacitor
      && typeof window.Capacitor.isNativePlatform === 'function'
      && window.Capacitor.isNativePlatform());
  } catch {
    return false;
  }
}

/** Native package identity, including the manifest matching its signing channel. */
export function nativeAppInfo() {
  const bridge = window.FreezerNative;
  return isNativeShell() && typeof bridge?.appInfo === 'function'
    ? parseBridgeJson(bridge.appInfo()) : null;
}

function nativeDownloadError(kind, detail) {
  const error = new Error(detail || kind);
  error.kind = kind;
  error.detail = detail || '';
  return error;
}

function parseBridgeJson(raw) {
  try {
    const value = JSON.parse(String(raw || ''));
    return value && typeof value === 'object' ? value : null;
  } catch {
    return null;
  }
}

const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * Enqueue a native APK download and monitor actual progress.
 * @param {string} url Signed HTTP(S) download URL.
 * @param {string} fileName Package filename.
 * @param {string} token Optional session token.
 * @param {{onProgress?: Function, onEnqueued?: Function, timeoutMs?: number}} options
 * @returns {Promise<{id: string, status: string}|false>}
 */
export async function downloadApk(url, fileName = 'Freezer.apk', token = '', options = {}) {
  const href = String(url || '');
  if (!href) throw nativeDownloadError('invalid', 'empty download URL');
  const name = String(fileName || 'Freezer.apk');
  if (!isNativeShell()) {
    // PWA/desktop path is handled by the caller's browser fallback.
    return false;
  }
  const bridge = window.FreezerNative;
  if (!bridge || typeof bridge.downloadApk !== 'function') {
    throw nativeDownloadError('native_bridge', 'FreezerNative.downloadApk missing');
  }
  let enqueued;
  try {
    enqueued = parseBridgeJson(bridge.downloadApk(href, name, String(token || '')));
  } catch (error) {
    throw nativeDownloadError('native_bridge', 'downloadApk bridge threw');
  }
  if (!enqueued || enqueued.ok !== true) {
    throw nativeDownloadError('enqueue', String(enqueued && enqueued.error || 'enqueue rejected'));
  }
  const id = String(enqueued.id || '');
  if (!id) throw nativeDownloadError('enqueue', 'download id missing');
  options.onEnqueued?.(id);
  return waitForApkDownload(id, options);
}

/** Resume monitoring an existing DownloadManager task without downloading twice. */
export async function waitForApkDownload(id, options = {}) {
  const bridge = window.FreezerNative;
  if (typeof bridge?.downloadStatus !== 'function') {
    throw nativeDownloadError('native_bridge', 'FreezerNative.downloadStatus missing');
  }
  const deadline = Date.now() + (options.timeoutMs || 60000);
  while (Date.now() < deadline) {
    let status;
    try {
      status = parseBridgeJson(bridge.downloadStatus(id));
    } catch (error) {
      throw nativeDownloadError('download_failed', 'downloadStatus bridge threw');
    }
    if (!status || status.ok !== true) {
      throw nativeDownloadError('download_failed', String(status && status.error || 'status unavailable'));
    }
    options.onProgress?.(status);
    if (status.status === 'successful') return { id, status: 'successful' };
    if (status.status === 'failed') {
      throw nativeDownloadError('download_failed', String(status.reason || status.reasonCode || 'download failed'));
    }
    await wait(1000);
  }
  return { id, status: 'pending' };
}

/** Verify and open Android's package installer; Android asks the user to confirm. */
export function installApk(id, sha256) {
  const bridge = window.FreezerNative;
  if (typeof bridge?.installApk !== 'function') {
    throw nativeDownloadError('native_bridge', 'FreezerNative.installApk missing');
  }
  const result = parseBridgeJson(bridge.installApk(String(id), String(sha256 || '')));
  if (!result || result.ok !== true) {
    throw nativeDownloadError('install', result?.error || 'install_failed');
  }
  return result;
}

/** Open a URL in the system browser (native bridge) or a new tab. */
export function openExternalUrl(url) {
  const href = String(url || '');
  if (!href) return false;
  if (isNativeShell()) {
    try {
      if (window.FreezerNative && typeof window.FreezerNative.openExternal === 'function') {
        return window.FreezerNative.openExternal(href) === true;
      }
    } catch { /* fall through to false */ }
    return false;
  }
  try {
    window.open(href, '_blank', 'noopener');
    return true;
  } catch {
    return false;
  }
}
