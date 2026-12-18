// Compatibility shim only. The update implementation (APK + PWA) moved to
// js/screens/account.js so the production 1.3.35 worker, whose shell whitelist
// predates this file, can still boot the app offline. Web startup never imports
// this module anymore; the export surface is kept for compatibility.
export * from './screens/account.js';
