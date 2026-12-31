import { randomUUID } from 'node:crypto';
import { createServer } from 'node:http';

// Only an observed partial download is optional (for example, on URL rejection).
const nextPhase = {
  start: ['/ready'],
  '/ready': ['/running'],
  '/running': ['/in-flight', '/verified'],
  '/in-flight': ['/verified'],
  '/verified': [],
};

const chunk = Buffer.alloc(65536, 65);
let background;
let interruption;
const batches = new Map();
const memoryTransfers = new Map();
const disconnected = new Set();

export function createTestServer(sendMemoryPressure, startFlow, progress = () => {}) {
  let launch;
  const held = new Set();

  return createServer((req, res) => {
    const [route, id] = req.url.split('?');
    console.log(req.url);
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('Content-Type', 'application/octet-stream');

    if (route === '/start') {
      if (!id) return res.writeHead(400).end();
      // The previous flow has returned. No response from it can serve the new launch.
      for (const response of held) response.destroy();
      launch?.resolve(false);
      launch = { id: randomUUID(), phase: 'start', ...Promise.withResolvers() };
      startFlow(id);
      res.setHeader('Content-Type', 'text/plain');
      return res.end(launch.id);
    }
    if (Object.hasOwn(nextPhase, route)) {
      if (!launch || id !== launch.id || !nextPhase[launch.phase].includes(route)) return res.writeHead(409).end();
      launch.phase = route;
      if (route === '/ready') launch.resolve(true);
      progress();
      return res.end('ok');
    }
    if (route === '/wait-ready') {
      if (!launch || id !== launch.id) return res.writeHead(409).end();
      const timeout = setTimeout(() => {
        console.error('Downloader panel did not report ready within 15s');
        res.writeHead(408).end();
      }, 15000);
      res.once('close', () => clearTimeout(timeout));
      launch.promise.then((current) => {
        if (!res.writableEnded) res.writeHead(current ? 200 : 409).end();
      });
      return;
    }

    // Only the runner's inactivity watchdog can expire an active flow's held downloads.
    if (['/memory', '/background', '/a', '/b'].includes(route)) {
      held.add(res);
      res.once('close', () => held.delete(res));
    }
    handleTransfer(route, id, res, sendMemoryPressure);
  });
}

function handleTransfer(route, id, res, sendMemoryPressure) {
  if (route === '/ok') return res.end(chunk);
  if (route === '/404' || route === '/503') return res.writeHead(Number(route.slice(1))).end('error');

  // Hold both children in RUNNING until the app has checked their native status.
  if (route === '/a' || route === '/b') {
    const pair = batches.get(id) ?? {};
    pair[route] = res;
    batches.set(id, pair);
    res.writeHead(200, { 'Content-Length': route === '/a' ? chunk.length : 2 * chunk.length });
    res.write(chunk.subarray(0, 32768));
    return;
  }
  if (route === '/release') {
    const pair = batches.get(id);
    if (!pair?.['/a'] || !pair['/b'] || pair['/a'].destroyed || pair['/b'].destroyed) return res.writeHead(409).end();
    batches.delete(id);
    pair['/a'].end(chunk.subarray(32768));
    pair['/b'].end(Buffer.alloc(2 * chunk.length - 32768, 66));
    return res.end('released');
  }

  if (route === '/memory') {
    // A previous iOS background session can reconnect after a failed flow.
    if (!id || memoryTransfers.has(id)) return res.writeHead(409).end();
    memoryTransfers.set(id, { response: res, signaled: false });
    res.once('close', () => memoryTransfers.delete(id));
    res.writeHead(200, { 'Content-Length': 2 * chunk.length });
    res.write(chunk);
    return;
  }
  if (route === '/signal' || route === '/received') {
    const memory = memoryTransfers.get(id);
    if (!memory || memory.response.destroyed || memory.response.writableEnded) return res.writeHead(409).end();
    if (route === '/signal') {
      if (memory.signaled) return res.writeHead(409).end();
      try {
        sendMemoryPressure();
        memory.signaled = true;
      } catch (error) {
        console.error('Memory pressure command failed', error);
        return res.writeHead(500).end();
      }
    } else {
      if (!memory.signaled) return res.writeHead(409).end();
      // Only the native memory callback lets the harness acknowledge delivery.
      memory.response.end(Buffer.alloc(chunk.length, 66));
    }
    return res.end('ok');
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
  if (route === '/interrupted') {
    if (!interruption?.armed) return res.writeHead(409).end();
    const timeout = setTimeout(() => res.writeHead(408).end(), 5000);
    interruption.closed.then((partial) => {
      clearTimeout(timeout);
      if (!res.writableEnded) res.writeHead(partial ? 200 : 409).end();
    });
    return;
  }
  if (route === '/arm') {
    if (!interruption || interruption.response.destroyed || interruption.response.writableEnded)
      return res.writeHead(409).end();
    interruption.armed = true;
    return res.end('armed');
  }
  if (route === '/slow' || route === '/interrupt') {
    // 32 MiB at 640 KiB/s. A real partial response is visible before cancellation.
    res.writeHead(200, { 'Content-Length': 512 * chunk.length });
    let sent = 0;
    if (route === '/interrupt') {
      const closed = new Promise((resolve) => {
        res.on('close', () => resolve(sent > 0 && sent < 512 && !res.writableEnded));
      });
      interruption = { response: res, closed, armed: false };
    }
    const timer = setInterval(() => {
      if (++sent === 512) res.end(chunk);
      else res.write(chunk);
    }, 100);
    res.on('close', () => clearInterval(timer));
    return;
  }
  res.writeHead(400).end();
}
