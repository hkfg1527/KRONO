import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const __dirname = path.dirname(fileURLToPath(import.meta.url));
const modulePath = path.resolve(__dirname, '../../main/assets/console/pc-files.js');

function loadPcFiles() {
  delete require.cache[modulePath];
  return require(modulePath);
}

class MemoryFileHandle {
  constructor(name, content = '', opts = {}) {
    this.kind = 'file';
    this.name = name;
    this.data = typeof content === 'string' ? new TextEncoder().encode(content) : new Uint8Array(content);
    this.mimeType = opts.mimeType || 'text/plain; charset=utf-8';
    this.lastModified = opts.lastModified || 1700000000000;
    this.writableAllowed = opts.writableAllowed !== false;
    this.permissionState = opts.permissionState || (this.writableAllowed ? 'granted' : 'prompt');
  }

  async getFile() {
    const bytes = this.data;
    return {
      name: this.name,
      size: bytes.byteLength,
      type: this.mimeType,
      lastModified: this.lastModified,
      async text() {
        return new TextDecoder('utf-8').decode(bytes);
      },
      async arrayBuffer() {
        return bytes.slice().buffer;
      },
    };
  }

  async createWritable() {
    if (!this.writableAllowed) {
      throw new DOMException('Write denied', 'NotAllowedError');
    }
    const handle = this;
    const chunks = [];
    return {
      async write(chunk) {
        if (typeof chunk === 'string') {
          chunks.push(new TextEncoder().encode(chunk));
        } else if (chunk instanceof Uint8Array) {
          chunks.push(new Uint8Array(chunk));
        } else if (chunk instanceof ArrayBuffer) {
          chunks.push(new Uint8Array(chunk));
        } else {
          throw new TypeError('unsupported chunk');
        }
      },
      async close() {
        const total = chunks.reduce((sum, c) => sum + c.byteLength, 0);
        const merged = new Uint8Array(total);
        let offset = 0;
        for (const c of chunks) {
          merged.set(c, offset);
          offset += c.byteLength;
        }
        handle.data = merged;
        handle.lastModified += 1;
      },
    };
  }
}

class MemoryDirectoryHandle {
  constructor(name, opts = {}) {
    this.kind = 'directory';
    this.name = name;
    this.children = new Map();
    this.permission = opts.permission || 'granted';
    this.requestPermissionResult = opts.requestPermissionResult || this.permission;
    this.queryPermissionCalls = 0;
    this.requestPermissionCalls = 0;
  }

  async queryPermission(descriptor) {
    this.queryPermissionCalls += 1;
    if (descriptor && descriptor.mode === 'readwrite') {
      return this.permission;
    }
    return this.permission === 'denied' ? 'denied' : 'granted';
  }

  async requestPermission(descriptor) {
    this.requestPermissionCalls += 1;
    if (descriptor && descriptor.mode === 'readwrite') {
      this.permission = this.requestPermissionResult;
      return this.permission;
    }
    return 'granted';
  }

  async getDirectoryHandle(name, opts = {}) {
    if (this.children.has(name)) {
      const existing = this.children.get(name);
      if (existing.kind !== 'directory') throw new Error('type mismatch');
      return existing;
    }
    if (!opts.create) {
      const err = new Error('not found');
      err.name = 'NotFoundError';
      throw err;
    }
    const created = new MemoryDirectoryHandle(name, {
      permission: this.permission,
      requestPermissionResult: this.requestPermissionResult,
    });
    this.children.set(name, created);
    return created;
  }

  async getFileHandle(name, opts = {}) {
    if (this.children.has(name)) {
      const existing = this.children.get(name);
      if (existing.kind !== 'file') throw new Error('type mismatch');
      return existing;
    }
    if (!opts.create) {
      const err = new Error('not found');
      err.name = 'NotFoundError';
      throw err;
    }
    const created = new MemoryFileHandle(name, '', {
      writableAllowed: this.permission === 'granted',
      permissionState: this.permission,
    });
    this.children.set(name, created);
    return created;
  }

