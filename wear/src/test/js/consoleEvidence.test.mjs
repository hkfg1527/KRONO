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
  appendChild(child) {
    child.parent = this;
    this.children.push(child);
  }
  setAttribute(key, value) { this[key] = value; }
  getAttribute(key) { return this[key]; }
  addEventListener(type, listener) { this[type] = listener; }
  querySelector() { return null; }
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

async function openTasksWithEvidence(t, { evidencePayload, evidenceStatus = 200 } = {}) {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const content = new Element();
  const byId = new Map([['content', content]]);
  const window = Object.assign(new EventTarget(), { scrollTo() {} });
  const location = { hash: '#/tasks', search: '?t=2468', protocol: 'http:', href: 'http://127.0.0.1:8080/?t=2468' };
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
    if (path === '/api/tasks') {
      return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, total: 0, truncated: false, tasks: [] }) };
    }
    if (path.startsWith('/api/evidence')) {
      return {
        ok: evidenceStatus < 400,
        status: evidenceStatus,
        text: async () => JSON.stringify(evidencePayload ?? {
          ok: true,
          session_id: null,
          source_mode: 'standard',
          receipt_cursor_present: true,
          verified_independently: false,
          active_run_count: 1,
          waiting_approval_count: 2,
          unresolved_unknown_count: 3,
          outcome_summary: {
            requested: 1,
            opened: 2,
            accepted: 3,
            succeeded: 4,
            failed: 5,
            unsupported: 6,
            unknown: 7,
            total_count: 28,
            verified_count: 4,
            unverified_count: 24,
          },
          recent_invocations: [],
          limitations: [
            'cursor_existence_is_not_independent_verification',
            'no_cross_process_replay_enabled',
          ],
        }),
      };
    }
    return { ok: true, status: 200, text: async () => '{}' };
  }
  runInNewContext(app, {
    document, window, location, fetch, AbortController, URLSearchParams, URL, Intl, Date,
    setTimeout, clearTimeout,
  });
  await setImmediate();
  await setImmediate();
  return { content, calls };
}

test('evidencePanel is rendered inside tasks page without innerHTML or replay controls', async t => {
  const fnStart = app.indexOf('function renderEvidencePanel(');
  assert.ok(fnStart >= 0, 'renderEvidencePanel must exist');
  const nextFn = app.indexOf('\n  /* ----------------', fnStart + 10);
  const block = app.slice(fnStart, nextFn > fnStart ? nextFn : fnStart + 12000);
  assert.equal(/innerHTML|\bhtml\s*:/.test(block), false, 'renderEvidencePanel must never use innerHTML or html:');
  assert.equal(/\b(POST|PUT|DELETE|PATCH)\b|\breplay\b/i.test(block.replace(/no_cross_process_replay_enabled/g, '').replace(/不提供重放按钮/g, '').replace(/未启用跨进程重放/g, '')), false);

  const page = await openTasksWithEvidence(t);
  const panel = page.content.find('evidence-panel');
  assert.ok(panel, 'evidence panel must mount inside tasks page');
  assert.equal(hasInnerHtmlAssignment(panel), false);
  const text = collectText(panel);
  assert.equal(/重放按钮|立即重放|重新执行/.test(text.replace(/不提供重放按钮/g, '')), false);
  const evidenceCalls = page.calls.filter(c => c.path.startsWith('/api/evidence'));
  assert.ok(evidenceCalls.length >= 1);
  assert.ok(evidenceCalls.every(c => c.method === 'GET'));
  assert.equal(evidenceCalls[0].headers['X-Console-Token'], '2468');
});

test('evidencePanel displays source mode, cursor warning, counts, all outcome stages, and limitations', async t => {
  const page = await openTasksWithEvidence(t, {
    evidencePayload: {
      ok: true,
      session_id: 'sess-9',
      source_mode: 'detached',
      receipt_cursor_present: true,
      verified_independently: false,
      active_run_count: 1,
      waiting_approval_count: 2,
      unresolved_unknown_count: 3,
      outcome_summary: {
        requested: 1,
        opened: 2,
        accepted: 3,
        succeeded: 4,
        failed: 5,
        unsupported: 6,
        unknown: 7,
        total_count: 28,
        verified_count: 4,
        unverified_count: 24,
      },
      recent_invocations: [],
      limitations: [
        'cursor_existence_is_not_independent_verification',
        'no_cross_process_replay_enabled',
        'detached_live_snapshot_only',
      ],
    },
  });

  const panel = page.content.find('evidence-panel');
  assert.match(panel.find('evidence-source-mode').textContent, /detached/);
  const banner = panel.find('evidence-verification-banner');
  assert.match(banner.className, /banner--warn/);
  assert.match(collectText(banner), /检测到回执游标（未独立核验）/);
  assert.equal(panel.find('evidence-active-count').textContent, '1');
  assert.equal(panel.find('evidence-waiting-count').textContent, '2');
  assert.equal(panel.find('evidence-unknown-count').textContent, '3');

  assert.match(panel.find('evidence-stage-requested').textContent, /1/);
  assert.match(panel.find('evidence-stage-opened').textContent, /2/);
  assert.match(panel.find('evidence-stage-accepted').textContent, /3/);
  assert.match(panel.find('evidence-stage-succeeded').textContent, /4/);
  assert.match(panel.find('evidence-stage-failed').textContent, /5/);
  assert.match(panel.find('evidence-stage-unsupported').textContent, /6/);
  assert.match(panel.find('evidence-stage-unknown').textContent, /7/);

  const limText = collectText(panel.find('evidence-limitations'));
  assert.match(limText, /cursor_existence_is_not_independent_verification/);
  assert.match(limText, /no_cross_process_replay_enabled/);
  assert.match(limText, /detached_live_snapshot_only/);
});

