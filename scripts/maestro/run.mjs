import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { appendFileSync, cpSync, existsSync, mkdirSync, readdirSync, statSync } from 'node:fs';
import { homedir } from 'node:os';
import { setTimeout as sleep } from 'node:timers/promises';
import { createTestServer } from './server.mjs';

const [, , platform, ...flows] = process.argv;
const android = platform === 'android';
if (!android && platform !== 'ios') throw new Error('Expected android or ios');
const device = android
  ? process.env.ANDROID_SERIAL || execFileSync('adb', ['get-serialno'], { encoding: 'utf8', timeout: 5000 }).trim()
  : process.env.IOS_UDID;
const pkg = 'app.capgo.downloader';
const port = 18765;
const socket = 'tcp:' + port;

function adb(args, timeout = 5000) {
  return execFileSync('adb', ['-s', device, ...args], { timeout, killSignal: 'SIGKILL', encoding: 'utf8' });
}

async function stopAndroid() {
  const deadline = performance.now() + 20000;
  const message = adb(['shell', 'am', 'force-stop', pkg]);
  if (/error|exception|failed/i.test(message)) throw new Error('force-stop failed: ' + message);
  // Clearing an existing task can schedule a delayed kill against the next launch.
  while (performance.now() < deadline) {
    const remaining = Math.max(1, Math.floor(deadline - performance.now()));
    const dump = adb(['shell', 'dumpsys', 'activity', 'activities'], Math.min(3000, remaining));
    if (!dump.includes('ACTIVITY MANAGER ACTIVITIES')) throw new Error('Invalid activity dump: ' + dump);
    if (!dump.includes(pkg + '/')) return;
    await sleep(Math.min(200, Math.max(0, deadline - performance.now())));
  }
  throw new Error('Activities still present after force-stop: ' + pkg);
}

function sendMemoryPressure() {
  if (android) {
    const message = adb(['shell', 'am', 'send-trim-memory', pkg, 'RUNNING_CRITICAL']);
    if (/error|exception|failed/i.test(message)) throw new Error(message);
    return;
  }
  // CoreSimulator exposes a separate memory warning file for each booted device.
  const path = execFileSync('xcrun', ['simctl', 'getenv', device, 'SIMULATOR_MEMORY_WARNINGS'], {
    encoding: 'utf8',
    timeout: 5000,
  }).trim();
  if (!path.endsWith('/' + device + '/data/var/run/memory_warning_simulation') || !existsSync(path)) {
    throw new Error('Missing simulator memory warning file for the selected device');
  }
  // UIKit reacts to a metadata change. Writing file contents alone is unreliable.
  execFileSync('touch', ['-c', path], { timeout: 5000 });
}

let child;
let deadline;
let activeFlow;
let stalled = false;
const started = Date.now();

// Keep Maestro and driver logs from this run when it fails, including a watchdog kill.
function saveDebugOutput() {
  const sources = [
    [homedir() + '/.maestro/tests', 'maestro-tests'],
    [homedir() + '/Library/Logs/maestro/xctest_runner_logs', 'xctest-runner-logs'],
  ];
  for (const [dir, name] of sources) {
    if (!existsSync(dir)) continue;
    for (const entry of readdirSync(dir)) {
      if (statSync(dir + '/' + entry).mtimeMs < started) continue;
      cpSync(dir + '/' + entry, output + '/' + name + '/' + entry, { recursive: true });
    }
  }
}

function monitor(name) {
  const label = name ?? 'Maestro startup';
  console.log('Starting ' + label);
  appendFileSync(output + '/progress.log', new Date().toISOString() + ' ' + label + '\n');

  // Switch from startup to the flow budget once. Launch announcements are not progress.
  const alreadyRunning = activeFlow !== undefined;
  activeFlow = name;
  if (alreadyRunning) return;
  const seconds = name ? 90 : 180;
  clearTimeout(deadline);
  deadline = setTimeout(() => {
    console.error((activeFlow ?? 'Maestro startup') + ' stalled for ' + seconds + 's without progress');
    stalled = true;
    process.kill(-child.pid, 'SIGKILL');
  }, seconds * 1000);
}

// The iOS run must not start adb or look for Android devices.
function maestroEnv() {
  const env = { ...process.env };
  if (!android) {
    for (const name of ['ANDROID_HOME', 'ANDROID_SDK_ROOT', 'ANDROID_SDK_HOME', 'ANDROID_SDK', 'ANDROID'])
      delete env[name];
  }
  return env;
}

const server = createTestServer(sendMemoryPressure, monitor, () => deadline.refresh());
const output = 'build/maestro-' + platform;
mkdirSync(output, { recursive: true });
if (android) await stopAndroid();
server.listen(port, '127.0.0.1');
await once(server, 'listening');
let reversed = false;
try {
  if (android) {
    adb(['reverse', '--no-rebind', socket, socket]);
    reversed = true;
  }
  child = spawn(
    'maestro',
    [
      ...(device ? ['--device', device] : []),
      'test',
      '--platform',
      platform,
      '--format',
      'JUNIT',
      '--output',
      output + '/report.xml',
      '--debug-output',
      output,
      '--test-output-dir',
      output,
      ...(flows.length ? flows : ['.maestro/flows']),
    ],
    { stdio: 'inherit', detached: true, env: maestroEnv() },
  );
  monitor();
  process.once('SIGINT', () => child.kill('SIGINT'));
  process.once('SIGTERM', () => child.kill('SIGTERM'));
  const [code] = await once(child, 'exit');
  process.exitCode = stalled ? 1 : (code ?? 1);
} finally {
  if (process.exitCode !== 0) {
    try {
      saveDebugOutput();
    } catch (error) {
      // Keep the original failure and the cleanup below.
      console.warn('Could not save debug output: ' + error.message);
    }
  }
  clearTimeout(deadline);
  server.close();
  server.closeAllConnections();
  if (reversed) adb(['reverse', '--remove', socket]);
}