  async removeEntry(name) {
    if (!this.children.has(name)) {
      const err = new Error('not found');
      err.name = 'NotFoundError';
      throw err;
    }
    this.children.delete(name);
  }

  async *entries() {
    for (const [k, v] of this.children.entries()) {
      yield [k, v];
    }
  }
}

test('detectCapabilities chooses fs-access on localhost/https and sandbox-upload on plain LAN HTTP', () => {
  const { detectCapabilities } = loadPcFiles();

  const localOk = detectCapabilities({
    isSecureContext: true,
    location: { protocol: 'http:', hostname: '127.0.0.1', port: '8080' },
    showDirectoryPicker: async () => new MemoryDirectoryHandle('work'),
  });
  assert.equal(localOk.mode, 'fs-access');
  assert.equal(localOk.supportsDirectoryPicker, true);
  assert.equal(localOk.requiresSecureContext, false);
  assert.equal(localOk.adbForwardCommand, null);

  const lanHttp = detectCapabilities({
    isSecureContext: false,
    location: { protocol: 'http:', hostname: '192.168.1.42', port: '8080' },
  });
  assert.equal(lanHttp.mode, 'sandbox-upload');
  assert.equal(lanHttp.supportsDirectoryPicker, false);
  assert.equal(lanHttp.requiresSecureContext, true);
  assert.equal(lanHttp.adbForwardCommand, 'adb forward tcp:8080 tcp:8080');

  const safariHttps = detectCapabilities({
    isSecureContext: true,
    location: { protocol: 'https:', hostname: 'console.local', port: '' },
  });
  assert.equal(safariHttps.mode, 'sandbox-upload');
  assert.equal(safariHttps.supportsDirectoryPicker, false);
  assert.equal(safariHttps.requiresSecureContext, false);
});

test('normalizeSafeRelPath rejects traversal, absolute paths, drives, ADS, null bytes, and reserved names', () => {
  const { normalizeSafeRelPath } = loadPcFiles();

  assert.deepEqual(normalizeSafeRelPath('notes/todo.md'), {
    ok: true,
    normalized: 'notes/todo.md',
    segments: ['notes', 'todo.md'],
  });
  assert.deepEqual(normalizeSafeRelPath('./sub//a.txt'), {
    ok: true,
    normalized: 'sub/a.txt',
    segments: ['sub', 'a.txt'],
  });
  assert.deepEqual(normalizeSafeRelPath('', { allowRoot: true }), {
    ok: true,
    normalized: '',
    segments: [],
  });

  const rejected = [
    '',
    '../secret.txt',
    'a/../../secret.txt',
    '/etc/passwd',
    '\\windows\\system32',
    'C:\\Users\\a.txt',
    'C:relative.txt',
    'file.txt:stream',
    'bad\u0000name.txt',
    'bad\nname.txt',
    'CON',
    'sub/nul.txt',
    'COM1.log',
    'a/'.repeat(17) + 'deep.txt',
    'x'.repeat(513),
  ];
  for (const input of rejected) {
    const res = normalizeSafeRelPath(input);
    assert.equal(res.ok, false, `must reject: ${JSON.stringify(input)}`);
    assert.ok(res.error, `must provide error code for: ${JSON.stringify(input)}`);
  }
});

