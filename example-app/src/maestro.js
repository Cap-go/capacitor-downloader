import { Capacitor, CapacitorHttp } from '@capacitor/core';
import { Directory, Encoding, Filesystem } from '@capacitor/filesystem';
import { CapacitorDownloader as plugin } from '@capgo/capacitor-downloader';

const ios = Capacitor.getPlatform() === 'ios';
const server = 'http://127.0.0.1:18765';
const launchId = navigator.userAgent.match(/DownloaderE2E\/([0-9a-f-]{36})/)?.[1];
const directory = ios ? Directory.Documents : Directory.Data;
const marker = { directory: Directory.Data, path: 'maestro-interrupted.txt' };
const panel = document.querySelector('main');
const status = document.createElement('strong');
panel.style.cssText = 'display:grid;grid-template-columns:1fr 1fr;padding:12px;gap:12px';
status.style.cssText = 'grid-column:span 2;overflow-wrap:anywhere';
panel.replaceChildren(status);
status.textContent = 'Downloader ready';

function check(condition, message) {
  if (!condition) throw new Error(message);
}

async function report(phase) {
  const { status } = await CapacitorHttp.get({ url: server + '/' + phase + '?' + launchId });
  check(status === 200, 'Rejected launch phase ' + phase);
}

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const folder = (id) => ({ directory, path: (ios ? 'files/' : '') + id });
const file = (id, name = 'result') => ({ directory, path: folder(id).path + '/' + name });
const spec = (id, route, name = 'result') => ({
  url: server + '/' + route + '?' + id,
  destination: 'files/' + id + '/' + name,
});

async function empty(id) {
  const { files } = await Filesystem.readdir(folder(id));
  check(files.length === 0, 'Unexpected files: ' + files.map((item) => item.name));
}

async function missingTask(id) {
  const error = await plugin.checkStatus({ id }).then(
    () => null,
    (e) => e.message,
  );
  check(error === (ios ? 'Task not found' : 'Download not found'), 'Task still tracked: ' + id);
}

const options = { androidHttpEngine: 'okhttp', notification: 'hidden', retries: 0 };

async function observe(id) {
  const events = [];
  const terminal = new Set();
  const active = new Set();
  let started;
  let finish;
  const partial = new Promise((resolve) => {
    started = resolve;
  });
  const inFlight = async () => {
    await partial;
    await report('in-flight');
  };
  const finished = new Promise((resolve) => {
    finish = resolve;
  });
  const record = (completed) => (event) => {
    if (event.id !== id) return;
    events.push({ ...event, completed });
    finish(events[0]);
  };
  await Promise.all([
    plugin.addListener('downloadCompleted', record(true)),
    plugin.addListener('downloadFailed', record(false)),
    plugin.addListener('downloadProgress', (event) => {
      if (event.id !== id) return;
      if (event.fileIndex != null) {
        if (event.fileProgress === 1) terminal.add(event.fileIndex);
        if (event.fileProgress > 0 && event.fileProgress < 1) active.add(event.fileIndex);
        if (active.size === 2) started();
      } else if (event.progress > 0 && event.progress < 1) started();
    }),
  ]);
  return { events, finished, inFlight, terminal };
}

