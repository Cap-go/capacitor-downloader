import { createServer } from 'node:http';

const chunk = Buffer.alloc(65536, 65);
let background;
const batches = new Map();
const disconnected = new Set();

export const server = createServer((req, res) => {
  const [route, id] = req.url.split('?');
  console.log(req.url);
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('Content-Type', 'application/octet-stream');

  if (route === '/ok') return res.end(chunk);
  if (route === '/404' || route === '/503') return res.writeHead(Number(route.slice(1))).end('error');

  // Neither child can finish unless both requests overlap.
  if (route === '/a' || route === '/b') {
    const pair = batches.get(id) ?? {};
    pair[route] = res;
    batches.set(id, pair);
    if (pair['/a'] && pair['/b']) {
      batches.delete(id);
      pair['/a'].end(chunk);
      pair['/b'].end(Buffer.alloc(2 * chunk.length, 66));
    }
    return;
  }

  if (route === '/background') {
    background = res;
    res.writeHead(200, { 'Content-Length': 1048576 });
    res.write(chunk);
    return;
  }
  if (route === '/finish') {
    if (!background || background.destroyed) return res.writeHead(409).end();
    // Let the OS finish switching apps, then keep the downloader off screen as the transfer drains.
    const transfer = background;
    background = undefined;
    setTimeout(() => {
      if (transfer.destroyed) return res.writeHead(409).end();
      transfer.end(Buffer.alloc(1048576 - chunk.length), () => setTimeout(() => res.end('sent'), 2000));
    }, 1500);
    return;
  }
  if (route === '/disconnect') {
    // Background URLSession can reconnect independently of the plugin retry budget.
    if (disconnected.has(id)) return res.end(Buffer.alloc(1048576, 65));
    res.writeHead(200, { 'Content-Length': 1048576 });
    res.write(chunk);
    setTimeout(() => {
      disconnected.add(id);
      res.destroy();
    }, 500);
    return;
  }
  if (route === '/slow') {
    // 32 MiB at 640 KiB/s. A real partial response is visible before cancellation.
    res.writeHead(200, { 'Content-Length': 512 * chunk.length });
    let sent = 0;
    const timer = setInterval(() => {
      if (++sent === 512) res.end(chunk);
      else res.write(chunk);
    }, 100);
    res.on('close', () => clearInterval(timer));
    return;
  }
  res.writeHead(400).end();
});
