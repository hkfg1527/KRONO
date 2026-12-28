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
  const MAX_VIRTUAL_FILES = 64;
  const MAX_VIRTUAL_TOTAL_BYTES = 8 * 1024 * 1024;
  const MAX_ACTIVE_OBJECT_URLS = 16;
  const OBJECT_URL_TTL_MS = 60_000;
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
    const setTimer = typeof env.setTimeout === 'function'
      ? env.setTimeout
      : (callback, delay) => setTimeout(callback, delay);
    const clearTimer = typeof env.clearTimeout === 'function'
      ? env.clearTimeout
      : (timer) => clearTimeout(timer);
    const triggerDownload = typeof env.triggerDownload === 'function'
      ? env.triggerDownload
      : defaultTriggerDownload;

    let directoryHandle = null;
    let directoryName = '';
    const virtualFiles = new Map();
    let virtualTotalBytes = 0;
    const activeObjectUrls = new Map();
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

    function revokeObjectUrl(href) {
      if (href && urlApi && typeof urlApi.revokeObjectURL === 'function') {
        urlApi.revokeObjectURL(href);
      }
    }

    function revokeTrackedObjectUrl(urlKey, tracked, cancelTimer = true) {
      if (activeObjectUrls.get(urlKey) !== tracked) return;
      activeObjectUrls.delete(urlKey);
      if (cancelTimer && tracked.timer != null) clearTimer(tracked.timer);
      revokeObjectUrl(tracked.href);
    }

    function trackObjectUrl(urlKey, href) {
      const prev = activeObjectUrls.get(urlKey);
      if (prev) revokeTrackedObjectUrl(urlKey, prev);
      const tracked = { href, timer: null };
      activeObjectUrls.set(urlKey, tracked);
      tracked.timer = setTimer(() => {
        revokeTrackedObjectUrl(urlKey, tracked, false);
        tracked.timer = null;
      }, OBJECT_URL_TTL_MS);
      while (activeObjectUrls.size > MAX_ACTIVE_OBJECT_URLS) {
        const oldestKey = activeObjectUrls.keys().next().value;
        revokeTrackedObjectUrl(oldestKey, activeObjectUrls.get(oldestKey));
      }
    }

    function putVirtualFile(normalizedPath, bytes, mimeType) {
      const existing = virtualFiles.get(normalizedPath);
      for (const existingPath of virtualFiles.keys()) {
        if (existingPath !== normalizedPath &&
            (existingPath.startsWith(`${normalizedPath}/`) || normalizedPath.startsWith(`${existingPath}/`))) {
          return { ok: false, error: 'path_conflict' };
        }
      }
      if (!existing && virtualFiles.size >= MAX_VIRTUAL_FILES) {
        return { ok: false, error: 'too_many_files' };
      }
      const existingBytes = existing ? existing.data.byteLength : 0;
      const nextTotal = virtualTotalBytes - existingBytes + bytes.byteLength;
      if (nextTotal > MAX_VIRTUAL_TOTAL_BYTES) {
        return { ok: false, error: 'storage_limit_exceeded' };
      }
      if (existing) existing.data.fill(0);
      virtualFiles.set(normalizedPath, {
        data: bytes,
        mimeType: String(mimeType || 'text/plain; charset=utf-8'),
        modifiedAtMs: nowFn(),
      });
      virtualTotalBytes = nextTotal;
      return { ok: true };
    }

    function queueBlobDownload(urlKey, fileName, bytes, mimeType) {
      if (!urlApi || typeof urlApi.createObjectURL !== 'function') {
        return { ok: false, error: 'download_unavailable' };
      }
      const blob = new Blob([bytes], { type: mimeType || 'application/octet-stream' });
      const href = urlApi.createObjectURL(blob);
      trackObjectUrl(urlKey, href);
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
      const stored = putVirtualFile(checked.normalized, bytes, mimeType);
      if (!stored.ok) {
        return { receipt: pushReceipt({ ok: false, action: 'import', mode: 'sandbox-upload', path: checked.normalized, outcome: 'failed', error: stored.error, bytes: bytes.byteLength }) };
      }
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

      const stored = putVirtualFile(checked.normalized, bytes, mimeType);
      if (!stored.ok) {
        return { receipt: pushReceipt({ ok: false, action: 'write', mode: 'sandbox-upload', path: checked.normalized, outcome: 'failed', error: stored.error, bytes: bytes.byteLength }) };
      }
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
      virtualTotalBytes = Math.max(0, virtualTotalBytes - entry.data.byteLength);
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

      const queued = queueBlobDownload(checked.normalized, leaf, bytes, mimeType);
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
      virtualTotalBytes = 0;
      for (const [urlKey, tracked] of activeObjectUrls) {
        revokeTrackedObjectUrl(urlKey, tracked);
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

    const byId = (id) => doc.getElementById(id);
    const search = byId('pfSearch'), sort = byId('pfSort'), kind = byId('pfKind');
    const crumbs = byId('pfCrumbs'), preview = byId('pfPreview'), previewText = byId('pfPreviewText');
    const exportSelected = byId('pfExportSelected');
    const selection = new Set();
    const selectionLimit = 10;
    let entries = [], visible = [], listingId = 0, readId = 0, exporting = false;
    let baseline = '', truncated = false;
    const dirty = () => editor.value !== baseline;
    const canDiscard = () => !dirty() || win.confirm('编辑区有未保存的修改。放弃这些修改？');
    function action(title, run) {
      const button = doc.createElement('button');
      button.type = 'button';
      button.className = 'btn btn--tonal btn--sm';
      button.textContent = title;
      button.addEventListener('click', run);
      return button;
    }
    function clearPreview() {
      readId++;
      preview.hidden = true;
      byId('pfPreviewTitle').textContent = previewText.textContent = '';
    }
    function resetEditor() {
      baseline = selectedPath = pathInput.value = editor.value = '';
    }
    function setStatus(text, isError = false) {
      if (!statusLine) return;
      statusLine.textContent = text;
      statusLine.dataset.state = isError ? 'error' : 'ok';
    }
    function formatError(code) {
      if (code === 'too_many_files') return `内存文件数已达上限（最多 ${MAX_VIRTUAL_FILES} 个），请先删除或清空会话`;
      if (code === 'storage_limit_exceeded') return `内存空间已达上限（最多 ${MAX_VIRTUAL_TOTAL_BYTES / (1024 * 1024)} MB），请先删除或清空会话`;
      if (code === 'path_conflict') return '路径与已有文件或目录冲突，请调整路径或先删除冲突文件';
      return code;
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
        hint.textContent = `${item.mode} · ${item.path || '/'} · ${item.bytes} ${item.action === 'list' ? '项' : 'B'}`;
        label.appendChild(title);
        label.appendChild(hint);
        row.appendChild(label);
        receiptLog.appendChild(row);
      }
    }

    function navigate(path) {
      dirInput.value = path;
      search.value = kind.value = '';
      return refreshList();
    }

    function updateSelection() {
      const bytes = entries.reduce((sum, e) => sum + (selection.has(e.path) ? e.size : 0), 0);
      byId('pfSelection').textContent = '已选 ' + selection.size + ' / ' + selectionLimit + ' · ' + bytes + ' B';
      exportSelected.disabled = !selection.size || exporting;
      byId('pfDeselect').disabled = !selection.size;
      byId('pfSelectVisible').disabled = !visible.some(canExport);
    }

    function exactPath(entry) {
      const checked = normalizeSafeRelPath(entry.path);
      return checked.ok && checked.normalized === entry.path;
    }

    function canExport(entry) {
      return entry.kind === 'file' && entry.size <= MAX_FILE_BYTES && exactPath(entry);
    }

    async function refreshList() {
      const request = ++listingId;
      clearPreview();
      entries = visible = [];
      selection.clear();
      updateSelection();
      fileList.textContent = '正在读取目录…';
      byId('pfSummary').textContent = '';
      const res = await session.list(dirInput.value.trim());
      if (listingId !== request) return;
      renderReceipts();
      if (!res.receipt.ok) {
        fileList.textContent = '未列出目录：' + (res.receipt.error || res.receipt.outcome);
        return;
      }
      currentDir = dirInput.value = res.receipt.path;
      crumbs.textContent = '';
      crumbs.appendChild(action('根目录', () => navigate('')));
      const segments = currentDir.split('/').filter(Boolean);
      segments.forEach((name, i) => {
        crumbs.appendChild(action(name, () => navigate(segments.slice(0, i + 1).join('/'))));
      });
      entries = res.entries;
      truncated = res.receipt.truncated;
      paintList();
    }

    function paintList() {
      const needle = search.value.trim().toLowerCase();
      visible = entries.filter(e => (!kind.value || e.kind === kind.value) && e.name.toLowerCase().includes(needle));
      visible.sort((a, b) => {
        if (a.kind !== b.kind) return a.kind === 'directory' ? -1 : 1;
        if (sort.value === 'size' && a.size !== b.size) return b.size - a.size;
        return a.name.localeCompare(b.name, undefined, { numeric: true }) * (sort.value === 'reverse' ? -1 : 1);
      });
      const bytes = visible.reduce((sum, item) => sum + (item.size || 0), 0);
      byId('pfSummary').textContent = '显示 ' + visible.length + ' / ' + entries.length +
        ' 项 · 可见文件 ' + bytes + ' B' + (truncated ? ' · 仅搜索前 ' + MAX_LIST_ENTRIES + ' 项' : '');
      updateSelection();
      fileList.textContent = visible.length ? '' : (entries.length ? '当前目录没有匹配项' : '目录为空');
      for (const entry of visible) {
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

        if (entry.kind === 'file') {
          const box = doc.createElement('input');
          box.type = 'checkbox';
          box.checked = selection.has(entry.path);
          box.disabled = !canExport(entry);
          box.setAttribute('aria-label', '选择 ' + entry.name);
          box.addEventListener('change', () => {
            if (box.checked && selection.size >= selectionLimit) {
              box.checked = false;
              setStatus('单次最多选择 10 个文件', true);
              return;
            }
            if (box.checked) selection.add(entry.path);
            else selection.delete(entry.path);
            updateSelection();
          });
          row.appendChild(box);
        }
        row.appendChild(label);
        if (!exactPath(entry)) {
          hint.textContent += ' · 路径不兼容';
        } else if (entry.kind === 'directory') {
          row.appendChild(action('进入', () => navigate(entry.path)));
        } else if (canExport(entry)) {
          row.appendChild(action('预览', () => openText(entry, true)));
          row.appendChild(action('打开', () => openText(entry, false)));
        } else {
          hint.textContent += ' · 超过 512 KB';
        }
        fileList.appendChild(row);
      }
    }

    async function openText(entry, readOnly) {
      clearPreview();
      const request = readId;
      const read = await session.readFile(entry.path);
      if (request !== readId) return;
      renderReceipts();
      if (!read.receipt.ok) return setStatus('读取失败：' + read.receipt.error, true);
      if (/[\x00-\x08\x0e-\x1f\ufffd]/.test(read.text)) {
        return setStatus('检测到二进制或无效编码，请选择原文件导出。', true);
      }
      if (readOnly) {
        const maxChars = 8192;
        preview.hidden = false;
        byId('pfPreviewTitle').textContent = entry.path + ' · ' + read.receipt.bytes + ' B' +
          (read.text.length > maxChars ? ' · 仅显示前 8192 字符' : ' · 只读');
        previewText.textContent = read.text.slice(0, maxChars);
        previewText.focus?.();
      } else if (canDiscard()) {
        selectedPath = pathInput.value = entry.path;
        editor.value = read.text;
        baseline = editor.value;
        editor.focus?.();
        setStatus('已读取 ' + entry.path + ' (' + read.receipt.bytes + ' B)');
      }
    }

    function refilter() {
      selection.clear();
      paintList();
    }
    search.addEventListener('input', refilter);
    kind.addEventListener('change', refilter);
    sort.addEventListener('change', paintList);
    dirInput.addEventListener('keydown', event => { if (event.key === 'Enter') navigate(dirInput.value); });
    byId('pfClosePreview').addEventListener('click', clearPreview);
    byId('pfDeselect').addEventListener('click', refilter);
    byId('pfSelectVisible').addEventListener('click', () => {
      const files = visible.filter(canExport);
      selection.clear();
      files.slice(0, selectionLimit).forEach(entry => selection.add(entry.path));
      if (files.length > selectionLimit) setStatus('仅选择前 10 个可导出文件。');
      paintList();
    });
    exportSelected.addEventListener('click', async () => {
      const paths = Array.from(selection);
      if (!paths.length || exporting || !win.confirm('将请求浏览器下载以下已保存文件，可能需要允许多文件下载。\n' + paths.join('\n'))) return;
      const request = listingId;
      exporting = true;
      updateSelection();
      let requested = 0;
      try {
        for (const path of paths) {
          if (request !== listingId) break;
          const result = await session.exportFile(path);
          if (result.receipt.ok) requested++;
        }
        if (request === listingId) setStatus('已请求下载 ' + requested + ' / ' + paths.length + ' 个文件，请核对浏览器下载记录。', requested < paths.length);
      } catch {
        setStatus('批量导出中止，请核对浏览器下载记录。', true);
      } finally {
        exporting = false;
        updateSelection();
        renderReceipts();
      }
    });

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
        if (exporting || !canDiscard()) return;
        const res = await session.authorizeDirectory('readwrite');
        if (res.receipt.ok) {
          resetEditor();
          dirInput.value = search.value = kind.value = '';
        }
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
        if (!files.length) return;
        if (!win.confirm('导入到 ' + (currentDir || '根目录') + '，同名文件会被覆盖。继续？')) {
          importInput.value = '';
          return;
        }
        const base = currentDir;
        const request = listingId;
        for (const file of files) {
          if (file.size > MAX_FILE_BYTES) {
            setStatus(`文件过大：${file.name} (${file.size} B > ${MAX_FILE_BYTES} B)`, true);
            continue;
          }
          const content = new Uint8Array(await file.arrayBuffer());
          if (request !== listingId) break;
          const targetPath = base ? base + '/' + file.name : file.name;
          const res = session.capabilities.supportsDirectoryPicker
            ? await session.writeFile(targetPath, content, file.type)
            : await session.importVirtualFile(targetPath, content, file.type);
          setStatus(res.receipt.ok ? `已导入 ${targetPath}` : `导入失败：${formatError(res.receipt.error)}`, !res.receipt.ok);
        }
        importInput.value = '';
        await refreshList();
      });
    }
    if (refreshBtn) refreshBtn.addEventListener('click', refreshList);
    if (saveBtn) {
      saveBtn.addEventListener('click', async () => {
        const target = pathInput ? pathInput.value.trim() : selectedPath;
        const checked = normalizeSafeRelPath(target);
        if (!checked.ok) return setStatus('无效路径：' + checked.error, true);
        if (!win.confirm('保存到 ' + checked.normalized + '？同名文件会被覆盖。')) return;
        const value = editor.value;
        const res = await session.writeFile(checked.normalized, value);
        if (res.receipt.ok && pathInput.value.trim() === target) {
          baseline = value;
          selectedPath = pathInput.value = checked.normalized;
        }
        setStatus(res.receipt.ok ? `已保存 ${target} (${res.receipt.bytes} B)` : `保存失败：${formatError(res.receipt.error)}`, !res.receipt.ok);
        await refreshList();
      });
    }
    if (exportBtn) {
      exportBtn.addEventListener('click', async () => {
        const target = pathInput ? pathInput.value.trim() : selectedPath;
        if (dirty() && !win.confirm('只导出已保存版本，不包含编辑区的修改。继续？')) return;
        const res = await session.exportFile(target);
        setStatus(res.receipt.ok ? `已发起浏览器导出：${target}（请确认系统下载结果）` : `导出失败：${res.receipt.error}`, !res.receipt.ok);
        renderReceipts();
      });
    }
    if (deleteBtn) {
      deleteBtn.addEventListener('click', async () => {
        const target = pathInput ? pathInput.value.trim() : selectedPath;
        const checked = normalizeSafeRelPath(target);
        if (!checked.ok) return setStatus('无效路径：' + checked.error, true);
        if (!win.confirm('确认删除 ' + checked.normalized + '？此操作不可撤销。')) return;
        const res = await session.deleteFile(checked.normalized);
        if (res.receipt.ok && selectedPath === checked.normalized && !dirty()) resetEditor();
        setStatus(res.receipt.ok ? `已删除 ${target}` : `删除失败：${res.receipt.error}`, !res.receipt.ok);
        await refreshList();
      });
    }
    if (clearBtn) {
      clearBtn.addEventListener('click', async () => {
        if (!win.confirm('将清空未保存的编辑、内存文件和目录授权。继续？')) return;
        session.clearSession();
        resetEditor();
        dirInput.value = currentDir = search.value = kind.value = '';
        setStatus('已清空本会话全部目录句柄、内存文件与临时链接');
        await refreshList();
      });
    }

    win.addEventListener('pagehide', () => {
      ++listingId;
      clearPreview();
      resetEditor();
      session.clearSession();
      currentDir = dirInput.value = search.value = kind.value = '';
      fileList.textContent = crumbs.textContent = receiptLog.textContent = statusLine.textContent = '';
      entries = visible = [];
      selection.clear();
      updateSelection();
      byId('pfSummary').textContent = '';
    });
    win.addEventListener('beforeunload', event => {
      if (!dirty()) return;
      event.preventDefault();
      event.returnValue = true;
    });
    renderReceipts();
    refreshList();
    return session;
  }

  return {
    MAX_LIST_ENTRIES,
    MAX_FILE_BYTES,
    MAX_VIRTUAL_FILES,
    MAX_VIRTUAL_TOTAL_BYTES,
    MAX_ACTIVE_OBJECT_URLS,
    MAX_PATH_CHARS,
    MAX_DEPTH,
    detectCapabilities,
    normalizeSafeRelPath,
    createPcFilesSession,
    mountUi,
  };
}));
