import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { setImmediate } from 'node:timers/promises';
import { runInNewContext } from 'node:vm';

// Run the shipped page at #/tasks with only its DOM and HTTP boundaries replaced.
const app = readFileSync(new URL('../../main/assets/console/app.js', import.meta.url), 'utf8');

class Element {
  children = [];
  dataset = {};
  isConnected = true;
  classList = { add() {}, remove() {}, toggle() {}, contains() { return false; } };

  set textContent(text) { this.text = text; this.children = []; }
  get textContent() { return this.text ?? ''; }
  appendChild(child) { this.children.push(child); }
  setAttribute(key, value) { this[key] = value; }
  getAttribute(key) { return this[key]; }
  addEventListener(type, listener) { this[type] = listener; }
  querySelector() { return null; }
  find(className) {
    if (this.className?.split(' ').includes(className)) return this;
    for (const child of this.children) {
      const match = child.find(className);
      if (match) return match;
    }
  }
}

const active = { total: 1, tasks: [{ running: true }] };

function textTree(element) {
  return [element.textContent, ...(element.children || []).map(textTree)].join('');
}

async function openBoard(t, snapshot, hidden = false) {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const content = new Element();
  const window = Object.assign(new EventTarget(), { scrollTo() {} });
  const location = { hash: '#/tasks' };
  const document = Object.assign(new EventTarget(), {
    hidden,
    documentElement: new Element(),
    createElement: tag => Object.assign(new Element(), { tagName: String(tag).toUpperCase() }),
    getElementById: id => id === 'content' ? content : new Element(),
  });
  const page = {
    content, snapshot, window, requests: [],
    async tick(ms) { t.mock.timers.tick(ms); await setImmediate(); },
    async hide(value) {
      document.hidden = value;
      document.dispatchEvent(new Event('visibilitychange'));
      await setImmediate();
    },
    async navigate(id) {
      location.hash = '#/' + id;
      window.dispatchEvent(new Event('hashchange'));
      await setImmediate();
    },
  };
  async function fetch(path, { signal }) {
    if (path !== '/api/tasks') return { ok: true, status: 200, text: async () => '{}' };
    page.requests.push(signal);
    const data = await page.snapshot;
    if (!data) throw new Error('offline');
    return { ok: true, status: 200, text: async () => JSON.stringify(data) };
  }
  runInNewContext(app, { document, window, location, fetch, AbortController, setTimeout, clearTimeout });
  await setImmediate();
  return page;
}

test('task board reports the last refresh outcome and preserves the previous list on failure', async t => {
  const page = await openBoard(t);
  const { content } = page;
  const summary = content.find('task-workbench-note');
  const button = content.find('task-refresh');
  const list = content.find('task-list');
  assert.match(summary.textContent, /暂时无法读取任务/);

  page.snapshot = { tasks: [{ running: true }, { waitingApproval: true }], total: 2, truncated: false };
  await button.click();
  assert.equal(list.children.length, 2);
  assert.match(summary.textContent, /已同步 2 项任务/);

  page.snapshot = undefined;
  await button.click();
  assert.match(summary.textContent, /更新失败，仍显示上次读取的数据/);
  assert.equal(list.children.length, 2);

  page.snapshot = { tasks: Array(50).fill({ status: 'COMPLETED' }), total: 70, truncated: true };
  await button.click();
  assert.equal(list.children.length, 50);
  assert.match(summary.textContent, /显示 50 \/ 70 项/);
  assert.equal(button.disabled, false);
});

test('visible tasks refresh after 15 seconds, including approvals, then stop on completion', async t => {
  const page = await openBoard(t, active);
  page.snapshot = { total: 1, tasks: [{ waitingApproval: true }] };
  await page.tick(14999);
  assert.equal(page.requests.length, 1);
  await page.tick(1);
  assert.equal(page.requests.length, 2);
  assert.equal(page.content.find('task-status').dataset.tone, 'approval');
  page.snapshot = { total: 1, tasks: [{ status: 'COMPLETED' }] };
  await page.tick(15000);
  assert.equal(page.content.find('task-status').dataset.tone, 'done');
  await page.tick(60000);
  assert.equal(page.requests.length, 3);
});

test('manual refresh resets the timer and cannot overlap a pending read', async t => {
  const page = await openBoard(t, active);
  const button = page.content.find('task-refresh');
  await page.tick(14000);
  let finish;
  page.snapshot = new Promise(resolve => { finish = resolve; });
  const pending = button.click();
  await page.tick(2000);
  await button.click();
  assert.equal(page.requests.length, 2);
  finish(active);
  await pending;
  await page.tick(14999);
  assert.equal(page.requests.length, 2);
  await page.tick(1);
  assert.equal(page.requests.length, 3);
});

