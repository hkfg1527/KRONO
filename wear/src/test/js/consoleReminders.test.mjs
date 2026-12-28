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

async function openTools(t, { listPayload, writeResponses = {} } = {}) {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const content = new Element();
  const byId = new Map([['content', content]]);
  const window = Object.assign(new EventTarget(), { scrollTo() {} });
  const location = { hash: '#/tools', search: '?t=2468', protocol: 'http:', href: 'http://127.0.0.1:8080/?t=2468' };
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
  const stateObj = {
    listPayload: listPayload ?? {
      ok: true,
      status: 'success',
      reconciliationCount: 0,
      readiness: {
        postNotificationsGranted: true,
        appNotificationsEnabled: true,
        channelExists: true,
        channelImportance: 'high',
        notificationsReady: true,
        exactAlarmAllowed: true,
      },
      items: [],
    },
  };
  async function fetch(path, opts = {}) {
    calls.push({ path, method: opts.method || 'GET', headers: opts.headers || {}, body: opts.body });
    if (path === '/api/state') {
      return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, settings: {}, capabilities: {}, runtime: { serverPort: 8080, uptimeMs: 1000 } }) };
    }
    if (path.startsWith('/api/reminders') && (!opts.method || opts.method === 'GET')) {
      return { ok: true, status: 200, text: async () => JSON.stringify(stateObj.listPayload) };
    }
    if (writeResponses[path]) {
      const resp = writeResponses[path];
      return { ok: resp.status < 400, status: resp.status, text: async () => JSON.stringify(resp.body) };
    }
    return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, status: 'scheduled' }) };
  }
  runInNewContext(app, {
    document, window, location, fetch, AbortController, URLSearchParams, URL, Intl, Date,
    setTimeout, clearTimeout,
  });
  await setImmediate();
  await setImmediate();
  return { content, calls, stateObj };
}

test('reminderManager is wired into app.js without innerHTML', () => {
  assert.match(app, /type:\s*'reminderManager'/);
  assert.match(app, /case\s*'reminderManager':\s*el\s*=\s*renderReminderManagerRow\(row\);/);
  const fnStart = app.indexOf('function renderReminderManagerRow(');
  assert.ok(fnStart >= 0, 'renderReminderManagerRow must exist');
  const nextFn = app.indexOf('\n  /* ----------------', fnStart + 10);
  const block = app.slice(fnStart, nextFn > fnStart ? nextFn : fnStart + 8000);
  assert.equal(/innerHTML|\bhtml\s*:/.test(block), false, 'renderReminderManagerRow must never use innerHTML or html:');
});

test('reminderManager loads readiness, toggles history, and refreshes', async t => {
  const page = await openTools(t, {
    listPayload: {
      ok: true,
      status: 'success',
      reconciliationCount: 2,
      readiness: {
        postNotificationsGranted: false,
        appNotificationsEnabled: true,
        channelExists: true,
        channelImportance: 'low',
        notificationsReady: false,
        exactAlarmAllowed: false,
      },
      items: [],
    },
  });
  const listCalls = () => page.calls.filter(c => c.path.startsWith('/api/reminders') && c.method === 'GET');
  assert.equal(listCalls().length, 1);
  assert.equal(listCalls()[0].headers['X-Console-Token'], '2468');

  const banner = page.content.find('reminder-readiness');
  assert.ok(banner, 'readiness banner must render');
  const bannerText = collectText(banner);
  assert.match(bannerText, /未授权|未就绪/);
  assert.match(bannerText, /low/);
  assert.match(bannerText, /非精确|未允许|受限/);
  assert.match(bannerText, /2/);

  const historyToggle = page.content.find('reminder-history-toggle');
  assert.ok(historyToggle);
  historyToggle.checked = true;
  historyToggle.change();
  await setImmediate();
  assert.equal(listCalls()[1].path, '/api/reminders?includeHistory=true');

  const refreshBtn = page.content.find('reminder-refresh-btn');
  assert.ok(refreshBtn);
  await refreshBtn.click();
  assert.equal(listCalls().length, 3);
});

test('quick add validates title and posts dueAtMs from minutes or datetime-local', async t => {
  const page = await openTools(t);
  const titleInp = page.content.find('reminder-title-input');
  const minsInp = page.content.find('reminder-minutes-input');
  const dtInp = page.content.find('reminder-datetime-input');
  const addBtn = page.content.find('reminder-add-btn');

  titleInp.value = '   ';
  await addBtn.click();
  assert.equal(page.calls.filter(c => c.method === 'POST' && c.path === '/api/reminders').length, 0);

  titleInp.value = 'x'.repeat(121);
  await addBtn.click();
  assert.equal(page.calls.filter(c => c.method === 'POST' && c.path === '/api/reminders').length, 0);

  titleInp.value = '喝水提醒';
  minsInp.value = '10';
  dtInp.value = '';
  const before = Date.now();
  await addBtn.click();
  const posts = page.calls.filter(c => c.method === 'POST' && c.path === '/api/reminders');
  assert.equal(posts.length, 1);
  const payload1 = JSON.parse(posts[0].body);
  assert.equal(payload1.title, '喝水提醒');
  assert.ok(payload1.dueAtMs >= before + 9 * 60_000 && payload1.dueAtMs <= before + 11 * 60_000);
  assert.equal(titleInp.value, '');

  const futureLocal = new Date(Date.now() + 3600_000);
  const pad = n => String(n).padStart(2, '0');
  const dtValue = `${futureLocal.getFullYear()}-${pad(futureLocal.getMonth() + 1)}-${pad(futureLocal.getDate())}T${pad(futureLocal.getHours())}:${pad(futureLocal.getMinutes())}`;
  titleInp.value = '开会';
  dtInp.value = dtValue;
  await addBtn.click();
  assert.equal(page.calls.filter(c => c.method === 'POST' && c.path === '/api/reminders').length, 2);
  const payload2 = JSON.parse(page.calls.filter(c => c.method === 'POST' && c.path === '/api/reminders')[1].body);
  assert.equal(payload2.title, '开会');
  assert.ok(payload2.dueAtMs > Date.now());
});