test('fs-access session enforces authorization, bounded listing, size cap, write/delete receipts, and zero content leaks', async () => {
  const { createPcFilesSession, MAX_LIST_ENTRIES, MAX_FILE_BYTES } = loadPcFiles();
  const root = new MemoryDirectoryHandle('demo');
  root.children.set('hello.txt', new MemoryFileHandle('hello.txt', 'hello secret body'));
  const sub = new MemoryDirectoryHandle('docs');
  sub.children.set('plan.md', new MemoryFileHandle('plan.md', '# plan'));
  root.children.set('docs', sub);

  const session = createPcFilesSession({
    isSecureContext: true,
    location: { protocol: 'http:', hostname: '127.0.0.1', port: '8080' },
    showDirectoryPicker: async () => root,
    now: () => 1700000001000,
  });

  const beforeAuth = await session.list('');
  assert.equal(beforeAuth.receipt.ok, false);
  assert.equal(beforeAuth.receipt.outcome, 'declined');
  assert.equal(beforeAuth.receipt.error, 'not_authorized');

  const auth = await session.authorizeDirectory('readwrite');
  assert.equal(auth.receipt.ok, true);
  assert.equal(auth.receipt.outcome, 'succeeded');
  assert.equal(auth.receipt.mode, 'fs-access');
  assert.equal(auth.directoryName, 'demo');

  const listed = await session.list('');
  assert.equal(listed.receipt.ok, true);
  assert.equal(listed.entries.length, 2);
  assert.equal(listed.receipt.truncated, false);

  const readRes = await session.readFile('hello.txt');
  assert.equal(readRes.receipt.ok, true);
  assert.equal(readRes.text, 'hello secret body');
  assert.equal(JSON.stringify(readRes.receipt).includes('hello secret body'), false);

  const travRes = await session.readFile('../outside.txt');
  assert.equal(travRes.receipt.ok, false);
  assert.equal(travRes.receipt.error, 'path_outside_root');

  const writeRes = await session.writeFile('docs/new.txt', 'new content');
  assert.equal(writeRes.receipt.ok, true);
  assert.equal(writeRes.receipt.outcome, 'succeeded');
  assert.equal(writeRes.receipt.bytes, 11);
  assert.equal(JSON.stringify(writeRes.receipt).includes('new content'), false);

  const readBack = await session.readFile('docs/new.txt');
  assert.equal(readBack.text, 'new content');

  const delRes = await session.deleteFile('docs/new.txt');
  assert.equal(delRes.receipt.ok, true);
  assert.equal(delRes.receipt.outcome, 'succeeded');

  // Verify size guard fails closed before loading huge file
  root.children.set('huge.bin', new MemoryFileHandle('huge.bin', new Uint8Array(MAX_FILE_BYTES + 1)));
  const hugeRes = await session.readFile('huge.bin');
  assert.equal(hugeRes.receipt.ok, false);
  assert.equal(hugeRes.receipt.error, 'file_too_large');

  // Verify listing cap sets truncated=true
  const bigDir = new MemoryDirectoryHandle('big');
  for (let i = 0; i < MAX_LIST_ENTRIES + 5; i += 1) {
    bigDir.children.set(`f${i}.txt`, new MemoryFileHandle(`f${i}.txt`, 'x'));
  }
  root.children.set('big', bigDir);
  const bigList = await session.list('big');
  assert.equal(bigList.entries.length, MAX_LIST_ENTRIES);
  assert.equal(bigList.receipt.truncated, true);
});

test('fs-access write refuses silently succeeding when readwrite permission is denied', async () => {
  const { createPcFilesSession } = loadPcFiles();
  const root = new MemoryDirectoryHandle('readonly', {
    permission: 'prompt',
    requestPermissionResult: 'denied',
  });
  root.children.set('note.txt', new MemoryFileHandle('note.txt', 'keep me', { writableAllowed: false }));

  const session = createPcFilesSession({
    isSecureContext: true,
    location: { protocol: 'http:', hostname: 'localhost', port: '8080' },
    showDirectoryPicker: async () => root,
  });

  await session.authorizeDirectory('read');
  const writeRes = await session.writeFile('note.txt', 'overwrite');
  assert.equal(writeRes.receipt.ok, false);
  assert.equal(writeRes.receipt.outcome, 'declined');
  assert.equal(writeRes.receipt.error, 'permission_denied');
  assert.equal(root.requestPermissionCalls, 1);

  const readRes = await session.readFile('note.txt');
  assert.equal(readRes.text, 'keep me');
});

