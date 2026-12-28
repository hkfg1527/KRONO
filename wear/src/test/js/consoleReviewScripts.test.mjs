import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { setImmediate } from 'node:timers/promises';
import { runInNewContext } from 'node:vm';

const app = readFileSync(new URL('../../main/assets/console/app.js', import.meta.url), 'utf8');

class Element {
  children = [];
  dataset = {};
  isConnected = true;
  classList = { add() {}, remove() {}, toggle() {}, contains() { return false; } };
  style = { setProperty() {}, removeProperty() {} };
  value = '';
  checked = false;
  disabled = false;
  hidden = false;

  set textContent(text) { this.text = String(text ?? ''); this.children = []; }
  get textContent() { return this.text ?? ''; }
  set innerHTML(val) {
    this.htmlAssigned = true;
    this._innerHTML = val;
  }
  get innerHTML() { return this._innerHTML ?? ''; }
  appendChild(child) { this.children.push(child); }
  setAttribute(key, value) { this[key] = value; }
  getAttribute(key) { return this[key]; }
  addEventListener(type, listener) { this[type] = listener; }
  querySelector(selector) {
    const attrMatch = /^\[([a-zA-Z0-9_-]+)="([^"]+)"\]$/.exec(selector || '');
    if (attrMatch) {
      const [, attr, val] = attrMatch;
      if (attr.startsWith('data-') && this.dataset?.[attr.slice(5)] === val) return this;
      if (this[attr] === val) return this;
    }
    if (selector?.startsWith('.') && this.className?.split(/\s+/).includes(selector.slice(1))) return this;
    for (const child of this.children) {
      if (child && typeof child.querySelector === 'function') {
        const hit = child.querySelector(selector);
        if (hit) return hit;
      }
    }
    return null;
  }
  find(className) {
    if (this.className?.split(/\s+/).includes(className)) return this;
    for (const child of this.children) {
      if (child && typeof child.find === 'function') {
        const match = child.find(className);
        if (match) return match;
      }
    }
  }
  findAll(className, out = []) {
    if (this.className?.split(/\s+/).includes(className)) out.push(this);
    for (const child of this.children) {
      if (child && typeof child.findAll === 'function') child.findAll(className, out);
    }
    return out;
  }
}

function collectText(node) {
  if (!node) return '';
  if (typeof node === 'string') return node;
  if (node.nodeType === 3) return node.nodeValue || '';
  return [node.textContent || '', ...(node.children || []).map(collectText)].join(' ');
}

function hasInnerHtmlAssignment(node) {
  if (!node || typeof node !== 'object') return false;
  if (node.htmlAssigned) return true;
  return (node.children || []).some(hasInnerHtmlAssignment);
}

async function openPage(t, hash, { reviewPayload, scriptsPayload, writeResponses = {} } = {}) {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const content = new Element();
  const byId = new Map([['content', content]]);
  const window = Object.assign(new EventTarget(), { scrollTo() {} });
  const location = { hash, search: '?t=2468', protocol: 'http:', href: 'http://127.0.0.1:8080/?t=2468' };
  const document = Object.assign(new EventTarget(), {
    hidden: false,
    readyState: 'complete',
    documentElement: new Element(),
    createElement: tag => Object.assign(new Element(), { tagName: String(tag).toUpperCase() }),
    createTextNode: text => ({ nodeType: 3, nodeValue: String(text) }),
    getElementById: id => {
      if (!byId.has(id)) byId.set(id, new Element());
      return byId.get(id);
    },
  });
  const calls = [];
  async function fetch(path, opts = {}) {
    calls.push({ path, method: opts.method || 'GET', headers: opts.headers || {}, body: opts.body });
    if (path === '/api/state') {
      return {
        ok: true,
        status: 200,
        text: async () => JSON.stringify({ ok: true, settings: {}, capabilities: {}, runtime: { serverPort: 8080, uptimeMs: 1000 } }),
      };
    }
    if (path === '/api/review' && (!opts.method || opts.method === 'GET')) {
      return { ok: true, status: 200, text: async () => JSON.stringify(reviewPayload ?? { ok: true, available: false, profiles: [], reports: [] }) };
    }
    if (path === '/api/scripts' && (!opts.method || opts.method === 'GET')) {
      return { ok: true, status: 200, text: async () => JSON.stringify(scriptsPayload ?? { ok: true, status: 'success', count: 0, scripts: [] }) };
    }
    if (writeResponses[path]) {
      const resp = writeResponses[path];
      return { ok: resp.status < 400, status: resp.status, text: async () => JSON.stringify(resp.body) };
    }
    return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true }) };
  }
  runInNewContext(app, {
    document, window, location, fetch, AbortController, URLSearchParams, URL, Intl, Date,
    setTimeout, clearTimeout,
  });
  await setImmediate();
  await setImmediate();
  return { content, calls };
}