async function run(scenario) {
  const id = 'e2e-' + Date.now();
  await Filesystem.mkdir({ ...folder(id), recursive: true });
  const start = (params) => plugin.download({ ...options, id, ...params });
  const { events, finished, inFlight, terminal } = await observe(id);

  if (scenario === 'invalid batch') {
    const files = [spec(id, 'a', 'one'), spec(id, 'b', 'two')];
    const invalid = ios
      ? { files, ...spec(id, 'a') }
      : {
          files: [files[0], { ...files[1], destination: 'offline/' + id }],
          androidHttpEngine: 'auto',
        };
    const error = await start(invalid).then(
      () => null,
      (e) => e.message,
    );
    check(
      error ===
        (ios
          ? 'Provide either url and destination or files, not both'
          : 'All files of a batch must resolve to the same Android HTTP engine'),
      'Batch validation: ' + error,
    );
  } else if (scenario === 'memory pressure') {
    await start(spec(id, 'memory'));
    await inFlight();
    const delivered = new Promise((resolve) => {
      window.addEventListener('downloaderMemoryPressure', resolve, { once: true });
    });
    status.textContent = 'Waiting for memory pressure signal';
    const signal = await CapacitorHttp.get({ url: server + '/signal?' + id });
    check(signal.status === 200, 'Could not send memory pressure signal');
    await delivered;
    check(!events.length, 'Transfer ended before memory pressure callback');
    const release = await CapacitorHttp.get({ url: server + '/received?' + id });
    check(release.status === 200, 'Held transfer lost');
    const result = await finished;
    check(result.completed, result.error);
    await verifySize(id, 'result', 131072);
    const { data } = await Filesystem.readFile({ ...file(id), encoding: Encoding.UTF8 });
    check(data === 'A'.repeat(65536) + 'B'.repeat(65536), 'Corrupt response after memory pressure');
  } else if (scenario === 'parallel batch') {
    const files = [spec(id, 'a', 'one'), spec(id, 'b', 'two')];
    const task = await start({
      files,
      iosContinuedProcessing: true,
      title: 'Maestro batch',
      description: 'Multi-file continued processing',
    });
    check(Number.isInteger(task.batchGeneration), 'Missing batch generation');
    check(task.childTaskIds?.length === 2 && new Set(task.childTaskIds).size === 2, 'Missing or duplicate child ids');
    await inFlight();
    // Android removes the child records as soon as the last transfer completes.
    for (const child of task.childTaskIds) {
      const state = await plugin.checkStatus({ id: child });
      check(state.state === 'RUNNING' || state.status === 2, 'Child not running: ' + JSON.stringify(state));
    }
    const release = await CapacitorHttp.get({ url: server + '/release?' + id });
    check(release.status === 200, 'Could not release active batch');
    const result = await finished;
    check(result.completed, result.error);
    for (const [index, child] of task.childTaskIds.entries()) {
      check(terminal.has(index), 'Missing terminal progress for child ' + index);
      if (ios) check((await plugin.checkStatus({ id: child })).state === 'DONE', 'Child incomplete');
      await verifySize(id, index === 0 ? 'one' : 'two', (index + 1) * 65536);
    }
  } else if (scenario === 'cancel' || scenario === 'interrupt') {
    await start(spec(id, scenario === 'interrupt' ? 'interrupt' : 'slow'));
    await inFlight();
    check(!events.length, 'Transfer already ended');
    if (scenario === 'interrupt') {
      await Filesystem.writeFile({ ...marker, data: id, encoding: Encoding.UTF8 });
      check(!events.length, 'Transfer ended while writing marker');
      status.textContent = 'Transfer in progress';
      await finished;
      throw new Error('Transfer ended before kill');
    }
    await plugin.stop({ id });
    await delay(500);
    await missingTask(id);
    await empty(id);
    check(!events.some((event) => event.completed), 'Cancelled transfer completed');
  } else if (['404', '503', 'bad URL', 'unwritable', 'disconnect'].includes(scenario)) {
    const params = spec(id, scenario);
    if (scenario === 'bad URL') params.url = 'http://[invalid';
    if (scenario === 'unwritable') {
      await Filesystem.writeFile({ ...file(id, 'blocker'), data: 'QQ==' });
      Object.assign(params, spec(id, 'ok', ios ? 'blocker/result' : 'blocker/subdir/result'));
    }
    const outcome = await start(params).then(
      () => finished,
      (e) => ({ error: e.message }),
    );
    const { error, errorCode, errorDomain } = outcome;
    if (scenario !== 'disconnect' || !ios) check(!outcome.completed, 'Unexpected success');
    if (scenario === 'bad URL') {
      check(ios ? error === 'Invalid parameters' : /invalid url host|invalid host/i.test(error), error);
    } else if (scenario === 'unwritable') {
      check(
        ios
          ? errorDomain === 'NSCocoaErrorDomain' && errorCode === 516
          : error === 'Could not create destination directory',
        JSON.stringify(outcome),
      );
      await verifySize(id, 'blocker', 1);
    } else if (scenario === 'disconnect') {
      await inFlight();
      if (ios) {
        check(outcome.completed && events.length === 1, JSON.stringify(outcome));
        await verifySize(id, 'result', 1048576);
      } else {
        check(/unexpected end of stream|connection reset/i.test(error), JSON.stringify(outcome));
        await empty(id);
      }
    } else {
      check(error === 'HTTP ' + scenario, JSON.stringify(outcome));
      await empty(id);
    }
  } else {
    if (scenario === 'recover') await checkInterruptedTransfer();
    const background = scenario === 'background';
    await start(spec(id, background ? 'background' : 'ok'));
    let hidden = false;
    if (background) {
      await inFlight();
      document.addEventListener('visibilitychange', () => {
        if (document.hidden) hidden = true;
      });
      status.textContent = 'Ready to background';
    }
    const result = await finished;
    check(!background || hidden, 'App stayed in the foreground');
    check(result.completed, result.error);
    await verifySize(id, 'result', background ? 1048576 : 65536);
  }
  if (['foreground', 'background', 'parallel batch', 'recover', 'memory pressure'].includes(scenario)) {
    await delay(2000);
    check(events.length === 1 && events[0].completed, 'Unexpected events: ' + JSON.stringify(events));
  }
  await Filesystem.rmdir({ ...folder(id), recursive: true });
}

async function checkInterruptedTransfer() {
  const { data: old } = await Filesystem.readFile({ ...marker, encoding: Encoding.UTF8 });
  check(/^e2e-[0-9]+$/.test(old), 'No interrupted transfer');
  const { files } = await Filesystem.readdir(folder(old));
  check(
    files.every((item) => !ios && item.name.endsWith('.capgo-download')),
    'Published an interrupted file',
  );
  // A background URLSession can outlive the app. Stop it before discarding its directory.
  if (ios) {
    await plugin.stop({ id: old }).catch((e) => check(e.message === 'Task not found', e.message));
  }
  await missingTask(old);
  await Filesystem.rmdir({ ...folder(old), recursive: true });
  await Filesystem.deleteFile(marker);
}

async function verifySize(id, name, size) {
  const info = await Filesystem.stat(file(id, name));
  check(info.size === size, name + ' size: ' + info.size);
}

for (const name of [
  'foreground',
  'background',
  'parallel batch',
  'invalid batch',
  'cancel',
  '404',
  '503',
  'bad URL',
  'unwritable',
  'disconnect',
  'interrupt',
  'recover',
  'memory pressure',
]) {
  const button = document.createElement('button');
  button.style.minHeight = '40px';
  button.textContent = name;
  button.onclick = async () => {
    panel.replaceChildren(status);
    status.textContent = 'Running ' + name;
    try {
      await report('running');
      await run(name);
      await plugin.removeAllListeners();
      await report('verified');
      status.textContent = 'Passed ' + name;
    } catch (error) {
      status.textContent = 'Failed ' + name + ': ' + error.message;
    }
  };
  panel.append(button);
}

// Signal only after the debug panel has mounted. Maestro still taps the actual scenario button.
requestAnimationFrame(() => report('ready'));
