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

async function openTools(t, { listsPayload, remindersPayload, writeResponses = {} } = {}) {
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
    listsPayload: listsPayload ?? {
      ok: true,
      status: 'success',
      store: 'personal',
      list: '',
      matched_count: 0,
      summary: { total_count: 0, open_count: 0, done_count: 0, duplicate_group_count: 0, recent_open: [] },
      items: [],
    },
    remindersPayload: remindersPayload ?? {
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
    if (path.startsWith('/api/lists') && (!opts.method || opts.method === 'GET')) {
      return { ok: true, status: 200, text: async () => JSON.stringify(typeof stateObj.listsPayload === "function" ? stateObj.listsPayload(path) : stateObj.listsPayload) };
    }
    if (path.startsWith('/api/reminders') && (!opts.method || opts.method === 'GET')) {
      return { ok: true, status: 200, text: async () => JSON.stringify(stateObj.remindersPayload) };
    }
    if (writeResponses[path]) {
      const resp = writeResponses[path];
      return { ok: resp.status < 400, status: resp.status, text: async () => JSON.stringify(resp.body) };
    }
    return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, status: 'success', merged_count: 1 }) };
  }
  runInNewContext(app, {
    document, window, location, fetch, AbortController, URLSearchParams, URL, Intl, Date,
    setTimeout, clearTimeout,
  });
  await setImmediate();
  await setImmediate();
  return { content, calls, stateObj };
}

test('listsManager is wired into tools page without innerHTML', () => {
  assert.match(app, /type:\s*'listsManager'/);
  assert.match(app, /case\s*'listsManager':\s*el\s*=\s*renderListsManagerRow\(row\);/);
  const fnStart = app.indexOf('function renderListsManagerRow(');
  assert.ok(fnStart >= 0, 'renderListsManagerRow must exist');
  const nextFn = app.indexOf('\n  /* ----------------', fnStart + 10);
  const block = app.slice(fnStart, nextFn > fnStart ? nextFn : fnStart + 10000);
  assert.equal(/innerHTML|\bhtml\s*:/.test(block), false, 'renderListsManagerRow must never use innerHTML or html:');
});

test('listsManager renders summary, switches personal/plan, searches, adds, toggles, removes, merges duplicates, and escapes XSS', async t => {
  const xssText = '<img src=x onerror="alert(1)">Buy milk';
  const page = await openTools(t, {
    listsPayload: {
      ok: true,
      status: 'success',
      store: 'personal',
      list: '',
      matched_count: 2,
      summary: { total_count: 3, open_count: 2, done_count: 1, duplicate_group_count: 1, recent_open: [xssText] },
      items: [
        { id: 'item-open', list: 'shopping', text: xssText, created_ms: 1, done: false },
        { id: 'item-done', list: 'notes', text: 'Read notes', created_ms: 2, done: true },
      ],
    },
  });

  const getListsCalls = () => page.calls.filter(c => c.path.startsWith('/api/lists') && c.method === 'GET');
  assert.equal(getListsCalls().length, 1);
  assert.equal(getListsCalls()[0].path, '/api/lists?store=personal&include_done=true');

  const summaryText = collectText(page.content.find('lists-summary'));
  assert.match(summaryText, /3/);
  assert.match(summaryText, /2/);
  assert.match(summaryText, /1/);

  const rows = page.content.findAll('lists-item');
  assert.equal(rows.length, 2);
  assert.equal(hasInnerHtmlAssignment(rows[0]), false);
  assert.ok(collectText(rows[0]).includes(xssText));

  // Complete open item, reopen done item, remove item
  await rows[0].find('lists-complete-btn').click();
  await rows[1].find('lists-reopen-btn').click();
  await rows[0].find('lists-remove-btn').click();

  const postCalls = () => page.calls.filter(c => c.path === '/api/lists' && c.method === 'POST').map(c => JSON.parse(c.body));
  assert.deepEqual(postCalls()[0], { store: 'personal', action: 'complete', id: 'item-open' });
  assert.deepEqual(postCalls()[1], { store: 'personal', action: 'reopen', id: 'item-done' });
  assert.deepEqual(postCalls()[2], { store: 'personal', action: 'remove', id: 'item-open' });

  // Merge duplicates
  await page.content.find('lists-merge-btn').click();
  assert.deepEqual(postCalls()[3], { store: 'personal', action: 'merge_duplicates' });

  // Filter by bucket & add expenses item
  const bucketSel = page.content.find('lists-bucket-select');
  bucketSel.value = 'expenses';
  bucketSel.change();
  await setImmediate();
  assert.match(getListsCalls().at(-1).path, /list=expenses/);

  const addInp = page.content.find('lists-add-input');
  const amtInp = page.content.find('lists-amount-input');
  const addBtn = page.content.find('lists-add-btn');
  addInp.value = 'Coffee';
  amtInp.value = '0';
  await addBtn.click();
  assert.equal(postCalls().length, 4, 'zero amount must be rejected client-side');

  amtInp.value = '18.50';
  await addBtn.click();
  assert.deepEqual(postCalls()[4], { store: 'personal', action: 'add', list: 'expenses', text: 'Coffee', amount: '18.50' });

  // Search box & include_done toggle
  const searchInp = page.content.find('lists-search-input');
  searchInp.value = 'milk';
  await page.content.find('lists-search-btn').click();
  assert.match(getListsCalls().at(-1).path, /query=milk/);

  const doneToggle = page.content.find('lists-include-done-toggle');
  doneToggle.checked = false;
  doneToggle.change();
  await setImmediate();
  assert.match(getListsCalls().at(-1).path, /include_done=false/);

  // Switch to plan store
  await page.content.find('lists-store-plan').click();
  assert.match(getListsCalls().at(-1).path, /store=plan/);
  assert.equal(bucketSel.hidden, true);

  addInp.value = 'Quarterly roadmap';
  await addBtn.click();
  assert.deepEqual(postCalls()[5], { store: 'plan', action: 'add', text: 'Quarterly roadmap' });
});