test('modelReviewManager and scriptsManager are wired without innerHTML', () => {
  assert.match(app, /type:\s*'modelReviewManager'/);
  assert.match(app, /case\s*'modelReviewManager':\s*el\s*=\s*renderModelReviewManagerRow\(row\);/);
  assert.match(app, /type:\s*'scriptsManager'/);
  assert.match(app, /case\s*'scriptsManager':\s*el\s*=\s*renderScriptsManagerRow\(row\);/);

  for (const fnName of ['renderModelReviewManagerRow', 'renderScriptsManagerRow']) {
    const start = app.indexOf(`function ${fnName}(`);
    assert.ok(start >= 0, `${fnName} must exist`);
    const next = app.indexOf('\n  /* ----------------', start + 10);
    const block = app.slice(start, next > start ? next : start + 10000);
    assert.equal(/innerHTML|\bhtml\s*:/.test(block), false, `${fnName} must never use innerHTML or html:`);
  }
});

test('modelReviewManager loads eligible profiles, starts review, and escapes report XSS', async t => {
  const xssReport = '<img src=x onerror="window.__xss=1"><script>alert(1)</script>';
  const page = await openPage(t, '#/model', {
    reviewPayload: {
      ok: true,
      available: true,
      sessionId: 'sess-9',
      sessionTitle: 'Demo',
      activeProfileId: 'prof-a',
      callBudget: 8,
      requestRetries: 1,
      profiles: [
        { id: 'prof-a', name: 'Alpha', host: 'api.alpha.example', model: 'alpha-1' },
        { id: 'prof-b', name: 'Beta', host: 'api.beta.example', model: 'beta-2' },
      ],
      reports: [
        { supplier: 'Alpha', text: xssReport },
      ],
    },
    writeResponses: {
      '/api/review/start': { status: 200, body: { ok: true, accepted: true, sessionId: 'sess-9' } },
    },
  });

  const getCalls = page.calls.filter(c => c.path === '/api/review' && c.method === 'GET');
  assert.equal(getCalls.length, 1);
  assert.equal(getCalls[0].headers['X-Console-Token'], '2468');

  const reportsBox = page.content.find('review-reports');
  assert.ok(reportsBox);
  assert.equal(hasInnerHtmlAssignment(reportsBox), false);
  assert.ok(collectText(reportsBox).includes(xssReport));

  const firstSelect = page.content.find('review-first-select');
  const secondSelect = page.content.find('review-second-select');
  const synthToggle = page.content.find('review-synth-toggle');
  const roundsSelect = page.content.find('review-rounds-select');
  const promptInput = page.content.find('review-prompt-input');
  const startBtn = page.content.find('review-start-btn');

  // Same profile rejected client-side
  firstSelect.value = 'prof-a';
  secondSelect.value = 'prof-a';
  promptInput.value = 'Compare carefully';
  await startBtn.click();
  assert.equal(page.calls.filter(c => c.path === '/api/review/start').length, 0);

  // Distinct profiles + optional synthesizer + valid prompt
  firstSelect.value = 'prof-a';
  secondSelect.value = 'prof-b';
  synthToggle.checked = true;
  roundsSelect.value = '1';
  promptInput.value = 'Compare carefully';
  await startBtn.click();

  const starts = page.calls.filter(c => c.path === '/api/review/start');
  assert.equal(starts.length, 1);
  const body = JSON.parse(starts[0].body);
  assert.deepEqual(body, {
    sessionId: 'sess-9',
    prompt: 'Compare carefully',
    firstProfileId: 'prof-a',
    secondProfileId: 'prof-b',
    synthesizerProfileId: 'prof-a',
    rounds: 1,
    maxCalls: 6,
    retries: 1,
    chinese: true,
  });
});