test('hidden pages defer loading, cancel reads and check once when visible again', async t => {
  const page = await openBoard(t, active, true);
  assert.equal(page.requests.length, 0);
  await page.hide(false);
  assert.equal(page.requests.length, 1);
  let finish;
  page.snapshot = new Promise(resolve => { finish = resolve; });
  await page.tick(15000);
  assert.equal(page.requests.length, 2);
  await page.hide(true);
  assert.equal(page.requests[1].aborted, true);
  await page.tick(60000);
  assert.equal(page.requests.length, 2);
  page.snapshot = active;
  await page.hide(false);
  finish({ total: 0, tasks: [] });
  await page.tick(0);
  assert.equal(page.requests.length, 3);
  assert.equal(page.content.find('task-status').dataset.tone, 'running');
  await page.navigate('device');
  await page.hide(true);
  await page.hide(false);
  await page.tick(60000);
  assert.equal(page.requests.length, 3);
});

test('refresh failures require manual retry across hide/show while online recovers after offline without clearing tasks', async t => {
  const page = await openBoard(t, active);
  const summary = page.content.find('task-workbench-note');
  const button = page.content.find('task-refresh');
  page.snapshot = undefined;
  await page.tick(15000);
  assert.match(summary.textContent, /手动刷新/);
  assert.equal(page.content.find('task-status').dataset.tone, 'running');
  page.snapshot = active;
  await page.hide(true);
  await page.hide(false);
  await page.tick(60000);
  assert.equal(page.requests.length, 2);
  await button.click();
  await page.tick(15000);
  assert.equal(page.requests.length, 4);
  page.window.dispatchEvent(new Event('offline'));
  assert.match(summary.textContent, /手动刷新/);
  page.window.dispatchEvent(new Event('online'));
  await page.tick(0);
  assert.equal(page.requests.length, 5);
  assert.equal(page.content.find('task-status').dataset.tone, 'running');
  await page.tick(15000);
  assert.equal(page.requests.length, 6);
});

test('the automatic refresh switch can pause updates without blocking manual reads', async t => {
  const page = await openBoard(t, active);
  const toggle = page.content.find('task-auto-refresh');
  assert.equal(toggle.checked, true);
  toggle.checked = false;
  toggle.change();
  await page.content.find('task-refresh').click();
  await page.hide(true);
  await page.hide(false);
  await page.tick(60000);
  assert.equal(page.requests.length, 2);
  toggle.checked = true;
  toggle.change();
  await page.tick(15000);
  assert.equal(page.requests.length, 3);
});

test('page cache suspension clears the timer, and an empty snapshot stays idle', async t => {
  const page = await openBoard(t, active);
  page.window.dispatchEvent(new Event('pagehide'));
  await page.tick(30000);
  assert.equal(page.requests.length, 1);
  page.snapshot = { total: 0, tasks: [] };
  page.window.dispatchEvent(new Event('pageshow'));
  await page.tick(0);
  assert.equal(page.requests.length, 2);
  assert.match(page.content.find('task-workbench-note').textContent, /已同步 0 项任务/);
  await page.tick(60000);
  assert.equal(page.requests.length, 2);
});

test('invalid task timestamps are ignored without breaking the task card', async t => {
  const page = await openBoard(t, { total: 1, tasks: [{ status: 'COMPLETED', createdAtMs: 8.64e21 }] });
  await page.tick(0);
  const card = page.content.find('task-card');
  assert.ok(card);
  assert.equal(page.content.find('task-time'), undefined);
  assert.equal(page.content.find('task-status').dataset.tone, 'done');
});

test('idle sessions show an explicit idle status', async t => {
  const page = await openBoard(t, { total: 1, tasks: [{ status: 'IDLE' }] });
  await page.tick(0);
  const status = page.content.find('task-status');
  assert.equal(status.dataset.tone, 'idle');
  assert.equal(status.children[1].textContent, '空闲');
});

test('recovery and receipt evidence states stay visible in the task card', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      status: 'RECOVERY_REQUIRED', recoveryRequired: true,
      harnessState: 'AVAILABLE', receiptOutcome: 'UNKNOWN', verifierState: 'NOT_PRESENT'
    }]
  });
  await page.tick(0);
  const status = page.content.find('task-status');
  assert.equal(status.dataset.tone, 'recovery');
  assert.equal(status.children[1].textContent, '需要恢复');
  const evidence = page.content.find('task-card').children[0]?.children[1];
  assert.ok(evidence);
  assert.ok(evidence.children.some(child => child.textContent === '工具回执：未知' && child.dataset.tone === 'unknown'));
});

test('recovery reason stays visible as a separate trusted evidence label', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      status: 'RECOVERY_REQUIRED', recoveryRequired: true,
      recoveryReason: 'tool_result_unknown', receiptOutcome: 'UNKNOWN'
    }]
  });
  await page.tick(0);
  const card = page.content.find('task-card');
  const evidence = card.children[0]?.children[1];
  assert.ok(evidence);
  assert.ok(evidence.children.some(child => child.textContent === '工具结果未知'));
});