test('sandbox-upload fallback supports in-memory import, edit, export as requested, and full cleanup on close', async () => {
  const { createPcFilesSession } = loadPcFiles();
  const revokedUrls = [];
  const createdUrls = [];
  const clickedLinks = [];
  let seq = 0;

  const session = createPcFilesSession({
    isSecureContext: false,
    location: { protocol: 'http:', hostname: '192.168.1.9', port: '8080' },
    urlApi: {
      createObjectURL(blob) {
        seq += 1;
        const url = `blob:krono-test-${seq}`;
        createdUrls.push({ url, size: blob.size, type: blob.type });
        return url;
      },
      revokeObjectURL(url) {
        revokedUrls.push(url);
      },
    },
    triggerDownload({ href, download }) {
      clickedLinks.push({ href, download });
    },
  });

  const imported = await session.importVirtualFile('draft.txt', 'alpha');
  assert.equal(imported.receipt.ok, true);
  assert.equal(imported.receipt.mode, 'sandbox-upload');
  assert.equal(imported.receipt.outcome, 'succeeded');

  const updated = await session.writeFile('draft.txt', 'alpha beta');
  assert.equal(updated.receipt.ok, true);

  const listed = await session.list('');
  assert.equal(listed.entries.length, 1);
  assert.equal(listed.entries[0].path, 'draft.txt');
  assert.equal(listed.entries[0].size, 10);

  const exported = await session.exportFile('draft.txt');
  assert.equal(exported.receipt.ok, true);
  assert.equal(exported.receipt.outcome, 'requested');
  assert.equal(createdUrls.length, 1);
  assert.equal(clickedLinks.length, 1);
  assert.equal(clickedLinks[0].download, 'draft.txt');

  const cleared = session.clearSession();
  assert.equal(cleared.receipt.ok, true);
  assert.equal(cleared.receipt.outcome, 'succeeded');
  assert.deepEqual(revokedUrls, ['blob:krono-test-1']);
  assert.equal(session.getReceipts().length, 1);
  assert.equal(session.getReceipts()[0].action, 'clear');

  const afterClear = await session.list('');
  assert.equal(afterClear.entries.length, 0);
  assert.equal(session.getReceipts().length, 2);
  assert.equal(session.getReceipts()[1].action, 'list');
});

test('pc-files.js never accesses persistent browser storage APIs or wildcard origins', () => {
  const source = fs.readFileSync(modulePath, 'utf8');
  for (const forbidden of [
    'localStorage',
    'sessionStorage',
    'indexedDB',
    'document.cookie',
    'caches.open',
    'X-Console-Token',
  ]) {
    assert.equal(source.includes(forbidden), false, `pc-files.js must not reference ${forbidden}`);
  }
});

test('local file browser filters, navigates and previews without discarding the editor', async () => {
  class Field {
    value = '';
    children = [];
    dataset = {};
    addEventListener(event, listener) { this[event] = listener; }
    set textContent(text) { this.text = text; this.children = []; }
    get textContent() { return this.text || ''; }
    appendChild(el) { this.children.push(el); }
    setAttribute(key, value) { this[key] = value; }
    find(label) { return this.text === label ? this : this.children.map(child => child.find(label)).find(Boolean); }
  }
  const fields = {};
  const doc = { createElement: () => new Field(), getElementById: key => (fields[key] ??= new Field()) };
  const win = { document: doc, addEventListener() {}, confirm: () => false, location: { protocol:'http:', hostname:'192.168.0.1' } };
  const session = loadPcFiles().mountUi(win);
  await session.importVirtualFile('box/a.txt', 'small');
  await session.importVirtualFile('box/z.md', '<script>test</script>');
  await fields.pfRefreshBtn.click();
  await fields.pfFileList.find('进入').click();
  assert.equal(fields.pfDirInput.value, 'box');
  fields.pfSort.value='size'; fields.pfSort.change();
  assert.ok(fields.pfFileList.children[0].find('[文件] z.md'));
  fields.pfSearch.value='Z.MD'; fields.pfSearch.input();
  assert.equal(fields.pfFileList.children.length,1);
  fields.pfEditor.value='draft';
  await fields.pfFileList.find('预览').click();
  assert.equal(fields.pfPreviewText.textContent,'<script>test</script>');
  await fields.pfFileList.find('打开').click();
  assert.equal(fields.pfEditor.value,'draft');
  await fields.pfSelectVisible.click();
  assert.equal(fields.pfExportSelected.disabled,false);
  await fields.pfExportSelected.click();
  assert.equal(session.getReceipts().some(r => r.action === 'export'),false);
  win.confirm = () => true;
  await fields.pfExportSelected.click();
  const exports = session.getReceipts().filter(r => r.action === 'export');
  assert.equal(exports.length, 1);
  assert.equal(exports[0].path, 'box/z.md');
  assert.equal(exports[0].outcome, 'requested');
  await fields.pfCrumbs.find('根目录').click();
  assert.equal(fields.pfDirInput.value,'');
  assert.equal(fields.pfExportSelected.disabled,true);
  assert.equal(fields.pfPreviewText.textContent,'');
  session.clearSession();
});

