#!/usr/bin/env node
// Renders every screen of every direction to an exact 1920x1080 PNG.
//
//   node render.mjs              all directions
//   node render.mjs a-board      one direction
//
// Needs Node 22+ and Google Chrome or Chromium; no npm packages.
// Set CHROME=/path/to/chrome to choose the browser.
// It drives Chrome over the DevTools protocol and captures only after fonts
// have loaded and two frames have painted, so repeated runs give identical files.
import { spawn } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const root = dirname(fileURLToPath(import.meta.url));
const directions = process.argv.length > 2 ? process.argv.slice(2) : ['a-board', 'b-cinema', 'c-ambient'];
const screens = ['home', 'details', 'player', 'search'];
const chrome = [process.env.CHROME, '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  '/usr/bin/chromium', '/usr/bin/chromium-browser', '/usr/bin/google-chrome'].find((p) => p && existsSync(p));
if (!chrome) throw new Error('Chrome not found. Set CHROME=/path/to/chrome.');

const profile = mkdtempSync(join(tmpdir(), 'velvet-render-'));
const proc = spawn(chrome, ['--headless=new', '--remote-debugging-port=0', `--user-data-dir=${profile}`,
  '--hide-scrollbars', '--allow-file-access-from-files', '--no-first-run', 'about:blank'], { stdio: ['ignore', 'ignore', 'pipe'] });
const wsUrl = await new Promise((resolve, reject) => {
  let err = '';
  proc.stderr.on('data', (d) => { err += d; const m = err.match(/DevTools listening on (ws:\/\/\S+)/); if (m) resolve(m[1]); });
  proc.on('exit', () => reject(new Error('Chrome exited before DevTools was ready:\n' + err)));
});

const ws = new WebSocket(wsUrl);
await new Promise((r) => ws.addEventListener('open', r, { once: true }));
let nextId = 0;
const pending = new Map(), waiters = [];
ws.addEventListener('message', (e) => {
  const msg = JSON.parse(e.data);
  if (msg.id && pending.has(msg.id)) {
    const { resolve, reject } = pending.get(msg.id);
    pending.delete(msg.id);
    msg.error ? reject(new Error(msg.error.message)) : resolve(msg.result);
  } else if (msg.method) {
    const i = waiters.findIndex((w) => w.method === msg.method);
    if (i >= 0) waiters.splice(i, 1)[0].resolve(msg.params);
  }
});
const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
  const id = ++nextId;
  pending.set(id, { resolve, reject });
  ws.send(JSON.stringify({ id, method, params, sessionId }));
});
const once = (method) => new Promise((resolve) => waiters.push({ method, resolve }));

try {
  const { targetId } = await send('Target.createTarget', { url: 'about:blank' });
  const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true });
  await send('Page.enable', {}, sessionId);
  await send('Emulation.setDeviceMetricsOverride', { width: 1920, height: 1080, deviceScaleFactor: 1, mobile: false }, sessionId);
  for (const d of directions) {
    mkdirSync(join(root, d), { recursive: true });
    for (const [i, s] of screens.entries()) {
      const loaded = once('Page.loadEventFired');
      await send('Page.navigate', { url: pathToFileURL(join(root, 'src', d, `${s}.html`)).href }, sessionId);
      await loaded;
      const ready = await send('Runtime.evaluate', {
        awaitPromise: true, returnByValue: true,
        expression: `document.fonts.ready.then(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() =>
          r(document.getElementById('screen').children.length)))))`,
      }, sessionId);
      if (!ready.result.value) throw new Error(`${d}/${s}: the screen rendered nothing`);
      const shot = await send('Page.captureScreenshot', { format: 'png', clip: { x: 0, y: 0, width: 1920, height: 1080, scale: 1 } }, sessionId);
      const out = join(root, d, `0${i + 1}-${s}.png`);
      writeFileSync(out, Buffer.from(shot.data, 'base64'));
      console.log(out);
    }
  }
} finally {
  ws.close();
  proc.kill();
  await new Promise((r) => proc.on('exit', r));
  rmSync(profile, { recursive: true, force: true });
}