test('receipt cursor presence is explicit but never described as independently verified', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{ status: 'COMPLETED', receiptOutcome: 'REPORTED_OK', receiptCursorPresent: true }]
  });
  await page.tick(0);
  const card = page.content.find('task-card');
  const evidence = card.children[0]?.children[1];
  assert.ok(evidence);
  assert.ok(evidence.children.some(child => child.textContent === '检查点含回执游标（未独立核验）'));
  assert.ok(evidence.children.find(child => child.textContent === '检查点含回执游标（未独立核验）').dataset.tone !== 'done');
  assert.equal(card.textContent.includes('receiptCursor'), false);
});

test('reported-ok receipt is distinguished from independent verification', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{ status: 'COMPLETED', receiptOutcome: 'REPORTED_OK' }]
  });
  await page.tick(0);
  const card = page.content.find('task-card');
  const evidence = card.children[0]?.children[1];
  assert.ok(evidence);
  const reported = evidence.children.find(child => child.textContent === '工具回执：报告成功');
  assert.ok(reported);
  assert.notEqual(reported.dataset.tone, 'done');
});

test('declined receipt is not styled as successful completion', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{ status: 'COMPLETED', harnessState: 'AVAILABLE', receiptOutcome: 'DECLINED' }]
  });
  await page.tick(0);
  const evidence = page.content.find('task-card').children[0]?.children[1].children
    .find(child => child.textContent === '工具回执：已拒绝');
  assert.ok(evidence);
  assert.equal(evidence.textContent, '工具回执：已拒绝');
  assert.equal(evidence.dataset.tone, 'declined');
});

test('unknown recovery reason is never echoed into the task card', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      status: 'RECOVERY_REQUIRED', recoveryRequired: true,
      recoveryReason: 'secret-user-data', receiptOutcome: 'UNKNOWN'
    }]
  });
  await page.tick(0);
  const card = page.content.find('task-card');
  const evidence = card.children[0]?.children[1];
  assert.ok(evidence);
  assert.equal(evidence.children.some(child => child.textContent === 'secret-user-data'), false);
});

test('not-run and verified states are mapped without collapsing to generic unknown', async t => {
  const page = await openBoard(t, {
    total: 2,
    tasks: [
      { status: 'NOT_RUN', receiptOutcome: 'NOT_RUN' },
      { status: 'VERIFIED', verifierState: 'VERIFIED' }
    ]
  });
  await page.tick(0);
  const cards = page.content.find('task-list').children;
  assert.equal(cards[0].dataset.tone, 'not-run');
  assert.equal(cards[0].find('task-status').children[1].textContent, '未执行');
  assert.equal(cards[1].dataset.tone, 'done');
  assert.equal(cards[1].find('task-status').children[1].textContent, '已完成');
  assert.ok(textTree(cards[1]).includes('独立核验通过'));
});

test('persistent Harness and checkpoint evidence is rendered from the backend projection', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      status: 'COMPLETED',
      runId: 'run-1',
      harnessState: 'AVAILABLE',
      harnessEventCount: 3,
      harnessEventsTruncated: true,
      latestSafeHarnessEvent: {
        kind: 'TOOL_RESULT_RECORDED', sequence: 12, durable: true, terminal: true, toolOutcome: 'REPORTED_OK'
      },
      checkpointRecoveryState: 'RECOVERY_REQUIRED',
      receiptOutcome: 'REPORTED_OK',
      receiptCursorPresent: true,
      verifierState: 'NOT_PRESENT'
    }]
  });
  await page.tick(0);
  const card = page.content.find('task-card');
  assert.equal(card.dataset.tone, 'recovery');
  assert.equal(card.find('task-status').children[1].textContent, '需要恢复');
  const values = card.find('task-snapshot-list').children
    .map(step => step.find('task-snapshot-step-value').textContent);
  assert.ok(values.includes('Harness事件：3'));
  assert.ok(values.includes('最近事件：工具结果已记录 · 序号 12 · 已持久记录 · 终态 · 工具报告成功'));
  assert.ok(values.includes('Harness事件摘要已截断'));
  assert.ok(values.includes('恢复状态：需要恢复'));
  assert.ok(values.includes('工具回执：报告成功'));
  assert.ok(values.includes('检查点含回执游标（未独立核验）'));
  assert.ok(values.includes('独立核验器未接入'));
  assert.equal(textTree(card).includes('run-1'), false);
});