test('scriptsManager lists metadata, registers, runs with JSON args, removes, and escapes stdout/stderr', async t => {
  const xssOut = '<svg onload=alert(1)>ok';
  const xssErr = '<script>bad()</script>warn';
  const page = await openPage(t, '#/tools', {
    scriptsPayload: {
      ok: true,
      status: 'success',
      count: 1,
      scripts: [
        {
          id: 'check_env',
          relative_path: 'scripts/check.sh',
          sha256: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
          version: 3,
          timeout_ms: 5000,
          description: 'Check env',
          args_schema: [],
        },
      ],
    },
    writeResponses: {
      '/api/scripts/register': {
        status: 200,
        body: { ok: true, status: 'success', id: 'hello_sh', relative_path: 'scripts/hello.sh', sha256: 'abcdef1234567890', version: 1, timeout_ms: 5000 },
      },
      '/api/scripts/run': {
        status: 200,
        body: { ok: true, status: 'completed', exit_code: 0, stdout: xssOut, stderr: xssErr, truncated: true, error_type: null },
      },
      '/api/scripts/remove': {
        status: 200,
        body: { ok: true, status: 'success', id: 'check_env', removed: true },
      },
    },
  });

  const listCalls = page.calls.filter(c => c.path === '/api/scripts' && c.method === 'GET');
  assert.equal(listCalls.length, 1);

  const items = page.content.findAll('script-item');
  assert.equal(items.length, 1);
  const itemText = collectText(items[0]);
  assert.ok(itemText.includes('check_env'));
  assert.ok(itemText.includes('scripts/check.sh'));
  assert.ok(itemText.includes('0123456789ab'));
  assert.ok(itemText.includes('v3'));
  assert.ok(itemText.includes('5000'));

  // Run with invalid JSON is blocked client-side
  const argsInput = items[0].find('script-args-input');
  const runBtn = items[0].find('script-run-btn');
  argsInput.value = '{bad';
  await runBtn.click();
  assert.equal(page.calls.filter(c => c.path === '/api/scripts/run').length, 0);

  // Run with valid JSON renders bounded textContent only
  argsInput.value = '{"flag":true}';
  await runBtn.click();
  const runs = page.calls.filter(c => c.path === '/api/scripts/run');
  assert.equal(runs.length, 1);
  assert.deepEqual(JSON.parse(runs[0].body), { id: 'check_env', args: { flag: true } });

  const outBox = page.content.find('scripts-output');
  assert.ok(outBox);
  assert.equal(hasInnerHtmlAssignment(outBox), false);
  const outText = collectText(outBox);
  assert.ok(outText.includes(xssOut));
  assert.ok(outText.includes(xssErr));
  assert.match(outText, /截断|truncated/);

  // Register script
  page.content.find('script-id-input').value = 'hello_sh';
  page.content.find('script-path-input').value = 'scripts/hello.sh';
  page.content.find('script-desc-input').value = 'Hello script';
  page.content.find('script-timeout-input').value = '5000';
  page.content.find('script-schema-input').value = '[]';
  await page.content.find('script-register-btn').click();

  const regs = page.calls.filter(c => c.path === '/api/scripts/register');
  assert.equal(regs.length, 1);
  assert.deepEqual(JSON.parse(regs[0].body), {
    id: 'hello_sh',
    relativePath: 'scripts/hello.sh',
    description: 'Hello script',
    argsSchema: [],
    timeoutMs: 5000,
  });

  // Remove script
  await items[0].find('script-remove-btn').click();
  const removes = page.calls.filter(c => c.path === '/api/scripts/remove');
  assert.equal(removes.length, 1);
  assert.deepEqual(JSON.parse(removes[0].body), { id: 'check_env' });
});
