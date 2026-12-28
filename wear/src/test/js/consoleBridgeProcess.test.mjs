import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const here = path.dirname(fileURLToPath(import.meta.url));
const assets = path.resolve(here, '../../main/assets/console');
const host = '127.0.0.1';
const python = findPython();
const powershell = process.platform === 'win32'
  ? path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe')
  : null;

function findPython() {
  const candidates = process.platform === 'win32'
    ? [process.env.PYTHON, 'python.exe', 'python3.exe']
    : [process.env.PYTHON, 'python3', 'python'];
  for (const candidate of candidates.filter(Boolean)) {
    const result = spawnSync(candidate, ['--version'], {
      encoding: 'utf8',
      timeout: 3000,
      windowsHide: true,
      stdio: ['ignore', 'ignore', 'ignore'],
    });
    if (result.status === 0) return candidate;
  }
  return null;
}

function reservePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once('error', reject);
    server.listen(0, host, () => {
      const { port } = server.address();
      server.close(error => error ? reject(error) : resolve(port));
    });
  });
}

function stopProcessTree(child) {
  if (!child?.pid) return;
  if (process.platform === 'win32') {
    spawnSync('taskkill.exe', ['/PID', String(child.pid), '/T', '/F'], {
      stdio: 'ignore',
      timeout: 5000,
      windowsHide: true,
    });
  }
  if (child.exitCode === null && child.signalCode === null) {
    try {
      child.kill('SIGTERM');
    } catch {
      // The process may have exited while its tree was being collected.
    }
  }
}

async function requestJson(url, token, options = {}, timeoutMs = 3000) {
  const response = await fetch(url, {
    ...options,
    headers: {
      'X-Bridge-Token': token,
      ...(options.body ? { 'Content-Type': 'application/json' } : {}),
      ...options.headers,
    },
    signal: AbortSignal.timeout(timeoutMs),
  });
  const body = await response.json();
  return { status: response.status, body };
}

async function withBridge(t, kind) {
  if (kind === 'powershell') {
    assert.ok(powershell && fs.existsSync(powershell), `Windows PowerShell executable not found: ${powershell}`);
  }
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'krono-bridge-process-'));
  const port = await reservePort();
  const token = randomBytes(32).toString('hex');
  const script = path.join(assets, kind === 'python' ? 'bridge.py' : 'bridge.ps1');
  const args = kind === 'python'
    ? [script, '--port', String(port), '--root', root, '--token', token]
    : [
        '-NoLogo', '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass',
        '-File', script, '-Port', String(port), '-Root', root, '-Token', token,
      ];
  const child = spawn(kind === 'python' ? python : powershell, args, {
    windowsHide: true,
    stdio: 'ignore',
  });
  t.after(() => {
    stopProcessTree(child);
    fs.rmSync(root, { recursive: true, force: true });
  });

  const baseUrl = `http://${host}:${port}`;
  let ready = false;
  const deadline = Date.now() + 12000;
  while (Date.now() < deadline && child.exitCode === null && child.signalCode === null) {
    try {
      const health = await requestJson(`${baseUrl}/health`, token, {}, 500);
      if (health.status === 200) {
        assert.deepEqual(health.body, {
          ok: true,
          bridge: 'krono-ephemeral-v1',
          rootName: path.basename(root),
        });
        ready = true;
        break;
      }
    } catch {
      await new Promise(resolve => setTimeout(resolve, 100));
    }
  }
  assert.equal(ready, true, `${kind} bridge did not become ready`);
  return { baseUrl, root, token };
}

