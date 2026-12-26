/* KRONO pure-browser PC files workspace (in-memory only, zero disk persistence).
 * Supports File System Access API on secure contexts (HTTPS / localhost / adb forward)
 * and falls back to bounded in-memory import/edit/download on plain LAN HTTP or browsers
 * without showDirectoryPicker. All handles, buffers, and object URLs clear on close.
 */
(function initKronoPcFiles(root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) {
    module.exports = api;
  }
  if (root && typeof root === 'object') {
    root.KronoPcFiles = api;
    if (typeof root.document === 'object' && root.document) {
      if (root.document.readyState === 'loading') {
        root.document.addEventListener('DOMContentLoaded', () => api.mountUi(root));
      } else {
        api.mountUi(root);
      }
    }
  }
}(typeof globalThis !== 'undefined' ? globalThis : this, () => {
  const MAX_LIST_ENTRIES = 500;
  const MAX_FILE_BYTES = 512 * 1024;
  const MAX_PATH_CHARS = 512;
  const MAX_DEPTH = 16;
  const MAX_RECEIPTS = 100;

  const RESERVED_WIN_NAME = /^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\..*)?$/i;

  function encodeUtf8(value) {
    if (value instanceof Uint8Array) return new Uint8Array(value);
    if (value instanceof ArrayBuffer) return new Uint8Array(value.slice(0));
    return new TextEncoder().encode(String(value ?? ''));
  }

  function decodeUtf8(bytes) {
    return new TextDecoder('utf-8').decode(bytes);
  }

  function isLoopbackHost(hostname) {
    const h = String(hostname || '').toLowerCase();
    return h === 'localhost' || h === '127.0.0.1' || h === '[::1]' || h === '::1';
  }

  function detectCapabilities(env = {}) {
    const loc = env.location || {};
    const protocol = String(loc.protocol || '').toLowerCase();
    const hostname = String(loc.hostname || '');
    const port = String(loc.port || '8080') || '8080';
    const isSecure = Boolean(env.isSecureContext) || protocol === 'https:' || isLoopbackHost(hostname);
    const hasPicker = typeof env.showDirectoryPicker === 'function';
    const supportsDirectoryPicker = isSecure && hasPicker;
    const requiresSecureContext = !isSecure;
    const adbForwardCommand = requiresSecureContext
      ? `adb forward tcp:${port} tcp:${port}`
      : null;

    return {
      mode: supportsDirectoryPicker ? 'fs-access' : 'sandbox-upload',
      supportsDirectoryPicker,
      requiresSecureContext,
      adbForwardCommand,
      originHost: hostname,
      originPort: port,
    };
  }

  function normalizeSafeRelPath(rawPath, opts = {}) {
    const allowRoot = Boolean(opts.allowRoot);
    if (typeof rawPath !== 'string') {
      return { ok: false, error: 'bad_path' };
    }
    if (rawPath.length > MAX_PATH_CHARS) {
      return { ok: false, error: 'path_too_long' };
    }
    for (let i = 0; i < rawPath.length; i += 1) {
      const code = rawPath.charCodeAt(i);
      if (code === 0) return { ok: false, error: 'path_outside_root' };
      if (code < 0x20 || code === 0x7f) return { ok: false, error: 'bad_path' };
    }
    const trimmed = rawPath.trim();
    if (trimmed === '' || trimmed === '.') {
      if (allowRoot) return { ok: true, normalized: '', segments: [] };
      return { ok: false, error: 'bad_path' };
    }
    if (trimmed.startsWith('/') || trimmed.startsWith('\\')) {
      return { ok: false, error: 'path_outside_root' };
    }
    if (/^[a-zA-Z]:/.test(trimmed)) {
      return { ok: false, error: 'path_outside_root' };
    }
    const unified = trimmed.replace(/\\/g, '/');
    const rawSegments = unified.split('/');
    const segments = [];
    for (const seg of rawSegments) {
      if (seg === '' || seg === '.') continue;
      if (seg === '..') return { ok: false, error: 'path_outside_root' };
      if (seg.includes(':')) return { ok: false, error: 'path_outside_root' };
      if (RESERVED_WIN_NAME.test(seg)) return { ok: false, error: 'reserved_name' };
      segments.push(seg);
    }
    if (segments.length === 0) {
      if (allowRoot) return { ok: true, normalized: '', segments: [] };
      return { ok: false, error: 'bad_path' };
    }
    if (segments.length > MAX_DEPTH) {
      return { ok: false, error: 'path_too_deep' };
    }
    return { ok: true, normalized: segments.join('/'), segments };
  }

  function createPcFilesSession(env = {}) {
    const caps = detectCapabilities(env);
    const nowFn = typeof env.now === 'function' ? env.now : () => Date.now();
    const urlApi = env.urlApi || (typeof URL === 'function' ? URL : null);
    const triggerDownload = typeof env.triggerDownload === 'function'
      ? env.triggerDownload
      : defaultTriggerDownload;

    let directoryHandle = null;
    let directoryName = '';
    const virtualFiles = new Map();
    const activeObjectUrls = new Set();
    let receipts = [];

    function pushReceipt({ ok, action, mode, path, outcome, bytes = 0, truncated = false, error = null }) {
      const receipt = {
        ok: Boolean(ok),
        action,
        mode: mode || caps.mode,
        path: String(path || ''),
        outcome,
        bytes: Number(bytes) || 0,
        truncated: Boolean(truncated),
        tsMs: nowFn(),
      };
      if (error) receipt.error = String(error);
      receipts.push(receipt);
      if (receipts.length > MAX_RECEIPTS) {
        receipts = receipts.slice(receipts.length - MAX_RECEIPTS);
      }
      return receipt;
    }

    function currentMode() {
      return directoryHandle ? 'fs-access' : caps.mode;
    }

    async function ensureFsPermission(handle, mode) {
      if (!handle) return false;
      if (typeof handle.queryPermission === 'function') {
        const state = await handle.queryPermission({ mode });
        if (state === 'granted') return true;
        if (typeof handle.requestPermission === 'function') {
          const next = await handle.requestPermission({ mode });
          return next === 'granted';
        }
        return false;
      }
      return true;
    }

    async function walkDirectory(segments, createParents) {
      let dir = directoryHandle;
      for (const seg of segments) {
        dir = await dir.getDirectoryHandle(seg, { create: Boolean(createParents) });
      }
      return dir;
    }

    function defaultTriggerDownload({ href, download }) {
      if (typeof document === 'undefined' || !document.createElement) return;
      const link = document.createElement('a');
      link.href = href;
      link.download = download;
      link.rel = 'noopener';
      link.style.display = 'none';
      document.body.appendChild(link);
      link.click();
      link.remove();
    }

    function queueBlobDownload(fileName, bytes, mimeType) {
      if (!urlApi || typeof urlApi.createObjectURL !== 'function') {
        return { ok: false, error: 'download_unavailable' };
      }
      const blob = new Blob([bytes], { type: mimeType || 'application/octet-stream' });
      const href = urlApi.createObjectURL(blob);
      activeObjectUrls.add(href);
      triggerDownload({ href, download: fileName });
      return { ok: true, bytes: bytes.byteLength };
    }

    async function authorizeDirectory(mode = 'readwrite') {
      if (!caps.supportsDirectoryPicker) {
        const receipt = pushReceipt({
          ok: false,
          action: 'authorize',
          mode: 'sandbox-upload',
          path: '',
          outcome: 'unsupported',
          error: caps.requiresSecureContext ? 'secure_context_required' : 'picker_unsupported',
        });
        return { receipt, directoryName: '' };
      }
      try {
        const handle = await env.showDirectoryPicker({ mode: mode === 'read' ? 'read' : 'readwrite' });
        directoryHandle = handle;
        directoryName = String(handle && handle.name ? handle.name : 'workspace');
        const receipt = pushReceipt({
          ok: true,
          action: 'authorize',
          mode: 'fs-access',
          path: directoryName,
          outcome: 'succeeded',
        });
        return { receipt, directoryName };
      } catch (err) {
        const cancelled = err && err.name === 'AbortError';
        const receipt = pushReceipt({
          ok: false,
          action: 'authorize',
          mode: 'fs-access',
          path: '',
          outcome: cancelled ? 'declined' : 'failed',
          error: cancelled ? 'user_cancelled' : 'authorize_failed',
        });
        return { receipt, directoryName: '' };
      }
    }

    async function importVirtualFile(rawPath, content, mimeType = 'text/plain; charset=utf-8') {
      const checked = normalizeSafeRelPath(rawPath);
      if (!checked.ok) {
        return { receipt: pushReceipt({ ok: false, action: 'import', mode: 'sandbox-upload', path: rawPath, outcome: 'failed', error: checked.error }) };
      }
      const bytes = encodeUtf8(content);
      if (bytes.byteLength > MAX_FILE_BYTES) {
        return { receipt: pushReceipt({ ok: false, action: 'import', mode: 'sandbox-upload', path: checked.normalized, outcome: 'failed', error: 'file_too_large', bytes: bytes.byteLength }) };
      }
      virtualFiles.set(checked.normalized, {
        data: bytes,
        mimeType: String(mimeType || 'text/plain; charset=utf-8'),
        modifiedAtMs: nowFn(),
      });
      return {
        receipt: pushReceipt({
          ok: true,
          action: 'import',
          mode: 'sandbox-upload',
          path: checked.normalized,
          outcome: 'succeeded',
          bytes: bytes.byteLength,
        }),
      };
    }

    async function list(rawPath = '') {
      const checked = normalizeSafeRelPath(rawPath, { allowRoot: true });
      if (!checked.ok) {
        return { entries: [], receipt: pushReceipt({ ok: false, action: 'list', mode: currentMode(), path: rawPath, outcome: 'failed', error: checked.error }) };
      }

      if (caps.supportsDirectoryPicker) {
        if (!directoryHandle) {
          return { entries: [], receipt: pushReceipt({ ok: false, action: 'list', mode: 'fs-access', path: checked.normalized, outcome: 'declined', error: 'not_authorized' }) };
        }
        try {
          const dir = await walkDirectory(checked.segments, false);
          const entries = [];
          let truncated = false;
          for await (const [name, handle] of dir.entries()) {
            if (entries.length >= MAX_LIST_ENTRIES) {
              truncated = true;
              break;
            }
            const rel = checked.normalized ? `${checked.normalized}/${name}` : name;
            let size = null;
            if (handle.kind === 'file' && typeof handle.getFile === 'function') {
              const info = await handle.getFile();
              size = info.size;
            }
            entries.push({ name, path: rel, kind: handle.kind, size });
          }
          entries.sort((a, b) => (a.kind === b.kind ? a.name.localeCompare(b.name) : a.kind === 'directory' ? -1 : 1));
          return {
            entries,
            receipt: pushReceipt({ ok: true, action: 'list', mode: 'fs-access', path: checked.normalized, outcome: 'succeeded', bytes: entries.length, truncated }),
          };
        } catch (err) {
          const code = err && err.name === 'NotFoundError' ? 'not_found' : 'list_failed';
          return { entries: [], receipt: pushReceipt({ ok: false, action: 'list', mode: 'fs-access', path: checked.normalized, outcome: 'failed', error: code }) };
        }
      }

      const prefix = checked.normalized ? `${checked.normalized}/` : '';
      const seen = new Map();
      let truncated = false;
      for (const [fullPath, entry] of virtualFiles.entries()) {
        if (prefix && !fullPath.startsWith(prefix)) continue;
        const remainder = prefix ? fullPath.slice(prefix.length) : fullPath;
        const slashIdx = remainder.indexOf('/');
        if (slashIdx >= 0) {
          const folderName = remainder.slice(0, slashIdx);
          if (!seen.has(`d:${folderName}`)) {
            if (seen.size >= MAX_LIST_ENTRIES) { truncated = true; break; }
            seen.set(`d:${folderName}`, {
              name: folderName,
              path: prefix ? `${prefix}${folderName}` : folderName,
              kind: 'directory',
              size: null,
            });
          }
        } else if (!seen.has(`f:${remainder}`)) {
          if (seen.size >= MAX_LIST_ENTRIES) { truncated = true; break; }
          seen.set(`f:${remainder}`, {
            name: remainder,
            path: fullPath,
            kind: 'file',
            size: entry.data.byteLength,
          });
        }
      }
      const entries = Array.from(seen.values()).sort((a, b) => (
        a.kind === b.kind ? a.name.localeCompare(b.name) : a.kind === 'directory' ? -1 : 1
      ));
      return {
        entries,
        receipt: pushReceipt({ ok: true, action: 'list', mode: 'sandbox-upload', path: checked.normalized, outcome: 'succeeded', bytes: entries.length, truncated }),
      };
    }

    async function readFile(rawPath) {
      const checked = normalizeSafeRelPath(rawPath);
      if (!checked.ok) {
        return { text: null, receipt: pushReceipt({ ok: false, action: 'read', mode: currentMode(), path: rawPath, outcome: 'failed', error: checked.error }) };
      }

      if (caps.supportsDirectoryPicker) {
        if (!directoryHandle) {
          return { text: null, receipt: pushReceipt({ ok: false, action: 'read', mode: 'fs-access', path: checked.normalized, outcome: 'declined', error: 'not_authorized' }) };
        }
        try {
          const parentSegs = checked.segments.slice(0, -1);
          const leaf = checked.segments[checked.segments.length - 1];
          const dir = await walkDirectory(parentSegs, false);
          const fh = await dir.getFileHandle(leaf, { create: false });
          const file = await fh.getFile();
          if (file.size > MAX_FILE_BYTES) {
            return { text: null, receipt: pushReceipt({ ok: false, action: 'read', mode: 'fs-access', path: checked.normalized, outcome: 'failed', bytes: file.size, error: 'file_too_large' }) };
          }
          const text = await file.text();
          return {
            text,
            mimeType: file.type || 'text/plain; charset=utf-8',
            receipt: pushReceipt({ ok: true, action: 'read', mode: 'fs-access', path: checked.normalized, outcome: 'succeeded', bytes: file.size }),
          };
        } catch (err) {
          const code = err && err.name === 'NotFoundError' ? 'not_found' : 'read_failed';
          return { text: null, receipt: pushReceipt({ ok: false, action: 'read', mode: 'fs-access', path: checked.normalized, outcome: 'failed', error: code }) };
        }
      }

      const item = virtualFiles.get(checked.normalized);
      if (!item) {
        return { text: null, receipt: pushReceipt({ ok: false, action: 'read', mode: 'sandbox-upload', path: checked.normalized, outcome: 'failed', error: 'not_found' }) };
      }
      return {
        text: decodeUtf8(item.data),
        mimeType: item.mimeType,
        receipt: pushReceipt({ ok: true, action: 'read', mode: 'sandbox-upload', path: checked.normalized, outcome: 'succeeded', bytes: item.data.byteLength }),
      };
    }

    async function writeFile(rawPath, content, mimeType = 'text/plain; charset=utf-8') {
      const checked = normalizeSafeRelPath(rawPath);
      if (!checked.ok) {
        return { receipt: pushReceipt({ ok: false, action: 'write', mode: currentMode(), path: rawPath, outcome: 'failed', error: checked.error }) };
      }
      const bytes = encodeUtf8(content);
      if (bytes.byteLength > MAX_FILE_BYTES) {
        return { receipt: pushReceipt({ ok: false, action: 'write', mode: currentMode(), path: checked.normalized, outcome: 'failed', bytes: bytes.byteLength, error: 'file_too_large' }) };
      }

      if (caps.supportsDirectoryPicker) {
        if (!directoryHandle) {
          return { receipt: pushReceipt({ ok: false, action: 'write', mode: 'fs-access', path: checked.normalized, outcome: 'declined', error: 'not_authorized' }) };
        }
        const granted = await ensureFsPermission(directoryHandle, 'readwrite');
        if (!granted) {
          return { receipt: pushReceipt({ ok: false, action: 'write', mode: 'fs-access', path: checked.normalized, outcome: 'declined', error: 'permission_denied' }) };
        }
        try {
          const parentSegs = checked.segments.slice(0, -1);
          const leaf = checked.segments[checked.segments.length - 1];
          const dir = await walkDirectory(parentSegs, true);
          const fh = await dir.getFileHandle(leaf, { create: true });
          const writable = await fh.createWritable();
          await writable.write(bytes);
          await writable.close();
          return { receipt: pushReceipt({ ok: true, action: 'write', mode: 'fs-access', path: checked.normalized, outcome: 'succeeded', bytes: bytes.byteLength }) };
        } catch (err) {
          const denied = err && (err.name === 'NotAllowedError' || err.name === 'SecurityError');
          return { receipt: pushReceipt({ ok: false, action: 'write', mode: 'fs-access', path: checked.normalized, outcome: denied ? 'declined' : 'failed', error: denied ? 'permission_denied' : 'write_failed' }) };
        }
      }

      virtualFiles.set(checked.normalized, {
        data: bytes,
        mimeType: String(mimeType || 'text/plain; charset=utf-8'),
        modifiedAtMs: nowFn(),
      });
      return { receipt: pushReceipt({ ok: true, action: 'write', mode: 'sandbox-upload', path: checked.normalized, outcome: 'succeeded', bytes: bytes.byteLength }) };
    }

    async function deleteFile(rawPath) {
      const checked = normalizeSafeRelPath(rawPath);
      if (!checked.ok) {
        return { receipt: pushReceipt({ ok: false, action: 'delete', mode: currentMode(), path: rawPath, outcome: 'failed', error: checked.error }) };
      }

      if (caps.supportsDirectoryPicker) {
        if (!directoryHandle) {
          return { receipt: pushReceipt({ ok: false, action: 'delete', mode: 'fs-access', path: checked.normalized, outcome: 'declined', error: 'not_authorized' }) };
        }
        const granted = await ensureFsPermission(directoryHandle, 'readwrite');
        if (!granted) {
          return { receipt: pushReceipt({ ok: false, action: 'delete', mode: 'fs-access', path: checked.normalized, outcome: 'declined', error: 'permission_denied' }) };
        }
        try {
          const parentSegs = checked.segments.slice(0, -1);
          const leaf = checked.segments[checked.segments.length - 1];
          const dir = await walkDirectory(parentSegs, false);
          await dir.removeEntry(leaf);
          return { receipt: pushReceipt({ ok: true, action: 'delete', mode: 'fs-access', path: checked.normalized, outcome: 'succeeded' }) };
        } catch (err) {
          const code = err && err.name === 'NotFoundError' ? 'not_found' : 'delete_failed';
          return { receipt: pushReceipt({ ok: false, action: 'delete', mode: 'fs-access', path: checked.normalized, outcome: 'failed', error: code }) };
        }
      }

      if (!virtualFiles.has(checked.normalized)) {
        return { receipt: pushReceipt({ ok: false, action: 'delete', mode: 'sandbox-upload', path: checked.normalized, outcome: 'failed', error: 'not_found' }) };
      }
      const entry = virtualFiles.get(checked.normalized);
      entry.data.fill(0);
      virtualFiles.delete(checked.normalized);
      return { receipt: pushReceipt({ ok: true, action: 'delete', mode: 'sandbox-upload', path: checked.normalized, outcome: 'succeeded' }) };
    }

    async function exportFile(rawPath) {
      const checked = normalizeSafeRelPath(rawPath);
      if (!checked.ok) {
        return { receipt: pushReceipt({ ok: false, action: 'export', mode: currentMode(), path: rawPath, outcome: 'failed', error: checked.error }) };
      }
      const leaf = checked.segments[checked.segments.length - 1];
      let bytes;
      let mimeType = 'application/octet-stream';

      if (caps.supportsDirectoryPicker) {
        if (!directoryHandle) {
          return { receipt: pushReceipt({ ok: false, action: 'export', mode: 'fs-access', path: checked.normalized, outcome: 'declined', error: 'not_authorized' }) };
        }
        try {
          const parentSegs = checked.segments.slice(0, -1);
          const dir = await walkDirectory(parentSegs, false);
          const fh = await dir.getFileHandle(leaf, { create: false });
          const file = await fh.getFile();
          if (file.size > MAX_FILE_BYTES) {
            return { receipt: pushReceipt({ ok: false, action: 'export', mode: 'fs-access', path: checked.normalized, outcome: 'failed', bytes: file.size, error: 'file_too_large' }) };
          }
          bytes = new Uint8Array(await file.arrayBuffer());
          mimeType = file.type || mimeType;
        } catch (err) {
          const code = err && err.name === 'NotFoundError' ? 'not_found' : 'export_failed';
          return { receipt: pushReceipt({ ok: false, action: 'export', mode: 'fs-access', path: checked.normalized, outcome: 'failed', error: code }) };
        }
      } else {
        const entry = virtualFiles.get(checked.normalized);
        if (!entry) {
          return { receipt: pushReceipt({ ok: false, action: 'export', mode: 'sandbox-upload', path: checked.normalized, outcome: 'failed', error: 'not_found' }) };
        }
        bytes = entry.data;
        mimeType = entry.mimeType;
      }

      const queued = queueBlobDownload(leaf, bytes, mimeType);
      if (!queued.ok) {
        return { receipt: pushReceipt({ ok: false, action: 'export', mode: currentMode(), path: checked.normalized, outcome: 'failed', error: queued.error }) };
      }
      // Browser download cannot verify whether the user kept the file on disk.
      return {
        receipt: pushReceipt({ ok: true, action: 'export', mode: currentMode(), path: checked.normalized, outcome: 'requested', bytes: queued.bytes }),
      };
    }

    function clearSession() {
      directoryHandle = null;
      directoryName = '';
      let wipedBytes = 0;
      for (const entry of virtualFiles.values()) {
        wipedBytes += entry.data.byteLength;
        entry.data.fill(0);
      }
      virtualFiles.clear();
      if (urlApi && typeof urlApi.revokeObjectURL === 'function') {
        for (const href of activeObjectUrls) {
          urlApi.revokeObjectURL(href);
        }
      }
      activeObjectUrls.clear();
      receipts = [];
      const receipt = pushReceipt({
        ok: true,
        action: 'clear',
        mode: caps.mode,
        path: '',
        outcome: 'succeeded',
        bytes: wipedBytes,
      });
      return { receipt };
    }

    return {
      capabilities: caps,
      getDirectoryName: () => directoryName,
      isAuthorized: () => (caps.supportsDirectoryPicker ? Boolean(directoryHandle) : true),
      getReceipts: () => receipts.slice(),
      authorizeDirectory,
      importVirtualFile,
      list,
      readFile,
      writeFile,
      deleteFile,
      exportFile,
      clearSession,
    };
  }

  function mountUi(win) {
    const doc = win && win.document;
    const mount = doc && doc.getElementById('pcFilesApp');
    if (!mount) return null;

    const session = createPcFilesSession({
      isSecureContext: win.isSecureContext,
      location: win.location,
      showDirectoryPicker: typeof win.showDirectoryPicker === 'function'
        ? (opts) => win.showDirectoryPicker(opts)
        : undefined,
      urlApi: win.URL,
    });

    let currentDir = '';
    let selectedPath = '';

    const modeBadge = doc.getElementById('pfModeBadge');
    const modeNote = doc.getElementById('pfModeNote');
    const adbHint = doc.getElementById('pfAdbHint');
    const authBtn = doc.getElementById('pfAuthBtn');
    const importBtn = doc.getElementById('pfImportBtn');
    const importInput = doc.getElementById('pfImportInput');
    const refreshBtn = doc.getElementById('pfRefreshBtn');
    const clearBtn = doc.getElementById('pfClearBtn');
    const dirInput = doc.getElementById('pfDirInput');
    const fileList = doc.getElementById('pfFileList');
    const pathInput = doc.getElementById('pfPathInput');
    const editor = doc.getElementById('pfEditor');
    const saveBtn = doc.getElementById('pfSaveBtn');
    const exportBtn = doc.getElementById('pfExportBtn');
    const deleteBtn = doc.getElementById('pfDeleteBtn');
    const receiptLog = doc.getElementById('pfReceiptLog');
    const statusLine = doc.getElementById('pfStatus');

    function setStatus(text, isError = false) {
      if (!statusLine) return;
      statusLine.textContent = text;
      statusLine.dataset.state = isError ? 'error' : 'ok';
    }

    function renderReceipts() {
      if (!receiptLog) return;
      receiptLog.textContent = '';
      const list = session.getReceipts().slice().reverse();
      if (list.length === 0) {
        const empty = doc.createElement('p');
        empty.className = 'row-hint';
        empty.textContent = '尚无操作回执';
        receiptLog.appendChild(empty);
        return;
      }
      for (const item of list) {
        const row = doc.createElement('div');
        row.className = 'row';
        const label = doc.createElement('div');
        label.className = 'row-label';
        const title = doc.createElement('div');
        title.className = 'row-title';
        title.textContent = `${item.action} · ${item.outcome}${item.error ? ` (${item.error})` : ''}`;
        const hint = doc.createElement('div');
        hint.className = 'row-hint';
        hint.textContent = `${item.mode} · ${item.path || '/'} · ${item.bytes} B`;
        label.appendChild(title);
        label.appendChild(hint);
        row.appendChild(label);
        receiptLog.appendChild(row);
      }
    }

    async function refreshList() {
      if (!fileList) return;
      const targetDir = dirInput ? dirInput.value.trim() : currentDir;
      currentDir = targetDir;
      const res = await session.list(targetDir);
      fileList.textContent = '';
      if (!res.receipt.ok) {
        const msg = doc.createElement('div');
        msg.className = 'row';
        msg.textContent = `未列出目录：${res.receipt.error || res.receipt.outcome}`;
        fileList.appendChild(msg);
        renderReceipts();
        return;
      }
      if (res.entries.length === 0) {
        const empty = doc.createElement('div');
        empty.className = 'row';
        empty.textContent = session.capabilities.supportsDirectoryPicker
          ? '目录为空'
          : '暂无内存文件，点击“导入文件”或直接新建并保存';
        fileList.appendChild(empty);
        renderReceipts();
        return;
      }
      for (const entry of res.entries) {
        const row = doc.createElement('div');
        row.className = 'row';
        const label = doc.createElement('div');
        label.className = 'row-label';
        const title = doc.createElement('div');
        title.className = 'row-title';
        title.textContent = `${entry.kind === 'directory' ? '[目录]' : '[文件]'} ${entry.name}`;
        const hint = doc.createElement('div');
        hint.className = 'row-hint';
        hint.textContent = entry.kind === 'file' && entry.size != null ? `${entry.path} · ${entry.size} B` : entry.path;
        label.appendChild(title);
        label.appendChild(hint);

        const openBtn = doc.createElement('button');
        openBtn.type = 'button';
        openBtn.className = 'btn btn--tonal btn--sm';
        openBtn.textContent = entry.kind === 'directory' ? '进入' : '打开';
        openBtn.addEventListener('click', async () => {
          if (entry.kind === 'directory') {
            if (dirInput) dirInput.value = entry.path;
            await refreshList();
            return;
          }
          const read = await session.readFile(entry.path);
          if (read.receipt.ok) {
            selectedPath = entry.path;
            if (pathInput) pathInput.value = entry.path;
            if (editor) editor.value = read.text ?? '';
            setStatus(`已读取 ${entry.path} (${read.receipt.bytes} B)`);
          } else {
            setStatus(`读取失败：${read.receipt.error}`, true);
          }
          renderReceipts();
        });

        row.appendChild(label);
        row.appendChild(openBtn);
        fileList.appendChild(row);
      }
      if (res.receipt.truncated) {
        const trunc = doc.createElement('div');
        trunc.className = 'row-hint';
        trunc.textContent = `已达到单页上限 ${MAX_LIST_ENTRIES} 项，列表已截断。`;
        fileList.appendChild(trunc);
      }
      renderReceipts();
    }

    if (modeBadge) {
      modeBadge.textContent = session.capabilities.supportsDirectoryPicker ? '目录授权模式' : '纯内存导入/导出';
    }
    if (modeNote) {
      modeNote.textContent = session.capabilities.supportsDirectoryPicker
        ? '当前为安全上下文，可直接通过浏览器授权本地目录。数据不写入浏览器持久存储，关闭页面即释放句柄。'
        : '当前页面无法直接调用目录授权接口（常见于局域网 HTTP 或未支持浏览器），已自动切换为纯内存导入/编辑/导出模式。';
    }
    if (adbHint && session.capabilities.adbForwardCommand) {
      adbHint.hidden = false;
      adbHint.textContent = `如需直接授权本机目录，请在终端执行：${session.capabilities.adbForwardCommand}，然后打开 http://127.0.0.1:${session.capabilities.originPort}/pc-files.html`;
    }
    if (authBtn) {
      authBtn.hidden = !session.capabilities.supportsDirectoryPicker;
      authBtn.addEventListener('click', async () => {
        const res = await session.authorizeDirectory('readwrite');
        setStatus(
          res.receipt.ok
            ? `已授权目录：${res.directoryName}`
            : `授权未完成：${res.receipt.error || res.receipt.outcome}`,
          !res.receipt.ok,
        );
        await refreshList();
      });
    }
    if (importBtn && importInput) {
      importBtn.addEventListener('click', () => importInput.click());
      importInput.addEventListener('change', async () => {
        const files = Array.from(importInput.files || []);
        for (const file of files) {
          if (file.size > MAX_FILE_BYTES) {
            setStatus(`文件过大：${file.name} (${file.size} B > ${MAX_FILE_BYTES} B)`, true);
            continue;
          }
          const content = new Uint8Array(await file.arrayBuffer());
          const targetPath = file.name;
          const res = session.capabilities.supportsDirectoryPicker
            ? await session.writeFile(targetPath, content, file.type)
            : await session.importVirtualFile(targetPath, content, file.type);
          setStatus(res.receipt.ok ? `已导入 ${targetPath}` : `导入失败：${res.receipt.error}`, !res.receipt.ok);
        }
        importInput.value = '';
        await refreshList();
      });
    }
    if (refreshBtn) refreshBtn.addEventListener('click', () => { refreshList(); });
    if (saveBtn) {
      saveBtn.addEventListener('click', async () => {
        const target = pathInput ? pathInput.value.trim() : selectedPath;
        const res = await session.writeFile(target, editor ? editor.value : '');
        setStatus(res.receipt.ok ? `已保存 ${target} (${res.receipt.bytes} B)` : `保存失败：${res.receipt.error}`, !res.receipt.ok);
        await refreshList();
      });
    }
    if (exportBtn) {
      exportBtn.addEventListener('click', async () => {
        const target = pathInput ? pathInput.value.trim() : selectedPath;
        const res = await session.exportFile(target);
        setStatus(res.receipt.ok ? `已发起浏览器导出：${target}（请确认系统下载结果）` : `导出失败：${res.receipt.error}`, !res.receipt.ok);
        renderReceipts();
      });
    }
    if (deleteBtn) {
      deleteBtn.addEventListener('click', async () => {
        const target = pathInput ? pathInput.value.trim() : selectedPath;
        const res = await session.deleteFile(target);
        if (res.receipt.ok && editor) editor.value = '';
        setStatus(res.receipt.ok ? `已删除 ${target}` : `删除失败：${res.receipt.error}`, !res.receipt.ok);
        await refreshList();
      });
    }
    if (clearBtn) {
      clearBtn.addEventListener('click', async () => {
        session.clearSession();
        if (editor) editor.value = '';
        if (pathInput) pathInput.value = '';
        selectedPath = '';
        setStatus('已清空本会话全部目录句柄、内存文件与临时链接');
        await refreshList();
      });
    }

    const cleanup = () => { session.clearSession(); };
    win.addEventListener('pagehide', cleanup);
    win.addEventListener('beforeunload', cleanup);
    renderReceipts();
    refreshList();
    return session;
  }

  return {
    MAX_LIST_ENTRIES,
    MAX_FILE_BYTES,
    MAX_PATH_CHARS,
    MAX_DEPTH,
    detectCapabilities,
    normalizeSafeRelPath,
    createPcFilesSession,
    mountUi,
  };
}));