test('sandbox-upload bounds retained object URLs, revokes on replace and cap, and revokes all on clear', async () => {
  const { createPcFilesSession, MAX_ACTIVE_OBJECT_URLS } = loadPcFiles();
  assert.equal(typeof MAX_ACTIVE_OBJECT_URLS, 'number');
  assert.ok(MAX_ACTIVE_OBJECT_URLS >= 10 && MAX_ACTIVE_OBJECT_URLS <= 32);

  let seq = 0;
  const revoked = [];
  const created = [];
  const session = createPcFilesSession({
    isSecureContext: false,
    location: { protocol: 'http:', hostname: '192.168.1.9', port: '8080' },
    urlApi: {
      createObjectURL() {
        seq += 1;
        const href = `blob:krono-cap-${seq}`;
        created.push(href);
        return href;
      },
      revokeObjectURL(href) {
        revoked.push(href);
      },
    },
    triggerDownload() {},
  });

  await session.importVirtualFile('dup.txt', 'v1');
  await session.exportFile('dup.txt');
  await session.exportFile('dup.txt');
  assert.deepEqual(revoked, ['blob:krono-cap-1']);

  for (let i = 0; i < MAX_ACTIVE_OBJECT_URLS; i += 1) {
    await session.importVirtualFile(`f${i}.txt`, `body-${i}`);
    await session.exportFile(`f${i}.txt`);
  }
  // dup.txt URL (blob:krono-cap-2) should have been evicted once cap was exceeded.
  assert.ok(revoked.includes('blob:krono-cap-2'));
  assert.equal(revoked.length, 2);

  session.clearSession();
  assert.equal(new Set(revoked).size, created.length);
});

test('sandbox-upload keeps export URLs valid for dispatch then revokes them after a bounded delay', async () => {
  const { createPcFilesSession } = loadPcFiles();

  const revoked = [];
  const timers = [];
  const downloads = [];
  const session = createPcFilesSession({
    isSecureContext: false,
    location: { protocol: 'http:', hostname: '192.168.1.9', port: '8080' },
    urlApi: {
      createObjectURL() { return 'blob:krono-expiring'; },
      revokeObjectURL(href) { revoked.push(href); },
    },
    setTimeout(callback, delay) {
      const timer = { callback, delay, cleared: false };
      timers.push(timer);
      return timer;
    },
    clearTimeout(timer) { timer.cleared = true; },
    triggerDownload(link) { downloads.push(link); },
  });

  await session.importVirtualFile('export.txt', 'payload');
  const result = await session.exportFile('export.txt');

  assert.equal(result.receipt.outcome, 'requested');
  assert.deepEqual(downloads, [{ href: 'blob:krono-expiring', download: 'export.txt' }]);
  assert.deepEqual(revoked, []);
  assert.equal(timers.length, 1);
  assert.equal(timers[0].delay, 60_000);

  timers[0].callback();
  assert.deepEqual(revoked, ['blob:krono-expiring']);
});

