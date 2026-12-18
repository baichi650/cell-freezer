// Compatibility shim only. APP_VERSION now lives in util.js so the production
// 1.3.35 shell worker (whose whitelist predates this file) is not needed to boot.
import { APP_VERSION } from './util.js';

export { APP_VERSION };

if (!globalThis.__FREEZER_APP_VERSION) globalThis.__FREEZER_APP_VERSION = APP_VERSION;