async function verifyFileAndCommand(t, kind) {
  const { baseUrl, token } = await withBridge(t, kind);
  const content = 'bridge round trip: 雪 watch\n';
  const put = await requestJson(`${baseUrl}/file`, token, {
    method: 'PUT',
    body: JSON.stringify({ path: 'note.txt', content }),
  });
  assert.equal(put.status, 200);
  assert.deepEqual(put.body, { ok: true, path: 'note.txt', bytes: Buffer.byteLength(content) });

  const fileUrl = new URL(`${baseUrl}/file`);
  fileUrl.searchParams.set('path', 'note.txt');
  const get = await requestJson(fileUrl, token);
  assert.equal(get.status, 200);
  assert.deepEqual(get.body, {
    ok: true,
    path: 'note.txt',
    content,
    bytes: Buffer.byteLength(content),
  });

  const filesUrl = new URL(`${baseUrl}/files`);
  const files = await requestJson(filesUrl, token);
  assert.equal(files.status, 200, JSON.stringify(files.body));
  assert.deepEqual(files.body.entries, [{ name: 'note.txt', type: 'file', size: Buffer.byteLength(content) }]);
  assert.equal(files.body.truncated, false);

  const cmd = process.platform === 'win32' ? 'echo bridge-ok' : 'printf bridge-ok';
  const exec = await requestJson(`${baseUrl}/exec`, token, {
    method: 'POST',
    body: JSON.stringify({ cmd, timeoutSec: 2 }),
  });
  assert.equal(exec.status, 200);
  assert.equal(exec.body.ok, true);
  assert.equal(exec.body.exitCode, 0);
  assert.equal(exec.body.stdout.trim(), 'bridge-ok');
  assert.equal(exec.body.timedOut, false);
  assert.equal(exec.body.truncated, false);
}

test('Python bridge serves real loopback health, UTF-8 file round-trip and command output', {
  skip: python || process.env.PYTHON ? false : 'Python 3 interpreter is not available',
}, t => {
  assert.ok(python, `Configured Python interpreter is not available: ${process.env.PYTHON}`);
  return verifyFileAndCommand(t, 'python');
});

test('PowerShell bridge serves real loopback health, UTF-8 file round-trip and command output', {
  skip: powershell ? false : 'requires Windows PowerShell',
}, t => verifyFileAndCommand(t, 'powershell'));

async function verifyBoundedDirectoryListing(t, kind) {
  const { baseUrl, root, token } = await withBridge(t, kind);
  const dirs = ['dir-a', 'dir-m', 'dir-z'];
  for (const name of dirs) fs.mkdirSync(path.join(root, name));

  const files = Array.from({ length: 1002 }, (_, index) => `file-${String(index).padStart(4, '0')}.txt`);
  for (const name of files) fs.writeFileSync(path.join(root, name), '');

  const filesUrl = new URL(`${baseUrl}/files`);
  const listing = await requestJson(filesUrl, token);
  assert.equal(listing.status, 200, JSON.stringify(listing.body));
  assert.deepEqual(listing.body.entries.map(entry => entry.name), [...dirs, ...files.slice(0, 997)]);
  assert.equal(listing.body.truncated, true);
}

test('Python bridge lists the globally sorted first 1000 entries and reports truncation', {
  skip: python || process.env.PYTHON ? false : 'Python 3 interpreter is not available',
}, t => {
  assert.ok(python, `Configured Python interpreter is not available: ${process.env.PYTHON}`);
  return verifyBoundedDirectoryListing(t, 'python');
});

test('PowerShell bridge lists the globally sorted first 1000 entries and reports truncation', {
  skip: powershell ? false : 'requires Windows PowerShell',
}, t => verifyBoundedDirectoryListing(t, 'powershell'));

test('PowerShell bridge reports a timeout and unsuccessful exit for a blocking command', {
  skip: powershell ? false : 'requires Windows PowerShell',
}, async t => {
  const { baseUrl, token } = await withBridge(t, 'powershell');
  // The outer quotes keep executable paths with spaces intact under cmd.exe /c.
  const cmd = `""${process.execPath}" -e "setTimeout(() => {}, 10000)""`;
  const startedAt = performance.now();
  const exec = await requestJson(`${baseUrl}/exec`, token, {
    method: 'POST',
    body: JSON.stringify({ cmd, timeoutSec: 1 }),
  }, 8000);
  const elapsedMs = performance.now() - startedAt;

  assert.equal(exec.status, 200);
  assert.equal(exec.body.ok, true);
  assert.equal(exec.body.timedOut, true);
  assert.ok(Number.isInteger(exec.body.exitCode));
  assert.notEqual(exec.body.exitCode, 0);
  assert.ok(elapsedMs < 7000, `bounded command exceeded external watchdog: ${elapsedMs}ms`);
});