test('items render badges, status-gated actions, snooze bounds, and escape XSS titles', async t => {
  const xssTitle = '<img src=x onerror="window.__xss=1"><script>alert(1)</script>';
  const page = await openTools(t, {
    listPayload: {
      ok: true,
      status: 'success',
      reconciliationCount: 0,
      readiness: {
        postNotificationsGranted: true,
        appNotificationsEnabled: true,
        channelExists: true,
        channelImportance: 'high',
        notificationsReady: true,
        exactAlarmAllowed: true,
      },
      items: [
        {
          id: 'rem-sched',
          title: xssTitle,
          due_at_ms: 1766725200000,
          due_local: '2026-12-26T13:00:00',
          zone: 'Asia/Shanghai',
          status: 'scheduled',
          delivery_mode: 'exact',
          delivery_guaranteed: true,
        },
        {
          id: 'rem-fired',
          title: '吃药',
          due_at_ms: 1766721600000,
          due_local: '2026-12-26T12:00:00',
          zone: 'Asia/Shanghai',
          status: 'fired',
          delivery_mode: 'inexact',
          delivery_guaranteed: false,
        },
      ],
    },
  });

  const rows = page.content.findAll('reminder-item');
  assert.equal(rows.length, 2);
  assert.equal(hasInnerHtmlAssignment(rows[0]), false);
  assert.ok(collectText(rows[0]).includes(xssTitle));
  assert.match(collectText(rows[0]), /exact/);
  assert.ok(rows[0].find('reminder-cancel-btn'));
  assert.equal(rows[0].find('reminder-snooze-5'), undefined);

  await rows[0].find('reminder-cancel-btn').click();
  const cancelCall = page.calls.find(c => c.path === '/api/reminders/cancel');
  assert.ok(cancelCall);
  assert.deepEqual(JSON.parse(cancelCall.body), { id: 'rem-sched' });

  assert.equal(rows[1].find('reminder-cancel-btn'), undefined);
  assert.match(collectText(rows[1]), /inexact/);
  await rows[1].find('reminder-snooze-5').click();
  await rows[1].find('reminder-snooze-15').click();

  const customInp = rows[1].find('reminder-snooze-custom-input');
  const customBtn = rows[1].find('reminder-snooze-custom-btn');
  customInp.value = '0';
  await customBtn.click();
  customInp.value = '1441';
  await customBtn.click();
  assert.equal(page.calls.filter(c => c.path === '/api/reminders/snooze').length, 2);

  customInp.value = '30';
  await customBtn.click();
  const snoozeCalls = page.calls.filter(c => c.path === '/api/reminders/snooze');
  assert.equal(snoozeCalls.length, 3);
  assert.deepEqual(JSON.parse(snoozeCalls[0].body), { id: 'rem-fired', delayMs: 5 * 60_000 });
  assert.deepEqual(JSON.parse(snoozeCalls[1].body), { id: 'rem-fired', delayMs: 15 * 60_000 });
  assert.deepEqual(JSON.parse(snoozeCalls[2].body), { id: 'rem-fired', delayMs: 30 * 60_000 });
});

test('missed filter includes reminders missed because notification permission was denied', async t => {
  const page = await openTools(t, {
    listPayload: {
      ok: true,
      status: 'success',
      reconciliationCount: 0,
      readiness: {
        postNotificationsGranted: false,
        appNotificationsEnabled: true,
        channelExists: true,
        channelImportance: 'high',
        notificationsReady: false,
        exactAlarmAllowed: true,
      },
      items: [
        { id: 'missed-delivered', title: '普通错过', status: 'missed', due_at_ms: 1000 },
        { id: 'missed-no-permission', title: '缺权限错过', status: 'missed_no_permission', due_at_ms: 2000 },
      ],
    },
  });

  const filter = page.content.find('agenda-filter');
  filter.value = 'missed';
  filter.change();

  assert.equal(page.content.find('agenda-count').textContent, '2 / 2');
  const visibleRows = page.content.findAll('reminder-item');
  assert.equal(visibleRows.length, 2);
  assert.match(collectText(visibleRows[0]), /普通错过/);
  assert.match(collectText(visibleRows[1]), /缺权限错过/);
});
