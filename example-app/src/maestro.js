import { Capacitor } from '@capacitor/core';
import { Directory, Filesystem } from '@capacitor/filesystem';
import { CapacitorDownloader as plugin } from '@capgo/capacitor-downloader';

const ios = Capacitor.getPlatform() === 'ios';
const server = 'http://127.0.0.1:18765';
const directory = ios ? Directory.Documents : Directory.Data;
const panel = document.querySelector('main');
const status = document.createElement('strong');
panel.style.cssText = 'display:grid;grid-template-columns:1fr 1fr;padding:12px;gap:12px';
status.style.cssText = 'grid-column:span 2;overflow-wrap:anywhere';
panel.replaceChildren(status);
status.textContent = 'Downloader ready';

function check(condition, message) {
  if (!condition) throw new Error(message);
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
  let started;
  let finish;
  const inFlight = new Promise((resolve) => {
    started = resolve;
  });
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
      if (event.id === id && event.progress > 0 && event.progress < 1) started();
    }),
  ]);
  return { events, finished, inFlight };
}

async function run(scenario) {
  const id = 'e2e-' + Date.now();
  await Filesystem.mkdir({ ...folder(id), recursive: true });
  const start = (params) => plugin.download({ ...options, id, ...params });
  const { events, finished, inFlight } = await observe(id);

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
  } else if (scenario === 'parallel batch') {
    const files = [spec(id, 'a', 'one'), spec(id, 'b', 'two')];
    const task = await start({ files });
    const result = await finished;
    check(result.completed, result.error);
    check(task.childTaskIds?.length === 2, 'Missing child ids');
    for (const [index, child] of task.childTaskIds.entries()) {
      const state = await plugin.checkStatus({ id: child });
      check(state.state === 'DONE' || state.status === 8, 'Child incomplete');
      await verifySize(id, index === 0 ? 'one' : 'two', (index + 1) * 65536);
    }
  } else if (scenario === 'cancel' || scenario === 'interrupt') {
    await start(spec(id, 'slow'));
    await inFlight;
    check(!events.length, 'Transfer already ended');
    if (scenario === 'interrupt') {
      localStorage.setItem('interrupted', id);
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
      await inFlight;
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
      await inFlight;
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
  if (['foreground', 'background', 'parallel batch', 'recover'].includes(scenario)) {
    await delay(2000);
    check(events.length === 1 && events[0].completed, 'Unexpected events: ' + JSON.stringify(events));
  }
  await Filesystem.rmdir({ ...folder(id), recursive: true });
}

async function checkInterruptedTransfer() {
  const old = localStorage.getItem('interrupted');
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
  localStorage.removeItem('interrupted');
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
]) {
  const button = document.createElement('button');
  button.style.minHeight = '40px';
  button.textContent = name;
  button.onclick = async () => {
    panel.replaceChildren(status);
    status.textContent = 'Running ' + name;
    try {
      await run(name);
      await plugin.removeAllListeners();
      status.textContent = 'Passed ' + name;
    } catch (error) {
      status.textContent = 'Failed ' + name + ': ' + error.message;
    }
  };
  panel.append(button);
}