test('sandbox-upload rejects file and directory path conflicts while preserving sibling paths', async () => {
  const { createPcFilesSession } = loadPcFiles();
  const session = createPcFilesSession({
    isSecureContext: false,
    location: { protocol: 'http:', hostname: '192.168.1.9', port: '8080' },
  });

  const ancestorFile = await session.importVirtualFile('alpha', 'file-content');
  assert.equal(ancestorFile.receipt.ok, true);
  const nestedWrite = await session.writeFile('alpha/child.txt', 'child-content');
  assert.equal(nestedWrite.receipt.ok, false);
  assert.equal(nestedWrite.receipt.error, 'path_conflict');
  assert.deepEqual((await session.list('')).entries, [
    { name: 'alpha', path: 'alpha', kind: 'file', size: 12 },
  ]);

  const descendantFile = await session.importVirtualFile('reports/2026/log.txt', 'log');
  assert.equal(descendantFile.receipt.ok, true);
  const ancestorWrite = await session.writeFile('reports', 'not-a-directory');
  assert.equal(ancestorWrite.receipt.ok, false);
  assert.equal(ancestorWrite.receipt.error, 'path_conflict');

  const siblingFile = await session.importVirtualFile('reports/summary.txt', 'summary');
  assert.equal(siblingFile.receipt.ok, true);
  const overwrite = await session.writeFile('reports/2026/log.txt', 'updated log');
  assert.equal(overwrite.receipt.ok, true);
  assert.equal((await session.readFile('reports/2026/log.txt')).text, 'updated log');
});

test('sandbox-upload enforces total file count and total byte caps cleanly', async () => {
  const {
    createPcFilesSession,
    MAX_FILE_BYTES,
    MAX_VIRTUAL_FILES,
    MAX_VIRTUAL_TOTAL_BYTES,
  } = loadPcFiles();
  assert.equal(typeof MAX_VIRTUAL_FILES, 'number');
  assert.equal(typeof MAX_VIRTUAL_TOTAL_BYTES, 'number');

  // Count cap
  const countSession = createPcFilesSession({
    isSecureContext: false,
    location: { protocol: 'http:', hostname: '192.168.1.9', port: '8080' },
  });
  for (let i = 0; i < MAX_VIRTUAL_FILES; i += 1) {
    const res = await countSession.importVirtualFile(`c${i}.txt`, 'ok');
    assert.equal(res.receipt.ok, true);
  }
  const overCount = await countSession.importVirtualFile('overflow.txt', 'nope');
  assert.equal(overCount.receipt.ok, false);
  assert.equal(overCount.receipt.error, 'too_many_files');
  // Overwriting an existing file still works at count cap.
  const overwrite = await countSession.writeFile('c0.txt', 'updated');
  assert.equal(overwrite.receipt.ok, true);
  // Deleting frees a slot.
  await countSession.deleteFile('c1.txt');
  const afterDelete = await countSession.importVirtualFile('replacement.txt', 'yes');
  assert.equal(afterDelete.receipt.ok, true);

  // Total byte cap
  const byteSession = createPcFilesSession({
    isSecureContext: false,
    location: { protocol: 'http:', hostname: '192.168.1.9', port: '8080' },
  });
  const chunk = new Uint8Array(MAX_FILE_BYTES);
  const maxFullFiles = Math.floor(MAX_VIRTUAL_TOTAL_BYTES / MAX_FILE_BYTES);
  for (let i = 0; i < maxFullFiles; i += 1) {
    const res = await byteSession.importVirtualFile(`b${i}.bin`, chunk);
    assert.equal(res.receipt.ok, true);
  }
  const overBytes = await byteSession.importVirtualFile('extra.bin', new Uint8Array(1));
  assert.equal(overBytes.receipt.ok, false);
  assert.equal(overBytes.receipt.error, 'storage_limit_exceeded');
  // Existing file must remain intact after rejected write/import.
  const checkExisting = await byteSession.writeFile('b0.bin', chunk);
  assert.equal(checkExisting.receipt.ok, true);
  // Clearing resets the byte accounting.
  byteSession.clearSession();
  const afterClear = await byteSession.importVirtualFile('fresh.bin', chunk);
  assert.equal(afterClear.receipt.ok, true);
});