test('reminderManager sends repeat on add, shows repeat and paused badges, and calls pause/resume', async t => {
  const page = await openTools(t, {
    remindersPayload: {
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
          id: 'rem-active',
          title: 'Morning stretch',
          due_at_ms: 1766725200000,
          due_local: '2026-12-26T08:00:00',
          zone: 'Asia/Shanghai',
          status: 'scheduled',
          repeat: 'weekdays',
          paused: false,
          delivery_mode: 'exact',
          delivery_guaranteed: true,
        },
        {
          id: 'rem-paused',
          title: 'Weekly review',
          due_at_ms: 1766728800000,
          due_local: '2026-12-26T09:00:00',
          zone: 'Asia/Shanghai',
          status: 'scheduled',
          repeat: 'weekly',
          paused: true,
          delivery_mode: 'paused',
          delivery_guaranteed: false,
        },
      ],
    },
  });

  const rows = page.content.findAll('reminder-item');
  assert.equal(rows.length, 2);

  assert.equal(rows[0].find('reminder-repeat-badge').dataset.repeat, 'weekdays');
  assert.match(collectText(rows[0]), /工作日/);
  assert.equal(rows[0].find('reminder-paused-badge'), undefined);
  assert.ok(rows[0].find('reminder-pause-btn'));
  assert.equal(rows[0].find('reminder-resume-btn'), undefined);

  assert.equal(rows[1].find('reminder-repeat-badge').dataset.repeat, 'weekly');
  assert.match(collectText(rows[1]), /每周/);
  assert.ok(rows[1].find('reminder-paused-badge'));
  assert.ok(rows[1].find('reminder-resume-btn'));
  assert.equal(rows[1].find('reminder-pause-btn'), undefined);

  await rows[0].find('reminder-pause-btn').click();
  await rows[1].find('reminder-resume-btn').click();
  assert.deepEqual(JSON.parse(page.calls.find(c => c.path === '/api/reminders/pause').body), { id: 'rem-active' });
  assert.deepEqual(JSON.parse(page.calls.find(c => c.path === '/api/reminders/resume').body), { id: 'rem-paused' });

  const titleInp = page.content.find('reminder-title-input');
  const repeatSel = page.content.find('reminder-repeat-select');
  const addBtn = page.content.find('reminder-add-btn');
  titleInp.value = 'Take vitamins';
  repeatSel.value = 'daily';
  await addBtn.click();

  const addPayload = JSON.parse(page.calls.find(c => c.path === '/api/reminders' && c.method === 'POST').body);
  assert.equal(addPayload.title, 'Take vitamins');
  assert.equal(addPayload.repeat, 'daily');
  assert.equal(repeatSel.value, 'once');
});

test('expenses add integer cents across every filtered page and never display partial totals', async t => {
  const rows = Array.from({length: 11}, (_, i) => ({id: String(i), list: 'expenses', amount: i === 10 ? '0.20' : '0.10', created_ms: Date.now()}));
  const {content, calls, stateObj} = await openTools(t, {listsPayload: path => ({
    matched_count: 11, items: path.includes('offset=10') ? rows.slice(10) : rows.slice(0, 10)
  })});
  const select = content.find('lists-bucket-select');
  select.value = 'expenses'; select.change();
  await setImmediate();
  await content.find('expenses-report-btn').click();
  assert.ok(calls.some(c => c.path.includes('list=expenses') && c.path.includes('offset=10')));
  assert.match(collectText(content.find('expenses-report')), /¥1.20/);
  stateObj.listsPayload = {matched_count: 11, items: rows.slice(0,10)};
  await content.find('expenses-report-btn').click();
  assert.doesNotMatch(collectText(content.find('expenses-report')), /¥/);
});

test('agenda narrows by title and risk, then reuses an existing reminder without writing', async t => {
  const {content, calls} = await openTools(t, {remindersPayload: {items: [
    {id:'a', title:'Walk', status:'scheduled', repeat:'daily', delivery_guaranteed:false},
    {id:'b', title:'Walk two', status:'paused', paused:true}, {id:'c', title:'Trip', status:'scheduled'}
  ]}});
  const search=content.find('agenda-search'), filter=content.find('agenda-filter');
  search.value='walk'; search.input(); filter.value='risk'; filter.change();
  assert.equal(content.findAll('reminder-item').length, 1);
  content.find('reminder-reuse').click();
  assert.equal(content.find('reminder-title-input').value,'Walk');
  assert.equal(content.find('reminder-repeat-select').value,'daily');
  assert.equal(content.find('reminder-minutes-input').value,'');
  assert.ok(calls.every(c=>c.method==='GET'));
});