test('Harness evidence fails closed for unavailable state and unrecognized event metadata', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      harnessState: 'UNAVAILABLE',
      harnessEventCount: 1025,
      latestSafeHarnessEvent: { kind: '<script>secret</script>', sequence: -1, durable: false, terminal: true },
      checkpointRecoveryState: 'UNKNOWN_PRIVATE_TEXT',
      verifierState: 'UNKNOWN_PRIVATE_TEXT'
    }]
  });
  await page.tick(0);
  const card = page.content.find('task-card');
  const values = card.find('task-snapshot-list').children
    .map(step => step.find('task-snapshot-step-value').textContent);
  assert.ok(values.includes('Harness状态：不可用'));
  assert.ok(values.includes('恢复状态：不可用'));
  assert.equal(values.some(value => value.includes('<script>') || value.includes('PRIVATE_TEXT')), false);
  assert.equal(values.some(value => value.includes('1025')), false);
});

test('Harness count and event metadata are ignored unless the backend says the run store is available', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      harnessState: 'NO_RUN_ID',
      harnessEventCount: 5,
      latestSafeHarnessEvent: { kind: 'TASK_STARTED', sequence: 1, durable: true, terminal: false }
    }]
  });
  await page.tick(0);
  const values = page.content.find('task-card').find('task-snapshot-list').children
    .map(step => step.find('task-snapshot-step-value').textContent);
  assert.ok(values.includes('Harness状态：未关联运行'));
  assert.equal(values.some(value => value.includes('Harness事件：5') || value.includes('最近事件：')), false);
});

test('running loop exposes phase and bounded active tool names without arguments', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      status: 'RUNNING',
      harnessState: 'AVAILABLE',
      harnessEventCount: 2,
      loopPhase: 'TOOL_EXECUTING',
      activeToolNames: ['run_shell', 'web_search']
    }]
  });
  await page.tick(0);
  const card = page.content.find('task-card');
  assert.ok(card.children[0]?.children[1].children.some(child => child.textContent === '工具执行中'));
  assert.ok(card.children[0]?.children[1].children.some(child => child.textContent === '调用：run_shell、web_search'));
  assert.equal(card.textContent.includes('arguments'), false);
});

test('task workbench renders a read-only snapshot sequence from trusted fields', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      status: 'RUNNING',
      harnessState: 'AVAILABLE',
      harnessEventCount: 2,
      loopPhase: 'TOOL_EXECUTING',
      activeToolCount: 1,
      completedToolCount: 2,
      activeToolNames: ['run_shell'],
      receiptOutcome: 'REPORTED_OK',
      verifierState: 'NOT_PRESENT',
      receiptCursorPresent: true
    }]
  });
  await page.tick(0);
  const card = page.content.find('task-card');
  const sequence = card.find('task-snapshot-list');
  assert.ok(sequence);
  assert.equal(sequence.tagName, 'UL');
  assert.equal(sequence.getAttribute('aria-label'), '运行快照摘要');
  assert.equal(card.find('task-snapshot-heading').textContent, '运行快照摘要');
  const values = sequence.children.map(step => step.find('task-snapshot-step-value').textContent);
  assert.deepEqual(values, [
    '运行中', '工具执行中', 'run_shell', '已完成 2',
    'Harness状态：可用', 'Harness事件：2', '恢复状态：不可用',
    '工具回执：报告成功', '检查点含回执游标（未独立核验）', '独立核验器未接入'
  ]);
  assert.equal(sequence.children[3].find('task-snapshot-step-label').textContent, '工具结果');
  const note = card.find('task-snapshot-note');
  assert.match(note.textContent, /不推断工具先后或耗时/);
});

test('snapshot sequence never echoes untrusted recovery codes or tool arguments', async t => {
  const page = await openBoard(t, {
    total: 1,
    tasks: [{
      status: 'RECOVERY_REQUIRED',
      recoveryRequired: true,
      recoveryReason: 'secret-user-data',
      activeToolNames: ['run_shell --token=secret'],
      harnessState: 'AVAILABLE', receiptOutcome: 'UNKNOWN'
    }]
  });
  await page.tick(0);
  const sequence = page.content.find('task-snapshot-list');
  const values = sequence.children.map(step => step.find('task-snapshot-step-value').textContent);
  assert.equal(values.some(value => value.includes('secret-user-data')), false);
  assert.equal(values.some(value => value.includes('--token=secret')), false);
  assert.ok(values.includes('工具回执：未知'));
});