test('evidencePanel escapes untrusted invocation strings and validates sessionId filter', async t => {
  const xssTool = '<img src=x onerror="window.__xss=1">';
  const xssReason = '<script>alert(1)</script>';
  const page = await openTasksWithEvidence(t, {
    evidencePayload: {
      ok: true,
      session_id: null,
      source_mode: 'standard',
      receipt_cursor_present: false,
      verified_independently: false,
      active_run_count: 0,
      waiting_approval_count: 0,
      unresolved_unknown_count: 1,
      outcome_summary: {
        requested: 0,
        opened: 0,
        accepted: 0,
        succeeded: 0,
        failed: 0,
        unsupported: 0,
        unknown: 1,
        total_count: 1,
        verified_count: 0,
        unverified_count: 1,
      },
      recent_invocations: [
        {
          tool_name: xssTool,
          stage: 'unknown',
          verified: false,
          reason: xssReason,
          status: 'unknown',
        },
      ],
      limitations: ['cursor_existence_is_not_independent_verification', 'no_cross_process_replay_enabled'],
    },
  });

  const panel = page.content.find('evidence-panel');
  const invs = panel.findAll('evidence-invocation-item');
  assert.equal(invs.length, 1);
  assert.equal(hasInnerHtmlAssignment(invs[0]), false);
  const invText = collectText(invs[0]);
  assert.ok(invText.includes(xssTool));
  assert.ok(invText.includes(xssReason));

  const filterInput = panel.find('evidence-session-input');
  const refreshBtn = panel.find('evidence-refresh-btn');
  const beforeCount = page.calls.filter(c => c.path.startsWith('/api/evidence')).length;

  filterInput.value = '../etc/passwd';
  await refreshBtn.click();
  assert.equal(page.calls.filter(c => c.path.startsWith('/api/evidence')).length, beforeCount);
  assert.match(panel.find('evidence-status').textContent, /会话 ID 格式无效/);

  filterInput.value = 'sess-ok_1';
  await refreshBtn.click();
  const evidenceCalls = page.calls.filter(c => c.path.startsWith('/api/evidence'));
  assert.equal(evidenceCalls.length, beforeCount + 1);
  assert.equal(evidenceCalls[evidenceCalls.length - 1].path, '/api/evidence?sessionId=sess-ok_1');
});

test('evidencePanel shows clear error on 503 unavailable response', async t => {
  const page = await openTasksWithEvidence(t, {
    evidenceStatus: 503,
    evidencePayload: { ok: false, error: 'evidence_unavailable' },
  });
  const panel = page.content.find('evidence-panel');
  assert.equal(panel.find('evidence-status').dataset.tone, 'bad');
  assert.match(panel.find('evidence-status').textContent, /503/);
});

test('stage drilldown and tool triage inspect only the current snapshot', async t => {
  const {content,calls}=await openTasksWithEvidence(t, {evidencePayload: {
    ok:true, outcome_summary:{failed:2}, recent_invocations:[
      {stage:'failed',tool_name:'search',reason:'timeout'},
      {stage:'succeeded',tool_name:'search',verified:true},
      {stage:'failed',tool_name:'files',reason:'denied'}
    ]
  }});
  const count=calls.length;
  content.find('evidence-stage-failed').click();
  assert.equal(content.findAll('evidence-invocation-item').length,2);
  content.find('evidence-tool-filter').click();
  assert.equal(content.findAll('evidence-invocation-item').length,1);
  assert.match(collectText(content.find('evidence-invocations')), /timeout/);
  content.find('evidence-reset').click();
  assert.equal(content.findAll('evidence-invocation-item').length,3);
  assert.equal(calls.length,count);
});
