let pending;

/** @returns {Promise<object>} The locally bundled SheetJS runtime. */
export function loadExcel() {
    if (globalThis.XLSX) return Promise.resolve(globalThis.XLSX);
    if (!pending) {
        pending = new Promise((resolve, reject) => {
            const script = document.createElement('script');
            script.src = new URL('../xlsx.full.min.js', import.meta.url).href;
            const fail = () => {
                script.remove();
                reject(new Error('XLSX runtime unavailable'));
            };
            script.addEventListener('load', () => {
                if (globalThis.XLSX) resolve(globalThis.XLSX);
                else fail();
            }, { once: true });
            script.addEventListener('error', fail, { once: true });
            document.head.appendChild(script);
        }).catch(error => {
            pending = undefined;
            throw error;
        });
    }
    return pending;
}