async function openBoardWithTransport(t, { snapshot, sseHandler, token = '2468' }) {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  // The route is built off-DOM. Only appending the wrapper to #content connects it.
  class BoardElement extends Element {
    constructor() {
      super();
      Object.defineProperty(this, 'isConnected', { get: () => this === content || !!this.parent?.isConnected });
    }
    appendChild(child) {
      child.parent = this;
      super.appendChild(child);
    }
  }
  const content = new BoardElement();
  const window = Object.assign(new EventTarget(), { scrollTo() {} });
  const location = { hash: '#/tasks', search: token ? '?t=' + token : '' };
  const document = Object.assign(new EventTarget(), {
    hidden: false,
    documentElement: new Element(),
    createElement: tag => Object.assign(new BoardElement(), { tagName: String(tag).toUpperCase() }),
    getElementById: id => id === 'content' ? content : new Element(),
  });
  const calls = [];
  const page = {
    content, snapshot, calls, window,
    async tick(ms) { t.mock.timers.tick(ms); await setImmediate(); },
    async hide(value) {
      document.hidden = value;
      document.dispatchEvent(new Event('visibilitychange'));
      await setImmediate();
    },
  };
  async function fetch(path, opts = {}) {
    calls.push({ path, method: opts.method || 'GET', headers: opts.headers || {}, body: opts.body, signal: opts.signal });
    if (path === '/api/tasks/stream') {
      if (sseHandler) return sseHandler(opts);
      return { ok: true, status: 200, text: async () => '{}' };
    }
    if (path === '/api/tasks') {
      const data = await page.snapshot;
      if (!data) throw new Error('offline');
      return { ok: true, status: 200, text: async () => JSON.stringify(data) };
    }
    if (path.startsWith('/api/tasks/')) {
      return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true }) };
    }
    return { ok: true, status: 200, text: async () => '{}' };
  }
  runInNewContext(app, {
    document, window, location, fetch, AbortController, URLSearchParams, TextDecoder,
    setTimeout, clearTimeout,
  });
  await setImmediate();
  return page;
}

test('composer and task action buttons invoke control endpoints with X-Console-Token and unique requestIds', async t => {
  const snapshot = {
    total: 2,
    tasks: [
      { id: 'sess-run', status: 'RUNNING', running: true },
      { id: 'sess-wait', status: 'WAITING_APPROVAL', waitingApproval: true, approvalRequestId: 'apr-1', approvalToolName: 'run_shell' },
      { id: 'sess-wait-no-id', status: 'WAITING_APPROVAL', waitingApproval: true }
    ]
  };
  const page = await openBoardWithTransport(t, { snapshot });
  const input = page.content.find('task-composer-input');
  const sendBtn = page.content.find('task-composer-send');
  input.value = '检查电量';
  await sendBtn.click();
  input.value = '再查一次';
  await sendBtn.click();

  const starts = page.calls.filter(c => c.path === '/api/tasks/start');
  assert.equal(starts.length, 2);
  assert.equal(starts[0].method, 'POST');
  assert.equal(starts[0].headers['X-Console-Token'], '2468');
  const startBody1 = JSON.parse(starts[0].body);
  const startBody2 = JSON.parse(starts[1].body);
  assert.equal(startBody1.prompt, '检查电量');
  assert.equal(startBody2.prompt, '再查一次');
  assert.notEqual(startBody1.requestId, startBody2.requestId);
  assert.equal(input.value, '');

  const stopBtn = page.content.find('task-action-stop');
  assert.ok(stopBtn);
  await stopBtn.click();
  const stopCall = page.calls.find(c => c.path === '/api/tasks/stop');
  assert.equal(stopCall.headers['X-Console-Token'], '2468');
  assert.deepEqual(JSON.parse(stopCall.body).sessionId, 'sess-run');

  const cards = page.content.find('task-list').children;
  assert.equal(cards[1].find('task-approval-tool').textContent, '审批工具：run_shell');
  assert.equal(cards[2].find('task-action-approve'), undefined);

  await cards[1].find('task-action-approve').click();
  await cards[1].find('task-action-deny').click();
  const approvals = page.calls.filter(c => c.path === '/api/tasks/approve');
  assert.equal(approvals.length, 2);
  assert.equal(approvals[0].headers['X-Console-Token'], '2468');
  assert.equal(JSON.parse(approvals[0].body).decision, 'ALLOW_ONCE');
  assert.equal(JSON.parse(approvals[0].body).approvalRequestId, 'apr-1');
  assert.equal(JSON.parse(approvals[1].body).decision, 'DENY');
});

