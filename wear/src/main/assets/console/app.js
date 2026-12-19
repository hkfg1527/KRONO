/* KRONO 控制台 · Material 3 Expressive (M3E) 设置面板
 * 纯原生 ES2020，零外部依赖、零 CDN。图标全部内联 SVG。
 * 写操作防抖 POST /api/settings；仅 SERVER_KEYS 中的键会外发给手表端。
 */
'use strict';

(function () {
  var LS_PAGE = 'wa_console_page';
  var LS_TOKEN = 'console_token';
  var LS_DRAFTS = 'wa_console_drafts';
  var SAVE_DEBOUNCE_MS = 300;
  var TOAST_MS = 1800;
  var CUSTOM_MODEL = '__custom__';
  var MODEL_FALLBACK = ['deepseek-chat', 'deepseek-reasoner'];
  var MAX_TOKEN_STEPS = [512, 1024, 2048, 4096, 8192];

  var SERVER_KEYS = [
    'baseUrl', 'apiKey', 'modelName', 'temperature', 'maxOutputTokens', 'customSystemPrompt',
    'securityMode', 'maxContextTurns', 'asrProvider', 'baiduApiKey', 'baiduSecretKey', 'asrEnabled',
    'toolDeviceStatusEnabled', 'toolVibrateEnabled', 'toolMatrixDensityEnabled',
    'toolWebSearchEnabled', 'toolClockEnabled', 'toolCalendarEnabled', 'isMcpEnabled', 'mcpEndpoint', 'providerProfiles',
    'matrixSpacingDp', 'streamMode', 'animationsEnabled', 'subAgentEnabled',
    'compactMode', 'providerManagedSearchEnabled', 'autoSpeakReplies',
    'asrLiveTranscript', 'defaultThinkingEnabled', 'memoryEnabled', 'autoCompressContext',
    'sandboxLevel', 'toolApprovalPolicy', 'historyCompressThreshold',
    'replyStyle', 'settingsStyle', 'requestTimeoutSeconds', 'requestRetries', 'retryBackoffMs',
    'wifiOnlyRequests', 'hapticsEnabled', 'visionEnabled',
    'apiBaseUrl', 'maxTokens', 'systemPrompt', 'memoryRounds', 'longTermMemoryEnabled', 'asrEngine',
    'samplingTopP', 'reasoningEffort', 'showThoughtChain', 'idleSpinStopAfter',
    'ttsSpeechRate', 'ttsVolume', 'ttsQueueMode', 'rotaryGain', 'hapticAmplitude', 'hapticStrength',
    'fontScale', 'accentPreset', 'modelConfigsJson', 'contextWindowTokens',
    'keepLastTurns', 'compactStrategy', 'summaryModel', 'maxAgentSteps',
    'toolRulesJson', 'mcpHeadersJson', 'mcpDisabledToolsJson', 'customHeaders', 'proxyUrl', 'promptPresetsJson',
    'activePromptPresetId', 'subagentMaxDepth', 'subagentIdleSpinLimit', 'imageDetail', 'parallelToolCalls',
    'autoExpandThought', 'foldThought', 'followReply', 'bottomBarAutoHideMs', 'clockFormat', 'sessionRetentionDays',
    'ttsInterruptMode', 'streamEmitIntervalMs', 'streamEmitChars', 'mcpMaxToolPages', 'toolResultMaxChars',
    'shellCommandTimeoutMs', 'approvalAllowThreshold', 'netDiagTimeoutMs',
    'longPressAction', 'doubleTapAction', 'sideKeyShortAction', 'sideKeyLongAction'
  ];

  var SKIN_WATCH_MAX = 420;
  var SKIN_PHONE_MAX = 900;
  var KNOWN_TOOLS = [
    'get_device_status', 'vibrate_device', 'adjust_matrix_density',
    'web_search', 'provider_web_search', 'set_alarm', 'start_timer',
    'create_calendar_event', 'remember_fact', 'run_shell', 'define_tool', 'list_tools',
    'remove_tool', 'run_subagent'
  ];

  var SVG = 'fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"';

  var ICONS = {
    push: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><rect x="3.5" y="4.5" width="17" height="15" rx="3"/><circle cx="8.8" cy="9.8" r="1.5"/><path d="M4.5 16.5l4.8-4.5 3.6 3.3 2.8-2.6 4.8 4.2"/></svg>',
    model: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><path d="M10.2 13.8a4.4 4.4 0 0 0 6.2 0l1.9-1.9a4.4 4.4 0 0 0-6.2-6.2l-1.1 1.1"/><path d="M13.8 10.2a4.4 4.4 0 0 0-6.2 0l-1.9 1.9a4.4 4.4 0 0 0 6.2 6.2l1.1-1.1"/></svg>',
    generate: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><path d="M4 7.5h8.4"/><path d="M16.2 7.5H20"/><circle cx="14.3" cy="7.5" r="1.9"/><path d="M4 16.5h3.4"/><path d="M11.2 16.5H20"/><circle cx="9.3" cy="16.5" r="1.9"/></svg>',
    dialog: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><path d="M12 3.4 5.8 5.9v5.2c0 3.9 2.6 7.3 6.2 9.1 3.6-1.8 6.2-5.2 6.2-9.1V5.9L12 3.4Z"/><path d="M9.4 12.1l1.9 1.9 3.4-3.7"/></svg>',
    voice: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><rect x="9.3" y="3" width="5.4" height="10.6" rx="2.7"/><path d="M5.8 11.3a6.2 6.2 0 0 0 12.4 0"/><path d="M12 17.5V21"/></svg>',
    tools: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><path d="M13.4 3 6.3 13.4h4.4L9.9 21l7.2-10.7h-4.6L13.4 3Z"/></svg>',
    iface: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><rect x="3.6" y="3.6" width="7" height="7" rx="2"/><rect x="13.4" y="3.6" width="7" height="7" rx="2"/><rect x="3.6" y="13.4" width="7" height="7" rx="2"/><rect x="13.4" y="13.4" width="7" height="7" rx="2"/></svg>',
    device: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><rect x="7" y="6.4" width="10" height="11.2" rx="3"/><path d="M9.4 6.2 9.9 3.2h4.2l.5 3"/><path d="M9.4 17.8 9.9 20.8h4.2l.5-3"/><path d="M10.8 12h2.4"/></svg>',
    provider: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><rect x="3.6" y="4.2" width="16.8" height="5.6" rx="2"/><rect x="3.6" y="14.2" width="16.8" height="5.6" rx="2"/><path d="M7.1 7h.01"/><path d="M7.1 17h.01"/></svg>',
    role: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><circle cx="12" cy="8.4" r="3.6"/><path d="M4.9 20a7.3 7.3 0 0 1 14.2 0"/></svg>',
    x: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" aria-hidden="true"><path d="M7 7l10 10M17 7 7 17"/></svg>',
    empty: '<svg viewBox="0 0 48 48" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="21" cy="21" r="9.5"/><path d="M28.2 28.2 38 38"/><path d="M15.5 21h11" opacity=".55"/><path d="M21 15.5v11" opacity=".55"/></svg>',
    eye: '<svg class="eye-on" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2.6 12S6.1 5.6 12 5.6 21.4 12 21.4 12 17.9 18.4 12 18.4 2.6 12 2.6 12Z"/><circle cx="12" cy="12" r="3.1"/></svg><svg class="eye-off" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M4 4l16 16"/><path d="M9.7 5.9A9.6 9.6 0 0 1 12 5.6c5.9 0 9.4 6.4 9.4 6.4a17.7 17.7 0 0 1-2.9 3.6"/><path d="M6.5 7.6A17.6 17.6 0 0 0 2.6 12s3.5 6.4 9.4 6.4c1.2 0 2.3-.2 3.3-.7"/><path d="M9.9 14.1a3 3 0 0 1 4.2-4.2"/></svg>'
  };

  /* ---------------- 运行状态 ---------------- */
  var state = {
    token: '',
    tokenStatus: 'unknown',
    settings: {},
    capabilities: {},
    runtime: {},
    ping: null,
    ready: false,
    rendered: false,
    page: null,
    skin: null
  };

  var dom = {};
  var registry = [];
  var dirty = {};
  var dirtyTimer = 0;
  var saving = false;
  var banners = new Map();
  var lastFailedBody = null;
  var drafts = {};
  var toastTimer = 0;
  var FIELD_LABEL = {};
  var searchIndex = [];
  var srSel = 0;
  var srHits = [];

  function paintSkin() {
    var w = window.innerWidth || document.documentElement.clientWidth || 0;
    var skin = w <= SKIN_WATCH_MAX ? 'watch' : (w <= SKIN_PHONE_MAX ? 'phone' : 'desktop');
    if (state.skin === skin && document.documentElement.getAttribute('data-skin') === skin) return skin;
    state.skin = skin;
    document.documentElement.setAttribute('data-skin', skin);
    return skin;
  }

  function applyAccentPreset() {
    var preset = (state.settings && state.settings.accentPreset) || drafts.accentPreset || 'MONET';
    document.documentElement.setAttribute('data-accent', String(preset));
  }

  function reduced() {
    try { return window.matchMedia('(prefers-reduced-motion: reduce)').matches; } catch (e) { return false; }
  }

  /* ---------------- DOM 构建 ---------------- */
  function h(tag, props, kids) {
    var node = document.createElement(tag);
    if (props) {
      for (var k in props) {
        if (!Object.prototype.hasOwnProperty.call(props, k)) continue;
        var v = props[k];
        if (v === null || v === undefined || v === false) continue;
        if (k === 'class') node.className = v;
        else if (k === 'text') node.textContent = v;
        else if (k === 'html') node.innerHTML = v;
        else if (k === 'dataset') Object.assign(node.dataset, v);
        else if (k.slice(0, 2) === 'on') node.addEventListener(k.slice(2), v);
        else node.setAttribute(k, v === true ? '' : String(v));
      }
    }
    if (kids) {
      (Array.isArray(kids) ? kids : [kids]).forEach(function (kid) {
        if (kid === null || kid === undefined || kid === false) return;
        node.appendChild(typeof kid === 'string' ? document.createTextNode(kid) : kid);
      });
    }
    return node;
  }

  /* ---------------- 4 位数字访问码 ---------------- */
  function readStoredToken() {
    try { return localStorage.getItem(LS_TOKEN) || ''; } catch (e) { return ''; }
  }

  function storeToken(t) {
    try {
      if (t) localStorage.setItem(LS_TOKEN, t);
      else localStorage.removeItem(LS_TOKEN);
    } catch (e) { /* 隐私模式忽略本地存储失败 */ }
  }

  function initToken() {
    var t = '';
    try {
      var params = new URLSearchParams(location.search);
      t = params.get('t') || '';
      if (!t && location.hash.indexOf('t=') >= 0) {
        t = new URLSearchParams(location.hash.slice(location.hash.indexOf('?') + 1)).get('t') || '';
      }
    } catch (e) { t = ''; }
    if (t) {
      state.token = t.trim();
      storeToken(state.token);
      stripTokenFromUrl();
    } else {
      state.token = readStoredToken();
    }
    state.tokenStatus = state.token ? 'unknown' : 'missing';
  }

  function stripTokenFromUrl() {
    try {
      var u = new URL(location.href);
      if (!u.searchParams.has('t')) return;
      u.searchParams.delete('t');
      history.replaceState(history.state, '', u.pathname + (u.search || '') + (u.hash || ''));
    } catch (e) { /* 非 HTTP 环境忽略 */ }
  }

  /* ---------------- API 层 ---------------- */
  function ApiError(kind, message, extra) {
    var err = new Error(message);
    err.kind = kind;
    err.status = extra && extra.status;
    err.data = extra && extra.data;
    return err;
  }

  function errorText(err) {
    if (!err) return '未知错误';
    if (err.kind === 'unauthorized') return '访问码无效或缺失（401）';
    if (err.kind === 'throttled') return '尝试次数过多（429）';
    if (err.kind === 'network') return err.message || '网络不可用';
    if (err.kind === 'parse') return '服务端响应不是合法 JSON';
    if (err.kind === 'api' && err.data) {
      var e = err.data.error;
      if (e === 'bad_type') return '字段「' + (FIELD_LABEL[err.data.field] || err.data.field) + '」类型不符（bad_type）';
      if (e === 'unauthorized') return '访问码无效或缺失（401）';
      if (e === 'too_many_attempts') return '尝试次数过多（429）';
      return '服务端返回错误：' + String(e);
    }
    return err.message || '请求失败';
  }

  async function api(path, opts) {
    opts = opts || {};
    var headers = { Accept: 'application/json' };
    if (state.token) headers['X-Console-Token'] = state.token;
    var body;
    if (opts.json !== undefined) {
      headers['Content-Type'] = 'application/json; charset=utf-8';
      body = JSON.stringify(opts.json);
    }
    var controller = typeof AbortController === 'function' ? new AbortController() : null;
    var timer = controller ? setTimeout(function () { controller.abort(); }, opts.timeout || 9000) : 0;
    var res;
    try {
      res = await fetch(path, {
        method: opts.method || 'GET',
        headers: headers,
        body: body,
        cache: 'no-store',
        credentials: 'same-origin',
        signal: controller ? controller.signal : undefined
      });
    } catch (e) {
      clearTimeout(timer);
      throw ApiError('network', e && e.name === 'AbortError' ? '请求超时，服务无响应' : '无法连接控制台服务');
    }
    clearTimeout(timer);

    var raw = '';
    try { raw = await res.text(); } catch (e2) { raw = ''; }
    var data = null;
    if (raw) { try { data = JSON.parse(raw); } catch (e3) { data = null; } }

    if (res.status === 401) throw ApiError('unauthorized', '访问码无效或缺失', { status: 401, data: data });
    if (res.status === 429) throw ApiError('throttled', '尝试次数过多，请稍后重试', { status: 429, data: data });
    if (!res.ok) {
      if (data && data.error) throw ApiError('api', String(data.error), { status: res.status, data: data });
      throw ApiError('http', 'HTTP ' + res.status, { status: res.status });
    }
    if (!data || typeof data !== 'object') throw ApiError('parse', '响应解析失败', { status: res.status });
    return data;
  }

  /* ---------------- 横幅 ---------------- */
  function setBanner(key, cfg) { banners.set(key, cfg); renderBanners(); }
  function clearBanner(key) { if (banners.delete(key)) renderBanners(); }

  function renderBanners() {
    var box = dom.banners;
    if (!box) return;
    box.textContent = '';
    banners.forEach(function (cfg, key) {
      var actions = h('div', { class: 'banner-actions' });
      (cfg.actions || []).forEach(function (a) {
        actions.appendChild(h('button', {
          type: 'button', class: 'btn btn--sm btn--outlined', text: a.label,
          onclick: function () { a.run(); }
        }));
      });
      if (cfg.dismissible !== false) {
        actions.appendChild(h('button', {
          type: 'button', class: 'banner-x', 'aria-label': '关闭提示', title: '关闭',
          html: ICONS.x, onclick: function () { clearBanner(key); }
        }));
      }
      box.appendChild(h('div', { class: 'banner banner--' + (cfg.tone || 'error'), role: 'alert' }, [
        h('div', { class: 'banner-body' }, [h('b', { text: cfg.title }), h('span', { text: cfg.text })]),
        actions
      ]));
    });
  }

  function offlineHint() {
    if (location.protocol === 'file:') {
      return '当前以本地文件打开，请在手机浏览器访问 http://<手表IP>:<端口>/?t=<4位访问码>。';
    }
    return '请确认手表端控制台服务正在运行，且手机与手表处于同一网络后重试。';
  }

  /* ---------------- 顶部栏 / 页脚 ---------------- */
  function setStatus(kind) {
    if (!dom.status) return;
    dom.status.dataset.state = kind;
    dom.status.title = kind === 'ok' ? '已连接' : (kind === 'connecting' ? '连接中' : '连接失败');
  }

  function fmtUptime(ms) {
    if (typeof ms !== 'number' || !isFinite(ms) || ms < 0) return '—';
    var s = Math.floor(ms / 1000);
    if (s < 60) return s + ' 秒';
    var m = Math.floor(s / 60);
    if (m < 60) return m + ' 分 ' + (s % 60) + ' 秒';
    var hr = Math.floor(m / 60);
    if (hr < 24) return hr + ' 时 ' + (m % 60) + ' 分';
    return Math.floor(hr / 24) + ' 天 ' + (hr % 24) + ' 时';
  }

  function deviceName() {
    var rt = state.runtime || {};
    var list = [rt.deviceName, state.capabilities && state.capabilities.deviceName, rt.device, rt.deviceModel, state.settings.deviceName];
    for (var i = 0; i < list.length; i++) {
      if (typeof list[i] === 'string' && list[i].trim()) return list[i].trim().slice(0, 28);
    }
    return '当前设备';
  }

  function backendName() {
    var b = state.capabilities && state.capabilities.activeBackend;
    return typeof b === 'string' && b ? b.toUpperCase() : '—';
  }

  function portName() {
    var p = state.runtime && state.runtime.serverPort;
    return typeof p === 'number' && isFinite(p) ? String(p) : '—';
  }

  function tokenInfo() {
    if (state.tokenStatus === 'ok') return { text: '有效', k: 'ok' };
    if (state.tokenStatus === 'invalid') return { text: '无效', k: 'bad' };
    if (state.tokenStatus === 'missing') return { text: '缺失', k: 'bad' };
    return { text: '待验证', k: '' };
  }

  function paintTopbar() {
    if (!dom.tbDevice) return;
    dom.tbDevice.textContent = deviceName();
    dom.tbDevice.title = deviceName();
    var back = backendName();
    dom.tbBackend.textContent = back;
    dom.tbBackend.dataset.k = back === 'ROOT' ? 'root' : (back === 'SHIZUKU' ? 'shizuku' : (back === 'DIRECT' ? 'direct' : 'none'));
    dom.tbPort.textContent = '端口 ' + portName();
    var tk = tokenInfo();
    dom.tbToken.textContent = '访问码 ' + tk.text;
    dom.tbToken.dataset.k = tk.k;
    dom.tbToken.title = tk.text === '有效' ? '4 位数字访问码有效，点击可更换' : '点击填写 4 位数字访问码';
    if (dom.sidebarNote) {
      dom.sidebarNote.textContent = state.ready
        ? ('已连接 · 运行 ' + fmtUptime(state.runtime && state.runtime.uptimeMs))
        : (state.tokenStatus === 'missing' ? '未填写访问码' : '正在连接…');
    }
  }

  function renderFoot() {
    if (!dom.foot) return;
    dom.foot.textContent = '';
    var bits = ['KRONO Material 3 控制台' + (state.ping && state.ping.version ? ' · API v' + state.ping.version : '')];
    if (state.ready) bits.push('运行 ' + fmtUptime(state.runtime && state.runtime.uptimeMs));
    bits.push('改动即时同步 · X-Console-Token 鉴权');
    dom.foot.appendChild(h('div', { text: bits.join(' · ') }));
    dom.foot.appendChild(h('div', { class: 'foot-actions' }, [
      h('button', { type: 'button', class: 'link-btn', text: '重新加载状态', onclick: function () { load({ silent: false }); } })
    ]));
  }

  /* ---------------- Snackbar / Toast ---------------- */
  function showToast(text, tone) {
    if (!dom.toast) return;
    dom.toastText.textContent = text;
    dom.toast.dataset.tone = tone || 'ok';
    dom.toast.hidden = false;
    void dom.toast.offsetWidth;
    dom.toast.classList.add('is-on');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () {
      dom.toast.classList.remove('is-on');
      setTimeout(function () {
        if (!dom.toast.classList.contains('is-on')) dom.toast.hidden = true;
      }, 240);
    }, TOAST_MS);
  }

  /* ---------------- 字段读写与 JSON 解析 ---------------- */
  function has(o, k) { return Object.prototype.hasOwnProperty.call(o, k); }
  function isServerKey(k) { return SERVER_KEYS.indexOf(k) >= 0; }

  function parseJsonValue(raw, fallback) {
    if (raw === null || raw === undefined || raw === '') return fallback;
    if (typeof raw === 'object') return raw;
    try { return JSON.parse(String(raw)); } catch (e) { return fallback; }
  }

  function readValue(row) {
    var s = state.settings || {};
    for (var i = 0; i < row.keys.length; i++) {
      var k = row.keys[i];
      if (has(drafts, k)) return drafts[k];
      if (has(s, k) && s[k] !== null && s[k] !== undefined) return s[k];
    }
    return row.def;
  }

  function loadDrafts() {
    try {
      var raw = localStorage.getItem(LS_DRAFTS);
      var obj = raw ? JSON.parse(raw) : null;
      if (obj && typeof obj === 'object' && !Array.isArray(obj)) drafts = obj;
    } catch (e) { drafts = {}; }
  }

  function saveDrafts() {
    try {
      if (Object.keys(drafts).length) localStorage.setItem(LS_DRAFTS, JSON.stringify(drafts));
      else localStorage.removeItem(LS_DRAFTS);
    } catch (e) { /* 隐私模式忽略 */ }
  }

  function pruneDrafts() {
    var s = state.settings || {};
    var changed = false;
    Object.keys(drafts).forEach(function (k) {
      if (has(s, k) && s[k] !== null && s[k] !== undefined) { delete drafts[k]; changed = true; }
    });
    if (changed) saveDrafts();
    return changed;
  }

  var draftSig = '';

  function draftBanner(keys) {
    var list = keys || [];
    if (!list.length) { draftSig = ''; clearBanner('draft'); return; }
    var sig = list.join('|');
    if (sig === draftSig && banners.has('draft')) return;
    draftSig = sig;
    setBanner('draft', {
      tone: 'warn',
      title: list.length + ' 项设置仅保存在本地浏览器',
      text: '以下键暂未落入手表存储：' + list.join('、') + '。',
      dismissible: true
    });
  }

  function noteIgnored(body, res) {
    var ignored = res && Array.isArray(res.ignored) ? res.ignored : [];
    var hit = [];
    ignored.forEach(function (k) {
      if (has(body, k)) { drafts[k] = body[k]; hit.push(k); }
    });
    if (hit.length) saveDrafts();
    return hit;
  }

  function rejectedKeys(body, res) {
    var list = res && Array.isArray(res.rejected) ? res.rejected : [];
    return list.filter(function (k) { return has(body, k); });
  }

  function coerce(row, value) {
    if (row.jsonString) {
      if (typeof value === 'string') return value;
      return JSON.stringify(value == null ? (row.defFallback || {}) : value);
    }
    if (row.type === 'switch') return !!value;
    if (row.type === 'slider') {
      var n = row.int === false ? Number(value) : Math.round(Number(value));
      if (!isFinite(n)) n = 0;
      if (row.round) { var f = Math.pow(10, row.round); n = Math.round(n * f) / f; }
      return n;
    }
    if (row.type === 'list') return Array.isArray(value) ? value : [];
    if (row.type === 'json') {
      if (value && typeof value === 'object') return value;
      var t = String(value);
      try { return JSON.parse(t); } catch (e) { return t; }
    }
    return String(value);
  }

  function splitBody(row, value) {
    var v = coerce(row, value);
    var server = {}, local = {};
    for (var i = 0; i < row.keys.length; i++) {
      if (isServerKey(row.keys[i])) server[row.keys[i]] = v;
      else local[row.keys[i]] = v;
    }
    return { server: server, local: local };
  }

  function queueSave(row, value) {
    var parts = splitBody(row, value);
    var localKeys = Object.keys(parts.local);
    if (localKeys.length) {
      localKeys.forEach(function (k) { drafts[k] = parts.local[k]; });
      saveDrafts();
      draftBanner(Object.keys(drafts));
    }
    var serverKeys = Object.keys(parts.server);
    if (!serverKeys.length) return;
    serverKeys.forEach(function (k) { dirty[k] = parts.server[k]; });
    if (parts.server.accentPreset) {
      state.settings.accentPreset = parts.server.accentPreset;
      applyAccentPreset();
    }
    clearTimeout(dirtyTimer);
    dirtyTimer = setTimeout(flush, SAVE_DEBOUNCE_MS);
  }

  async function flush() {
    if (saving) return;
    var body = dirty;
    dirty = {};
    if (!Object.keys(body).length) return;
    saving = true;
    try {
      var res = await api('/api/settings', { method: 'POST', json: body });
      lastFailedBody = null;
      clearBanner('save');
      if (res && res.settings && typeof res.settings === 'object') {
        state.settings = res.settings;
        state.ready = true;
      }
      var ignoredHit = noteIgnored(body, res);
      var rejectedHit = rejectedKeys(body, res);
      pruneDrafts();
      state.tokenStatus = 'ok';
      applyAccentPreset();
      syncAll();
      if (rejectedHit.length) {
        lastFailedBody = body;
        setBanner('save', {
          tone: 'error',
          title: '保存失败：手表拒绝了 ' + rejectedHit.length + ' 项',
          text: rejectedHit.join('、') + '　已保留你刚才的输入。',
          actions: [{
            label: '重试保存',
            run: function () {
              if (!lastFailedBody) return;
              Object.keys(lastFailedBody).forEach(function (k) { dirty[k] = lastFailedBody[k]; });
              clearTimeout(dirtyTimer);
              flush();
            }
          }]
        });
        showToast('未保存', 'bad');
      } else if (ignoredHit.length) {
        draftBanner(ignoredHit);
        showToast('已保存 · ' + ignoredHit.length + ' 项待后端支持', 'warn');
      } else {
        draftBanner(Object.keys(drafts));
        showToast('已保存');
      }
    } catch (err) {
      if (err.kind === 'unauthorized') {
        state.tokenStatus = 'invalid';
        paintTopbar();
        setAuthBanner();
      }
      lastFailedBody = body;
      setBanner('save', {
        tone: 'error',
        title: '保存失败',
        text: errorText(err) + '　已保留你刚才的输入。',
        actions: [{
          label: '重试保存',
          run: function () {
            if (!lastFailedBody) return;
            Object.keys(lastFailedBody).forEach(function (k) { dirty[k] = lastFailedBody[k]; });
            clearTimeout(dirtyTimer);
            flush();
          }
        }]
      });
      showToast('未保存', 'bad');
    } finally {
      saving = false;
      if (Object.keys(dirty).length) {
        clearTimeout(dirtyTimer);
        dirtyTimer = setTimeout(flush, 80);
      }
    }
  }

  function setAuthBanner() {
    setBanner('auth', {
      tone: 'warn',
      title: '需要 4 位数字访问码',
      text: '访问码显示在手表端控制台面板（4 位数字）。点击「填写访问码」或顶部栏「访问码」按钮输入。',
      dismissible: false,
      actions: [{ label: '填写访问码', run: openTokenSheet }]
    });
  }

  function syncAll() {
    for (var i = 0; i < registry.length; i++) {
      try { registry[i].sync(); } catch (e) { /* 单个控件同步异常隔离 */ }
    }
    paintTopbar();
    renderFoot();
  }

  /* ---------------- 通用行渲染器 ---------------- */
  function rowShell(row, extra) {
    return h('div', { class: 'row' + (extra ? ' ' + extra : ''), dataset: { id: row.id } }, [
      h('div', { class: 'row-label' }, [
        h('div', { class: 'row-title', dataset: { role: 'titleline' } }, [h('span', { text: row.label })]),
        row.hint ? h('div', { class: 'row-hint', text: row.hint }) : null
      ])
    ]);
  }

  function renderTextRow(row) {
    var el = rowShell(row, 'row--block');
    var input = h('input', {
      class: 'input', type: 'text',
      value: readValue(row) == null ? '' : String(readValue(row)),
      placeholder: row.placeholder || '', spellcheck: 'false', autocomplete: 'off', autocapitalize: 'off',
      'aria-label': row.label
    });
    if (row.inputmode) input.setAttribute('inputmode', row.inputmode);
    input.addEventListener('input', function () { queueSave(row, input.value); });
    el.appendChild(h('div', { class: 'row-control' }, [input]));
    registry.push({
      sync: function () {
        if (document.activeElement === input) return;
        input.value = readValue(row) == null ? '' : String(readValue(row));
      }
    });
    return el;
  }

  function renderSecretRow(row) {
    var el = rowShell(row, 'row--block');
    var input = h('input', {
      class: 'input', type: 'password',
      value: readValue(row) == null ? '' : String(readValue(row)),
      placeholder: row.placeholder || '未设置', spellcheck: 'false', autocomplete: 'new-password', autocapitalize: 'off',
      'aria-label': row.label
    });
    var toggle = h('button', { type: 'button', class: 'icon-btn', 'aria-label': '显示或隐藏内容', html: ICONS.eye });
    toggle.addEventListener('click', function () {
      var shown = toggle.dataset.shown === '1';
      toggle.dataset.shown = shown ? '0' : '1';
      input.type = shown ? 'password' : 'text';
      toggle.setAttribute('aria-label', shown ? '显示内容' : '隐藏内容');
    });
    input.addEventListener('input', function () { queueSave(row, input.value); });
    el.appendChild(h('div', { class: 'row-control' }, [h('div', { class: 'field' }, [input, toggle])]));
    registry.push({
      sync: function () {
        if (document.activeElement === input) return;
        input.value = readValue(row) == null ? '' : String(readValue(row));
      }
    });
    return el;
  }

  function renderTextareaRow(row) {
    var el = rowShell(row, 'row--block');
    var area = h('textarea', {
      class: 'textarea', rows: String(row.rows || 4), placeholder: row.placeholder || '',
      spellcheck: 'false', 'aria-label': row.label
    });
    area.value = readValue(row) == null ? '' : String(readValue(row));
    var counter = h('span', { text: '' });
    function updateCount() { counter.textContent = area.value.length + ' 字'; }
    updateCount();
    area.addEventListener('input', function () { updateCount(); queueSave(row, area.value); });
    el.appendChild(h('div', { class: 'row-control' }, [area]));
    el.appendChild(h('div', { class: 'field-note' }, [h('span', { text: row.note || '' }), counter]));
    registry.push({
      sync: function () {
        if (document.activeElement === area) return;
        area.value = readValue(row) == null ? '' : String(readValue(row));
        updateCount();
      }
    });
    return el;
  }

  function renderSwitchRow(row) {
    var el = rowShell(row);
    var input = h('input', { type: 'checkbox', role: 'switch', 'aria-label': row.label });
    input.checked = !!readValue(row);
    input.addEventListener('change', function () { queueSave(row, input.checked); });
    el.appendChild(h('div', { class: 'row-control' }, [
      h('label', { class: 'switch' }, [input, h('span', { class: 'switch-track' }, [h('span', { class: 'switch-knob' })])])
    ]));
    registry.push({
      sync: function () {
        var pending = false;
        (row.keys || []).forEach(function (k) {
          if (Object.prototype.hasOwnProperty.call(dirty, k)) pending = true;
        });
        if (pending) return;
        input.checked = !!readValue(row);
      }
    });
    return el;
  }

  function renderSegmentedRow(row) {
    var el = rowShell(row);
    var group = h('div', { class: 'segmented', role: 'radiogroup', 'aria-label': row.label });
    var buttons = [];
    function paint(current) {
      buttons.forEach(function (b) { b.setAttribute('aria-checked', b.dataset.v === String(current) ? 'true' : 'false'); });
    }
    row.options.forEach(function (opt) {
      var btn = h('button', { type: 'button', class: 'seg', role: 'radio', text: opt.t, dataset: { v: opt.v } });
      btn.addEventListener('click', function () { paint(opt.v); queueSave(row, opt.v); });
      buttons.push(btn);
      group.appendChild(btn);
    });
    paint(readValue(row));
    el.appendChild(h('div', { class: 'row-control' }, [group]));
    registry.push({ sync: function () { paint(readValue(row)); } });
    return el;
  }

  function renderSliderRow(row) {
    var el = rowShell(row, 'row--block');
    el.querySelector('[data-role="titleline"]').appendChild(h('span', { class: 'value-pill', text: '' }));
    var pill = el.querySelector('.value-pill');

    var steps = row.steps || null;
    var min = steps ? 0 : row.min;
    var max = steps ? steps.length - 1 : row.max;
    var step = steps ? 1 : (row.step || 1);

    var input = h('input', {
      class: 'slider', type: 'range',
      min: String(min), max: String(max), step: String(step), 'aria-label': row.label
    });

    function valueOf(pos) { return steps ? steps[Math.round(pos)] : Number(pos); }
    function posOf(value) {
      var n = Number(value);
      if (steps) {
        var idx = -1;
        for (var i = 0; i < steps.length; i++) if (steps[i] === n) { idx = i; break; }
        if (idx < 0) {
          var best = 0, dist = Infinity;
          for (var j = 0; j < steps.length; j++) {
            var d = Math.abs(steps[j] - n);
            if (d < dist) { dist = d; best = j; }
          }
          idx = best;
        }
        return idx;
      }
      if (!isFinite(n)) n = Number(row.def != null ? row.def : row.min);
      return Math.min(row.max, Math.max(row.min, n));
    }
    function fmt(v) { return row.fmt ? row.fmt(v) : String(v); }
    function paint(pos) {
      var pct = max === min ? 0 : ((pos - min) / (max - min)) * 100;
      input.style.setProperty('--p', pct.toFixed(2) + '%');
      pill.textContent = fmt(valueOf(pos)) + (row.unit ? ' ' + row.unit : '');
    }

    var startPos = posOf(readValue(row));
    input.value = String(startPos);
    paint(startPos);
    input.addEventListener('input', function () {
      var pos = Number(input.value);
      paint(pos);
      queueSave(row, valueOf(pos));
    });

    var ends = h('div', { class: 'slider-ends' }, [
      h('span', { text: fmt(steps ? steps[0] : row.min) }),
      h('span', { text: fmt(steps ? steps[steps.length - 1] : row.max) })
    ]);
    el.appendChild(h('div', { class: 'row-control slider-wrap' }, [input, ends]));
    registry.push({
      sync: function () {
        if (document.activeElement === input) return;
        var pos = posOf(readValue(row));
        input.value = String(pos);
        paint(pos);
      }
    });
    return el;
  }

  function modelOptions(current) {
    var seen = [];
    function push(name) {
      var v = String(name || '').trim();
      if (v && seen.indexOf(v) < 0) seen.push(v);
    }
    push(current);
    var cached = (state.capabilities && state.capabilities.cachedRemoteModels) || (state.settings && state.settings.cachedRemoteModels);
    if (typeof cached === 'string' && cached) cached.split(',').forEach(push);
    else if (Array.isArray(cached)) cached.forEach(push);
    MODEL_FALLBACK.forEach(push);
    return seen;
  }

  function renderSelectRow(row) {
    var el = rowShell(row, 'row--block');
    var select = h('select', { class: 'select', 'aria-label': row.label });
    var customInput = h('input', {
      class: 'input', type: 'text', placeholder: row.placeholder || '输入模型 ID',
      spellcheck: 'false', autocomplete: 'off', autocapitalize: 'off', 'aria-label': row.label + '（自定义）'
    });
    var customRow = h('div', { class: 'row row--block', dataset: { id: row.id + '-custom' }, hidden: true }, [
      h('div', { class: 'row-label' }, [
        h('div', { class: 'row-title', text: '自定义模型 ID' }),
        h('div', { class: 'row-hint', text: '手填的模型名会直接写入 modelName' })
      ]),
      h('div', { class: 'row-control' }, [customInput])
    ]);

    function fill(current) {
      var list = modelOptions(current);
      select.textContent = '';
      list.forEach(function (name) { select.appendChild(h('option', { value: name, text: name })); });
      select.appendChild(h('option', { value: CUSTOM_MODEL, text: '自定义模型…' }));
      return list;
    }

    function apply(current) {
      var list = fill(current);
      if (list.indexOf(String(current)) >= 0) {
        select.value = String(current);
        customRow.hidden = true;
      } else {
        select.value = CUSTOM_MODEL;
        customRow.hidden = false;
        if (document.activeElement !== customInput) customInput.value = String(current == null ? '' : current);
      }
    }

    select.addEventListener('change', function () {
      if (select.value === CUSTOM_MODEL) { customRow.hidden = false; customInput.focus(); return; }
      customRow.hidden = true;
      queueSave(row, select.value);
    });
    customInput.addEventListener('input', function () {
      var v = customInput.value.trim();
      if (v) queueSave(row, v);
    });

    el.appendChild(h('div', { class: 'row-control' }, [select]));
    apply(readValue(row));
    registry.push({
      sync: function () {
        if (document.activeElement === select || document.activeElement === customInput) return;
        apply(readValue(row));
      }
    });
    return [el, customRow];
  }

  function renderInfoRow(row) {
    var el = rowShell(row, 'row--info');
    var holder = h('div', { class: 'row-control' });
    el.appendChild(holder);
    function paint() {
      var info = (row.get && row.get()) || {};
      holder.textContent = '';
      if (info.tone) holder.appendChild(h('span', { class: 'dot-badge', dataset: { tone: info.tone }, text: info.text }));
      else holder.appendChild(h('span', { class: 'row-value', text: info.text }));
    }
    paint();
    registry.push({ sync: paint });
    return el;
  }

  function renderActionRow(row) {
    var el = rowShell(row, 'row--action');
    var result = h('div', { class: 'action-result', role: 'status' });
    var btn = h('button', {
      type: 'button',
      class: 'btn ' + (row.danger ? 'btn--danger' : 'btn--tonal'),
      text: row.actionLabel || row.label,
      dataset: { action: row.actionName }
    });
    btn.addEventListener('click', function () { runAction(row, btn, result); });
    el.appendChild(h('div', { class: 'row-control' }, [btn]));
    el.appendChild(result);
    registry.push({ sync: function () {} });
    return el;
  }

  /* ---------------- 列表与 JSON 行 ---------------- */
  function listFieldsOf(row, item) {
    if (row.fields) return row.fields;
    if (item && typeof item === 'object' && !Array.isArray(item)) return Object.keys(item);
    return null;
  }

  function listBlank(row) {
    if (row.blank !== undefined) return JSON.parse(JSON.stringify(row.blank));
    var tpl = Array.isArray(row.def) && row.def.length ? row.def[0] : null;
    var fields = tpl && typeof tpl === 'object' ? listFieldsOf(row, tpl) : (row.fields || null);
    if (fields) {
      var o = {};
      fields.forEach(function (k) { o[k] = ''; });
      return o;
    }
    return '';
  }

  function renderListRow(row) {
    var el = rowShell(row, 'row--block');
    var box = h('div', { class: 'list' });
    var count = h('span', { class: 'list-count' });
    var addBtn = h('button', { type: 'button', class: 'btn btn--tonal btn--sm', text: row.addLabel || '添加一项' });
    var result = h('div', { class: 'action-result', dataset: { tone: 'idle' } });
    var work = [];

    function clone(v) {
      return v.map(function (it) { return it && typeof it === 'object' ? JSON.parse(JSON.stringify(it)) : it; });
    }
    function snapshot() {
      var v = readValue(row);
      if (row.jsonString) v = parseJsonValue(v, []);
      return Array.isArray(v) ? clone(v) : [];
    }
    function commit() { queueSave(row, work.slice()); }
    function fieldLabel(fld) { return (row.fieldLabels && row.fieldLabels[fld]) || fld; }
    function paintCount() { count.textContent = work.length + ' 项'; }

    function paint(focusIdx) {
      box.textContent = '';
      work.forEach(function (item, idx) {
        var node = h('div', { class: 'list-item' });
        var fields = listFieldsOf(row, item);
        var first = null;
        if (fields) {
          var grid = h('div', { class: 'list-grid' });
          fields.forEach(function (fld) {
            var val = item && typeof item === 'object' && item[fld] !== null && item[fld] !== undefined ? String(item[fld]) : '';
            var fieldSpec = row.fieldSpecs && row.fieldSpecs[fld];
            var input;
            if (fieldSpec && fieldSpec.options) {
              input = h('select', { class: 'select select--sm', 'aria-label': row.label + ' ' + fieldLabel(fld) });
              fieldSpec.options.forEach(function (opt) {
                input.appendChild(h('option', { value: opt.v, text: opt.t }));
              });
              input.value = val || fieldSpec.def || fieldSpec.options[0].v;
              input.addEventListener('change', function () {
                if (!item || typeof item !== 'object') { item = {}; work[idx] = item; }
                item[fld] = input.value;
                commit();
              });
            } else {
              input = h('input', {
                class: 'input input--sm',
                type: 'text',
                value: val,
                placeholder: (fieldSpec && fieldSpec.placeholder) || '',
                'aria-label': row.label + ' ' + fieldLabel(fld)
              });
              input.addEventListener('input', function () {
                if (!item || typeof item !== 'object') { item = {}; work[idx] = item; }
                item[fld] = input.value;
                commit();
              });
            }
            if (!first) first = input;
            grid.appendChild(h('label', { class: 'list-field' + (fieldSpec && fieldSpec.wide ? ' list-field--wide' : '') }, [
              h('span', { class: 'list-field-k', text: fieldLabel(fld) }), input
            ]));
          });
          node.appendChild(grid);
        } else {
          var one = h('input', { class: 'input input--sm', type: 'text', value: item === null || item === undefined ? '' : String(item), 'aria-label': row.label + ' 第 ' + (idx + 1) + ' 项' });
          one.addEventListener('input', function () { work[idx] = one.value; commit(); });
          first = one;
          node.appendChild(one);
        }
        var del = h('button', { type: 'button', class: 'icon-btn list-del', 'aria-label': '删除第 ' + (idx + 1) + ' 项', html: ICONS.x });
        del.addEventListener('click', function () {
          work.splice(idx, 1);
          paint();
          commit();
        });
        node.appendChild(h('div', { class: 'list-item-foot' }, [
          h('span', { class: 'list-idx', text: '#' + (idx + 1) }), del
        ]));
        box.appendChild(node);
        if (focusIdx === idx && first) first.focus();
      });
      if (!work.length) box.appendChild(h('p', { class: 'list-empty', text: row.emptyText || '暂无条目，点下面按钮添加' }));
      paintCount();
    }

    work = snapshot();
    paint();

    addBtn.addEventListener('click', function () {
      var nextItem = listBlank(row);
      if (row.id === 'providerProfiles' && nextItem && typeof nextItem === 'object' && !String(nextItem.name || '').trim()) {
        nextItem.name = '供应商 ' + (work.length + 1);
      }
      work.push(nextItem);
      paint(work.length - 1);
      commit();
    });

    var footKids = [addBtn, count];
    if (row.actionName) {
      var actBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm', text: row.actionLabel || '测试连接', dataset: { action: row.actionName } });
      actBtn.addEventListener('click', function () {
        runAction({ actionName: row.actionName, label: row.actionLabel || row.label, hint: row.actionHint || '' }, actBtn, result);
      });
      footKids.push(actBtn);
    }
    var kids = [box, h('div', { class: 'list-foot' }, footKids)];
    if (row.actionName) kids.push(result);
    el.appendChild(h('div', { class: 'row-control' }, kids));

    registry.push({
      sync: function () {
        var v = snapshot();
        if (JSON.stringify(work) === JSON.stringify(v)) return;
        work = v;
        paint();
      }
    });
    return el;
  }

  function renderJsonRow(row) {
    var el = rowShell(row, 'row--block');
    var area = h('textarea', { class: 'textarea', rows: String(row.rows || 4), spellcheck: 'false', 'aria-label': row.label });
    var stateEl = h('span', { class: 'json-state' });
    var note = h('div', { class: 'field-note' }, [stateEl]);

    function fmt(v) {
      if (v === null || v === undefined || v === '') return '';
      if (typeof v === 'object') { try { return JSON.stringify(v, null, 2); } catch (e) { return String(v); } }
      var parsed = parseJsonValue(v, null);
      if (parsed !== null && typeof parsed === 'object') return JSON.stringify(parsed, null, 2);
      return String(v);
    }

    area.value = fmt(readValue(row));
    area.addEventListener('input', function () {
      var raw = area.value.trim();
      var emptyVal = row.expectArray ? [] : {};
      if (!raw) {
        stateEl.textContent = row.expectArray ? '空数组' : '空对象';
        stateEl.dataset.tone = 'ok';
        queueSave(row, emptyVal);
        return;
      }
      var obj = null;
      try { obj = JSON.parse(raw); } catch (e) { obj = null; }
      var valid = row.expectArray ? Array.isArray(obj) : (obj && typeof obj === 'object' && !Array.isArray(obj));
      if (!valid) {
        stateEl.textContent = 'JSON 格式不合法，未提交（输入已保留）';
        stateEl.dataset.tone = 'bad';
        return;
      }
      stateEl.textContent = row.expectArray
        ? ('已记录 ' + obj.length + ' 项')
        : ('已记录 ' + Object.keys(obj).length + ' 个键值');
      stateEl.dataset.tone = 'ok';
      queueSave(row, obj);
    });

    el.appendChild(h('div', { class: 'row-control' }, [area, note]));
    registry.push({
      sync: function () {
        if (document.activeElement === area) return;
        area.value = fmt(readValue(row));
        stateEl.textContent = '';
        delete stateEl.dataset.tone;
      }
    });
    return el;
  }

  /* ---------------- 专用编辑器：每模型能力编辑器 (modelConfigsJson) ---------------- */
  function renderModelConfigsRow(row) {
    var el = rowShell(row, 'row--block');
    var box = h('div', { class: 'list' });
    var addBtn = h('button', { type: 'button', class: 'btn btn--tonal btn--sm', text: '新增模型能力覆盖' });
    var items = [];

    function loadItems() {
      var parsed = parseJsonValue(readValue(row), {});
      if (Array.isArray(parsed)) return parsed.map(function (it) { return Object.assign({}, it, { modelId: it.modelId || it.id }); });
      if (parsed && typeof parsed === 'object') {
        return Object.keys(parsed).map(function (id) {
          var cfg = Object.assign({}, parsed[id] || {}, { modelId: id });
          return cfg;
        });
      }
      return [];
    }

    function commitItems() {
      var out = Object.create(null);
      var ids = items.map(function (it) { return String(it.modelId || '').trim().toLowerCase(); });
      if (ids.indexOf('') !== -1 || new Set(ids).size !== ids.length) {
        showToast('模型 ID 不能为空或重复，当前编辑尚未保存', 'error');
        return;
      }
      items.forEach(function (it) {
        var id = String(it.modelId || '').trim();
        out[id] = {
          displayName: (it.displayName || '').trim() || id,
          protocol: it.protocol || 'OPENAI_CHAT',
          customReasoningEffort: (it.customReasoningEffort || '').trim(),
          supportsToolCall: it.supportsToolCall,
          supportsVision: it.supportsVision,
          supportsThinking: it.supportsThinking,
          reasoningEffortOverride: it.reasoningEffortOverride || '',
          thinkingBudgetTokens: Number(it.thinkingBudgetTokens) || 0,
          contextWindowTokens: Number(it.contextWindowTokens) || 0,
          temperatureOverride: it.temperatureOverride === '' || it.temperatureOverride == null ? null : Number(it.temperatureOverride),
          topPOverride: it.topPOverride === '' || it.topPOverride == null ? null : Number(it.topPOverride),
          maxOutputTokensOverride: Number(it.maxOutputTokensOverride) || 0
        };
      });
      queueSave(row, JSON.stringify(out));
    }

    function checkToggle(label, checked, onChange) {
      var cb = h('select', { class: 'select select--sm' }, [
        h('option', { value: '', text: '自动' }),
        h('option', { value: 'true', text: '开启' }),
        h('option', { value: 'false', text: '关闭' })
      ]);
      cb.value = checked == null ? '' : String(checked);
      cb.addEventListener('change', function () { onChange(cb.value === '' ? null : cb.value === 'true'); });
      return h('label', { class: 'list-field' }, [h('span', { class: 'list-field-k', text: label }), cb]);
    }

    function numField(label, val, placeholder, onInput) {
      var inp = h('input', {
        class: 'input input--sm', type: 'number', step: 'any',
        value: val == null || (val === 0 && label !== 'temperatureOverride' && label !== 'topPOverride') ? '' : String(val),
        placeholder: placeholder || '默认'
      });
      inp.addEventListener('input', function () { onInput(inp.value); });
      return h('label', { class: 'list-field' }, [h('span', { class: 'list-field-k', text: label }), inp]);
    }

    function paint() {
      box.textContent = '';
      if (!items.length) {
        box.appendChild(h('p', { class: 'list-empty', text: '暂无模型能力覆盖，点下方按钮为特定模型配置工具/识图/思考参数。' }));
        return;
      }
      items.forEach(function (it, idx) {
        var card = h('div', { class: 'list-item' });
        var idInp = h('input', { class: 'input input--sm', type: 'text', value: it.modelId || '', placeholder: '如 deepseek-reasoner / gpt-4o' });
        idInp.addEventListener('change', function () { it.modelId = idInp.value; commitItems(); });
        var alias = h('input', { class: 'input input--sm', type: 'text', maxlength: '48', value: it.displayName === it.modelId ? '' : (it.displayName || ''), placeholder: '仅显示，留空使用 API ID' });
        alias.addEventListener('change', function () { it.displayName = alias.value; commitItems(); });
        var custom = h('input', { class: 'input input--sm', type: 'text', maxlength: '48', value: it.customReasoningEffort || '', placeholder: 'max / ultra_max，留空使用预设' });
        custom.addEventListener('change', function () {
          var value = custom.value.trim();
          if (value && !/^[a-zA-Z0-9][a-zA-Z0-9_. -]{0,47}$/.test(value)) {
            showToast('等级须以英文或数字开头，最多 48 个字符', 'error');
            custom.value = it.customReasoningEffort || '';
            return;
          }
          it.customReasoningEffort = value;
          commitItems();
        });

        var protoSel = h('select', { class: 'select select--sm' }, [
          h('option', { value: 'OPENAI_CHAT', text: 'OpenAI Chat' }),
          h('option', { value: 'OPENAI_RESPONSES', text: 'OpenAI Responses' }),
          h('option', { value: 'ANTHROPIC_MESSAGES', text: 'Anthropic Messages' }),
          h('option', { value: 'GEMINI_NATIVE', text: 'Google Gemini' }),
          h('option', { value: 'AZURE_OPENAI', text: 'Azure OpenAI' })
        ]);
        protoSel.value = it.protocol || 'OPENAI_CHAT';
        protoSel.addEventListener('change', function () { it.protocol = protoSel.value; commitItems(); });

        var effSel = h('select', { class: 'select select--sm' }, [
          h('option', { value: '', text: '跟随全局' }),
          h('option', { value: 'NONE', text: '关闭' }),
          h('option', { value: 'LOW', text: 'LOW' }),
          h('option', { value: 'MEDIUM', text: 'MEDIUM' }),
          h('option', { value: 'HIGH', text: 'HIGH' })
        ]);
        effSel.value = it.reasoningEffortOverride || '';
        effSel.addEventListener('change', function () { it.reasoningEffortOverride = effSel.value; commitItems(); });

        var toggles = h('div', { class: 'cap-toggles' }, [
          checkToggle('工具调用', it.supportsToolCall, function (v) { it.supportsToolCall = v; commitItems(); }),
          checkToggle('识图', it.supportsVision, function (v) { it.supportsVision = v; commitItems(); }),
          checkToggle('深度思考', it.supportsThinking, function (v) { it.supportsThinking = v; commitItems(); })
        ]);

        var grid = h('div', { class: 'list-grid' }, [
          h('label', { class: 'list-field' }, [h('span', { class: 'list-field-k', text: '模型 ID' }), idInp]),
          h('label', { class: 'list-field' }, [h('span', { class: 'list-field-k', text: '显示名称' }), alias]),
          h('label', { class: 'list-field' }, [h('span', { class: 'list-field-k', text: '请求协议' }), protoSel]),
          h('label', { class: 'list-field' }, [h('span', { class: 'list-field-k', text: '思考预设' }), effSel]),
          h('label', { class: 'list-field' }, [h('span', { class: 'list-field-k', text: '自定义等级 · 优先于预设，需开启思考' }), custom]),
          numField('thinkingBudgetTokens', it.thinkingBudgetTokens, '如 4096', function (v) { it.thinkingBudgetTokens = Number(v) || 0; commitItems(); }),
          numField('contextWindowTokens', it.contextWindowTokens, '如 65536', function (v) { it.contextWindowTokens = Number(v) || 0; commitItems(); }),
          numField('temperatureOverride', it.temperatureOverride, '0.0~2.0', function (v) { it.temperatureOverride = v === '' ? null : Number(v); commitItems(); }),
          numField('topPOverride', it.topPOverride, '0.0~1.0', function (v) { it.topPOverride = v === '' ? null : Number(v); commitItems(); }),
          numField('maxOutputTokensOverride', it.maxOutputTokensOverride, '如 4096', function (v) { it.maxOutputTokensOverride = Number(v) || 0; commitItems(); })
        ]);

        var del = h('button', { type: 'button', class: 'icon-btn list-del', 'aria-label': '删除模型配置', html: ICONS.x });
        del.addEventListener('click', function () { items.splice(idx, 1); paint(); commitItems(); });

        card.appendChild(grid);
        card.appendChild(toggles);
        card.appendChild(h('div', { class: 'list-item-foot' }, [h('span', { class: 'list-idx', text: '模型 #' + (idx + 1) }), del]));
        box.appendChild(card);
      });
    }

    items = loadItems();
    paint();
    addBtn.addEventListener('click', function () {
      items.push({
        modelId: items.length ? '' : ((state.settings && state.settings.modelName) || ''),
        supportsToolCall: null,
        supportsVision: null,
        supportsThinking: null,
        reasoningEffortOverride: '',
        thinkingBudgetTokens: 0,
        contextWindowTokens: 0,
        temperatureOverride: null,
        topPOverride: null,
        maxOutputTokensOverride: 0
      });
      paint();
      box.lastElementChild.querySelector('input').focus();
    });

    el.appendChild(h('div', { class: 'row-control' }, [box, h('div', { class: 'list-foot' }, [addBtn])]));
    registry.push({
      sync: function () {
        if (box.contains(document.activeElement)) return;
        var fresh = loadItems();
        if (JSON.stringify(fresh) === JSON.stringify(items)) return;
        items = fresh;
        paint();
      }
    });
    return el;
  }

  /* ---------------- 专用编辑器：每工具权限矩阵 (toolRulesJson) ---------------- */
  function renderToolRulesRow(row) {
    var el = rowShell(row, 'row--block');
    var box = h('div', { class: 'list' });
    var customInp = h('input', { class: 'input input--sm', type: 'text', placeholder: '添加工具名（如 mcp:filesystem）' });
    var addBtn = h('button', { type: 'button', class: 'btn btn--tonal btn--sm', text: '添加规则' });
    var rules = {};

    function loadRules() {
      var obj = parseJsonValue(readValue(row), {});
      return obj && typeof obj === 'object' && !Array.isArray(obj) ? Object.assign({}, obj) : {};
    }

    function commitRules() {
      queueSave(row, JSON.stringify(rules));
    }

    function allTools() {
      var seen = KNOWN_TOOLS.slice();
      Object.keys(rules).forEach(function (k) { if (seen.indexOf(k) < 0) seen.push(k); });
      return seen;
    }

    function paint() {
      box.textContent = '';
      allTools().forEach(function (tool) {
        var cur = String(rules[tool] || 'ask').toLowerCase();
        var grp = h('div', { class: 'segmented', role: 'radiogroup', 'aria-label': tool + ' 权限' });
        [{ v: 'allow', t: '允许 (allow)' }, { v: 'ask', t: '确认 (ask)' }, { v: 'deny', t: '拒绝 (deny)' }].forEach(function (opt) {
          var b = h('button', {
            type: 'button', class: 'seg', role: 'radio', text: opt.t,
            'aria-checked': cur === opt.v ? 'true' : 'false'
          });
          b.addEventListener('click', function () {
            rules[tool] = opt.v;
            paint();
            commitRules();
          });
          grp.appendChild(b);
        });
        box.appendChild(h('div', { class: 'tool-rule-row' }, [
          h('span', { class: 'tool-rule-name', text: tool }),
          grp
        ]));
      });
    }

    rules = loadRules();
    paint();

    addBtn.addEventListener('click', function () {
      var name = customInp.value.trim();
      if (!name) return;
      rules[name] = 'ask';
      customInp.value = '';
      paint();
      commitRules();
    });

    el.appendChild(h('div', { class: 'row-control' }, [
      box,
      h('div', { class: 'field' }, [customInp, addBtn])
    ]));

    registry.push({
      sync: function () {
        var fresh = loadRules();
        if (JSON.stringify(fresh) === JSON.stringify(rules)) return;
        rules = fresh;
        paint();
      }
    });
    return el;
  }

  /* ---------------- 专用面板：长期记忆 CRUD (/api/memory) ---------------- */
  function renderMemoryManagerRow(row) {
    var el = rowShell(row, 'row--block');
    var listBox = h('div', { class: 'list' });
    var newInp = h('input', { class: 'input input--sm', type: 'text', placeholder: '新增一条长期记忆要点，如「偏好简短结论」' });
    var addBtn = h('button', { type: 'button', class: 'btn btn--filled btn--sm', text: '添加记忆' });
    var reloadBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm', text: '刷新列表' });
    var statusEl = h('div', { class: 'action-result', role: 'status' });
    var entries = [];
    var loadedOnce = false;

    async function fetchMemory() {
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在加载记忆条目…';
      try {
        var res = await api('/api/memory');
        entries = Array.isArray(res.entries) ? res.entries : [];
        paint();
        statusEl.dataset.tone = 'ok';
        statusEl.textContent = '共 ' + entries.length + ' 条长期记忆';
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '加载失败：' + errorText(err);
      }
    }

    async function addMemory() {
      var content = newInp.value.trim();
      if (!content) return;
      addBtn.disabled = true;
      try {
        await api('/api/memory', { method: 'POST', json: { content: content } });
        newInp.value = '';
        showToast('已写入记忆');
        await fetchMemory();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      } finally {
        addBtn.disabled = false;
      }
    }

    async function updateMemory(id, content) {
      try {
        await api('/api/memory', { method: 'POST', json: { id: id, content: content } });
        showToast('已更新记忆');
        await fetchMemory();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      }
    }

    async function deleteMemory(id) {
      try {
        await api('/api/memory?id=' + encodeURIComponent(id), { method: 'DELETE' });
        showToast('已删除记忆');
        await fetchMemory();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      }
    }

    function paint() {
      listBox.textContent = '';
      if (!entries.length) {
        listBox.appendChild(h('p', { class: 'list-empty', text: '暂无长期记忆条目。' }));
        return;
      }
      entries.forEach(function (entry) {
        var inp = h('textarea', { class: 'textarea', rows: '2', 'aria-label': '记忆内容' });
        inp.value = entry.content || '';
        var saveBtn = h('button', { type: 'button', class: 'btn btn--tonal btn--sm', text: '保存修改' });
        var delBtn = h('button', { type: 'button', class: 'btn btn--danger btn--sm', text: '删除' });
        saveBtn.addEventListener('click', function () { updateMemory(entry.id, inp.value.trim()); });
        delBtn.addEventListener('click', function () { deleteMemory(entry.id); });
        listBox.appendChild(h('div', { class: 'memory-item' }, [
          h('div', { class: 'memory-meta' }, [
            h('span', { text: 'ID: ' + String(entry.id || '') }),
            h('div', { class: 'banner-actions' }, [saveBtn, delBtn])
          ]),
          inp
        ]));
      });
    }

    addBtn.addEventListener('click', addMemory);
    reloadBtn.addEventListener('click', fetchMemory);

    el.appendChild(h('div', { class: 'row-control' }, [
      h('div', { class: 'field' }, [newInp, addBtn, reloadBtn]),
      listBox,
      statusEl
    ]));

    paint();
    registry.push({
      sync: function () {
        if (state.ready && !loadedOnce) {
          loadedOnce = true;
          fetchMemory();
        }
      }
    });
    return el;
  }

  /* ---------------- 专用面板：手机传图到手表 (/api/chat/draft-image) ---------------- */
  function compressImageFile(file) {
    return new Promise(function (resolve, reject) {
      var reader = new FileReader();
      reader.onerror = function () { reject(new Error('读取图片失败')); };
      reader.onload = function () {
        var img = new Image();
        img.onerror = function () { reject(new Error('解码图片失败')); };
        img.onload = function () {
          var maxSide = 1024;
          var w = img.naturalWidth || img.width;
          var hgt = img.naturalHeight || img.height;
          var scale = Math.min(1, maxSide / Math.max(w, hgt));
          var tw = Math.max(1, Math.round(w * scale));
          var th = Math.max(1, Math.round(hgt * scale));
          var canvas = document.createElement('canvas');
          canvas.width = tw;
          canvas.height = th;
          var ctx = canvas.getContext('2d');
          ctx.drawImage(img, 0, 0, tw, th);
          var dataUrl = canvas.toDataURL('image/jpeg', 0.84);
          resolve({ dataUrl: dataUrl, width: tw, height: th, name: file.name || 'image.jpg' });
        };
        img.src = String(reader.result);
      };
      reader.readAsDataURL(file);
    });
  }

  function renderImagePushRow(row) {
    var el = rowShell(row, 'row--block');
    var fileInp = h('input', { type: 'file', accept: 'image/*', multiple: true, 'aria-label': '选择图片（最多 3 张）' });
    var promptInp = h('input', { class: 'input', type: 'text', placeholder: '可选附言：如「帮我识别图里的报错」' });
    var grid = h('div', { class: 'upload-grid' });
    var sendBtn = h('button', { type: 'button', class: 'btn btn--filled', text: '推送图片到手表草稿' });
    var clearBtn = h('button', { type: 'button', class: 'btn btn--outlined', text: '清空已选' });
    var statusEl = h('div', { class: 'action-result', role: 'status' });
    var selected = [];

    function paintGrid() {
      grid.textContent = '';
      selected.forEach(function (it, idx) {
        var rm = h('button', { type: 'button', class: 'link-btn', text: '移除' });
        rm.addEventListener('click', function () { selected.splice(idx, 1); paintGrid(); });
        grid.appendChild(h('div', { class: 'upload-thumb' }, [
          h('img', { src: it.dataUrl, alt: it.name }),
          h('div', { class: 'upload-thumb-meta' }, [
            h('span', { text: it.width + '×' + it.height }),
            rm
          ])
        ]));
      });
      sendBtn.disabled = selected.length === 0;
    }

    fileInp.addEventListener('change', async function () {
      var files = Array.prototype.slice.call(fileInp.files || [], 0, 3);
      if (!files.length) return;
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在压缩至 ≤1024px JPEG…';
      try {
        selected = [];
        for (var i = 0; i < files.length; i++) {
          selected.push(await compressImageFile(files[i]));
        }
        paintGrid();
        statusEl.dataset.tone = 'ok';
        statusEl.textContent = '已就绪 ' + selected.length + ' 张图片，点击下方按钮推送到手表。';
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = err.message || '图片处理失败';
      }
    });

    clearBtn.addEventListener('click', function () {
      selected = [];
      fileInp.value = '';
      paintGrid();
      statusEl.textContent = '';
    });

    sendBtn.addEventListener('click', async function () {
      if (!selected.length) return;
      sendBtn.disabled = true;
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在推送到手表…';
      try {
        var payload = {
          images: selected.map(function (it) { return it.dataUrl; }),
          prompt: promptInp.value.trim()
        };
        await api('/api/chat/draft-image', { method: 'POST', json: payload, timeout: 15000 });
        statusEl.dataset.tone = 'ok';
        statusEl.textContent = '已推送 ' + selected.length + ' 张图片至手表聊天草稿。';
        showToast('图片已推送到手表');
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '推送失败：' + errorText(err);
      } finally {
        sendBtn.disabled = selected.length === 0;
      }
    });

    paintGrid();
    el.appendChild(h('div', { class: 'row-control' }, [
      h('div', { class: 'upload-box' }, [fileInp, grid]),
      promptInp,
      h('div', { class: 'list-foot' }, [sendBtn, clearBtn]),
      statusEl
    ]));
    registry.push({ sync: function () {} });
    return el;
  }

  /* ---------------- 页面定义 ---------------- */
  var PAGES = [
    {
      id: 'push', title: '发图到手表', sub: '从手机选择图片自动压缩并推送至手表聊天输入框', icon: 'push',
      sections: [{
        title: '图片草稿推送', rows: [
          { id: 'draftImagePush', type: 'imagePush', label: '选择并推送图片', hint: '最多 3 张；自动缩放至 ≤1024px JPEG 并附带可选提问词，提交至 /api/chat/draft-image', kw: 'image upload push 传图 识图 手机 发送草稿 draft-image' }
        ]
      }, {
        title: '视觉参数', rows: [
          { id: 'visionEnabled', type: 'switch', label: '图片识图', hint: '允许模型接收多模态图片输入', keys: ['visionEnabled'], def: true, kw: 'vision image 识图 图片 多模态' },
          { id: 'imageDetail', type: 'segmented', label: '识图清晰度', hint: '控制视觉模型的图像解析精度', keys: ['imageDetail'], def: 'auto', options: [{ v: 'auto', t: '自动' }, { v: 'low', t: '省流量' }, { v: 'high', t: '高精' }], kw: 'imageDetail 清晰度 识图 分辨率' }
        ]
      }]
    },
    {
      id: 'model', title: '模型与连接', sub: '接口协议、凭据、模型能力矩阵与采样微调', icon: 'model',
      sections: [{
        title: '基础接口', rows: [
          { id: 'baseUrl', type: 'text', label: 'API 端点', hint: 'OpenAI / Anthropic / Gemini 兼容 Base URL', placeholder: 'https://api.deepseek.com', inputmode: 'url', keys: ['baseUrl', 'apiBaseUrl'], def: 'https://api.deepseek.com', kw: 'api base url 地址 endpoint 接口' },
          { id: 'apiKey', type: 'secret', label: 'API 密钥', hint: '留空时回退到默认或构建内置密钥', keys: ['apiKey'], def: '', kw: 'key token 密钥 授权 apikey' },
          { id: 'modelName', type: 'select', label: '当前模型', hint: '可下拉选择或手填自定义模型 ID', keys: ['modelName'], def: 'deepseek-chat', kw: 'model 模型 deepseek' },
          { id: 'actModels', type: 'action', label: '刷新模型列表', hint: '从服务商拉取可用模型并更新下拉目录', actionName: 'refresh-models', actionLabel: '刷新模型', kw: 'model 模型 刷新 拉取 列表' }
        ]
      }, {
        title: '每模型能力覆盖 (modelConfigsJson)', rows: [
          { id: 'modelConfigsJson', type: 'modelConfigs', label: '模型能力编辑器', hint: '为指定模型单独覆盖 supportsToolCall / supportsVision / supportsThinking / thinkingBudgetTokens / contextWindowTokens 等参数', keys: ['modelConfigsJson'], def: '{}', jsonString: true, defFallback: {}, kw: 'modelConfigsJson supportsToolCall supportsVision supportsThinking thinkingBudgetTokens 模型能力' }
        ]
      }, {
        title: '请求与采样', rows: [
          { id: 'streamMode', type: 'switch', label: '流式输出', hint: '边生成边回传，首字更快', keys: ['streamMode'], def: true, kw: 'stream 流式 sse' },
          { id: 'defaultThinkingEnabled', type: 'switch', label: '默认深度思考', hint: '新会话默认开启推理思考链', keys: ['defaultThinkingEnabled'], def: true, kw: 'think 思考 推理 reasoning' },
          { id: 'showThoughtChain', type: 'switch', label: '展示思考链', hint: '在手表对话气泡中展开或折叠思考过程', keys: ['showThoughtChain'], def: true, kw: 'showThoughtChain 思考链 推理过程' },
          { id: 'autoExpandThought', type: 'switch', label: '自动展开思考', hint: '收到首段思考摘要时自动展开胶囊', keys: ['autoExpandThought'], def: true, kw: 'autoExpandThought 自动展开 思考' },
          { id: 'foldThought', type: 'switch', label: '思考后自动收起', hint: '仅收起自动展开的摘要，保留手动打开项', keys: ['foldThought'], def: true, kw: 'foldThought 收起 思考' },
          { id: 'streamEmitIntervalMs', type: 'slider', label: '流式合帧间隔', hint: '流式吐字合并刷新的最小间隔（8–200ms）', min: 8, max: 200, step: 8, int: true, unit: 'ms', keys: ['streamEmitIntervalMs'], def: 32, kw: 'streamEmitIntervalMs 流式 合帧 帧率' },
          { id: 'streamEmitChars', type: 'slider', label: '突发字符阈值', hint: '单包超过该字数时按突发刷新（4–40）', min: 4, max: 40, step: 4, int: true, unit: '字', keys: ['streamEmitChars'], def: 12, kw: 'streamEmitChars 突发 阈值' },
          { id: 'reasoningEffort', type: 'segmented', label: '推理强度', hint: '控制推理模型的思考预算等级', keys: ['reasoningEffort'], def: 'MEDIUM', options: [{ v: 'LOW', t: '低' }, { v: 'MEDIUM', t: '中' }, { v: 'HIGH', t: '高' }], kw: 'reasoningEffort 推理 强度 思考' },
          { id: 'samplingTopP', type: 'slider', label: 'topP 核采样', hint: '累积概率上限，1.0 表示不裁剪', min: 0.05, max: 1, step: 0.05, int: false, round: 2, fmt: function (v) { return Number(v).toFixed(2); }, keys: ['samplingTopP'], def: 1.0, kw: 'samplingTopP topP 核采样 概率' },
          { id: 'providerManagedSearchEnabled', type: 'switch', label: '供应商托管搜索', hint: '由服务商执行联网检索', keys: ['providerManagedSearchEnabled'], def: false, kw: 'search 搜索 联网 托管' }
        ]
      }]
    },
    {
      id: 'provider', title: '供应商与网络', sub: '多协议供应商档案、多 Key 轮询、请求头与代理', icon: 'provider',
      sections: [{
        title: '供应商档案 v2', rows: [
          {
            id: 'providerProfiles',
            type: 'list',
            label: '供应商档案列表',
            hint: '支持 apiProtocol（OPENAI / ANTHROPIC / GEMINI）、多 Key（apiKeys 逗号分隔）、customHeadersJson 与 proxyUrl',
            addLabel: '新增供应商',
            emptyText: '还没有供应商档案',
            fields: ['name', 'apiProtocol', 'baseUrl', 'model', 'apiKeys', 'customHeadersJson', 'proxyUrl'],
            fieldLabels: {
              name: '名称',
              apiProtocol: '协议 (apiProtocol)',
              baseUrl: '端点 (baseUrl)',
              model: '默认模型',
              apiKeys: '多 Key (apiKeys)',
              customHeadersJson: '请求头 JSON',
              proxyUrl: '代理 (proxyUrl)'
            },
            fieldSpecs: {
              apiProtocol: {
                def: 'OPENAI',
                options: [
                  { v: 'OPENAI', t: 'OpenAI 兼容' },
                  { v: 'OPENAI_RESPONSES', t: 'OpenAI Responses' },
                  { v: 'ANTHROPIC', t: 'Anthropic Messages' },
                  { v: 'GEMINI', t: 'Google Gemini' }
                ]
              },
              apiKeys: { wide: true, placeholder: '多个 Key 用逗号分隔，支持失败自动轮换' },
              customHeadersJson: { wide: true, placeholder: '{"X-Custom":"1"}' }
            },
            blank: { name: '', apiProtocol: 'OPENAI', baseUrl: '', model: '', apiKeys: '', customHeadersJson: '{}', proxyUrl: '' },
            actionName: 'connection-test',
            actionLabel: '测试连接',
            actionHint: '向当前激活供应商发起最小连通性测试',
            keys: ['providerProfiles'],
            def: [],
            kw: 'provider 供应商 apiProtocol multiKey 多 Key customHeaders proxyUrl 连接测试'
          }
        ]
      }, {
        title: '全局请求头与网络代理', rows: [
          { id: 'customHeaders', type: 'json', label: '全局自定义请求头', hint: '随手表每次模型请求下发（含网关鉴权或路由头，敏感值保存后自动脱敏）', rows: 3, keys: ['customHeaders'], def: {}, kw: 'customHeaders 请求头 json' },
          { id: 'proxyUrl', type: 'text', label: '全局代理地址', hint: '支持 http:// 或 socks5:// 代理地址，留空则直连', placeholder: 'http://127.0.0.1:7890', inputmode: 'url', keys: ['proxyUrl'], def: '', kw: 'proxyUrl 代理 直连' }
        ]
      }]
    },
    {
      id: 'role', title: '角色与提示词', sub: '提示词预设管理与系统指令定制', icon: 'role',
      sections: [{
        title: '提示词预设', rows: [
          { id: 'activePromptPresetId', type: 'text', label: '当前激活预设 ID', hint: '对应下方 promptPresetsJson 中的预设 id', placeholder: 'default', keys: ['activePromptPresetId'], def: '', kw: 'activePromptPresetId 预设 激活 提示词' },
          {
            id: 'promptPresetsJson',
            type: 'list',
            label: '提示词预设列表 (promptPresetsJson)',
            hint: '管理多套系统提示词预设（id / name / prompt）',
            addLabel: '新增预设',
            emptyText: '还没有提示词预设',
            fields: ['id', 'name', 'prompt'],
            fieldLabels: { id: '预设 ID', name: '名称', prompt: '系统提示词' },
            fieldSpecs: { prompt: { wide: true } },
            blank: { id: '', name: '', prompt: '' },
            jsonString: true,
            defFallback: [],
            keys: ['promptPresetsJson'],
            def: '[]',
            kw: 'promptPresetsJson 提示词 预设 模板 角色'
          }
        ]
      }, {
        title: '系统提示词正文', rows: [
          { id: 'customSystemPrompt', type: 'textarea', label: '自定义系统提示词', hint: '留空则使用内置系统提示词', note: '直接同步至 Watch 端', rows: 5, keys: ['customSystemPrompt', 'systemPrompt'], def: '', kw: 'system prompt 系统提示词 人设' }
        ]
      }]
    },
    {
      id: 'generate', title: '生成与上下文', sub: '温度、输出长度、上下文窗口与摘要压缩', icon: 'generate',
      sections: [{
        title: '采样与长度', rows: [
          { id: 'temperature', type: 'slider', label: '温度', hint: '越高越发散，0 表示尽量确定（0.0–2.0）', min: 0, max: 2.0, step: 0.1, int: false, round: 1, fmt: function (v) { return Number(v).toFixed(1); }, keys: ['temperature'], def: 0.7, kw: 'temperature 温度 随机 发散' },
          { id: 'maxTokens', type: 'slider', label: '最大输出 tokens', hint: '档位 512 / 1024 / 2048 / 4096 / 8192', steps: MAX_TOKEN_STEPS, keys: ['maxOutputTokens', 'maxTokens'], def: 2048, kw: 'tokens max 输出长度 maxOutputTokens' }
        ]
      }, {
        title: '上下文窗口与压缩', rows: [
          { id: 'maxContextTurns', type: 'slider', label: '上下文轮数上限', hint: '每次请求最多带入的历史对话轮数（1–200 轮）', min: 1, max: 200, step: 1, unit: '轮', keys: ['maxContextTurns', 'memoryRounds'], def: 30, kw: 'context 上下文 轮数 memoryRounds maxContextTurns' },
          { id: 'contextWindowTokens', type: 'slider', label: '上下文窗口 (contextWindowTokens)', hint: '模型单次可携带的最大上下文 Token 容量', steps: [4096, 8192, 16384, 32768, 65536, 131072, 262144], fmt: function (v) { return Math.round(Number(v) / 1024) + 'k'; }, unit: 'tokens', keys: ['contextWindowTokens'], def: 32768, kw: 'contextWindowTokens 上下文 窗口 tokens' },
          { id: 'keepLastTurns', type: 'slider', label: '压缩保留近期轮数', hint: '执行摘要或截断时始终完整保留的最新轮数', min: 1, max: 50, step: 1, unit: '轮', keys: ['keepLastTurns'], def: 6, kw: 'keepLastTurns 保留 轮数 压缩' },
          { id: 'autoCompressContext', type: 'switch', label: '自动压缩上下文', hint: '超出阈值后自动触发上下文裁剪或摘要', keys: ['autoCompressContext'], def: true, kw: 'autoCompressContext 自动压缩 上下文' },
          { id: 'followReply', type: 'switch', label: '自动跟随回复', hint: '流式回答时随新内容滚动，手动回翻时暂停', keys: ['followReply'], def: true, kw: 'followReply 跟随 滚动' },
          { id: 'sessionRetentionDays', type: 'slider', label: '历史保留天数', hint: '0 表示永不清理；超时旧非活跃会话启动时自动清除', steps: [0, 7, 30, 90], fmt: function (v) { return Number(v) === 0 ? '永不' : v + ' 天'; }, keys: ['sessionRetentionDays'], def: 0, kw: 'sessionRetentionDays 会话 清理 保留 天数' },
          { id: 'historyCompressThreshold', type: 'slider', label: '压缩触发阈值', hint: '占用超过该比例后开始压缩历史', min: 0.3, max: 0.95, step: 0.05, int: false, round: 2, fmt: function (v) { return Math.round(Number(v) * 100) + '%'; }, keys: ['historyCompressThreshold'], def: 0.8, kw: 'historyCompressThreshold 压缩 阈值' },
          { id: 'compactStrategy', type: 'segmented', label: '压缩策略', hint: '超出窗口时采用截断或 AI 摘要', keys: ['compactStrategy'], def: 'summary', options: [{ v: 'trim', t: '裁剪历史' }, { v: 'summary', t: '生成摘要' }], kw: 'compactStrategy SUMMARY 压缩 策略 摘要' },
          { id: 'summaryModel', type: 'text', label: '摘要专用模型 (summaryModel)', hint: '留空则复用当前主模型生成上下文摘要', placeholder: '如 deepseek-chat', keys: ['summaryModel'], def: '', kw: 'summaryModel 摘要 模型' },
          { id: 'actCompactNow', type: 'action', label: '立即压缩当前上下文', hint: '调用 /api/action/compact-now 立即对当前会话生成摘要压缩', actionName: 'compact-now', actionLabel: '立即压缩', kw: 'compact-now 立即压缩 摘要 上下文' }
        ]
      }]
    },
    {
      id: 'dialog', title: '记忆与安全', sub: '长期记忆 CRUD、沙箱安全与子代理限制', icon: 'dialog',
      sections: [{
        title: '长期记忆库', rows: [
          { id: 'longTermMemoryEnabled', type: 'switch', label: '启用长期记忆', hint: '自动提取要点写入手表本地记忆库', keys: ['longTermMemoryEnabled', 'memoryEnabled'], def: true, kw: 'memory 长期记忆 memoryEnabled' },
          { id: 'memoryManager', type: 'memoryManager', label: '记忆条目管理 (/api/memory)', hint: '查看、添加、编辑或单条删除手表长期记忆', kw: 'memory manager 记忆 增删改查 crud' },
          { id: 'actClearMemory', type: 'action', danger: true, label: '仅清空记忆', hint: '调用 /api/action/clear-memory 清空全部长期记忆，不可撤销', actionName: 'clear-memory', actionLabel: '仅清空记忆', kw: 'clear-memory 清空 记忆 删除' }
        ]
      }, {
        title: '安全与子代理', rows: [
          { id: 'securityMode', type: 'segmented', label: '安全模式', hint: '选择风险确认后生效。严格逐次确认，标准放行低风险，专家减少确认。特权操作单独审批', keys: ['securityMode'], def: 'STANDARD', options: [{ v: 'NOVICE', t: '严格' }, { v: 'STANDARD', t: '标准' }, { v: 'EXPERT', t: '专家' }], kw: 'securityMode 安全 模式 严格 标准 专家' },
          { id: 'sandboxLevel', type: 'segmented', label: '沙箱等级', hint: '限制工具调用可触碰的文件与系统范围', keys: ['sandboxLevel'], def: 'FULL', options: [{ v: 'READ_ONLY', t: '只读' }, { v: 'WORKSPACE', t: '工作区' }, { v: 'FULL', t: '全权限' }], kw: 'sandboxLevel 沙箱 权限' },
          { id: 'subAgentEnabled', type: 'switch', label: '启用子代理', hint: '允许主代理派发独立子任务', keys: ['subAgentEnabled'], def: false, kw: 'subAgentEnabled 子代理' },
          { id: 'subagentMaxDepth', type: 'slider', label: '子代理最大嵌套深度', hint: '0 关闭派发，1 允许一层子代理', min: 0, max: 1, step: 1, unit: '层', keys: ['subagentMaxDepth'], def: 1, kw: 'subagentMaxDepth 子代理 深度' },
          { id: 'subagentIdleSpinLimit', type: 'slider', label: '子代理空转步数上限', hint: '子代理连续重复相同调用达到该次数后自动熔断（2–8）', min: 2, max: 8, step: 1, unit: '步', keys: ['subagentIdleSpinLimit'], def: 4, kw: 'subagentIdleSpinLimit 子代理 空转' }
        ]
      }]
    },
    {
      id: 'tools', title: '工具与 MCP', sub: '本机工具、每工具权限矩阵、步数上限与 MCP 协议', icon: 'tools',
      sections: [{
        title: '本机工具开关', rows: [
          { id: 'toolDeviceStatusEnabled', type: 'switch', label: '设备状态', hint: '读取电量、存储与运行状态', keys: ['toolDeviceStatusEnabled'], def: true, kw: 'device status 设备状态' },
          { id: 'toolVibrateEnabled', type: 'switch', label: '振动反馈', hint: '允许触发马达振动', keys: ['toolVibrateEnabled'], def: true, kw: 'vibrate 振动' },
          { id: 'toolMatrixDensityEnabled', type: 'switch', label: '点阵密度', hint: '允许调整点阵密度', keys: ['toolMatrixDensityEnabled'], def: true, kw: 'matrix density 点阵' },
          { id: 'toolWebSearchEnabled', type: 'switch', label: '联网搜索', hint: '允许联网检索网页', keys: ['toolWebSearchEnabled'], def: true, kw: 'web search 联网搜索' },
          { id: 'toolClockEnabled', type: 'switch', label: '闹钟与倒计时', hint: '允许 Agent 把闹钟和倒计时交给系统时钟应用', keys: ['toolClockEnabled'], def: true, kw: 'alarm timer 闹钟 计时器 倒计时' },
          { id: 'toolCalendarEnabled', type: 'switch', label: '新建日程', hint: '打开手表日历的新建界面并预填内容', keys: ['toolCalendarEnabled'], def: true, kw: 'calendar event 日程 日历' }
        ]
      }, {
        title: 'Agent 调度与权限矩阵', rows: [
          { id: 'toolApprovalPolicy', type: 'segmented', label: '全局审批策略', hint: '全部确认或不确认会覆盖普通工具的审查等级。建议保留风险确认', keys: ['toolApprovalPolicy'], def: 'RISKY', options: [{ v: 'ALWAYS', t: '全部确认' }, { v: 'RISKY', t: '风险确认' }, { v: 'NEVER', t: '不确认' }], kw: 'toolApprovalPolicy 审批 策略' },
          { id: 'parallelToolCalls', type: 'switch', label: '并行工具调用', hint: '允许模型单轮同时发起多个无依赖工具', keys: ['parallelToolCalls'], def: true, kw: 'parallelToolCalls 并行 工具' },
          { id: 'maxAgentSteps', type: 'slider', label: '单轮最大推理步数', hint: '限制 Agent 单次任务最多连续执行的工具步数', min: 1, max: 100, step: 1, unit: '步', keys: ['maxAgentSteps'], def: 24, kw: 'maxAgentSteps 步数 上限' },
          { id: 'idleSpinStopAfter', type: 'slider', label: '空转熔断步数', hint: '连续重复相同调用达到该次数后中断', min: 2, max: 8, step: 1, unit: '次', keys: ['idleSpinStopAfter'], def: 5, kw: 'idleSpinStopAfter 空转 熔断' },
          { id: 'toolResultMaxChars', type: 'slider', label: '工具返回字符上限', hint: '单次工具结果注入上下文的最大长度', min: 500, max: 50000, step: 500, int: true, unit: '字', keys: ['toolResultMaxChars'], def: 8000, kw: 'toolResultMaxChars 工具 结果 上限' },
          { id: 'shellCommandTimeoutMs', type: 'slider', label: 'Shell 默认超时', hint: '特权命令默认超时毫秒数（1000–120000）', min: 1000, max: 120000, step: 1000, int: true, fmt: function (v) { return Math.round(Number(v) / 1000) + 's'; }, keys: ['shellCommandTimeoutMs'], def: 15000, kw: 'shellCommandTimeoutMs 命令 超时' },
          { id: 'approvalAllowThreshold', type: 'slider', label: '审批滑动阈值', hint: '高危审批滑块滑过该比例即放行', min: 0.5, max: 0.98, step: 0.05, int: false, round: 2, fmt: function (v) { return Math.round(Number(v) * 100) + '%'; }, keys: ['approvalAllowThreshold'], def: 0.85, kw: 'approvalAllowThreshold 审批 滑块 阈值' },
          { id: 'toolRulesJson', type: 'toolRules', label: '每工具权限矩阵 (toolRulesJson)', hint: '为每个工具单独指定 allow / ask / deny 规则', keys: ['toolRulesJson'], def: '{}', jsonString: true, defFallback: {}, kw: 'toolRulesJson allow ask deny 工具 权限 矩阵' }
        ]
      }, {
        title: 'MCP 外部服务', rows: [
          { id: 'isMcpEnabled', type: 'switch', label: '启用 MCP', hint: '接入 Model Context Protocol 服务', keys: ['isMcpEnabled'], def: true, kw: 'isMcpEnabled mcp 开关' },
          { id: 'mcpEndpoint', type: 'text', label: 'MCP 端点', hint: 'SSE 服务地址', placeholder: 'http://127.0.0.1:8000/sse', inputmode: 'url', keys: ['mcpEndpoint'], def: 'http://127.0.0.1:8000/sse', kw: 'mcpEndpoint 端点 sse' },
          { id: 'mcpMaxToolPages', type: 'slider', label: 'MCP 工具分页上限', hint: 'tools/list 最多抓取的分页数量（1–10）', min: 1, max: 10, step: 1, int: true, unit: '页', keys: ['mcpMaxToolPages'], def: 5, kw: 'mcpMaxToolPages 分页 mcp' },
          { id: 'mcpHeadersJson', type: 'json', label: 'MCP 请求头 (mcpHeadersJson)', hint: '随 MCP 初始化及工具调用下发的自定义请求头 JSON（敏感值保存后自动脱敏）', rows: 3, jsonString: true, defFallback: {}, keys: ['mcpHeadersJson'], def: '{}', kw: 'mcpHeadersJson 请求头 mcp' },
          { id: 'mcpDisabledToolsJson', type: 'json', expectArray: true, label: '禁用 MCP 工具列表 (mcpDisabledToolsJson)', hint: 'JSON 字符串数组，如 ["delete_file", "drop_table"]', rows: 3, jsonString: true, defFallback: [], keys: ['mcpDisabledToolsJson'], def: '[]', kw: 'mcpDisabledToolsJson 禁用 mcp 工具' }
        ]
      }]
    },
    {
      id: 'voice', title: '语音与朗读', sub: 'ASR 转写引擎、百度凭据与 TTS 播报参数', icon: 'voice',
      sections: [{
        title: '语音识别 (ASR)', rows: [
          { id: 'asrEnabled', type: 'switch', label: '启用语音转写', hint: '关闭后不发起录音或语音识别请求', keys: ['asrEnabled'], def: false, kw: 'asrEnabled 语音 转写' },
          { id: 'asrLiveTranscript', type: 'switch', label: '实时字幕', hint: '录音时边转写边显示', keys: ['asrLiveTranscript'], def: true, kw: 'asrLiveTranscript 实时字幕' },
          { id: 'asrProvider', type: 'segmented', label: '识别引擎', hint: '系统引擎无需额外凭据', keys: ['asrProvider', 'asrEngine'], def: 'SYSTEM', options: [{ v: 'SYSTEM', t: '系统' }, { v: 'BAIDU', t: '百度' }], kw: 'asrProvider 引擎 系统 百度' },
          { id: 'baiduApiKey', type: 'secret', label: '百度 API Key', hint: '百度短语音识别凭据', keys: ['baiduApiKey'], def: '', kw: 'baiduApiKey 百度' },
          { id: 'baiduSecretKey', type: 'secret', label: '百度 Secret Key', hint: '仅保存在手表本地', keys: ['baiduSecretKey'], def: '', kw: 'baiduSecretKey 百度' }
        ]
      }, {
        title: '语音朗读 (TTS)', rows: [
          { id: 'autoSpeakReplies', type: 'switch', label: '自动朗读回复', hint: '回答结束后自动语音播报', keys: ['autoSpeakReplies'], def: false, kw: 'autoSpeakReplies 自动朗读 tts' },
          { id: 'ttsSpeechRate', type: 'slider', label: '朗读语速', hint: '调节语音播报速度（0.5x–2.0x）', min: 0.5, max: 2.0, step: 0.1, int: false, round: 1, fmt: function (v) { return Number(v).toFixed(1) + 'x'; }, keys: ['ttsSpeechRate'], def: 1.0, kw: 'ttsSpeechRate 语速 朗读' },
          { id: 'ttsVolume', type: 'slider', label: '朗读音量', hint: '控制 TTS 播报相对音量', min: 0.1, max: 1, step: 0.05, int: false, round: 2, fmt: function (v) { return Math.round(Number(v) * 100) + '%'; }, keys: ['ttsVolume'], def: 1.0, kw: 'ttsVolume 音量 tts' },
          { id: 'ttsQueueMode', type: 'segmented', label: '播报队列模式', hint: 'FLUSH 打断当前播报，ADD 顺序排队', keys: ['ttsQueueMode'], def: 'INTERRUPT', options: [{ v: 'INTERRUPT', t: '插播 (FLUSH)' }, { v: 'QUEUE', t: '排队 (ADD)' }], kw: 'ttsQueueMode 队列 播报' },
          { id: 'ttsInterruptMode', type: 'segmented', label: '句间打断策略', hint: '多句朗读或重叠到达时的衔接方式', keys: ['ttsInterruptMode'], def: 'QUEUE', options: [{ v: 'QUEUE', t: '顺序接续' }, { v: 'RESTART', t: '立即打断' }], kw: 'ttsInterruptMode 句间 打断 朗读' }
        ]
      }]
    },
    {
      id: 'interface', title: '表端外观与交互', sub: 'M3E / 终端皮肤、主题强调色、字体缩放与表冠触感', icon: 'iface',
      sections: [{
        title: '视觉风格与主题', rows: [
          { id: 'settingsStyle', type: 'segmented', label: '设置页风格', hint: '手表端设置页外壳样式', keys: ['settingsStyle'], def: 'M3E', options: [{ v: 'M3E', t: 'Material 3 Expressive' }, { v: 'TERMINAL', t: '终端风格' }], kw: 'settingsStyle M3E TERMINAL 风格' },
          { id: 'accentPreset', type: 'segmented', label: '强调色预设', hint: '默认黑白灰，可切换固定预设色或系统动态取色', keys: ['accentPreset'], def: 'MONO', options: [{ v: 'MONO', t: '黑白灰' }, { v: 'MONET', t: '动态取色' }, { v: 'CYAN', t: '青釉' }, { v: 'MINT', t: '薄荷' }, { v: 'VIOLET', t: '紫罗兰' }, { v: 'ROSE', t: '蔷薇' }, { v: 'AMBER', t: '琥珀' }], kw: 'accentPreset 强调色 主题 颜色 黑白灰' },
          { id: 'replyStyle', type: 'segmented', label: '回答风格', hint: '注入系统提示词的表达约束', keys: ['replyStyle'], def: 'BALANCED', options: [{ v: 'CONCISE', t: '精炼' }, { v: 'BALANCED', t: '平衡' }, { v: 'DETAILED', t: '详尽' }], kw: 'replyStyle 回答风格' },
          { id: 'fontScale', type: 'slider', label: '字体缩放', hint: '调整手表端文本显示倍率', min: 0.85, max: 1.45, step: 0.05, int: false, round: 2, fmt: function (v) { return Math.round(Number(v) * 100) + '%'; }, keys: ['fontScale'], def: 1.0, kw: 'fontScale 字体 缩放 字号' },
          { id: 'compactMode', type: 'switch', label: '紧凑排版', hint: '缩小行距，表盘单屏容纳更多信息', keys: ['compactMode'], def: false, kw: 'compactMode 紧凑' },
          { id: 'animationsEnabled', type: 'switch', label: '动画效果', hint: '关闭后减少动效并降低功耗', keys: ['animationsEnabled'], def: true, kw: 'animationsEnabled 动画' },
          { id: 'matrixSpacingDp', type: 'slider', label: '点阵间距', hint: '点阵信息密度，越大越疏', min: 0, max: 64, step: 1, unit: 'dp', keys: ['matrixSpacingDp'], def: 16, kw: 'matrixSpacingDp 点阵 间距' },
          { id: 'clockFormat', type: 'segmented', label: '时钟制式', hint: '顶部弧形时间显示格式', keys: ['clockFormat'], def: 'H24', options: [{ v: 'H24', t: '24 小时' }, { v: 'H12', t: '12 小时' }], kw: 'clockFormat 时钟 制式' }
        ]
      }, {
        title: '表冠与触觉', rows: [
          { id: 'rotaryGain', type: 'slider', label: '表冠滚动增益', hint: '调节旋转表冠滚动灵敏度', min: 0.5, max: 3.0, step: 0.1, int: false, round: 1, fmt: function (v) { return Number(v).toFixed(1) + 'x'; }, keys: ['rotaryGain'], def: 1.0, kw: 'rotaryGain 表冠 灵敏度 滚动' },
          { id: 'bottomBarAutoHideMs', type: 'slider', label: '底栏收起延时', hint: '滚动变淡后多久自动收成弧条', min: 1000, max: 8000, step: 1000, int: true, fmt: function (v) { return Math.round(Number(v) / 1000) + 's'; }, keys: ['bottomBarAutoHideMs'], def: 3000, kw: 'bottomBarAutoHideMs 底栏 收起 延时' },
          { id: 'hapticsEnabled', type: 'switch', label: '触觉反馈', hint: '点按、滚动与确认时触发震动反馈', keys: ['hapticsEnabled'], def: true, kw: 'hapticsEnabled 触觉 震动' },
          { id: 'hapticStrength', type: 'slider', label: '震动强度', hint: '无级调节手表操作与滚动的触觉反馈力度', min: 0.05, max: 1.0, step: 0.01, int: false, round: 2, fmt: function (v) { return Math.round(Number(v) * 100) + '%'; }, keys: ['hapticStrength'], def: 0.35, kw: 'hapticStrength hapticAmplitude 震动 强度' }
        ]
      }, {
        title: '硬件手势与侧键', rows: [
          { id: 'longPressAction', type: 'segmented', label: '屏幕长按', hint: '聊天界面长按触发动作', keys: ['longPressAction'], def: 'NONE', options: [{ v: 'NONE', t: '无' }, { v: 'STOP_TURN', t: '停止' }, { v: 'SWITCH_MODEL', t: '切模型' }, { v: 'FORGET_REMEMBERED', t: '清记住' }], kw: 'longPressAction 手势 长按' },
          { id: 'doubleTapAction', type: 'segmented', label: '双击动作', hint: '聊天界面双击快捷动作', keys: ['doubleTapAction'], def: 'NONE', options: [{ v: 'NONE', t: '无' }, { v: 'STOP_TURN', t: '停止' }, { v: 'SWITCH_MODEL', t: '切模型' }, { v: 'FORGET_REMEMBERED', t: '清记住' }], kw: 'doubleTapAction 手势 双击' },
          { id: 'sideKeyShortAction', type: 'segmented', label: '侧键短按', hint: '物理侧键短按映射', keys: ['sideKeyShortAction'], def: 'NONE', options: [{ v: 'NONE', t: '无' }, { v: 'STOP_TURN', t: '停止' }, { v: 'SWITCH_MODEL', t: '切模型' }, { v: 'FORGET_REMEMBERED', t: '清记住' }], kw: 'sideKeyShortAction 侧键 短按' },
          { id: 'sideKeyLongAction', type: 'segmented', label: '侧键长按', hint: '物理侧键长按映射', keys: ['sideKeyLongAction'], def: 'NONE', options: [{ v: 'NONE', t: '无' }, { v: 'STOP_TURN', t: '停止' }, { v: 'SWITCH_MODEL', t: '切模型' }, { v: 'FORGET_REMEMBERED', t: '清记住' }], kw: 'sideKeyLongAction 侧键 长按' }
        ]
      }]
    },
    {
      id: 'network', title: '网络与重试', sub: '超时控制、自动重试、退避与 Wi-Fi 策略', icon: 'provider',
      sections: [{
        title: '请求策略', rows: [
          { id: 'requestTimeoutSeconds', type: 'slider', label: '请求超时', hint: '单次请求最长等待时间（10–180 秒）', min: 10, max: 180, step: 10, int: true, fmt: function (v) { return Math.round(Number(v)) + 's'; }, keys: ['requestTimeoutSeconds'], def: 40, kw: 'requestTimeoutSeconds 超时' },
          { id: 'requestRetries', type: 'slider', label: '自动重试次数', hint: '网络波动或限流时自动重试次数（0–3）', min: 0, max: 3, step: 1, int: true, fmt: function (v) { return Math.round(Number(v)) + ' 次'; }, keys: ['requestRetries'], def: 1, kw: 'requestRetries 重试' },
          { id: 'retryBackoffMs', type: 'slider', label: '重试退避时间', hint: '重试前等待的基础毫秒数（0–5000）', min: 0, max: 5000, step: 200, int: true, fmt: function (v) { return Math.round(Number(v)) + 'ms'; }, keys: ['retryBackoffMs'], def: 800, kw: 'retryBackoffMs 退避' },
          { id: 'netDiagTimeoutMs', type: 'slider', label: '网络自检超时', hint: '单步网络诊断的 Socket 超时时间（1000–10000ms）', min: 1000, max: 10000, step: 500, int: true, unit: 'ms', keys: ['netDiagTimeoutMs'], def: 3000, kw: 'netDiagTimeoutMs 诊断 超时' },
          { id: 'wifiOnlyRequests', type: 'switch', label: '仅 Wi-Fi 请求', hint: '蜂窝网络下不发出模型请求', keys: ['wifiOnlyRequests'], def: false, kw: 'wifiOnlyRequests wifi 蜂窝' }
        ]
      }]
    },
    {
      id: 'device', title: '设备与控制台', sub: '只读运行状态、权限探针与配置导出', icon: 'device',
      sections: [{
        title: '运行状态', rows: [
          { id: 'infoRoot', type: 'info', label: 'Root 权限', hint: 'su 是否可直接提权', kw: 'root 权限', get: function () { return flagInfo(state.capabilities && state.capabilities.root, '可用', '不可用'); } },
          { id: 'infoShizuku', type: 'info', label: 'Shizuku', hint: '免 Root 提权通道', kw: 'shizuku 授权', get: function () { return shizukuInfo(); } },
          { id: 'infoInternet', type: 'info', label: '网络连通', hint: '模型接口连通前提', kw: 'internet 网络', get: function () { return flagInfo(state.capabilities && state.capabilities.internet, '已连接', '离线'); } }
        ]
      }, {
        title: '控制台诊断与备份', rows: [
          { id: 'actProbe', type: 'action', label: '运行提权探针', hint: '检测执行后端与 Root/Shizuku 可用性', actionName: 'probe-privilege', actionLabel: '运行探针', kw: 'probe-privilege 探针 诊断' },
          { id: 'actNetDiag', type: 'action', label: '运行网络自检', hint: '立即探测 DNS / TCP / TLS 与目标端点延迟', actionName: 'net-diag', actionLabel: '网络自检', kw: 'net-diag 网络 自检 诊断' },
          { id: 'actAsr', type: 'action', label: '测试语音链路', hint: '发起一次语音识别自检', actionName: 'test-asr', actionLabel: '测试语音', kw: 'test-asr 语音 测试' },
          { id: 'actExport', type: 'action', label: '导出配置快照', hint: '不含密钥、请求头、代理和地址中的登录信息、查询参数。仍含服务路径和自定义提示词，分享前请检查。', actionName: 'export-settings', actionLabel: '导出配置', kw: 'export-settings 导出 备份' },
          { id: 'actResetSettings', type: 'action', danger: true, label: '恢复出厂设置', hint: '调用 /api/action/reset-settings 重置全部配置（谨慎操作）', actionName: 'reset-settings', actionLabel: '重置设置', kw: 'reset-settings 重置 恢复 出厂' }
        ]
      }]
    }
  ];

  function flagInfo(flag, yes, no) {
    if (flag === undefined || flag === null) return { text: '—' };
    return flag ? { text: yes, tone: 'ok' } : { text: no, tone: 'bad' };
  }

  function shizukuInfo() {
    var c = state.capabilities || {};
    if (c.shizukuReady) return { text: '就绪', tone: 'ok' };
    if (c.shizukuInstalled) return { text: '已安装未授权', tone: 'accent' };
    return { text: '未安装', tone: 'bad' };
  }

  function pageById(id) {
    for (var i = 0; i < PAGES.length; i++) if (PAGES[i].id === id) return PAGES[i];
    return null;
  }

  /* ---------------- 导航与路由 ---------------- */
  function renderNav() {
    dom.nav.textContent = '';
    dom.tabs.textContent = '';
    PAGES.forEach(function (p) {
      var item = h('button', {
        type: 'button', class: 'nav-item', dataset: { page: p.id }, 'aria-current': 'false'
      }, [
        h('span', { class: 'nav-ic', html: ICONS[p.icon] || '' }),
        h('span', { class: 'nav-text', text: p.title })
      ]);
      item.addEventListener('click', function () { go(p.id); });
      dom.nav.appendChild(item);

      var tab = h('button', { type: 'button', class: 'tab', role: 'tab', dataset: { page: p.id }, text: p.title });
      tab.addEventListener('click', function () { go(p.id); });
      dom.tabs.appendChild(tab);
    });
    markActive();
  }

  function markActive() {
    [dom.nav, dom.tabs].forEach(function (box) {
      if (!box) return;
      Array.prototype.forEach.call(box.children, function (el) {
        var on = el.dataset.page === state.page;
        el.classList.toggle('is-active', on);
        if (el.classList.contains('nav-item')) el.setAttribute('aria-current', on ? 'page' : 'false');
        else el.setAttribute('aria-selected', on ? 'true' : 'false');
        if (on && box === dom.tabs) {
          var left = el.offsetLeft - 14;
          if (Math.abs(box.scrollLeft - left) > 4) box.scrollLeft = Math.max(0, left);
        }
      });
    });
  }

  function hashPage() {
    var m = /^#\/([a-z0-9_-]+)/i.exec(location.hash || '');
    return m ? m[1] : null;
  }

  function storedPage() {
    try { return localStorage.getItem(LS_PAGE) || null; } catch (e) { return null; }
  }

  function storePage(id) {
    try { localStorage.setItem(LS_PAGE, id); } catch (e) { /* 忽略 */ }
  }

  function go(id, opts) {
    opts = opts || {};
    if (!pageById(id)) id = PAGES[0].id;
    var changed = state.page !== id;
    state.page = id;
    storePage(id);
    markActive();
    if (changed || opts.force) {
      if (state.ready) renderPage();
      else renderSkeleton();
    }
    if (!opts.keepUrl) {
      var want = '#/' + id;
      if (location.hash !== want) {
        try { history.pushState({ page: id }, '', want); } catch (e) { location.hash = want; }
      }
    }
    if (!opts.noScroll) window.scrollTo(0, 0);
  }

  /* ---------------- 骨架 / 页面渲染 ---------------- */
  function renderSkeleton() {
    state.rendered = false;
    dom.content.textContent = '';
    dom.content.dataset.page = state.page || '';
    var wrap = h('div', { class: 'content-in' }, [
      h('div', { class: 'sk sk-title' }),
      h('div', { class: 'sk sk-sub' })
    ]);
    for (var s = 0; s < 2; s++) {
      var card = h('div', { class: 'card sk-card' });
      for (var i = 0; i < 4; i++) {
        card.appendChild(h('div', { class: 'sk-row' }, [h('div', { class: 'sk sk-line' }), h('div', { class: 'sk sk-pill' })]));
      }
      wrap.appendChild(h('div', { class: 'group' }, [h('div', { class: 'sk sk-gtitle' }), card]));
    }
    dom.content.appendChild(wrap);
  }

  function addRow(card, row) {
    var el;
    switch (row.type) {
      case 'text': el = renderTextRow(row); break;
      case 'secret': el = renderSecretRow(row); break;
      case 'textarea': el = renderTextareaRow(row); break;
      case 'switch': el = renderSwitchRow(row); break;
      case 'segmented': el = renderSegmentedRow(row); break;
      case 'slider': el = renderSliderRow(row); break;
      case 'select': el = renderSelectRow(row); break;
      case 'info': el = renderInfoRow(row); break;
      case 'action': el = renderActionRow(row); break;
      case 'list': el = renderListRow(row); break;
      case 'json': el = renderJsonRow(row); break;
      case 'modelConfigs': el = renderModelConfigsRow(row); break;
      case 'toolRules': el = renderToolRulesRow(row); break;
      case 'memoryManager': el = renderMemoryManagerRow(row); break;
      case 'imagePush': el = renderImagePushRow(row); break;
      default: el = h('div', { class: 'row', text: row.label }); break;
    }
    (Array.isArray(el) ? el : [el]).forEach(function (node) { card.appendChild(node); });
  }

  function renderPage() {
    registry = [];
    state.rendered = true;
    var p = pageById(state.page) || PAGES[0];
    dom.content.textContent = '';
    dom.content.dataset.page = p.id;

    var wrap = h('div', { class: 'content-in' }, [
      h('div', { class: 'page-head', dataset: { page: p.id } }, [
        h('span', { class: 'page-ic', html: ICONS[p.icon] || '' }),
        h('div', { class: 'page-head-text' }, [
          h('h1', { class: 'page-title', text: p.title }),
          h('p', { class: 'page-sub', text: p.sub })
        ])
      ])
    ]);

    p.sections.forEach(function (sec) {
      var card = h('div', { class: 'card' });
      sec.rows.forEach(function (row) { addRow(card, row); });
      wrap.appendChild(h('section', { class: 'group', dataset: { page: p.id } }, [
        h('h2', { class: 'group-title', text: sec.title }),
        card
      ]));
    });

    dom.content.appendChild(wrap);
    document.title = p.title + ' · KRONO 控制台';
    syncAll();
  }

  /* ---------------- 搜索 ---------------- */
  function buildSearchIndex() {
    searchIndex = [{
      page: 'device', pageTitle: '设备与控制台', section: '访问码', id: '__token__',
      label: '4 位数字访问码', hint: '填写或更换控制台 4 位数字访问码（X-Console-Token）',
      hay: '访问码 token console 控制台 4位 数字 授权 认证 401'
    }];
    PAGES.forEach(function (p) {
      p.sections.forEach(function (sec) {
        sec.rows.forEach(function (row) {
          var hay = [row.label, row.hint || '', row.kw || '', p.title, sec.title, row.actionName || ''].join(' ').toLowerCase();
          searchIndex.push({ page: p.id, pageTitle: p.title, section: sec.title, id: row.id, label: row.label, hint: row.hint || '', hay: hay });
        });
      });
    });
  }

  function openSearch() {
    if (!dom.overlay) return;
    dom.overlay.hidden = false;
    document.body.classList.add('is-locked');
    dom.searchInput.value = '';
    srSel = 0;
    renderResults('');
    dom.searchInput.focus();
  }

  function closeSearch() {
    if (!dom.overlay || dom.overlay.hidden) return;
    dom.overlay.hidden = true;
    document.body.classList.remove('is-locked');
  }

  function highlight(text, q) {
    var frag = document.createDocumentFragment();
    if (!q) { frag.appendChild(document.createTextNode(text)); return frag; }
    var lower = text.toLowerCase();
    var from = 0, at;
    while ((at = lower.indexOf(q, from)) >= 0) {
      if (at > from) frag.appendChild(document.createTextNode(text.slice(from, at)));
      var mark = document.createElement('mark');
      mark.textContent = text.slice(at, at + q.length);
      frag.appendChild(mark);
      from = at + q.length;
    }
    if (from < text.length) frag.appendChild(document.createTextNode(text.slice(from)));
    return frag;
  }

  function renderResults(raw) {
    var q = String(raw || '').trim().toLowerCase();
    var box = dom.searchResults;
    box.textContent = '';
    srHits = q ? searchIndex.filter(function (it) { return it.hay.indexOf(q) >= 0; }).slice(0, 40) : searchIndex.slice(0, 40);
    if (!srHits.length) {
      box.appendChild(h('div', { class: 'sr-empty' }, [
        h('span', { html: ICONS.empty }),
        h('b', { text: '没有匹配「' + String(raw).trim().slice(0, 18) + '」的设置项' }),
        h('span', { text: '试试「访问码」「温度」「记忆」「模型」「MCP」等关键词。' })
      ]));
      return;
    }
    srSel = Math.min(srSel, srHits.length - 1);
    srHits.forEach(function (it, idx) {
      var btn = h('button', { type: 'button', class: 'sr-item' + (idx === srSel ? ' is-sel' : ''), role: 'option', 'aria-selected': idx === srSel ? 'true' : 'false' });
      var page = h('span', { class: 'sr-page' });
      page.textContent = it.pageTitle + ' › ' + it.section;
      var title = h('span', { class: 'sr-title' });
      title.appendChild(highlight(it.label, q));
      btn.appendChild(page);
      btn.appendChild(title);
      if (it.hint) btn.appendChild(h('span', { class: 'sr-hint', text: it.hint }));
      btn.addEventListener('click', function () { jumpTo(it); });
      box.appendChild(btn);
    });
  }

  function moveSel(delta) {
    if (!srHits.length) return;
    srSel = (srSel + delta + srHits.length) % srHits.length;
    Array.prototype.forEach.call(dom.searchResults.children, function (c, i) {
      c.classList.toggle('is-sel', i === srSel);
      if (i === srSel && c.scrollIntoView) c.scrollIntoView({ block: 'nearest' });
    });
  }

  function jumpTo(item) {
    closeSearch();
    go(item.page);
    if (item.id === '__token__') { openTokenSheet(); return; }
    var el = dom.content.querySelector('.row[data-id="' + item.id + '"]');
    if (!el) return;
    if (el.scrollIntoView) el.scrollIntoView({ block: 'center', behavior: reduced() ? 'auto' : 'smooth' });
    el.classList.add('is-flash');
    setTimeout(function () { el.classList.remove('is-flash'); }, 1500);
  }

  /* ---------------- 底部模态 Sheet ---------------- */
  var sheetCtx = null;

  function openSheet(cfg) {
    return new Promise(function (resolve) {
      sheetCtx = { resolve: resolve, hasInput: !!cfg.input };
      dom.sheetTitle.textContent = cfg.title || '确认操作';
      dom.sheetMsg.textContent = cfg.message || '';
      dom.sheetOk.textContent = cfg.confirmText || '确认';
      dom.sheetOk.className = 'btn ' + (cfg.danger ? 'btn--danger-solid' : 'btn--filled');
      if (cfg.input) {
        dom.sheetField.hidden = false;
        dom.sheetInput.type = cfg.input.type || 'text';
        dom.sheetInput.placeholder = cfg.input.placeholder || '';
        dom.sheetInput.value = cfg.input.value || '';
        dom.sheetEye.hidden = !cfg.input.eye;
        dom.sheetEye.dataset.shown = '0';
      } else {
        dom.sheetField.hidden = true;
      }
      dom.sheet.hidden = false;
      if (cfg.input) dom.sheetInput.focus();
      else dom.sheetOk.focus();
    });
  }

  function closeSheet(ok) {
    if (!dom.sheet || dom.sheet.hidden) return;
    dom.sheet.hidden = true;
    var ctx = sheetCtx;
    sheetCtx = null;
    if (!ctx) return;
    var value = ctx.hasInput ? dom.sheetInput.value : '';
    if (ctx.hasInput) dom.sheetInput.value = '';
    ctx.resolve({ ok: !!ok, value: value });
  }

  function openTokenSheet() {
    openSheet({
      title: '控制台访问码',
      message: '请输入手表端显示的 4 位数字访问码（用于 X-Console-Token 校验）。',
      confirmText: '应用并重连',
      input: { type: 'password', value: state.token || '', placeholder: '4 位数字访问码', eye: true }
    }).then(function (res) {
      if (!res.ok) return;
      state.token = String(res.value || '').trim();
      storeToken(state.token);
      state.tokenStatus = state.token ? 'unknown' : 'missing';
      state.ready = false;
      clearBanner('auth');
      paintTopbar();
      load({ silent: false });
    });
  }

  /* ---------------- 动作调用 ---------------- */
  async function runAction(row, btn, resultEl) {
    var name = row.actionName;

    async function execute() {
      btn.disabled = true;
      resultEl.dataset.tone = 'running';
      resultEl.textContent = '正在执行…';
      try {
        var res = await api('/api/action/' + encodeURIComponent(name), { method: 'POST', json: {}, timeout: 25000 });
        var text = res && res.result !== undefined && res.result !== null ? res.result : '已完成';
        if (typeof text !== 'string') text = JSON.stringify(text);
        resultEl.dataset.tone = 'ok';
        resultEl.textContent = text || '已完成';
        showToast('操作已完成');
        if (name === 'refresh-models') await load({ silent: true, keepPage: true });
      } catch (err) {
        resultEl.dataset.tone = 'bad';
        resultEl.textContent = errorText(err);
        if (err.kind === 'unauthorized') {
          state.tokenStatus = 'invalid';
          paintTopbar();
          setAuthBanner();
        }
      } finally {
        btn.disabled = false;
      }
    }

    if (row.danger) {
      var res = await openSheet({
        title: row.label,
        message: (row.hint || '') + '　确认后立即执行，无法撤销。',
        confirmText: row.actionLabel || '确认执行',
        danger: true
      });
      if (!res.ok) return;
    }
    execute();
  }

  /* ---------------- 初始加载 ---------------- */
  async function load(opts) {
    opts = opts || {};
    if (!opts.silent) setStatus('connecting');
    var st;
    try {
      st = await api('/api/state', { timeout: 8000 });
    } catch (err) {
      state.ready = false;
      if (err.kind === 'unauthorized') {
        state.tokenStatus = 'invalid';
        state.capabilities = {};
        state.runtime = {};
        paintTopbar();
        setAuthBanner();
        setStatus('error');
        clearBanner('net');
      } else if (err.kind === 'throttled') {
        state.tokenStatus = 'invalid';
        paintTopbar();
        setBanner('net', {
          tone: 'warn',
          title: '尝试次数过多',
          text: '连续输错访问码会临时锁定 60 秒，请稍后重试或点击顶部「访问码」修改。',
          actions: [{ label: '重试', run: function () { load({ silent: false }); } }]
        });
        setStatus('error');
        clearBanner('auth');
      } else {
        state.tokenStatus = state.token ? 'unknown' : 'missing';
        paintTopbar();
        setBanner('net', {
          tone: 'error',
          title: '无法连接控制台服务',
          text: errorText(err) + '　' + offlineHint(),
          actions: [{ label: '重试', run: function () { load({ silent: false }); } }]
        });
        setStatus('error');
      }
      if (!state.rendered) renderPage();
      syncAll();
      return;
    }

    clearBanner('net');
    clearBanner('auth');
    state.settings = st.settings && typeof st.settings === 'object' ? st.settings : {};
    if (pruneDrafts()) clearBanner('draft');
    draftBanner(Object.keys(drafts));
    state.capabilities = st.capabilities && typeof st.capabilities === 'object' ? st.capabilities : {};
    state.runtime = st.runtime && typeof st.runtime === 'object' ? st.runtime : {};
    state.ready = true;
    state.tokenStatus = 'ok';
    applyAccentPreset();
    setStatus('ok');
    if (opts.keepPage && state.rendered) syncAll();
    else renderPage();

    try {
      state.ping = await api('/api/ping', { timeout: 6000 });
      renderFoot();
    } catch (e) { /* ping 失败不影响主流程 */ }
  }

  /* ---------------- 启动引导 ---------------- */
  function boot() {
    dom.status = document.getElementById('status');
    dom.tbDevice = document.getElementById('tbDevice');
    dom.tbBackend = document.getElementById('tbBackend');
    dom.tbPort = document.getElementById('tbPort');
    dom.tbToken = document.getElementById('tbToken');
    dom.nav = document.getElementById('nav');
    dom.tabs = document.getElementById('tabs');
    dom.sidebarNote = document.getElementById('sidebarNote');
    dom.banners = document.getElementById('banners');
    dom.content = document.getElementById('content');
    dom.foot = document.getElementById('foot');
    dom.toast = document.getElementById('toast');
    dom.toastText = document.getElementById('toastText');
    dom.overlay = document.getElementById('overlay');
    dom.searchInput = document.getElementById('searchInput');
    dom.searchResults = document.getElementById('searchResults');
    dom.searchOpen = document.getElementById('searchOpen');
    dom.searchClose = document.getElementById('searchClose');
    dom.sheet = document.getElementById('sheet');
    dom.sheetTitle = document.getElementById('sheetTitle');
    dom.sheetMsg = document.getElementById('sheetMsg');
    dom.sheetField = document.getElementById('sheetField');
    dom.sheetInput = document.getElementById('sheetInput');
    dom.sheetEye = document.getElementById('sheetEye');
    dom.sheetCancel = document.getElementById('sheetCancel');
    dom.sheetOk = document.getElementById('sheetOk');

    if (!dom.content || !dom.nav) return;

    loadDrafts();
    paintSkin();
    var skinRaf = 0;
    function onViewport() {
      if (skinRaf) return;
      skinRaf = requestAnimationFrame(function () { skinRaf = 0; paintSkin(); });
    }
    window.addEventListener('resize', onViewport, { passive: true });
    window.addEventListener('orientationchange', onViewport, { passive: true });

    PAGES.forEach(function (p) {
      p.sections.forEach(function (sec) {
        sec.rows.forEach(function (row) {
          if (row.keys) row.keys.forEach(function (k) { FIELD_LABEL[k] = row.label; });
        });
      });
    });
    buildSearchIndex();

    initToken();
    setStatus('connecting');
    state.page = hashPage() || storedPage() || PAGES[0].id;
    if (!pageById(state.page)) state.page = PAGES[0].id;
    try { history.replaceState({ page: state.page }, '', '#/' + state.page); } catch (e) { /* 忽略 */ }

    renderNav();
    paintTopbar();
    renderFoot();
    renderSkeleton();

    window.addEventListener('popstate', function () {
      var id = hashPage() || storedPage() || PAGES[0].id;
      go(id, { keepUrl: true, force: true });
    });
    window.addEventListener('hashchange', function () {
      var id = hashPage();
      if (id && id !== state.page) go(id, { keepUrl: true });
    });

    dom.searchOpen.addEventListener('click', openSearch);
    dom.searchClose.addEventListener('click', closeSearch);
    dom.overlay.addEventListener('click', function (e) {
      if (e.target && e.target.hasAttribute && e.target.hasAttribute('data-search-close')) closeSearch();
    });
    dom.searchInput.addEventListener('input', function () {
      srSel = 0;
      renderResults(dom.searchInput.value);
    });
    dom.searchInput.addEventListener('keydown', function (e) {
      if (e.key === 'ArrowDown') { e.preventDefault(); moveSel(1); }
      else if (e.key === 'ArrowUp') { e.preventDefault(); moveSel(-1); }
      else if (e.key === 'Enter') {
        e.preventDefault();
        if (srHits[srSel]) jumpTo(srHits[srSel]);
      } else if (e.key === 'Escape') { e.preventDefault(); closeSearch(); }
    });

    dom.tbToken.addEventListener('click', openTokenSheet);
    dom.sheetCancel.addEventListener('click', function () { closeSheet(false); });
    dom.sheetOk.addEventListener('click', function () { closeSheet(true); });
    var backdrop = dom.sheet.querySelector('[data-sheet-close]');
    if (backdrop) backdrop.addEventListener('click', function () { closeSheet(false); });
    dom.sheetEye.addEventListener('click', function () {
      var shown = dom.sheetEye.dataset.shown === '1';
      dom.sheetEye.dataset.shown = shown ? '0' : '1';
      dom.sheetInput.type = shown ? 'password' : 'text';
    });
    dom.sheetInput.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') { e.preventDefault(); closeSheet(true); }
    });

    document.addEventListener('keydown', function (e) {
      var tag = (e.target && e.target.tagName || '').toLowerCase();
      var typing = tag === 'input' || tag === 'textarea' || tag === 'select' || (e.target && e.target.isContentEditable);
      if ((e.key === 'k' || e.key === 'K') && (e.metaKey || e.ctrlKey)) {
        e.preventDefault();
        openSearch();
        return;
      }
      if (e.key === '/' && !typing) {
        e.preventDefault();
        openSearch();
        return;
      }
      if (e.key === 'Escape') {
        if (!dom.overlay.hidden) { closeSearch(); return; }
        if (!dom.sheet.hidden) closeSheet(false);
      }
    });

    var reloadBtn = document.getElementById('reloadBtn');
    if (reloadBtn) reloadBtn.addEventListener('click', function () { load({ silent: false }); });
    window.addEventListener('online', function () { load({ silent: true }); });

    load({ silent: false });
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot);
  else boot();
})();
