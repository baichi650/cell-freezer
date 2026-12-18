/**
 * Static file server for the real-browser translation acceptance test.
 *
 * Serves .tmp/mt-live as a same-origin tree with the MIME types the app's
 * Python/Tornado server must also produce:
 *   .wasm -> application/wasm, .mjs/.js -> text/javascript, .onnx -> octet-stream
 *
 * It records every request path so the test can prove which assets the engine
 * actually fetched, and that nothing outside the packaged tree was contacted.
 */
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');

const ROOT = path.resolve(__dirname, '..', '..', '.tmp', 'mt-live');

const TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.wasm': 'application/wasm',
  '.onnx': 'application/octet-stream',
  '.css': 'text/css; charset=utf-8',
};

function serve(port = 0) {
  const requests = [];
  const blocked = [];
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    requests.push(url.pathname);
    const target = path.join(ROOT, decodeURIComponent(url.pathname));
    if (!target.startsWith(ROOT)) {
      blocked.push(url.pathname);
      res.writeHead(403).end('forbidden');
      return;
    }
    if (url.pathname === '/') {
      res.writeHead(200, { 'Content-Type': TYPES['.html'] });
      res.end(HTML);
      return;
    }
    fs.readFile(target, (error, data) => {
      if (error) {
        res.writeHead(404, { 'Content-Type': 'text/plain' }).end('not found: ' + url.pathname);
        return;
      }
      res.writeHead(200, {
        'Content-Type': TYPES[path.extname(target)] || 'application/octet-stream',
        'Cache-Control': 'no-store',
      });
      res.end(data);
    });
  });
  return new Promise(resolve => {
    server.listen(port, '127.0.0.1', () => {
      resolve({
        server,
        port: server.address().port,
        requests,
        blocked,
        base: 'http://127.0.0.1:' + server.address().port,
        close: () => new Promise(done => server.close(done)),
      });
    });
  });
}

const HTML = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<title>Freezer MT harness</title>
<script src="/messages.js"></script>
<script src="/freezer-i18n.js"></script>
<script src="/freezer-mt.js" data-freezer-mt></script>
</head><body>
<div id="folder-list">
  <div class="tree-row"><span class="tree-label">液氮罐 2 号</span></div>
  <div class="tree-row"><span class="tree-label">细胞样本A</span></div>
  <div class="tree-row"><span class="tree-label">HEK293 细胞</span></div>
</div>
<div id="box-list"><div class="item"><div class="item-info">低库存 3</div></div></div>
<div id="box-location-badge" title="点击查看该细胞所有库存位置">未分类 · A1</div>
<div id="app-toast-root"></div>
<div id="toolbar-modal">
  <code id="mcp-endpoint">http://127.0.0.1:8362/api/mcp</code>
  <span class="barcode">ABC-1234567890</span>
  <span id="secret-box">密钥 ABCDEF123456</span>
</div>
<div id="business-hint" data-mt-scope title="点击查看该细胞所有库存位置">低库存 3</div>
<script>
window.__mtEvents = [];
window.FreezerMt.onStatus(function (s) { window.__mtEvents.push(JSON.parse(JSON.stringify(s))); });
</script>
</body></html>`;

module.exports = { serve, ROOT };