test('SSE stream sends token in header, renders live updates, aborts on hide, and falls back to polling on drop', async t => {
  const encoder = new TextEncoder();
  let streamSignal;
  let emit;
  let finishStream;
  const page = await openBoardWithTransport(t, {
    snapshot: { total: 1, tasks: [{ id: 's1', status: 'RUNNING', running: true }] },
    sseHandler(opts) {
      streamSignal = opts.signal;
      return {
        ok: true,
        status: 200,
        body: {
          getReader() {
            let step = 0;
            return {
              read() {
                if (step === 0) {
                  step += 1;
                  return Promise.resolve({
                    done: false,
                    value: encoder.encode('event: tasks\ndata: {"total":1,"tasks":[{"id":"s1","status":"RUNNING","running":true}]}\n\n')
                  });
                }
                return new Promise(resolve => {
                  emit = chunk => resolve({ done: false, value: encoder.encode(chunk) });
                  finishStream = () => resolve({ done: true });
                });
              },
              releaseLock() {}
            };
          }
        }
      };
    }
  });

  const streamCall = page.calls.find(c => c.path === '/api/tasks/stream');
  assert.ok(streamCall);
  assert.equal(streamCall.path.includes('2468'), false);
  assert.equal(streamCall.headers['X-Console-Token'], '2468');
  assert.equal(page.calls.filter(c => c.path === '/api/tasks').length, 0);
  assert.equal(page.content.find('task-status').dataset.tone, 'running');

  emit('event: tasks\ndata: {"total":1,"tasks":[{"id":"s1","status":"WAITING_APPROVAL","waitingApproval":true,"approvalRequestId":"a1"}]}\n\n');
  await setImmediate();
  assert.equal(page.content.find('task-status').dataset.tone, 'approval');

  // Stream disconnect falls back to 15s polling.
  finishStream();
  await setImmediate();
  await page.tick(14999);
  assert.equal(page.calls.filter(c => c.path === '/api/tasks').length, 0);
  await page.tick(1);
  assert.equal(page.calls.filter(c => c.path === '/api/tasks').length, 1);

  await page.hide(true);
  assert.equal(streamSignal.aborted, true);
});

test('idle streams resume on show and reconnect after silence or EOF using only reads', async t => {
  let stream;
  const page = await openBoardWithTransport(t, {
    snapshot: active,
    sseHandler() {
      return { ok: true, body: new ReadableStream({ start(controller) {
        stream = controller;
        stream.enqueue(new TextEncoder().encode('event: tasks\ndata: {"total":0,"tasks":[]}\n\n'));
      } }) };
    }
  });
  const streams = () => page.calls.filter(call => call.path === '/api/tasks/stream');
  await page.hide(true);
  assert.ok(streams()[0].signal.aborted);
  await page.hide(false);
  assert.equal(streams().length, 2);
  await page.tick(15000);
  stream.enqueue(new TextEncoder().encode(': ping\n\n'));
  await page.tick(0);
  await page.tick(24000);
  assert.equal(streams()[1].signal.aborted, false);
  await page.tick(12000);
  assert.ok(streams()[1].signal.aborted);
  assert.equal(streams().length, 3);
  stream.close();
  await page.tick(0);
  assert.match(page.content.find('task-workbench-note').textContent, /重连/);
  await page.tick(15000);
  assert.equal(streams().length, 4);
  assert.ok(page.calls.every(call => call.method === 'GET'));

  // A delayed snapshot must not take the UI back to the pre-event status.
  let complete;
  page.snapshot = new Promise(resolve => { complete = resolve; });
  const read = page.content.find('task-refresh').click();
  stream.enqueue(new TextEncoder().encode('event: tasks\ndata: {"total":1,"tasks":[{"waitingApproval":true}]}\n\n'));
  await page.tick(0);
  complete(active);
  await read;
  assert.equal(page.content.find('task-status').dataset.tone, 'approval');
  const toggle = page.content.find('task-auto-refresh');
  toggle.checked = false;
  toggle.change();
  assert.ok(streams()[3].signal.aborted);
  assert.match(page.content.find('task-workbench-note').textContent, /暂停/);
  await page.hide(true);
  await page.tick(60000);
  assert.equal(streams().length, 4);
});

async function openBoardWithBridge(t) {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const content = new Element();
  const storageWrites = [];
  const makeStorage = name => ({
    getItem() { return null; },
    setItem(k, v) { storageWrites.push({ name, k, v }); },
    removeItem(k) { storageWrites.push({ name, k, removed: true }); },
  });
  const localStorage = makeStorage('localStorage');
  const sessionStorage = makeStorage('sessionStorage');
  let seq = 0;
  const crypto = {
    getRandomValues(buf) {
      for (let i = 0; i < buf.length; i++) buf[i] = (seq++ * 17 + 5) & 0xff;
      return buf;
    },
  };
  const window = Object.assign(new EventTarget(), { scrollTo() {} });
  const location = {
    hash: '#/tasks',
    search: '?t=2468',
    origin: 'http://192.168.1.20:8080',
    protocol: 'http:',
    host: '192.168.1.20:8080',
  };
  const document = Object.assign(new EventTarget(), {
    hidden: false,
    documentElement: new Element(),
    createElement: tag => Object.assign(new Element(), { tagName: String(tag).toUpperCase() }),
    getElementById: id => id === 'content' ? content : new Element(),
  });
  const calls = [];
  async function fetch(url, opts = {}) {
    calls.push({ url, method: opts.method || 'GET', headers: opts.headers || {}, body: opts.body });
    if (String(url).startsWith('http://127.0.0.1:')) {
      return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, bridge: 'krono-ephemeral-v1', rootName: 'demo' }) };
    }
    if (url === '/api/tasks') return { ok: true, status: 200, text: async () => JSON.stringify({ total: 0, tasks: [] }) };
    return { ok: true, status: 200, text: async () => '{}' };
  }
  runInNewContext(app, {
    document, window, location, fetch, AbortController, URLSearchParams, TextDecoder,
    localStorage, sessionStorage, crypto, setTimeout, clearTimeout,
  });
  await setImmediate();
  return { content, calls, storageWrites };
}

test('ephemeral bridge commands exclude the watch token and never touch browser storage', async t => {
  const { content, storageWrites } = await openBoardWithBridge(t);
  const details = content.find('bridge-card');
  assert.ok(details, 'bridge card must render on tasks page');
  const writesBeforeBridge = storageWrites.slice();

  details.open = true;
  details.toggle();

  const pyCmd = content.find('bridge-cmd-py').textContent;
  const psCmd = content.find('bridge-cmd-ps').textContent;
  const note = content.find('bridge-notice').textContent;

  assert.match(pyCmd, /bridge\.py/);
  assert.match(pyCmd, /--origin/);
  assert.match(pyCmd, /http:\/\/192\.168\.1\.20:8080/);
  assert.match(pyCmd, /--token\b/);
  assert.match(psCmd, /bridge\.ps1/);
  assert.match(psCmd, /-Origin/);
  assert.match(psCmd, /http:\/\/192\.168\.1\.20:8080/);
  assert.match(psCmd, /-Token\b/);
  assert.equal(pyCmd.includes('2468'), false);
  assert.equal(psCmd.includes('2468'), false);
  const sha256 = name => createHash('sha256')
    .update(readFileSync(new URL(`../../main/assets/console/${name}`, import.meta.url)))
    .digest('hex');
  const pyDigest = sha256('bridge.py');
  const psDigest = sha256('bridge.ps1');
  assert.ok(pyCmd.includes(pyDigest), 'Python bootstrap must pin the bundled script digest');
  assert.ok(psCmd.includes(psDigest), 'PowerShell bootstrap must pin the bundled script digest');
  assert.ok(
    pyCmd.indexOf(`hashlib.sha256(s).hexdigest()=='${pyDigest}' or sys.exit(`) < pyCmd.indexOf('exec(compile('),
    'Python bootstrap must explicitly stop on a digest mismatch before execution',
  );
  assert.equal(pyCmd.includes('assert hashlib.sha256(s).hexdigest()=='), false,
    'Python bootstrap integrity checks must remain active under python -O');
  assert.ok(
    psCmd.indexOf('[Security.Cryptography.SHA256]::Create()') < psCmd.indexOf('[scriptblock]::Create('),
    'PowerShell bootstrap must verify downloaded bytes before execution',
  );
  assert.ok(psCmd.includes(`if($actual -ne '${psDigest}')`), 'PowerShell bootstrap must fail on a digest mismatch');
  assert.match(note, /摘要由同一控制台页面提供，不验证来源/);
  assert.match(note, /关掉终端立刻失效/);
  assert.deepEqual(storageWrites, writesBeforeBridge);
});

test('ephemeral bridge connects with X-Bridge-Token only and disconnect clears pairing token', async t => {
  const { content, calls, storageWrites } = await openBoardWithBridge(t);
  const details = content.find('bridge-card');
  details.open = true;
  details.toggle();
  const writesBefore = storageWrites.slice();

  const pyBefore = content.find('bridge-cmd-py').textContent;
  const tokenMatch = pyBefore.match(/'([0-9a-f]{32})'/);
  assert.ok(tokenMatch, 'python command must include a 32-char lowercase hex pairing token');
  const pairingToken = tokenMatch[1];
  assert.notEqual(pairingToken, '2468');

  await content.find('bridge-connect-btn').click();
  const healthCall = calls.find(c => c.url === 'http://127.0.0.1:18765/health');
  assert.ok(healthCall);
  assert.equal(healthCall.headers['X-Bridge-Token'], pairingToken);
  assert.equal(healthCall.headers['X-Console-Token'], undefined);
  assert.match(content.find('bridge-status').textContent, /已连接/);

  content.find('bridge-output').textContent = 'sensitive-output';
  content.find('bridge-disconnect-btn').click();
  assert.equal(content.find('bridge-output').textContent, '');
  assert.equal(content.find('bridge-cmd-py').textContent.includes(pairingToken), false);
  assert.deepEqual(storageWrites, writesBefore);
});

test('online event clears offline failure and restarts a single SSE task stream without duplicates', async t => {
  let streamCount = 0;
  const page = await openBoardWithTransport(t, {
    snapshot: active,
    sseHandler() {
      streamCount += 1;
      return {
        ok: true,
        status: 200,
        body: new ReadableStream({
          start(controller) {
            controller.enqueue(new TextEncoder().encode('event: tasks\ndata: {"total":1,"tasks":[{"id":"s1","status":"RUNNING","running":true}]}\n\n'));
          }
        })
      };
    }
  });
  assert.equal(streamCount, 1);

  page.window.dispatchEvent(new Event('offline'));
  assert.match(page.content.find('task-workbench-note').textContent, /手动刷新/);
  assert.equal(page.calls.find(c => c.path === '/api/tasks/stream').signal.aborted, true);

  // Repeated online events must restart exactly one stream (no duplicate concurrent streams).
  page.window.dispatchEvent(new Event('online'));
  page.window.dispatchEvent(new Event('online'));
  await setImmediate();
  assert.equal(streamCount, 2);
  assert.equal(page.content.find('task-status').dataset.tone, 'running');
});

test('online event does not bypass 401 auth failure before load succeeds', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  class BoardElement extends Element {
    constructor() {
      super();
      Object.defineProperty(this, 'isConnected', { get: () => this === content || !!this.parent?.isConnected });
    }
    appendChild(child) {
      child.parent = this;
      super.appendChild(child);
    }
  }
  const content = new BoardElement();
  const window = Object.assign(new EventTarget(), { scrollTo() {} });
  const location = { hash: '#/tasks', search: '?t=2468' };
  const document = Object.assign(new EventTarget(), {
    hidden: false,
    documentElement: new Element(),
    createElement: tag => Object.assign(new BoardElement(), { tagName: String(tag).toUpperCase() }),
    getElementById: id => id === 'content' ? content : new Element(),
  });
  let authed = false;
  let streamCount = 0;
  async function fetch(path) {
    if (path === '/api/state') {
      return authed
        ? { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, settings: {}, capabilities: {}, runtime: {} }) }
        : { ok: false, status: 401, text: async () => JSON.stringify({ ok: false, error: 'unauthorized' }) };
    }
    if (path === '/api/ping') return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true }) };
    if (path === '/api/tasks/stream') {
      streamCount += 1;
      if (!authed) {
        return { ok: false, status: 401, text: async () => JSON.stringify({ ok: false, error: 'unauthorized' }) };
      }
      return {
        ok: true,
        status: 200,
        body: new ReadableStream({
          start(controller) {
            controller.enqueue(new TextEncoder().encode('event: tasks\ndata: {"total":1,"tasks":[{"id":"s1","status":"RUNNING","running":true}]}\n\n'));
          }
        })
      };
    }
    return { ok: true, status: 200, text: async () => '{}' };
  }
  runInNewContext(app, {
    document, window, location, fetch, AbortController, URLSearchParams, TextDecoder,
    setTimeout, clearTimeout,
  });
  await setImmediate();
  assert.equal(streamCount, 1);
  // While /api/state is still 401, online event must not bypass auth failure and hammer /api/tasks/stream.
  window.dispatchEvent(new Event('online'));
  await setImmediate();
  assert.equal(streamCount, 1);
  // Once /api/state succeeds with valid auth, sync resumes cleanly.
  authed = true;
  window.dispatchEvent(new Event('online'));
  await setImmediate();
  assert.equal(streamCount, 2);
});

test('api timeout stays active through response body reading', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const content = new Element();
  const window = Object.assign(new EventTarget(), { scrollTo() {} });
  const location = { hash: '#/tasks', search: '?t=2468' };
  const document = Object.assign(new EventTarget(), {
    hidden: false,
    documentElement: new Element(),
    createElement: tag => Object.assign(new Element(), { tagName: String(tag).toUpperCase() }),
    getElementById: id => id === 'content' ? content : new Element(),
  });
  let bodyAborted = false;
  let taskSignal = null;
  async function fetch(path, opts = {}) {
    if (path === '/api/state') {
      return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, settings: {}, capabilities: {}, runtime: {} }) };
    }
    if (path === '/api/ping') {
      return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true }) };
    }
    if (path === '/api/tasks') {
      taskSignal = opts.signal;
      return {
        ok: true,
        status: 200,
        text() {
          return new Promise((_resolve, reject) => {
            opts.signal.addEventListener('abort', () => {
              bodyAborted = true;
              const err = new Error('aborted');
              err.name = 'AbortError';
              reject(err);
            }, { once: true });
          });
        }
      };
    }
    return { ok: true, status: 200, text: async () => '{}' };
  }
  runInNewContext(app, {
    document, window, location, fetch, AbortController, URLSearchParams, TextDecoder,
    setTimeout, clearTimeout,
  });
  await setImmediate();
  assert.ok(taskSignal, 'expected /api/tasks request');
  assert.equal(taskSignal.aborted, false);
  t.mock.timers.tick(9000);
  await setImmediate();
  assert.equal(taskSignal.aborted, true);
  assert.equal(bodyAborted, true);
  assert.match(content.find('task-workbench-note').textContent, /请求超时/);
});
