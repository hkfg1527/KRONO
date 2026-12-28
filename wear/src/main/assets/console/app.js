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
  var TASK_REFRESH_MS = 15000;
  var CUSTOM_MODEL = '__custom__';
  var MODEL_FALLBACK = ['deepseek-chat', 'deepseek-reasoner'];
  var MAX_TOKEN_STEPS = [512, 1024, 2048, 4096, 8192];

  var SERVER_KEYS = [
    'baseUrl', 'apiKey', 'modelName', 'temperature', 'maxOutputTokens', 'customSystemPrompt',
    'securityMode', 'maxContextTurns', 'asrProvider', 'baiduApiKey', 'baiduSecretKey', 'asrEnabled',
    'toolDeviceStatusEnabled', 'toolVibrateEnabled', 'toolMatrixDensityEnabled', 'toolPowerModeEnabled',
    'toolWeatherEnabled', 'toolWebSearchEnabled', 'toolClockEnabled', 'toolCalendarEnabled', 'isMcpEnabled', 'mcpEndpoint', 'providerProfiles',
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
    'modelCallBudget', 'modelRepeatLimit', 'modelRunTimeoutSeconds', 'maxConcurrentTasks',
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
    'device', 'personal', 'plan', 'reminder', 'monitor', 'root_diagnose', 'time_calc', 'next_alarm', 'calendar_view',
    'memory_search', 'memory_update', 'memory_forget', 'web_fetch',
    'fs.read', 'fs.write', 'fs.edit', 'fs.grep', 'fs.glob', 'fs_copy', 'fs_append', 'fs_compare', 'fs_inspect',
    'get_device_status', 'vibrate_device', 'adjust_matrix_density', 'set_system_power_mode',
    'query_time_weather', 'web_search', 'provider_web_search', 'set_alarm', 'start_timer',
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
    tasks: '<svg viewBox="0 0 24 24" ' + SVG + ' aria-hidden="true"><rect x="5" y="4.5" width="14" height="16" rx="3"/><path d="M9 4.5V3.6h6v.9M8.5 10h7M8.5 14h7M8.5 17h4"/></svg>',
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
  var disposePage = null;
  var resumeTaskSync = null;
  var taskAutoRefresh = true;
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
    var preset = (state.settings && state.settings.accentPreset) || drafts.accentPreset || 'MONO';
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
    if (err.kind === 'forbidden') return '请求来源被拒绝（403）';
    if (err.kind === 'throttled') return '尝试次数过多（429）';
    if (err.kind === 'network') return err.message || '网络不可用';
    if (err.kind === 'parse') return '服务端响应不是合法 JSON';
    if (err.kind === 'api' && err.data) {
      var e = err.data.error;
      if (e === 'bad_type') return '字段「' + (FIELD_LABEL[err.data.field] || err.data.field) + '」类型不符（bad_type）';
      if (e === 'unauthorized') return '访问码无效或缺失（401）';
      if (e === 'forbidden_origin') return '请求来源被拒绝（403）';
      if (e === 'too_many_attempts') return '尝试次数过多（429）';
      if (e === 'idempotency_conflict') return '请求 ID 与已有内容冲突（409）';
      if (e === 'idempotency_in_progress') return '相同请求正在处理中，请稍候（409）';
      if (e === 'approval_mismatch') return '审批请求已变更，请刷新后重试（409）';
      if (e === 'approval_not_found') return '当前没有待审批请求（409）';
      if (e === 'approval_not_rememberable') return '该操作不允许记住放行（409）';
      if (e === 'task_rejected') return '当前无法启动任务（可能有任务正在运行或状态不可写）';
      if (e === 'session_not_found') return '未找到对应会话（404）';
      if (e === 'runtime_unavailable') return '手表运行时暂不可用（503）';
      if (e === 'evidence_unavailable') return '运行证据服务暂不可用（503）';
      if (e === 'reminders_unavailable') return '手表提醒服务暂不可用（503）';
      if (e === 'reconciliation_required') return '存在未确认的提醒对账回执，请先检查后再操作（409）';
      if (e === 'invalid_title') return '提醒标题须为 1 至 120 字';
      if (e === 'invalid_zone') return '时区无效';
      if (e === 'invalid_repeat') return '重复规则无效，仅支持 once / daily / weekdays / weekly';
      if (e === 'past_due_time') return '提醒时间必须晚于当前时刻';
      if (e === 'reminder_limit') return '待触发提醒已达上限，请先清理（409）';
      if (e === 'invalid_state') return '当前提醒状态不允许该操作（409）';
      if (e === 'invalid_snooze') return '稍后时间须在 1 至 1440 分钟之间';
      if (e === 'storage_unavailable') return '存储暂不可用（503）';
      if (e === 'lists_unavailable') return '清单存储服务暂不可用（503）';
      if (e === 'list_limit') return '清单已满 100 条，请先清理旧记录（409）';
      if (e === 'list_mismatch') return '条目不属于指定清单（409）';
      if (e === 'unsupported') return '当前服务不支持该操作（409）';
      if (e === 'review_unavailable') return '多模型评审暂不可用（503）';
      if (e === 'scripts_unavailable' || e === 'workspace_unavailable') return '工作区脚本服务暂不可用（503）';
      if (e === 'busy') return '当前会话正忙，请稍后重试（409）';
      if (e === 'refused') return '评审配置已变更或不符合当前活跃档案，请刷新后重试（409）';
      if (e === 'digest_mismatch') return '脚本摘要与登记记录不一致，已拒绝执行（409）';
      if (e === 'path_outside_workspace') return '脚本路径超出 workspace/scripts/ 范围（409）';
      if (e === 'registry_limit_reached') return '已登记脚本数量已达上限（409）';
      if (e === 'registry_corrupted') return '脚本注册表损坏（409）';
      if (e === 'script_missing') return '脚本文件不存在（404）';
      if (e === 'invalid_id') return '脚本 ID 须匹配 ^[a-z][a-z0-9_-]{1,39}$';
      if (e === 'invalid_path') return '脚本路径无效，须位于 scripts/ 目录内';
      if (e === 'invalid_timeout') return '脚本超时须在 500 至 30000 ms 之间';
      if (e === 'invalid_description') return '脚本描述无效或超过长度上限';
      if (e === 'invalid_schema') return '脚本参数模式无效';
      if (e === 'unknown_arg') return '存在未在参数模式中声明的参数';
      if (e === 'missing_arg') return '缺少必填脚本参数';
      if (e === 'invalid_arg_type' || e === 'invalid_arg_value' || e === 'arg_too_long' || e === 'arg_out_of_range') return '脚本参数类型或范围无效';
      if (e === 'launch_failed') return '脚本进程启动失败（503）';
      if (e === 'not_found') return '未找到对应记录（404）';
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
    var controller = opts.controller || (typeof AbortController === 'function' ? new AbortController() : null);
    var timedOut = false;
    var timer = controller ? setTimeout(function () {
      timedOut = true;
      controller.abort();
    }, opts.timeout || 9000) : 0;
    var res;
    var raw = '';
    try {
      res = await fetch(path, {
        method: opts.method || 'GET',
        headers: headers,
        body: body,
        cache: 'no-store',
        credentials: 'same-origin',
        signal: controller ? controller.signal : undefined
      });
      try {
        raw = await res.text();
      } catch (e2) {
        if (timedOut || (e2 && e2.name === 'AbortError') || (controller && controller.signal && controller.signal.aborted)) {
          throw e2;
        }
        raw = '';
      }
    } catch (e) {
      throw ApiError('network', (timedOut || (e && e.name === 'AbortError')) ? '请求超时，服务无响应' : '无法连接控制台服务');
    } finally {
      clearTimeout(timer);
    }
    var data = null;
    if (raw) { try { data = JSON.parse(raw); } catch (e3) { data = null; } }

    if (res.status === 401) throw ApiError('unauthorized', '访问码无效或缺失', { status: 401, data: data });
    if (res.status === 403) throw ApiError('forbidden', '请求来源被拒绝', { status: 403, data: data });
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

  /* ---------------- 专用面板：提醒管理 (/api/reminders) ---------------- */
  function renderReminderManagerRow(row) {
    var el = rowShell(row, 'row--block');
    var readinessBox = h('div', { class: 'banner reminder-readiness', role: 'status' });
    var agendaSearch = h('input', {
      type: 'search', class: 'input input--sm agenda-search', placeholder: '搜索提醒标题',
      'aria-label': '搜索提醒标题', autocomplete: 'off', maxlength: '120', oninput: paintItems
    });
    var agendaFilter = h('select', { class: 'input input--sm agenda-filter', 'aria-label': '筛选日程', onchange: paintItems }, [
      h('option', { value: '', text: '全部提醒' }),
      h('option', { value: 'today', text: '今天待触发（本地）' }),
      h('option', { value: 'risk', text: '待触发 · 未保障' }),
      h('option', { value: 'paused', text: '已暂停' }),
      h('option', { value: 'missed', text: '已错过（历史）' })
    ]);
    var agendaCount = h('span', { class: 'badge agenda-count', role: 'status' });
    function isPaused(item) {
      return item.paused === true || item.status === 'paused' || item.delivery_mode === 'paused';
    }
    var historyToggle = h('input', { class: 'reminder-history-toggle', type: 'checkbox' });
    var historyLabel = h('label', { class: 'reminder-history-label' }, [
      historyToggle,
      h('span', { text: ' 显示历史记录' })
    ]);
    var reloadBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm reminder-refresh-btn', text: '刷新列表' });

    var titleInp = h('input', {
      class: 'input input--sm reminder-title-input', type: 'text', maxlength: '120',
      placeholder: '提醒内容（1–120 字）', 'aria-label': '提醒内容'
    });
    var minsInp = h('input', {
      class: 'input input--sm reminder-minutes-input', type: 'number', min: '1', step: '1', value: '15',
      placeholder: '几分钟后', 'aria-label': '几分钟后'
    });
    var dtInp = h('input', {
      class: 'input input--sm reminder-datetime-input', type: 'datetime-local',
      'aria-label': '指定时间（可选）'
    });
    var repeatSel = h('select', {
      class: 'input input--sm reminder-repeat-select', 'aria-label': '重复规则'
    }, [
      h('option', { value: 'once', text: '单次 (once)' }),
      h('option', { value: 'daily', text: '每天 (daily)' }),
      h('option', { value: 'weekdays', text: '工作日 (weekdays)' }),
      h('option', { value: 'weekly', text: '每周 (weekly)' })
    ]);
    repeatSel.value = 'once';
    var addBtn = h('button', { type: 'button', class: 'btn btn--filled btn--sm reminder-add-btn', text: '添加提醒' });

    var listBox = h('div', { class: 'list reminder-list' });
    var statusEl = h('div', { class: 'action-result reminder-status', role: 'status' });
    var items = [];
    var readiness = null;
    var reconciliationCount = null;
    var includeHistory = false;
    var loadedOnce = false;

    function detectZone() {
      try {
        if (typeof Intl === 'object' && Intl.DateTimeFormat) {
          return Intl.DateTimeFormat().resolvedOptions().timeZone || '';
        }
      } catch (e) { /* 忽略环境不支持 */ }
      return '';
    }

    function statusLabel(raw) {
      if (raw === 'scheduled') return '待触发';
      if (raw === 'paused') return '已暂停';
      if (raw === 'fired') return '已触发';
      if (raw === 'cancelled') return '已取消';
      if (raw === 'missed') return '已错过';
      if (raw === 'missed_no_permission') return '缺权限未送达';
      return String(raw || 'unknown');
    }

    function repeatLabel(raw) {
      var v = String(raw || 'once').toLowerCase();
      if (v === 'daily') return '每天';
      if (v === 'weekdays') return '工作日';
      if (v === 'weekly') return '每周';
      return '单次';
    }

    function deliveryTone(mode, guaranteed) {
      if (guaranteed === true && mode === 'exact') return 'ok';
      if (mode === 'notification_permission_denied' || mode === 'unscheduled') return 'bad';
      return 'warn';
    }

    function paintReadiness() {
      readinessBox.textContent = '';
      if (!readiness) {
        readinessBox.className = 'banner reminder-readiness';
        readinessBox.appendChild(h('div', { class: 'banner-body' }, [
          h('b', { text: '提醒就绪状态' }),
          h('span', { text: '尚未获取设备通知与闹钟权限状态。' })
        ]));
        return;
      }
      var notifOk = readiness.notificationsReady === true && readiness.postNotificationsGranted !== false;
      var exactOk = readiness.exactAlarmAllowed === true;
      var reconNum = typeof reconciliationCount === 'number' ? reconciliationCount : null;
      var degraded = !notifOk || !exactOk || (reconNum !== null && reconNum > 0);
      readinessBox.className = 'banner reminder-readiness' + (degraded ? ' banner--warn' : '');
      var notifText = notifOk ? '通知已就绪' : '通知未授权 / 未就绪';
      var chanText = '渠道重要性：' + String(readiness.channelImportance || (readiness.channelExists ? 'unknown' : 'missing'));
      var exactText = exactOk ? '精确闹钟：已允许' : '精确闹钟：非精确 / 受限';
      var reconText = reconNum === null ? '待对账回执：不可用' : ('待对账回执：' + String(reconNum));
      readinessBox.appendChild(h('div', { class: 'banner-body' }, [
        h('b', { text: notifText }),
        h('span', { text: chanText + ' · ' + exactText + ' · ' + reconText })
      ]));
    }

    var agendaRevision = 0;
    async function fetchReminders() {
      var revision = ++agendaRevision;
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在加载提醒…';
      try {
        var path = includeHistory ? '/api/reminders?includeHistory=true' : '/api/reminders';
        var res = await api(path);
        if (revision !== agendaRevision) return;
        items = Array.isArray(res.items) ? res.items : [];
        readiness = res.readiness && typeof res.readiness === 'object' ? res.readiness : null;
        if (typeof res.reconciliationCount === 'number') reconciliationCount = res.reconciliationCount;
        else if (typeof res.reconciliation_count === 'number') reconciliationCount = res.reconciliation_count;
        else reconciliationCount = null;
        paintReadiness();
        paintItems();
        statusEl.dataset.tone = 'ok';
        statusEl.textContent = '共 ' + items.length + ' 条提醒';
      } catch (err) {
        if (revision !== agendaRevision) return;
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '加载失败：' + errorText(err);
      }
    }

    async function addReminder() {
      var title = titleInp.value.trim();
      if (!title || title.length > 120) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '提醒内容须为 1 至 120 字';
        return;
      }
      var dueAtMs = 0;
      var rawDt = dtInp.value.trim();
      if (rawDt) {
        var parsedDt = new Date(rawDt).getTime();
        if (!isFinite(parsedDt) || parsedDt <= Date.now()) {
          statusEl.dataset.tone = 'bad';
          statusEl.textContent = '指定时间必须是未来的有效日期时间';
          return;
        }
        dueAtMs = Math.round(parsedDt);
      } else {
        var mins = Number(minsInp.value.trim());
        if (!isFinite(mins) || mins < 1) {
          statusEl.dataset.tone = 'bad';
          statusEl.textContent = '请输入至少 1 分钟的正数延时';
          return;
        }
        dueAtMs = Date.now() + Math.round(mins * 60000);
      }
      var body = { title: title, dueAtMs: dueAtMs, repeat: repeatSel.value || 'once' };
      var zoneId = detectZone();
      if (zoneId) body.zoneId = zoneId;
      addBtn.disabled = true;
      try {
        await api('/api/reminders', { method: 'POST', json: body });
        titleInp.value = '';
        dtInp.value = '';
        repeatSel.value = 'once';
        showToast('已创建提醒');
        await fetchReminders();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      } finally {
        addBtn.disabled = false;
      }
    }

    async function pauseReminder(id) {
      try {
        await api('/api/reminders/pause', { method: 'POST', json: { id: id } });
        showToast('已暂停提醒');
        await fetchReminders();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      }
    }

    async function resumeReminder(id) {
      try {
        await api('/api/reminders/resume', { method: 'POST', json: { id: id } });
        showToast('已恢复提醒');
        await fetchReminders();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      }
    }

    async function cancelReminder(id) {
      try {
        await api('/api/reminders/cancel', { method: 'POST', json: { id: id } });
        showToast('已取消提醒');
        await fetchReminders();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      }
    }

    async function snoozeReminder(id, minutes) {
      var mins = Number(minutes);
      if (!isFinite(mins) || Math.floor(mins) !== mins || mins < 1 || mins > 1440) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '稍后分钟数须为 1 至 1440 的整数';
        return;
      }
      try {
        await api('/api/reminders/snooze', { method: 'POST', json: { id: id, delayMs: mins * 60000 } });
        showToast('已延后 ' + mins + ' 分钟');
        await fetchReminders();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      }
    }

    function paintItems() {
      listBox.textContent = '';
      var needle = agendaSearch.value.trim().toLowerCase();
      var today = new Date().toDateString();
      var visible = items.filter(function (item) {
        if (!item || String(item.title || '').toLowerCase().indexOf(needle) < 0) return false;
        var active = item.status === 'scheduled' && !isPaused(item);
        switch (agendaFilter.value) {
          case 'today': return active && new Date(Number(item.due_at_ms)).toDateString() === today;
          case 'risk': return active && item.delivery_guaranteed !== true;
          case 'paused': return isPaused(item);
          case 'missed': return item.status === 'missed' || item.status === 'missed_no_permission';
          default: return true;
        }
      });
      agendaCount.textContent = visible.length + ' / ' + items.length;
      if (!visible.length) {
        var empty = agendaFilter.value === 'missed' && !includeHistory ? '请勾选显示历史记录以查看错过的提醒。'
          : (needle || agendaFilter.value ? '没有匹配的提醒。' : (includeHistory ? '暂无提醒记录。' : '暂无待触发提醒。'));
        listBox.appendChild(h('p', { class: 'list-empty', text: empty }));
        return;
      }
      visible.forEach(function (item) {
        var id = String(item.id || '');
        var rawStatus = String(item.status || 'unknown');
        var mode = String(item.delivery_mode || 'unscheduled');
        var paused = isPaused(item);
        var repeat = String(item.repeat || 'once').toLowerCase();
        var guaranteed = item.delivery_guaranteed === true;
        var dueText = item.due_local ? String(item.due_local) : (item.due_at_ms ? String(item.due_at_ms) : '—');
        var zoneText = String(item.zone_id || item.zone || '');
        var actions = h('div', { class: 'banner-actions' });

        if (rawStatus === 'scheduled' || rawStatus === 'paused') {
          if (paused) {
            var resumeBtn = h('button', { type: 'button', class: 'btn btn--tonal btn--sm reminder-resume-btn', text: '恢复' });
            resumeBtn.addEventListener('click', function () { resumeReminder(id); });
            actions.appendChild(resumeBtn);
          } else {
            var pauseBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm reminder-pause-btn', text: '暂停' });
            pauseBtn.addEventListener('click', function () { pauseReminder(id); });
            actions.appendChild(pauseBtn);
          }
          var cancelBtn = h('button', { type: 'button', class: 'btn btn--danger btn--sm reminder-cancel-btn', text: '取消' });
          cancelBtn.addEventListener('click', function () { cancelReminder(id); });
          actions.appendChild(cancelBtn);
        } else if (rawStatus === 'fired' || rawStatus === 'missed') {
          var snooze5 = h('button', { type: 'button', class: 'btn btn--tonal btn--sm reminder-snooze-5', text: '稍后 5 分钟' });
          var snooze15 = h('button', { type: 'button', class: 'btn btn--tonal btn--sm reminder-snooze-15', text: '稍后 15 分钟' });
          var customInp = h('input', {
            class: 'input input--sm reminder-snooze-custom-input', type: 'number', min: '1', max: '1440', step: '1', value: '10',
            'aria-label': '自定义稍后分钟数（1–1440）'
          });
          var customBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm reminder-snooze-custom-btn', text: '稍后' });
          snooze5.addEventListener('click', function () { snoozeReminder(id, 5); });
          snooze15.addEventListener('click', function () { snoozeReminder(id, 15); });
          customBtn.addEventListener('click', function () { snoozeReminder(id, customInp.value.trim()); });
          actions.appendChild(snooze5);
          actions.appendChild(snooze15);
          actions.appendChild(customInp);
          actions.appendChild(customBtn);
        }

        actions.appendChild(h('button', {
          type: 'button', class: 'btn btn--tonal btn--sm reminder-reuse', text: '复用为新提醒',
          onclick: function () {
            if (addBtn.disabled) return;
            if ((titleInp.value || dtInp.value || (minsInp.value && minsInp.value !== '15') || repeatSel.value !== 'once') && !window.confirm('替换当前未提交的提醒草稿？')) return;
            titleInp.value = String(item.title || '');
            repeatSel.value = ['daily', 'weekdays', 'weekly'].indexOf(repeat) >= 0 ? repeat : 'once';
            dtInp.value = '';
            minsInp.value = '';
            statusEl.dataset.tone = 'ok';
            statusEl.textContent = '已复制提醒内容与重复规则，请重新指定时间后添加。';
            if (typeof minsInp.focus === 'function') minsInp.focus();
          }
        }));
        var badgeNodes = [
          h('span', { class: 'badge reminder-status-badge', text: paused ? '已暂停' : statusLabel(rawStatus) }),
          h('span', {
            class: 'badge reminder-repeat-badge',
            dataset: { repeat: repeat },
            text: repeatLabel(repeat)
          })
        ];
        if (paused) {
          badgeNodes.push(h('span', { class: 'badge reminder-paused-badge', dataset: { tone: 'warn' }, text: '已暂停' }));
        }
        badgeNodes.push(
          h('span', {
            class: 'badge reminder-mode-badge',
            dataset: { tone: deliveryTone(mode, guaranteed) },
            text: mode
          }),
          h('span', {
            class: 'badge reminder-guaranteed-badge',
            text: guaranteed ? '精确保障' : '非精确/未保障'
          })
        );
        var badges = h('div', { class: 'banner-actions reminder-badges' }, badgeNodes);

        listBox.appendChild(h('div', { class: 'memory-item reminder-item' }, [
          h('div', { class: 'memory-meta' }, [
            h('b', { class: 'reminder-title', text: String(item.title || '') }),
            actions
          ]),
          badges,
          h('div', { class: 'row-hint reminder-meta', text: '时间：' + dueText + (zoneText ? ' · ' + zoneText : '') + (item.revision ? ' · rev ' + String(item.revision) : '') })
        ]));
      });
    }

    historyToggle.addEventListener('change', function () {
      includeHistory = !!historyToggle.checked;
      fetchReminders();
    });
    addBtn.addEventListener('click', addReminder);
    reloadBtn.addEventListener('click', fetchReminders);

    el.appendChild(h('div', { class: 'row-control' }, [
      readinessBox,
      h('div', { class: 'field' }, [historyLabel, reloadBtn]),
      h('div', { class: 'field' }, [titleInp, minsInp, dtInp, repeatSel, addBtn]),
      h('div', { class: 'banner-actions agenda-controls' }, [agendaSearch, agendaFilter, agendaCount]),
      listBox,
      statusEl
    ]));

    paintReadiness();
    paintItems();
    registry.push({
      sync: function () {
        if (state.ready && !loadedOnce) {
          loadedOnce = true;
          fetchReminders();
        }
      }
    });
    return el;
  }

  /* ---------------- 专用面板：清单与计划 (/api/lists) ---------------- */
  function renderListsManagerRow(row) {
    var el = rowShell(row, 'row--block');
    var personalBtn = h('button', { type: 'button', class: 'btn btn--filled btn--sm lists-store-personal', text: '个人清单' });
    var planBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm lists-store-plan', text: '计划清单' });
    var bucketSel = h('select', { class: 'input input--sm lists-bucket-select', 'aria-label': '清单分类' }, [
      h('option', { value: '', text: '全部分类' }),
      h('option', { value: 'todo', text: '待办 (todo)' }),
      h('option', { value: 'shopping', text: '购物 (shopping)' }),
      h('option', { value: 'notes', text: '笔记 (notes)' }),
      h('option', { value: 'expenses', text: '记账 (expenses)' })
    ]);
    var summaryBox = h('div', { class: 'banner lists-summary', role: 'status' });
    var searchInp = h('input', {
      class: 'input input--sm lists-search-input', type: 'text', maxlength: '120',
      placeholder: '搜索内容…', 'aria-label': '搜索清单'
    });
    var doneToggle = h('input', { class: 'lists-include-done-toggle', type: 'checkbox' });
    doneToggle.checked = true;
    var doneLabel = h('label', { class: 'lists-include-done-label' }, [
      doneToggle,
      h('span', { text: ' 显示已完成' })
    ]);
    var searchBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm lists-search-btn', text: '搜索' });
    var reloadBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm lists-refresh-btn', text: '刷新' });
    var mergeBtn = h('button', { type: 'button', class: 'btn btn--tonal btn--sm lists-merge-btn', text: '合并重复项' });

    var addInp = h('input', {
      class: 'input input--sm lists-add-input', type: 'text', maxlength: '240',
      placeholder: '新增条目（1–240 字）', 'aria-label': '新增清单条目'
    });
    var amountInp = h('input', {
      class: 'input input--sm lists-amount-input', type: 'text',
      placeholder: '金额（如 12.50）', 'aria-label': '记账金额'
    });
    var addBtn = h('button', { type: 'button', class: 'btn btn--filled btn--sm lists-add-btn', text: '添加' });

    var reportBtn = h('button', {
      type: 'button', class: 'btn btn--tonal btn--sm expenses-report-btn', text: '分析匹配支出', onclick: expenseReport
    });
    var report = h('div', { class: 'expenses-report', role: 'status' });
    var listRevision = 0;
    var listBox = h('div', { class: 'list lists-items' });
    var prevBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm lists-prev-btn', text: '上一页' });
    var nextBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm lists-next-btn', text: '下一页' });
    var pagerBox = h('div', { class: 'banner-actions lists-pager' }, [prevBtn, nextBtn]);
    var statusEl = h('div', { class: 'action-result lists-status', role: 'status' });

    var currentStore = 'personal';
    var currentList = '';
    var includeDone = true;
    var queryText = '';
    var offset = 0;
    var summary = { total_count: 0, open_count: 0, done_count: 0, duplicate_group_count: 0 };
    var items = [];
    var matchedCount = 0;
    var loadedOnce = false;

    function paintStoreControls() {
      var isPersonal = currentStore === 'personal';
      personalBtn.className = 'btn btn--sm lists-store-personal ' + (isPersonal ? 'btn--filled' : 'btn--outlined');
      planBtn.className = 'btn btn--sm lists-store-plan ' + (!isPersonal ? 'btn--filled' : 'btn--outlined');
      bucketSel.disabled = !isPersonal;
      bucketSel.hidden = !isPersonal;
      var showAmount = isPersonal && currentList === 'expenses';
      amountInp.disabled = !showAmount;
      amountInp.hidden = !showAmount;
      reportBtn.hidden = !showAmount;
    }

    function paintSummary() {
      summaryBox.textContent = '';
      var total = Number(summary.total_count || 0);
      var open = Number(summary.open_count || 0);
      var done = Number(summary.done_count || 0);
      var dups = Number(summary.duplicate_group_count || 0);
      summaryBox.className = 'banner lists-summary' + (dups > 0 ? ' banner--warn' : '');
      summaryBox.appendChild(h('div', { class: 'banner-body' }, [
        h('b', { text: currentStore === 'plan' ? '计划清单汇总' : ('个人清单汇总' + (currentList ? ' · ' + currentList : '')) }),
        h('span', { text: '总计 ' + String(total) + ' · 未完成 ' + String(open) + ' · 已完成 ' + String(done) + ' · 重复组 ' + String(dups) })
      ]));
    }

    function paintPager() {
      pagerBox.hidden = matchedCount <= 10 && offset === 0;
      prevBtn.disabled = offset <= 0;
      nextBtn.disabled = offset + 10 >= matchedCount;
    }

    function paintItems() {
      listBox.textContent = '';
      if (!items.length) {
        listBox.appendChild(h('p', { class: 'list-empty', text: '暂无清单条目。' }));
        paintPager();
        return;
      }
      items.forEach(function (item) {
        var id = String(item.id || '');
        var done = item.done === true;
        var bucket = String(item.list || (currentStore === 'plan' ? 'plan' : 'todo'));
        var actions = h('div', { class: 'banner-actions' });
        var toggleBtn = h('button', {
          type: 'button',
          class: 'btn btn--sm ' + (done ? 'btn--outlined lists-reopen-btn' : 'btn--tonal lists-complete-btn'),
          text: done ? '重开' : '完成'
        });
        toggleBtn.addEventListener('click', function () {
          mutateList(done ? 'reopen' : 'complete', { id: id }, done ? '已重开条目' : '已完成条目');
        });
        var removeBtn = h('button', { type: 'button', class: 'btn btn--danger btn--sm lists-remove-btn', text: '删除' });
        removeBtn.addEventListener('click', function () {
          mutateList('remove', { id: id }, '已删除条目');
        });
        actions.appendChild(toggleBtn);
        actions.appendChild(removeBtn);

        var badges = [
          h('span', { class: 'badge lists-item-bucket', text: bucket }),
          h('span', { class: 'badge lists-item-status', text: done ? '已完成' : '待办' })
        ];
        if (item.amount !== undefined && item.amount !== null && String(item.amount) !== '') {
          badges.push(h('span', { class: 'badge lists-item-amount', text: '¥' + String(item.amount) }));
        }

        listBox.appendChild(h('div', { class: 'memory-item lists-item' }, [
          h('div', { class: 'memory-meta' }, [
            h('b', { class: 'lists-item-text', text: String(item.text || '') }),
            actions
          ]),
          h('div', { class: 'banner-actions lists-item-badges' }, badges)
        ]));
      });
      paintPager();
    }

    function listUrl(start) {
      var params = ['store=' + encodeURIComponent(currentStore), 'include_done=' + (includeDone ? 'true' : 'false')];
      if (currentStore === 'personal' && currentList) params.push('list=' + encodeURIComponent(currentList));
      if (queryText) params.push('query=' + encodeURIComponent(queryText));
      if (start > 0) params.push('offset=' + String(start));
      return '/api/lists?' + params.join('&');
    }

    // Read only on demand. PocketLists limits one store to 100 entries and a page to 10.
    async function expenseReport() {
      if (reportBtn.disabled || currentStore !== 'personal' || currentList !== 'expenses') return;
      var revision = listRevision;
      reportBtn.disabled = true;
      report.textContent = '正在核对各页支出…';
      var seen = new Set(), count = null, sum = 0, peak = 0;
      var months = new Map();
      try {
        do {
          var page = await api(listUrl(seen.size));
          if (revision !== listRevision || !report.isConnected) return;
          if (count === null) count = page.matched_count;
          if (!Number.isInteger(count) || count > 100 || count < 0 || count !== page.matched_count ||
              !Array.isArray(page.items) || page.items.length !== Math.min(10, count - seen.size)) {
            throw new Error('分页数量变化，请刷新重试');
          }
          page.items.forEach(function (item) {
            if (!item.id || seen.has(item.id) || item.list !== 'expenses' || !/^\d{1,8}(\.\d{1,2})?$/.test(item.amount)) {
              throw new Error('记录重复或金额无效，请刷新重试');
            }
            seen.add(item.id);
            var cents = Math.round(Number(item.amount) * 100);
            sum += cents;
            peak = Math.max(peak, cents);
            var date = new Date(Number(item.created_ms));
            var month = item.created_ms && isFinite(date.getTime())
              ? date.getFullYear() + '-' + String(date.getMonth() + 1).padStart(2, '0') : '时间未知';
            months.set(month, (months.get(month) || 0) + cents);
          });
        } while (seen.size < count);
        report.textContent = '';
        if (!count) { report.textContent = '无匹配支出。'; return; }
        function money(cents) { return '¥' + (cents / 100).toFixed(2); }
        report.appendChild(h('div', { class: 'insight-metrics' }, [
          ['总支出', money(sum)], ['笔数', count], ['平均每笔', money(Math.round(sum / count))], ['最大单笔', money(peak)]
        ].map(function (pair) {
          return h('div', { class: 'insight-total' }, [h('span', { text: pair[0] }), h('strong', { text: pair[1] })]);
        })));
        report.appendChild(h('div', { class: 'row-hint', text: '按本地记账月份 · 当前筛选的全部匹配项' }));
        Array.from(months.keys()).sort().reverse().forEach(function (month) {
          report.appendChild(h('div', { class: 'expense-month' }, [
            h('span', { text: month }),
            h('meter', { min: 0, max: sum || 1, value: months.get(month), 'aria-label': month + ' 支出占比' }),
            h('strong', { text: money(months.get(month)) })
          ]));
        });
      } catch (err) {
        if (revision === listRevision) report.textContent = '统计中止 · ' + errorText(err);
      } finally {
        if (revision === listRevision) reportBtn.disabled = false;
      }
    }

    async function fetchLists() {
      var revision = ++listRevision;
      reportBtn.disabled = false;
      report.textContent = '';
      listBox.textContent = '';
      summaryBox.textContent = '';
      pagerBox.hidden = true;
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在加载清单…';
      try {
        var res = await api(listUrl(offset));
        if (revision !== listRevision) return;
        if (offset && Number.isInteger(res.matched_count) && offset >= res.matched_count) {
          offset = Math.max(0, Math.floor((res.matched_count - 1) / 10) * 10);
          return fetchLists();
        }
        summary = res.summary && typeof res.summary === 'object'
          ? res.summary
          : { total_count: 0, open_count: 0, done_count: 0, duplicate_group_count: 0 };
        items = Array.isArray(res.items) ? res.items : [];
        matchedCount = typeof res.matched_count === 'number' ? res.matched_count : items.length;
        paintSummary();
        paintItems();
        statusEl.dataset.tone = 'ok';
        statusEl.textContent = '匹配 ' + String(matchedCount) + ' 条';
      } catch (err) {
        if (revision !== listRevision) return;
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '加载失败：' + errorText(err);
      }
    }

    async function mutateList(action, extra, okMsg) {
      var body = { store: currentStore, action: action };
      if (currentStore === 'personal' && currentList) body.list = currentList;
      if (extra) {
        for (var k in extra) {
          if (Object.prototype.hasOwnProperty.call(extra, k)) body[k] = extra[k];
        }
      }
      try {
        var res = await api('/api/lists', { method: 'POST', json: body });
        if (action === 'merge_duplicates') {
          var merged = Number(res.merged_count || 0);
          showToast('已合并 ' + String(merged) + ' 条重复项');
        } else {
          showToast(okMsg);
        }
        await fetchLists();
        return true;
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
        return false;
      }
    }

    async function addItem() {
      var text = addInp.value.trim();
      if (!text || text.length > 240) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '条目内容须为 1 至 240 字';
        return;
      }
      var extra = { text: text };
      if (currentStore === 'personal' && currentList === 'expenses') {
        var amt = amountInp.value.trim();
        if (!/^[0-9]{1,8}(\.[0-9]{1,2})?$/.test(amt) || !(Number(amt) > 0)) {
          statusEl.dataset.tone = 'bad';
          statusEl.textContent = '请输入正数金额，最多两位小数';
          return;
        }
        extra.amount = amt;
      }
      addBtn.disabled = true;
      try {
        var ok = await mutateList('add', extra, '已添加条目');
        if (ok) {
          addInp.value = '';
          amountInp.value = '';
        }
      } finally {
        addBtn.disabled = false;
      }
    }

    personalBtn.addEventListener('click', function () {
      if (currentStore === 'personal') return;
      currentStore = 'personal';
      offset = 0;
      paintStoreControls();
      fetchLists();
    });
    planBtn.addEventListener('click', function () {
      if (currentStore === 'plan') return;
      currentStore = 'plan';
      currentList = '';
      bucketSel.value = '';
      offset = 0;
      paintStoreControls();
      fetchLists();
    });
    bucketSel.addEventListener('change', function () {
      currentList = bucketSel.value || '';
      offset = 0;
      paintStoreControls();
      fetchLists();
    });
    doneToggle.addEventListener('change', function () {
      includeDone = !!doneToggle.checked;
      offset = 0;
      fetchLists();
    });
    searchBtn.addEventListener('click', function () {
      queryText = searchInp.value.trim();
      offset = 0;
      fetchLists();
    });
    reloadBtn.addEventListener('click', fetchLists);
    mergeBtn.addEventListener('click', function () {
      mutateList('merge_duplicates', null, '已合并重复项');
    });
    addBtn.addEventListener('click', addItem);
    prevBtn.addEventListener('click', function () {
      offset = Math.max(0, offset - 10);
      fetchLists();
    });
    nextBtn.addEventListener('click', function () {
      if (offset + 10 < matchedCount) {
        offset += 10;
        fetchLists();
      }
    });

    el.appendChild(h('div', { class: 'row-control' }, [
      h('div', { class: 'banner-actions' }, [personalBtn, planBtn, bucketSel, reportBtn]),
      summaryBox,
      h('div', { class: 'field' }, [searchInp, doneLabel, searchBtn, reloadBtn, mergeBtn]),
      report,
      h('div', { class: 'field' }, [addInp, amountInp, addBtn]),
      listBox,
      pagerBox,
      statusEl
    ]));

    paintStoreControls();
    paintSummary();
    paintItems();
    registry.push({
      sync: function () {
        if (state.ready && !loadedOnce) {
          loadedOnce = true;
          fetchLists();
        }
      }
    });
    return el;
  }

  /* ---------------- 专用面板：多模型交叉评审 (/api/review) ---------------- */
  function renderModelReviewManagerRow(row) {
    var el = rowShell(row, 'row--block');
    var infoEl = h('div', { class: 'row-hint review-info', text: '正在读取可用 HTTPS 供应商档案…' });
    var firstSel = h('select', { class: 'input input--sm review-first-select', 'aria-label': '评审模型 A' });
    var secondSel = h('select', { class: 'input input--sm review-second-select', 'aria-label': '评审模型 B' });
    var synthToggle = h('input', { class: 'review-synth-toggle', type: 'checkbox' });
    var synthLabelText = h('span', { text: ' 启用主模型综合（仅使用当前活跃档案）' });
    var synthLabel = h('label', { class: 'review-synth-label' }, [synthToggle, synthLabelText]);
    var roundsSel = h('select', { class: 'input input--sm review-rounds-select', 'aria-label': '评审轮数' }, [
      h('option', { value: '1', text: '1 轮' }),
      h('option', { value: '2', text: '2 轮' }),
      h('option', { value: '3', text: '3 轮' })
    ]);
    roundsSel.value = '1';
    var promptInp = h('textarea', {
      class: 'textarea review-prompt-input', rows: '3', maxlength: '2000',
      placeholder: '输入待交叉评审的任务或问题（1–2000 字）', 'aria-label': '评审提示词'
    });
    var budgetEl = h('div', { class: 'row-hint review-budget', text: '' });
    var refreshBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm review-refresh-btn', text: '刷新档案' });
    var startBtn = h('button', { type: 'button', class: 'btn btn--filled btn--sm review-start-btn', text: '开始评审' });
    var statusEl = h('div', { class: 'action-result review-status', role: 'status' });
    var reportsBox = h('div', { class: 'list review-reports' });

    var reviewState = {
      available: false,
      sessionId: null,
      sessionTitle: '',
      profiles: [],
      activeProfileId: null,
      callBudget: 0,
      requestRetries: 0,
      reports: []
    };
    var loadedOnce = false;

    function computeMaxCalls() {
      var rounds = Math.min(3, Math.max(1, Number(roundsSel.value) || 1));
      var useSynth = !!synthToggle.checked && !!reviewState.activeProfileId;
      var minCalls = rounds * 2 + (useSynth ? 1 : 0);
      var retries = Math.max(0, Number(reviewState.requestRetries) || 0);
      var budget = Math.max(0, Number(reviewState.callBudget) || 0);
      return {
        rounds: rounds,
        useSynth: useSynth,
        minCalls: minCalls,
        retries: retries,
        budget: budget,
        maxCalls: Math.min(budget, minCalls * (retries + 1))
      };
    }

    function paintBudget() {
      var c = computeMaxCalls();
      budgetEl.textContent = '请求预算：最少 ' + String(c.minCalls) + ' 次 · 本次上限 ' + String(c.maxCalls) + ' / ' + String(c.budget) + ' 次 · 重试 ' + String(c.retries) + ' 次';
    }

    function fillSelect(sel, profiles, preferredId) {
      var prev = sel.value;
      sel.textContent = '';
      if (!profiles.length) {
        sel.appendChild(h('option', { value: '', text: '无可用 HTTPS 档案' }));
        sel.value = '';
        return;
      }
      profiles.forEach(function (p) {
        var label = String(p.name || p.id || '') + ' · ' + String(p.model || '') + (p.host ? ' (' + String(p.host) + ')' : '');
        sel.appendChild(h('option', { value: String(p.id || ''), text: label }));
      });
      var hasPrev = profiles.some(function (p) { return p.id === prev; });
      if (hasPrev) sel.value = prev;
      else if (preferredId && profiles.some(function (p) { return p.id === preferredId; })) sel.value = preferredId;
      else sel.value = String(profiles[0].id || '');
    }

    function paintReports() {
      reportsBox.textContent = '';
      var list = Array.isArray(reviewState.reports) ? reviewState.reports : [];
      if (!list.length) {
        reportsBox.appendChild(h('p', { class: 'list-empty', text: '暂无评审报告。' }));
        return;
      }
      list.forEach(function (rep) {
        var title = rep && rep.supplier ? ('来源：' + String(rep.supplier)) : '最近一次评审报告';
        reportsBox.appendChild(h('div', { class: 'memory-item review-report-item' }, [
          h('div', { class: 'memory-meta' }, [h('b', { text: title })]),
          h('pre', { class: 'review-report-text', text: String((rep && rep.text) || '') })
        ]));
      });
    }

    function paintState() {
      var profiles = Array.isArray(reviewState.profiles) ? reviewState.profiles : [];
      var active = profiles.find(function (p) { return p.id === reviewState.activeProfileId; }) || null;
      if (!reviewState.available) {
        infoEl.textContent = '当前运行时不可用或未就绪，暂时无法启动多模型评审。';
      } else {
        infoEl.textContent = '当前会话：' + String(reviewState.sessionTitle || reviewState.sessionId || '—') + ' · 可用档案：' + String(profiles.length) + ' 套（仅展示主机与模型，不含密钥）';
      }
      fillSelect(firstSel, profiles, profiles[0] && profiles[0].id);
      fillSelect(secondSel, profiles, (profiles[1] && profiles[1].id) || (profiles[0] && profiles[0].id));
      synthToggle.disabled = !active;
      if (!active) synthToggle.checked = false;
      synthLabelText.textContent = active
        ? (' 启用主模型综合（' + String(active.name || active.id) + '）')
        : ' 启用主模型综合（当前活跃档案不可用或未钉扎）';
      startBtn.disabled = !reviewState.available || profiles.length < 2;
      paintBudget();
      paintReports();
    }

    async function fetchReview() {
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在加载评审状态…';
      try {
        var res = await api('/api/review');
        reviewState = {
          available: res.available === true,
          sessionId: res.sessionId || null,
          sessionTitle: res.sessionTitle || '',
          profiles: Array.isArray(res.profiles) ? res.profiles : [],
          activeProfileId: res.activeProfileId || null,
          callBudget: typeof res.callBudget === 'number' ? res.callBudget : 0,
          requestRetries: typeof res.requestRetries === 'number' ? res.requestRetries : 0,
          reports: Array.isArray(res.reports) ? res.reports : []
        };
        paintState();
        statusEl.dataset.tone = reviewState.available ? 'ok' : 'warn';
        statusEl.textContent = reviewState.available ? '评审状态已同步' : '评审服务暂不可用';
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '加载失败：' + errorText(err);
      }
    }

    async function startReview() {
      if (!reviewState.available || !reviewState.sessionId) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '当前会话或运行时不可用';
        return;
      }
      var firstId = String(firstSel.value || '').trim();
      var secondId = String(secondSel.value || '').trim();
      if (!firstId || !secondId || firstId === secondId) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '请选择两套不同的评审档案';
        return;
      }
      var prompt = promptInp.value;
      if (!prompt.trim() || prompt.length > 2000) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '评审提示词须为 1 至 2000 字';
        return;
      }
      var c = computeMaxCalls();
      if (c.budget < c.minCalls || c.maxCalls < c.minCalls) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '子模型请求额度不足（至少需要 ' + String(c.minCalls) + ' 次）';
        return;
      }
      var payload = {
        sessionId: reviewState.sessionId,
        prompt: prompt,
        firstProfileId: firstId,
        secondProfileId: secondId,
        rounds: c.rounds,
        maxCalls: c.maxCalls,
        retries: c.retries,
        chinese: true
      };
      if (c.useSynth && reviewState.activeProfileId) {
        payload.synthesizerProfileId = reviewState.activeProfileId;
      }
      startBtn.disabled = true;
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在提交评审任务…';
      try {
        await api('/api/review/start', { method: 'POST', json: payload });
        showToast('已启动多模型评审');
        statusEl.dataset.tone = 'ok';
        statusEl.textContent = '已提交评审任务';
        await fetchReview();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      } finally {
        startBtn.disabled = !reviewState.available || reviewState.profiles.length < 2;
      }
    }

    synthToggle.addEventListener('change', paintBudget);
    roundsSel.addEventListener('change', paintBudget);
    refreshBtn.addEventListener('click', fetchReview);
    startBtn.addEventListener('click', startReview);

    el.appendChild(h('div', { class: 'row-control' }, [
      infoEl,
      h('div', { class: 'field' }, [firstSel, secondSel, roundsSel]),
      synthLabel,
      promptInp,
      budgetEl,
      h('div', { class: 'banner-actions' }, [startBtn, refreshBtn]),
      statusEl,
      reportsBox
    ]));

    paintState();
    registry.push({
      sync: function () {
        if (state.ready && !loadedOnce) {
          loadedOnce = true;
          fetchReview();
        }
      }
    });
    return el;
  }

  /* ---------------- 专用面板：工作区脚本管理 (/api/scripts) ---------------- */
  function renderScriptsManagerRow(row) {
    var el = rowShell(row, 'row--block');
    var reloadBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm scripts-refresh-btn', text: '刷新列表' });
    var listBox = h('div', { class: 'list scripts-list' });

    var idInp = h('input', {
      class: 'input input--sm script-id-input', type: 'text',
      placeholder: '脚本 ID（如 check_env）', 'aria-label': '脚本 ID'
    });
    var pathInp = h('input', {
      class: 'input input--sm script-path-input', type: 'text',
      placeholder: 'scripts/check.sh', 'aria-label': '脚本相对路径'
    });
    var descInp = h('input', {
      class: 'input input--sm script-desc-input', type: 'text', maxlength: '256',
      placeholder: '脚本说明（可选）', 'aria-label': '脚本说明'
    });
    var timeoutInp = h('input', {
      class: 'input input--sm script-timeout-input', type: 'number', min: '500', max: '30000', step: '500', value: '5000',
      placeholder: '超时 ms', 'aria-label': '脚本超时毫秒'
    });
    var schemaInp = h('textarea', {
      class: 'textarea script-schema-input', rows: '2',
      placeholder: '参数模式 JSON 数组，如 []', 'aria-label': '脚本参数模式 JSON'
    });
    schemaInp.value = '[]';
    var regBtn = h('button', { type: 'button', class: 'btn btn--filled btn--sm script-register-btn', text: '登记脚本' });
    var statusEl = h('div', { class: 'action-result scripts-status', role: 'status' });
    var outputBox = h('div', { class: 'memory-item scripts-output', role: 'region', 'aria-label': '脚本执行输出' });

    var scripts = [];
    var loadedOnce = false;

    function paintOutput(result) {
      outputBox.textContent = '';
      if (!result) {
        outputBox.appendChild(h('p', { class: 'list-empty', text: '尚未执行脚本。' }));
        return;
      }
      var head = '状态：' + String(result.status || 'unknown');
      if (result.exit_code !== null && result.exit_code !== undefined) head += ' · 退出码：' + String(result.exit_code);
      if (result.error_type) head += ' · 错误：' + String(result.error_type);
      if (result.truncated) head += ' · 输出已截断';
      outputBox.appendChild(h('div', { class: 'memory-meta' }, [h('b', { text: head })]));
      if (result.stdout) {
        outputBox.appendChild(h('div', { class: 'row-hint', text: 'stdout' }));
        outputBox.appendChild(h('pre', { class: 'script-stdout', text: String(result.stdout) }));
      }
      if (result.stderr) {
        outputBox.appendChild(h('div', { class: 'row-hint', text: 'stderr' }));
        outputBox.appendChild(h('pre', { class: 'script-stderr', text: String(result.stderr) }));
      }
    }

    async function fetchScripts() {
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在加载工作区脚本…';
      try {
        var res = await api('/api/scripts');
        scripts = Array.isArray(res.scripts) ? res.scripts : [];
        paintItems();
        statusEl.dataset.tone = 'ok';
        statusEl.textContent = '共 ' + scripts.length + ' 个已登记脚本';
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '加载失败：' + errorText(err);
      }
    }

    async function registerScript() {
      var id = idInp.value.trim();
      var relPath = pathInp.value.trim();
      var desc = descInp.value.trim();
      var timeoutMs = Number(timeoutInp.value.trim());
      if (!/^[a-z][a-z0-9_-]{1,39}$/.test(id)) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '脚本 ID 须匹配 ^[a-z][a-z0-9_-]{1,39}$';
        return;
      }
      if (!relPath || relPath.indexOf('scripts/') !== 0) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '脚本路径须以 scripts/ 开头';
        return;
      }
      if (!isFinite(timeoutMs) || Math.floor(timeoutMs) !== timeoutMs || timeoutMs < 500 || timeoutMs > 30000) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '超时须为 500 至 30000 的整数毫秒';
        return;
      }
      var schema;
      try {
        schema = JSON.parse(schemaInp.value.trim() || '[]');
      } catch (e) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '参数模式不是合法 JSON 数组';
        return;
      }
      if (!Array.isArray(schema)) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '参数模式必须是 JSON 数组';
        return;
      }
      regBtn.disabled = true;
      try {
        await api('/api/scripts/register', {
          method: 'POST',
          json: {
            id: id,
            relativePath: relPath,
            description: desc,
            argsSchema: schema,
            timeoutMs: timeoutMs
          }
        });
        showToast('已登记脚本');
        await fetchScripts();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      } finally {
        regBtn.disabled = false;
      }
    }

    async function removeScript(id) {
      try {
        await api('/api/scripts/remove', { method: 'POST', json: { id: id } });
        showToast('已移除脚本登记');
        await fetchScripts();
      } catch (err) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      }
    }

    async function runScript(id, rawArgs) {
      var parsedArgs = {};
      var trimmed = String(rawArgs || '').trim();
      if (trimmed) {
        try {
          parsedArgs = JSON.parse(trimmed);
        } catch (e) {
          statusEl.dataset.tone = 'bad';
          statusEl.textContent = '运行参数不是合法 JSON 对象';
          return;
        }
        if (!parsedArgs || typeof parsedArgs !== 'object' || Array.isArray(parsedArgs)) {
          statusEl.dataset.tone = 'bad';
          statusEl.textContent = '运行参数必须是 JSON 对象';
          return;
        }
      }
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在执行 ' + id + '…';
      try {
        var res = await api('/api/scripts/run', { method: 'POST', json: { id: id, args: parsedArgs } });
        paintOutput(res);
        statusEl.dataset.tone = res.ok ? 'ok' : 'warn';
        statusEl.textContent = res.ok ? ('执行完成：' + id) : ('执行结束：' + String(res.status || res.error_type || 'failed'));
      } catch (err) {
        if (err && err.data) paintOutput(err.data);
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = errorText(err);
      }
    }

    function paintItems() {
      listBox.textContent = '';
      if (!scripts.length) {
        listBox.appendChild(h('p', { class: 'list-empty', text: '暂无已登记的工作区脚本。' }));
        return;
      }
      scripts.forEach(function (item) {
        var id = String(item.id || '');
        var relPath = String(item.relative_path || item.relativePath || '');
        var sha = String(item.sha256 || '');
        var shaShort = sha ? sha.slice(0, 12) : '—';
        var ver = item.version != null ? ('v' + String(item.version)) : 'v1';
        var timeout = item.timeout_ms != null ? (String(item.timeout_ms) + 'ms') : '—';
        var desc = String(item.description || '');
        var argsInp = h('input', {
          class: 'input input--sm script-args-input', type: 'text',
          placeholder: '运行参数 JSON，如 {}', 'aria-label': '脚本运行参数 JSON'
        });
        argsInp.value = '{}';
        var runBtn = h('button', { type: 'button', class: 'btn btn--tonal btn--sm script-run-btn', text: '运行' });
        var delBtn = h('button', { type: 'button', class: 'btn btn--danger btn--sm script-remove-btn', text: '移除' });
        runBtn.addEventListener('click', function () { return runScript(id, argsInp.value); });
        delBtn.addEventListener('click', function () { return removeScript(id); });

        listBox.appendChild(h('div', { class: 'memory-item script-item' }, [
          h('div', { class: 'memory-meta' }, [
            h('b', { class: 'script-title', text: id }),
            h('div', { class: 'banner-actions' }, [runBtn, delBtn])
          ]),
          h('div', { class: 'row-hint script-meta', text: relPath + ' · ' + shaShort + ' · ' + ver + ' · ' + timeout }),
          desc ? h('div', { class: 'row-hint script-desc', text: desc }) : null,
          argsInp
        ]));
      });
    }

    regBtn.addEventListener('click', registerScript);
    reloadBtn.addEventListener('click', fetchScripts);

    el.appendChild(h('div', { class: 'row-control' }, [
      h('div', { class: 'field' }, [reloadBtn]),
      listBox,
      h('div', { class: 'field' }, [idInp, pathInp, timeoutInp]),
      descInp,
      schemaInp,
      h('div', { class: 'banner-actions' }, [regBtn]),
      statusEl,
      outputBox
    ]));

    paintItems();
    paintOutput(null);
    registry.push({
      sync: function () {
        if (state.ready && !loadedOnce) {
          loadedOnce = true;
          fetchScripts();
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
      id: 'tasks', title: '任务工作台', sub: '查看正在运行的智能体、待审批任务与工具进度', icon: 'tasks',
      sections: [], render: renderTaskBoard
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
      }, {
        title: '多模型交叉评审', rows: [
          { id: 'modelReviewManager', type: 'modelReviewManager', label: '多模型交叉评审 (/api/review)', hint: '选择两套已配置的 HTTPS 供应商档案执行交叉评审，可选主模型综合（不展示或传输密钥）', kw: 'review 多模型 交叉评审 综合 model review' }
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
          { id: 'toolPowerModeEnabled', type: 'switch', label: '电源模式', hint: '允许切换省电 / 性能模式', keys: ['toolPowerModeEnabled'], def: true, kw: 'power 电源模式' },
          { id: 'toolWeatherEnabled', type: 'switch', label: '天气查询', hint: '允许查询天气', keys: ['toolWeatherEnabled'], def: true, kw: 'weather 天气' },
          { id: 'toolWebSearchEnabled', type: 'switch', label: '联网搜索', hint: '允许联网检索网页', keys: ['toolWebSearchEnabled'], def: true, kw: 'web search 联网搜索' },
          { id: 'toolClockEnabled', type: 'switch', label: '闹钟与倒计时', hint: '允许 Agent 把闹钟和倒计时交给系统时钟应用', keys: ['toolClockEnabled'], def: true, kw: 'alarm timer 闹钟 计时器 倒计时' },
          { id: 'toolCalendarEnabled', type: 'switch', label: '新建日程', hint: '打开手表日历的新建界面并预填内容', keys: ['toolCalendarEnabled'], def: true, kw: 'calendar event 日程 日历' }
        ]
      }, {
        title: '提醒管理', rows: [
          { id: 'reminderManager', type: 'reminderManager', label: '提醒列表与调度 (/api/reminders)', hint: '查看权限就绪与待对账计数，快速新建、暂停/恢复、取消或延后提醒', kw: 'reminder 提醒 闹钟 重复 暂停 恢复 稍后 snooze cancel pause resume repeat' }
        ]
      }, {
        title: '清单与计划', rows: [
          { id: 'listsManager', type: 'listsManager', label: '清单与计划管理 (/api/lists)', hint: '切换个人清单与计划账本，搜索、新增、完成/重开、删除及合并重复项', kw: 'lists checklist todo shopping notes expenses plan 清单 计划 待办 购物 笔记 记账 去重 merge_duplicates' }
        ]
      }, {
        title: '工作区脚本管理', rows: [
          { id: 'scriptsManager', type: 'scriptsManager', label: '工作区脚本 (/api/scripts)', hint: '登记、移除或执行 workspace/scripts/ 下的受限脚本（校验 SHA-256 与参数模式）', kw: 'scripts 脚本 工作区 workspace sha256 run register remove' }
        ]
      }, {
        title: 'Agent 调度与权限矩阵', rows: [
          { id: 'toolApprovalPolicy', type: 'segmented', label: '全局审批策略', hint: '全部确认或不确认会覆盖普通工具的审查等级。建议保留风险确认', keys: ['toolApprovalPolicy'], def: 'RISKY', options: [{ v: 'ALWAYS', t: '全部确认' }, { v: 'RISKY', t: '风险确认' }, { v: 'NEVER', t: '不确认' }], kw: 'toolApprovalPolicy 审批 策略' },
          { id: 'parallelToolCalls', type: 'switch', label: '并行工具调用', hint: '允许模型单轮同时发起多个无依赖工具', keys: ['parallelToolCalls'], def: true, kw: 'parallelToolCalls 并行 工具' },
          { id: 'maxAgentSteps', type: 'slider', label: '单轮最大推理步数', hint: '限制 Agent 单次任务最多连续执行的工具步数', min: 1, max: 100, step: 1, unit: '步', keys: ['maxAgentSteps'], def: 24, kw: 'maxAgentSteps 步数 上限' },
          { id: 'modelCallBudget', type: 'slider', label: '子模型请求上限', hint: '同一任务的所有子代理共享次数，网络重试也计入', min: 1, max: 32, step: 1, int: true, unit: '次', keys: ['modelCallBudget'], def: 8, kw: 'modelCallBudget 子代理 模型 额度' },
          { id: 'modelRepeatLimit', type: 'slider', label: '连续相同请求上限', hint: '限制子模型连续发送相同请求的次数，设为 1 时只发一次', min: 1, max: 5, step: 1, int: true, unit: '次', keys: ['modelRepeatLimit'], def: 3, kw: 'modelRepeatLimit 子代理 重复 重试' },
          { id: 'modelRunTimeoutSeconds', type: 'slider', label: '子代理总时限', hint: '从首次调用子代理起计时，同一任务的后续调用、审批等待和重试共享时限', min: 30, max: 600, step: 30, int: true, unit: '秒', keys: ['modelRunTimeoutSeconds'], def: 120, kw: 'modelRunTimeoutSeconds 子代理 超时' },
          { id: 'maxConcurrentTasks', type: 'slider', label: '并发任务上限', hint: '等待审批也占用名额。调低上限不会停止已有任务。低内存手表建议保留 1 个', min: 1, max: 3, step: 1, int: true, unit: '个', keys: ['maxConcurrentTasks'], def: 1, kw: 'maxConcurrentTasks 并发 后台 任务' },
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
          { id: 'hapticsEnabled', type: 'switch', label: '触觉反馈', hint: '点按与确认时触发震动反馈', keys: ['hapticsEnabled'], def: true, kw: 'hapticsEnabled 触觉 震动' },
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
  function clearPage() {
    if (disposePage) disposePage();
    disposePage = null;
    dom.content.textContent = '';
  }

  function renderSkeleton() {
    state.rendered = false;
    clearPage();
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
      case 'reminderManager': el = renderReminderManagerRow(row); break;
      case 'listsManager': el = renderListsManagerRow(row); break;
      case 'modelReviewManager': el = renderModelReviewManagerRow(row); break;
      case 'scriptsManager': el = renderScriptsManagerRow(row); break;
      case 'imagePush': el = renderImagePushRow(row); break;
      default: el = h('div', { class: 'row', text: row.label }); break;
    }
    (Array.isArray(el) ? el : [el]).forEach(function (node) { card.appendChild(node); });
  }

  function renderPage() {
    registry = [];
    state.rendered = true;
    var p = pageById(state.page) || PAGES[0];
    clearPage();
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

    if (typeof p.render === 'function') {
      wrap.appendChild(p.render());
    } else {
      p.sections.forEach(function (sec) {
        var card = h('div', { class: 'card' });
        sec.rows.forEach(function (row) { addRow(card, row); });
        wrap.appendChild(h('section', { class: 'group', dataset: { page: p.id } }, [
          h('h2', { class: 'group-title', text: sec.title }),
          card
        ]));
      });
    }

    dom.content.appendChild(wrap);
    document.title = p.title + ' · KRONO 控制台';
    syncAll();
  }

  /* ---------------- 任务快照工作台 ---------------- */
  function taskStatus(task) {
    if (task && task.waitingApproval === true) return { tone: 'approval', label: '需要审批' };
    var raw = task && typeof task.status === 'string' ? task.status.trim().toUpperCase() : '';
    if (task && task.recoveryRequired === true) return { tone: 'recovery', label: '需要恢复' };
    if (task && task.checkpointRecoveryState === 'RECOVERY_REQUIRED') return { tone: 'recovery', label: '需要恢复' };
    if (task && task.checkpointRecoveryState === 'WAITING_APPROVAL') return { tone: 'approval', label: '需要审批' };
    if (task && task.running === true) return { tone: 'running', label: '运行中' };
    if (raw === 'WAITING_APPROVAL') return { tone: 'approval', label: '需要审批' };
    if (raw === 'IDLE') return { tone: 'idle', label: '空闲' };
    if (raw === 'RUNNING' || raw === 'ACTIVE') return { tone: 'running', label: '运行中' };
    if (raw === 'PENDING' || raw === 'QUEUED' || raw === 'SCHEDULED') return { tone: 'queued', label: '等待执行' };
    if (raw === 'COMPLETED' || raw === 'SUCCEEDED' || raw === 'DONE') return { tone: 'done', label: '已完成' };
    if (raw === 'VERIFIED') return { tone: 'done', label: '已完成' };
    if (raw === 'UNVERIFIED') return { tone: 'unknown', label: '待验证' };
    if (raw === 'VALIDATION_FAILED') return { tone: 'failed', label: '验证失败' };
    if (raw === 'RECOVERY_REQUIRED') return { tone: 'recovery', label: '需要恢复' };
    if (raw === 'UNKNOWN') return { tone: 'unknown', label: '未确认' };
    if (raw === 'NOT_RUN') return { tone: 'not-run', label: '未执行' };
    if (raw === 'FAILED' || raw === 'ERROR') return { tone: 'failed', label: '执行失败' };
    if (raw === 'CANCELLED' || raw === 'CANCELED' || raw === 'STOPPED' || raw === 'INTERRUPTED') return { tone: 'stopped', label: '已停止' };
    return { tone: 'unknown', label: '状态未知' };
  }

  function taskEvidence(task) {
    var labels = [];
    var harnessState = task && typeof task.harnessState === 'string'
      ? task.harnessState.trim().toUpperCase() : '';
    var harnessStateLabels = {
      AVAILABLE: ['Harness状态：可用', 'reported'],
      NO_RUN_ID: ['Harness状态：未关联运行', 'unknown'],
      UNAVAILABLE: ['Harness状态：不可用', 'unknown']
    };
    if (harnessState && harnessStateLabels[harnessState]) {
      labels.push({ text: harnessStateLabels[harnessState][0], tone: harnessStateLabels[harnessState][1] });
    } else {
      labels.push({ text: 'Harness状态未知', tone: 'unknown' });
    }

    var eventCount = task && task.harnessEventCount;
    if (harnessState === 'AVAILABLE' && typeof eventCount === 'number' && Number.isSafeInteger(eventCount) && eventCount >= 0 && eventCount <= 4096) {
      labels.push({ text: 'Harness事件：' + eventCount, tone: 'reported' });
    }
    var latestEvent = harnessState === 'AVAILABLE' && task && task.latestSafeHarnessEvent;
    if (latestEvent && typeof latestEvent === 'object' && !Array.isArray(latestEvent)) {
      var eventKinds = {
        TASK_STARTED: '任务已开始',
        MODEL_TURN_STARTED: '模型轮次已开始',
        TOOL_REQUESTED: '工具调用已请求',
        TOOL_RESULT_RECORDED: '工具结果已记录',
        HANDOFF_STARTED: '子代理交接已开始',
        HANDOFF_COMPLETED: '子代理交接已完成',
        SNAPSHOT_SAVED: '快照已保存',
        TASK_STOPPED: '任务已停止',
        TASK_FAILED: '任务失败'
      };
      var eventKind = typeof latestEvent.kind === 'string' ? latestEvent.kind.trim().toUpperCase() : '';
      var eventSequence = latestEvent.sequence;
      if (eventKinds[eventKind] && typeof eventSequence === 'number' && Number.isSafeInteger(eventSequence) && eventSequence > 0) {
        var eventParts = ['最近事件：' + eventKinds[eventKind], '序号 ' + eventSequence];
        eventParts.push(latestEvent.durable === true ? '已持久记录' : '持久状态未知');
        if (typeof latestEvent.terminal === 'boolean') eventParts.push(latestEvent.terminal ? '终态' : '非终态');
        var eventOutcome = typeof latestEvent.toolOutcome === 'string' ? latestEvent.toolOutcome.trim().toUpperCase() : '';
        var eventOutcomeLabels = {
          REPORTED_OK: '工具报告成功', FAILED: '工具报告失败', DECLINED: '工具报告拒绝',
          UNKNOWN: '工具结果未知', NOT_RUN: '工具未执行'
        };
        if (eventKind === 'TOOL_RESULT_RECORDED' && eventOutcomeLabels[eventOutcome]) {
          eventParts.push(eventOutcomeLabels[eventOutcome]);
        }
        labels.push({ text: eventParts.join(' · '), tone: 'reported' });
      }
    }
    if (harnessState === 'AVAILABLE' && task && task.harnessEventsTruncated === true) {
      labels.push({ text: 'Harness事件摘要已截断', tone: 'unknown' });
    }

    var recoveryState = task && typeof task.checkpointRecoveryState === 'string'
      ? task.checkpointRecoveryState.trim().toUpperCase() : '';
    var recoveryStateLabels = {
      NO_CHECKPOINT: ['恢复状态：无检查点', 'unknown'],
      EXECUTION_IN_PROGRESS: ['恢复状态：执行中', 'running'],
      RECOVERY_REQUIRED: ['恢复状态：需要恢复', 'recovery'],
      WAITING_APPROVAL: ['恢复状态：等待审批', 'approval'],
      COMPLETED: ['恢复状态：已完成', 'done'],
      FAILED: ['恢复状态：执行失败', 'failed'],
      CANCELLED: ['恢复状态：已取消', 'stopped'],
      INTERRUPTED: ['恢复状态：已中断', 'stopped'],
      UNAVAILABLE: ['恢复状态：不可用', 'unknown']
    };
    if (recoveryState && recoveryStateLabels[recoveryState]) {
      labels.push({ text: recoveryStateLabels[recoveryState][0], tone: recoveryStateLabels[recoveryState][1] });
    } else if (task && task.recoveryRequired === true) {
      // Compatibility for an older API response; new responses use the explicit
      // checkpointRecoveryState and omit the legacy boolean/reason pair.
      labels.push({ text: '恢复状态：需要恢复', tone: 'recovery' });
    } else {
      labels.push({ text: '恢复状态：不可用', tone: 'unknown' });
    }

    var receipt = task && typeof task.receiptOutcome === 'string'
      ? task.receiptOutcome.trim().toUpperCase() : '';
    var receiptLabels = {
      REPORTED_OK: ['工具回执：报告成功', 'reported'],
      UNKNOWN: ['工具回执：未知', 'unknown'],
      NOT_RUN: ['工具回执：未执行', 'not-run'],
      DECLINED: ['工具回执：已拒绝', 'declined'],
      FAILED: ['工具回执：失败', 'failed']
    };
    if (receipt && receiptLabels[receipt]) {
      labels.push({ text: receiptLabels[receipt][0], tone: receiptLabels[receipt][1] });
    }
    if (task && task.receiptCursorPresent === true) {
      labels.push({ text: '检查点含回执游标（未独立核验）', tone: 'unknown' });
    }
    var verifierState = task && typeof task.verifierState === 'string'
      ? task.verifierState.trim().toUpperCase() : '';
    var verifierLabels = {
      NOT_PRESENT: ['独立核验器未接入', 'unknown'],
      UNAVAILABLE: ['独立核验状态不可用', 'unknown'],
      NOT_RUN: ['独立核验未运行', 'unknown'],
      PENDING: ['独立核验待运行', 'unknown'],
      VERIFIED: ['独立核验通过', 'done'],
      PASSED: ['独立核验通过', 'done'],
      UNVERIFIED: ['独立核验待确认', 'unknown'],
      FAILED: ['独立核验失败', 'failed'],
      INVALID: ['独立核验失败', 'failed'],
      UNKNOWN: ['独立核验状态未知', 'unknown']
    };
    if (verifierState && verifierLabels[verifierState]) {
      labels.push({ text: verifierLabels[verifierState][0], tone: verifierLabels[verifierState][1] });
    } else {
      labels.push({ text: '独立核验状态不可用', tone: 'unknown' });
    }
    // recoveryReason is a bounded detail code from ConsoleBridge, never free-form
    // tool output. Keep the UI explicit about the recovery gate while refusing to
    // surface an unrecognized value as if it were trusted evidence.
    var recoveryReason = task && typeof task.recoveryReason === 'string'
      ? task.recoveryReason.trim().toUpperCase() : '';
    var recoveryLabels = {
      TOOL_RESULT_UNKNOWN: '工具结果未知',
      PENDING_AWAIT_UNKNOWN: '等待回执未确认',
      RECEIPT_NOT_FOUND: '未找到持久回执',
      JOURNAL_ERROR: '回执日志异常',
      OWNER_MISMATCH: '任务所有者不匹配',
      RECEIPT_CONFLICT: '回执发生冲突'
    };
    if (recoveryReason && recoveryLabels[recoveryReason]) {
      labels.push({ text: recoveryLabels[recoveryReason], tone: 'recovery' });
    }
    return labels;
  }

  function loopPhaseLabel(value) {
    var phase = typeof value === 'string' ? value.trim().toUpperCase() : '';
    var labels = {
      WAITING_APPROVAL: '等待审批',
      TOOL_EXECUTING: '工具执行中',
      MODEL_THINKING: '模型处理中',
      RUNNING: '循环运行中'
    };
    return labels[phase] || '';
  }

  // The API deliberately exposes a narrow task snapshot rather than a raw
  // event log. Build a presentation sequence from those trusted fields and
  // label it as a snapshot projection; never imply ordering or timestamps that
  // the endpoint did not provide.
  function taskSnapshotSequence(task, status, phaseLabel, evidence, activeToolNames, activeTools, completedTools) {
    var steps = [{ label: '任务状态', value: status.label, tone: status.tone }];
    if (phaseLabel) steps.push({ label: '循环阶段', value: phaseLabel, tone: 'running' });
    if (activeToolNames.length) {
      steps.push({ label: '当前工具', value: activeToolNames.join('、'), tone: 'running' });
    } else if (activeTools > 0) {
      steps.push({ label: '当前工具', value: '活动工具 ' + activeTools, tone: 'running' });
    }
    if (completedTools > 0) {
      steps.push({ label: '工具结果', value: '已完成 ' + completedTools, tone: 'done' });
    }
    evidence.forEach(function (item) {
      steps.push({ label: '运行证据', value: item.text, tone: item.tone });
    });
    return steps;
  }

  function taskCount(value) {
    var n = Number(value);
    return isFinite(n) && n > 0 ? Math.floor(n) : 0;
  }

  // The server already emits name-only tool values. Keep the UI defensive when
  // a stale/proxy response contains a display string with arguments: retain
  // only the first token and the same portable name alphabet used by ConsoleApi.
  function taskToolName(value) {
    if (typeof value !== 'string') return '';
    var token = value.trim().split(/\s+/, 1)[0] || '';
    return token.replace(/[^A-Za-z0-9_.:-]/g, '').slice(0, 96);
  }

  function taskCreatedAt(value) {
    var ms = Number(value);
    if (!isFinite(ms) || ms <= 0) return '';
    var date = new Date(ms);
    if (!isFinite(date.getTime())) return '';
    try {
      return new Intl.DateTimeFormat('zh-CN', {
        year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit'
      }).format(date);
    } catch (e) { return ''; }
  }

  function taskCreatedAtIso(value) {
    var ms = Number(value);
    if (!isFinite(ms) || ms <= 0) return '';
    var date = new Date(ms);
    if (!isFinite(date.getTime())) return '';
    try { return date.toISOString(); } catch (e) { return ''; }
  }

  function renderTaskBoard() {
    var data = [];
    var loaded = false;
    var active = false;
    var failed = false;
    var timer = 0;
    var request = null;
    var streamController = null;
    var streamDeadline = 0;
    var streamRevision = 0;
    var sseUnsupported = false;
    var authFailed = false;
    var controlBusy = false;
    var reqSeq = 0;
    var board = h('section', { class: 'task-workbench', 'aria-label': '任务工作台', 'aria-busy': 'false' });
    var evidenceController = renderEvidencePanel();
    var toggle = h('input', { type: 'checkbox', role: 'switch', class: 'task-auto-refresh', 'aria-label': '自动刷新任务' });
    toggle.checked = taskAutoRefresh;
    var syncLabel = h('span');
    var totalValue = h('strong', { class: 'task-metric-value', text: '—' });
    var runningValue = h('strong', { class: 'task-metric-value', text: '—' });
    var approvalValue = h('strong', { class: 'task-metric-value', text: '—' });
    var summary = h('p', { class: 'task-workbench-note', role: 'status', 'aria-live': 'polite', text: '正在读取任务快照…' });
    var composerInput = h('input', {
      type: 'text', class: 'input task-composer-input', placeholder: '输入要发给手表的任务…',
      maxlength: '4096', 'aria-label': '任务指令', spellcheck: 'false', autocomplete: 'off'
    });
    var composerButton = h('button', {
      type: 'button', class: 'btn btn--filled task-composer-send', text: '发送任务'
    });
    var composerStatus = h('span', { class: 'task-composer-status', role: 'status', 'aria-live': 'polite', text: '' });
    var refreshButton = h('button', {
      type: 'button', class: 'btn btn--tonal task-refresh', 'aria-label': '刷新任务快照'
    }, [h('svg', { viewBox: '0 0 24 24', fill: 'none', stroke: 'currentColor', 'stroke-width': '1.8', 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'aria-hidden': 'true' }, [
      h('path', { d: 'M20 7v5h-5M4 17v-5h5' }), h('path', { d: 'M5.6 9a7 7 0 0 1 11.8-2L20 12M4 12l2.6 5a7 7 0 0 0 11.8-2' })
    ]), h('span', { text: '刷新' })]);
    var list = h('div', { class: 'task-list', role: 'list', 'aria-label': '任务列表' });
    var updatedAt = h('span', { class: 'task-updated', text: '' });

    var metrics = h('div', { class: 'task-metrics', 'aria-label': '任务概览' }, [
      h('div', { class: 'task-metric task-metric--total' }, [h('span', { class: 'task-metric-label', text: '全部任务' }), totalValue]),
      h('div', { class: 'task-metric task-metric--running' }, [h('span', { class: 'task-metric-label', text: '运行中' }), runningValue]),
      h('div', { class: 'task-metric task-metric--approval' }, [h('span', { class: 'task-metric-label', text: '待审批' }), approvalValue])
    ]);

    function makeRequestId() {
      if (typeof crypto !== 'undefined' && crypto && typeof crypto.randomUUID === 'function') {
        return crypto.randomUUID();
      }
      reqSeq += 1;
      return 'req-' + Date.now() + '-' + reqSeq + '-' + Math.random().toString(36).slice(2, 10);
    }

    async function sendControl(path, body, okText, clearComposer) {
      if (controlBusy) return;
      controlBusy = true;
      composerButton.disabled = true;
      composerStatus.dataset.tone = 'running';
      composerStatus.textContent = '正在发送指令…';
      try {
        await api(path, { method: 'POST', json: body, timeout: 12000 });
        if (clearComposer) composerInput.value = '';
        composerStatus.dataset.tone = 'ok';
        composerStatus.textContent = okText;
        showToast(okText);
        if (!document.hidden && board.isConnected) await refresh();
      } catch (err) {
        if (err && err.kind === 'unauthorized') {
          state.tokenStatus = 'invalid';
          paintTopbar();
          setAuthBanner();
        }
        composerStatus.dataset.tone = 'bad';
        composerStatus.textContent = errorText(err);
        showToast(errorText(err), 'bad');
      } finally {
        controlBusy = false;
        composerButton.disabled = false;
      }
    }

    function startTask() {
      var prompt = String(composerInput.value || '').trim();
      if (!prompt) {
        composerStatus.dataset.tone = 'bad';
        composerStatus.textContent = '请输入任务内容';
        return Promise.resolve();
      }
      return sendControl('/api/tasks/start', { prompt: prompt, requestId: makeRequestId() }, '已发送任务', true);
    }

    composerButton.addEventListener('click', startTask);
    composerInput.addEventListener('keydown', function (e) {
      if (e && e.key === 'Enter') {
        if (typeof e.preventDefault === 'function') e.preventDefault();
        startTask();
      }
    });

    function paintList() {
      list.textContent = '';
      if (!data.length) {
        list.appendChild(h('div', { class: 'task-empty', role: 'status' }, [
          h('span', { class: 'task-empty-mark', 'aria-hidden': 'true', text: '○' }),
          h('strong', { text: loaded ? '此刻没有任务' : '任务快照尚未载入' }),
          h('span', { text: loaded ? '有新任务时，重新整理后会显示在这里。' : '点击右上角刷新，再试一次。' })
        ]));
        return;
      }

      data.forEach(function (task) {
        if (!task || typeof task !== 'object') return;
        var status = taskStatus(task);
        var title = typeof task.title === 'string' ? task.title.trim().slice(0, 64) : '';
        var taskId = typeof task.id === 'string' ? task.id.trim() : '';
        var isWaiting = task.waitingApproval === true || status.tone === 'approval';
        var isRunning = !isWaiting && (task.running === true || status.tone === 'running');
        var approvalReqId = typeof task.approvalRequestId === 'string' ? task.approvalRequestId.trim() : '';
        var approvalToolName = taskToolName(task.approvalToolName);
        var activeTools = taskCount(task.activeToolCount);
        var completedTools = taskCount(task.completedToolCount);
        var activeToolNames = Array.isArray(task.activeToolNames)
          ? task.activeToolNames.map(taskToolName).filter(Boolean).slice(0, 4)
          : [];
        var phaseLabel = loopPhaseLabel(task.loopPhase);
        var timestamp = taskCreatedAt(task.createdAtMs);
        var timestampIso = taskCreatedAtIso(task.createdAtMs);
        var evidence = taskEvidence(task);
        var snapshotSequence = taskSnapshotSequence(task, status, phaseLabel, evidence, activeToolNames, activeTools, completedTools);
        var meta = h('div', { class: 'task-card-meta' }, [
          h('span', { class: 'task-tool-count', text: '活动工具 ' + activeTools }),
          h('span', { class: 'task-meta-dot', 'aria-hidden': 'true', text: '·' }),
          h('span', { class: 'task-tool-count', text: '已完成 ' + completedTools })
        ]);
        evidence.forEach(function (item) {
          meta.appendChild(h('span', { class: 'task-evidence', dataset: { tone: item.tone }, text: item.text }));
        });
        if (timestamp && timestampIso) meta.appendChild(h('time', { class: 'task-time', dateTime: timestampIso, text: timestamp }));
        if (phaseLabel) meta.appendChild(h('span', { class: 'task-loop-phase', dataset: { tone: 'running' }, text: phaseLabel }));
        if (activeToolNames.length) {
          meta.appendChild(h('span', {
            class: 'task-active-tools',
            title: '当前工具调用（仅名称）',
            text: '调用：' + activeToolNames.join('、')
          }));
        }
        var sequence = h('ul', {
          class: 'task-snapshot-list',
          role: 'list',
          'aria-label': '运行快照摘要'
        });
        snapshotSequence.forEach(function (step) {
          sequence.appendChild(h('li', { class: 'task-snapshot-step', dataset: { tone: step.tone } }, [
            h('span', { class: 'task-snapshot-step-marker', 'aria-hidden': 'true' }),
            h('span', { class: 'task-snapshot-step-label', text: step.label }),
            h('strong', { class: 'task-snapshot-step-value', text: step.value })
          ]));
        });
        var copyChildren = [
          h('div', { class: 'task-card-titleline' }, [
            h('h3', { class: 'task-card-title', text: title || '未命名任务' }),
            h('span', { class: 'task-status', dataset: { tone: status.tone } }, [
              h('span', { class: 'task-status-dot', 'aria-hidden': 'true' }),
              h('span', { text: status.label })
            ])
          ]),
          meta,
          h('h4', { class: 'task-snapshot-heading', text: '运行快照摘要' }),
          sequence,
          h('p', {
            class: 'task-snapshot-note',
            text: '展示后端当前任务与持久事件摘要；持久记录不等于独立核验，未提供事件日志时不推断工具先后或耗时。'
          })
        ];
        var actionKids = [];
        if (taskId && isWaiting && approvalReqId) {
          if (approvalToolName) {
            actionKids.push(h('span', { class: 'task-approval-tool', text: '审批工具：' + approvalToolName }));
          }
          actionKids.push(h('button', {
            type: 'button', class: 'btn btn--filled btn--sm task-action-approve', text: '批准一次',
            onclick: function () {
              return sendControl('/api/tasks/approve', {
                sessionId: taskId,
                approvalRequestId: approvalReqId,
                decision: 'ALLOW_ONCE',
                requestId: makeRequestId()
              }, '已批准一次', false);
            }
          }));
          actionKids.push(h('button', {
            type: 'button', class: 'btn btn--danger btn--sm task-action-deny', text: '拒绝',
            onclick: function () {
              return sendControl('/api/tasks/approve', {
                sessionId: taskId,
                approvalRequestId: approvalReqId,
                decision: 'DENY',
                requestId: makeRequestId()
              }, '已拒绝操作', false);
            }
          }));
        } else if (taskId && isRunning) {
          actionKids.push(h('button', {
            type: 'button', class: 'btn btn--outlined btn--sm task-action-stop', text: '停止',
            onclick: function () {
              return sendControl('/api/tasks/stop', {
                sessionId: taskId,
                requestId: makeRequestId()
              }, '已发送停止指令', false);
            }
          }));
        }
        if (actionKids.length) {
          copyChildren.push(h('div', { class: 'task-card-actions' }, actionKids));
        }
        list.appendChild(h('article', { class: 'task-card', dataset: { tone: status.tone }, role: 'listitem' }, [
          h('div', { class: 'task-card-copy' }, copyChildren)
        ]));
      });
    }

    function paintSummary(payload, error) {
      if (error) {
        summary.textContent = (loaded ? '更新失败，仍显示上次读取的数据。' : '暂时无法读取任务。') +
          errorText(error) + '。请手动刷新。';
        return;
      }
      var truncated = !!(payload && payload.truncated);
      var total = taskCount(payload && payload.total);
      var shown = data.length;
      summary.textContent = truncated
        ? ('显示 ' + shown + ' / ' + total + ' 项。列表已达上限，请在手表端查看完整任务。')
        : ('已同步 ' + total + ' 项任务。此处只展示任务状态与工具计数。');
    }

    function applyPayload(payload) {
      if (!payload || !Array.isArray(payload.tasks)) throw ApiError('parse', '任务快照格式无效');
      data = payload.tasks.slice(0, 50);
      loaded = true;
      var running = data.filter(function (task) { return task && task.waitingApproval !== true && (task.running === true || taskStatus(task).tone === 'running'); }).length;
      var approvals = data.filter(function (task) { return task && task.waitingApproval === true; }).length;
      active = running + approvals > 0;
      failed = false;
      authFailed = false;
      totalValue.textContent = String(taskCount(payload.total));
      runningValue.textContent = String(running);
      approvalValue.textContent = String(approvals);
      updatedAt.textContent = '更新于 ' + new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', second: '2-digit' }).format(new Date());
      paintList();
      paintSummary(payload, null);
    }

    function schedule() {
      clearTimeout(timer);
      if (taskAutoRefresh && (active || !sseUnsupported) && !failed && !request && !streamController && !document.hidden && board.isConnected) {
        timer = setTimeout(refresh, TASK_REFRESH_MS);
      }
    }

    function paintSyncLabel() {
      syncLabel.textContent = !taskAutoRefresh ? '自动同步已暂停'
        : sseUnsupported ? '运行或待审批时每 ' + (TASK_REFRESH_MS / 1000) + ' 秒刷新'
        : '实时同步任务，断流后自动重连';
    }

    function finish() {
      request = null;
      board.setAttribute('aria-busy', 'false');
      refreshButton.disabled = false;
      refreshButton.classList.remove('is-loading');
    }

    function stopStream() {
      clearTimeout(streamDeadline);
      if (!streamController) return;
      var current = streamController;
      streamController = null;
      current.abort();
    }

    function recoverStream(controller, timedOut) {
      if (streamController !== controller) return;
      stopStream();
      if (!taskAutoRefresh || failed || document.hidden || !board.isConnected) return;
      if (!loaded || timedOut) {
        summary.textContent = '实时连接中断，正在重新读取任务快照…';
        refresh();
      } else {
        summary.textContent = '实时连接中断，仍显示上次快照。' + (TASK_REFRESH_MS / 1000) + ' 秒后重连。';
        schedule();
      }
    }

    function watchStream(controller, timeoutMs) {
      // The watch sends ": ping" every 15s, including when no tasks are active.
      clearTimeout(streamDeadline);
      streamDeadline = setTimeout(function () { recoverStream(controller, true); }, timeoutMs);
    }

    function stop() {
      clearTimeout(timer);
      stopStream();
      if (!request) return;
      if (request.controller) request.controller.abort();
      finish();
    }

    function offline() {
      stop();
      failed = true;
      paintSummary(null, ApiError('network', '网络已断开'));
    }

    function restartUpdates(allowAuthRecovery) {
      if (typeof navigator !== 'undefined' && navigator.onLine === false) return;
      if (authFailed && !allowAuthRecovery) return;
      failed = false;
      if (allowAuthRecovery) authFailed = false;
      if (document.hidden || !board.isConnected || streamController || request) return;
      clearTimeout(timer);
      resumeUpdates();
    }

    function onOnline() {
      restartUpdates(false);
    }

    function resumeUpdates() {
      if (failed || request || document.hidden || !board.isConnected) return;
      if (!evidenceController.loaded) evidenceController.refresh();
      if (taskAutoRefresh && !sseUnsupported) startStream();
      else if (!loaded || (taskAutoRefresh && active)) refresh();
    }

    function onVisibility() {
      if (document.hidden) stop();
      else resumeUpdates();
    }

    function onPageHide() {
      stop();
    }

    function onPageShow() {
      resumeUpdates();
    }

    function parseSseFrames(buffer, onFrame) {
      var normalized = buffer.replace(/\r\n/g, '\n');
      var parts = normalized.split('\n\n');
      var rest = parts.pop();
      parts.forEach(function (chunk) {
        var eventName = 'message';
        var dataLines = [];
        chunk.split('\n').forEach(function (line) {
          if (!line || line.charAt(0) === ':') return;
          var colon = line.indexOf(':');
          var field = colon < 0 ? line : line.slice(0, colon);
          var value = colon < 0 ? '' : line.slice(colon + 1);
          if (value.charAt(0) === ' ') value = value.slice(1);
          if (field === 'event') eventName = value;
          else if (field === 'data') dataLines.push(value);
        });
        if (dataLines.length) onFrame(eventName, dataLines.join('\n'));
      });
      return rest;
    }

    async function startStream() {
      if (sseUnsupported || streamController || failed || !taskAutoRefresh || document.hidden || !board.isConnected) return;
      if (typeof navigator !== 'undefined' && navigator.onLine === false) return offline();
      var controller = typeof AbortController === 'function' ? new AbortController() : null;
      if (!controller) {
        sseUnsupported = true;
        paintSyncLabel();
        if (!loaded) refresh();
        else schedule();
        return;
      }
      streamController = controller;
      if (loaded) summary.textContent = '正在连接实时更新，仍显示上次快照。';
      watchStream(controller, 9000);
      var headers = { Accept: 'text/event-stream' };
      if (state.token) headers['X-Console-Token'] = state.token;
      var res;
      try {
        res = await fetch('/api/tasks/stream', {
          method: 'GET',
          headers: headers,
          cache: 'no-store',
          credentials: 'same-origin',
          signal: controller.signal
        });
      } catch (err) {
        recoverStream(controller);
        return;
      }
      if (streamController !== controller) return;
      if (!res || !res.ok || !res.body || typeof res.body.getReader !== 'function') {
        if (res && (res.status === 401 || res.status === 403)) {
          stop();
          failed = true;
          authFailed = true;
          if (res.status === 403) {
            paintSummary(null, ApiError('forbidden', '请求来源被拒绝', { status: 403 }));
            return;
          }
          state.tokenStatus = 'invalid';
          paintTopbar();
          setAuthBanner();
          paintSummary(null, ApiError('unauthorized', '访问码无效或缺失', { status: 401 }));
          return;
        }
        if (res && (res.status === 404 || res.status === 405 || (res.ok && (!res.body || typeof res.body.getReader !== 'function')))) {
          stopStream();
          sseUnsupported = true;
          paintSyncLabel();
          refresh();
        } else recoverStream(controller);
        return;
      }
      clearTimeout(timer);
      var reader = res.body.getReader();
      var decoder = typeof TextDecoder === 'function' ? new TextDecoder('utf-8') : null;
      var buffer = '';
      try {
        while (streamController === controller && !controller.signal.aborted && !document.hidden && board.isConnected) {
          var next = await reader.read();
          if (streamController !== controller || controller.signal.aborted) break;
          if (!next || next.done) break;
          if (next.value) {
            watchStream(controller, 35000);
            var text = decoder
              ? decoder.decode(next.value, { stream: true })
              : (typeof next.value === 'string' ? next.value : '');
            buffer += text;
            buffer = parseSseFrames(buffer, function (eventName, dataText) {
              if (eventName !== 'tasks' && eventName !== 'message') return;
              var parsed = null;
              try { parsed = JSON.parse(dataText); } catch (e) { parsed = null; }
              if (parsed) {
                applyPayload(parsed);
                streamRevision++;
              }
            });
          }
        }
      } catch (err) {
        // Stream aborted or disconnected; fall back to polling below when still active.
      } finally {
        if (typeof reader.releaseLock === 'function') {
          try { reader.releaseLock(); } catch (e) { /* ignore */ }
        }
        recoverStream(controller);
      }
    }

    async function refresh() {
      if (request || document.hidden) return;
      if (typeof navigator !== 'undefined' && navigator.onLine === false) return offline();
      clearTimeout(timer);
      var revision = streamRevision;
      var current = { controller: typeof AbortController === 'function' ? new AbortController() : null };
      request = current;
      board.setAttribute('aria-busy', 'true');
      refreshButton.disabled = true;
      refreshButton.classList.add('is-loading');
      try {
        var payload = await api('/api/tasks', { timeout: 9000, controller: current.controller });
        if (request !== current || !board.isConnected || revision !== streamRevision) return;
        applyPayload(payload);
        evidenceController.refresh();
        if (taskAutoRefresh && !sseUnsupported && !streamController) startStream();
      } catch (err) {
        if (request !== current || !board.isConnected) return;
        if (err.kind === 'unauthorized' || err.kind === 'forbidden') {
          authFailed = true;
          stopStream();
        } else if (revision !== streamRevision) return;
        failed = true;
        paintSummary(null, err);
        if (!loaded) paintList();
      } finally {
        if (request === current) {
          finish();
          schedule();
        }
      }
    }

    toggle.addEventListener('change', function () {
      taskAutoRefresh = toggle.checked;
      paintSyncLabel();
      if (!taskAutoRefresh) {
        stopStream();
        if (!failed && !request) summary.textContent = loaded ? '已暂停更新，仍显示上次快照。' : '已暂停更新，可手动刷新。';
      } else if (!failed && !sseUnsupported) {
        if (!loaded) summary.textContent = '正在读取任务快照…';
        startStream();
      } else if (!failed && !request) {
        if (!loaded) refresh();
        else summary.textContent = active ? '已恢复定时刷新。' : '暂无运行中或待审批的任务，可手动刷新。';
      }
      schedule();
    });
    document.addEventListener('visibilitychange', onVisibility);
    window.addEventListener('pagehide', onPageHide);
    window.addEventListener('pageshow', onPageShow);
    window.addEventListener('offline', offline);
    window.addEventListener('online', onOnline);
    resumeTaskSync = function () { restartUpdates(true); };
    disposePage = function () {
      stop();
      resumeTaskSync = null;
      evidenceController.dispose();
      document.removeEventListener('visibilitychange', onVisibility);
      window.removeEventListener('pagehide', onPageHide);
      window.removeEventListener('pageshow', onPageShow);
      window.removeEventListener('offline', offline);
      window.removeEventListener('online', onOnline);
    };
    refreshButton.addEventListener('click', refresh);
    board.appendChild(h('div', { class: 'task-workbench-head' }, [
      h('div', { class: 'task-workbench-heading' }, [
        h('span', { class: 'task-eyebrow', text: 'TASK OVERVIEW' }),
        h('h2', { class: 'task-workbench-title', text: '工作中的智能体' }),
        h('p', { class: 'task-workbench-description', text: '查看运行状态与工具进度，审批内容和任务正文不会在此展示。' })
      ]),
      refreshButton
    ]));
    board.appendChild(h('div', { class: 'task-composer' }, [
      composerInput,
      composerButton,
      composerStatus
    ]));
    board.appendChild(metrics);
    board.appendChild(h('div', { class: 'task-workbench-status' }, [
      h('label', { class: 'task-auto' }, [
        h('span', { class: 'switch' }, [
          toggle, h('span', { class: 'switch-track' }, [h('span', { class: 'switch-knob' })])
        ]),
        syncLabel
      ]),
      updatedAt
    ]));
    board.appendChild(summary);
    board.appendChild(list);
    board.appendChild(evidenceController.element);
    board.appendChild(renderBridgeCard());
    paintSyncLabel();
    paintList();
    // renderPage attaches the completed wrapper after this function returns.
    Promise.resolve().then(resumeUpdates);
    return board;
  }

  /* ---------------- 只读运行证据面板 (/api/evidence) ---------------- */
  var EVIDENCE_STAGE_KEYS = ['requested', 'opened', 'accepted', 'succeeded', 'failed', 'unsupported', 'unknown'];
  var EVIDENCE_STAGE_LABELS = {
    requested: '已请求',
    opened: '已打开界面',
    accepted: '已受理',
    succeeded: '执行成功',
    failed: '失败',
    unsupported: '不支持',
    unknown: '未知'
  };
  var EVIDENCE_LIMITATION_LABELS = {
    cursor_existence_is_not_independent_verification: '回执游标存在不等于已完成独立核验',
    no_cross_process_replay_enabled: '未启用跨进程重放（只读视图）',
    no_independent_verifier_wired: '尚未接入独立外部核验器',
    detached_live_snapshot_only: '分离模式下仅展示当前实时快照与本地存储',
    checkpoint_store_unavailable: '检查点存储暂不可读',
    harness_store_unavailable: 'Harness 事件存储暂不可读',
    receipt_ledger_unavailable: '回执账本暂不可读',
    manifest_store_unavailable: '未决调用清单暂不可读',
    recent_invocations_truncated: '最近调用列表已截断（最多 20 条）'
  };

  function escText(value) {
    return String(value == null ? '' : value);
  }

  function safeEvidenceCount(value) {
    var n = Number(value);
    return isFinite(n) && n >= 0 ? Math.floor(n) : 0;
  }

  function isSafeEvidenceSessionFilter(raw) {
    if (!raw) return true;
    if (raw.length > 64 || raw === '.' || raw.indexOf('..') >= 0 || raw.indexOf('/') >= 0 || raw.indexOf('\\') >= 0) {
      return false;
    }
    return /^[A-Za-z0-9_.:-]{1,64}$/.test(raw);
  }

  function renderEvidencePanel() {
    var panel = h('section', { class: 'card evidence-panel', role: 'region', 'aria-label': '运行证据面板' });
    var sourceBadge = h('span', { class: 'badge evidence-source-mode', text: '来源模式：—' });
    var sessionInp = h('input', {
      type: 'text',
      class: 'input input--sm evidence-session-input',
      maxlength: '64',
      placeholder: '按会话 ID 筛选（可选）',
      'aria-label': '证据筛选会话 ID',
      spellcheck: 'false',
      autocomplete: 'off'
    });
    var refreshBtn = h('button', {
      type: 'button',
      class: 'btn btn--outlined btn--sm evidence-refresh-btn',
      text: '刷新证据'
    });
    var verificationBanner = h('div', { class: 'banner banner--warn evidence-verification-banner', role: 'status' });
    var activeValue = h('strong', { class: 'task-metric-value evidence-active-count', text: '—' });
    var waitingValue = h('strong', { class: 'task-metric-value evidence-waiting-count', text: '—' });
    var unknownValue = h('strong', { class: 'task-metric-value evidence-unknown-count', text: '—' });
    var metrics = h('div', { class: 'task-metrics evidence-counts', 'aria-label': '运行计数' }, [
      h('div', { class: 'task-metric' }, [h('span', { class: 'task-metric-label', text: '运行中' }), activeValue]),
      h('div', { class: 'task-metric' }, [h('span', { class: 'task-metric-label', text: '待审批' }), waitingValue]),
      h('div', { class: 'task-metric' }, [h('span', { class: 'task-metric-label', text: '未决/未知' }), unknownValue])
    ]);
    var summaryBox = h('div', { class: 'list evidence-outcome-summary', 'aria-label': '结果阶段统计' });
    var triage = h('div', { class: 'evidence-triage' });
    var recent = [], stageFilter = '', toolFilter = '', pendingOnly = false, phaseButtons = [];
    var invocationsBox = h('div', { class: 'list evidence-invocations', 'aria-label': '最近脱敏调用' });
    var limitationsBox = h('ul', { class: 'list evidence-limitations', 'aria-label': '未验证边界与限制' });
    var statusEl = h('div', { class: 'action-result evidence-status', role: 'status', text: '尚未读取运行证据。' });
    var activeRequest = null;
    var loaded = false;

    function paintVerification(cursorPresent, verifiedIndependently) {
      verificationBanner.textContent = '';
      var hasCursor = cursorPresent === true;
      var verified = verifiedIndependently === true;
      verificationBanner.className = 'banner evidence-verification-banner' + (verified ? '' : ' banner--warn');
      var title = verified
        ? '已完成独立核验'
        : (hasCursor ? '检测到回执游标（未独立核验）' : '未检测到回执游标 · 未独立核验');
      var detail = verified
        ? '外部核验器已确认。'
        : '游标存在不代表独立核验通过；本面板仅提供只读摘要，不提供重放按钮。';
      verificationBanner.appendChild(h('div', { class: 'banner-body' }, [
        h('b', { text: title }),
        h('span', { text: detail })
      ]));
    }

    function paintOutcomeSummary(summary) {
      summaryBox.textContent = '';
      phaseButtons = [];
      stageFilter = toolFilter = '';
      pendingOnly = false;
      var src = summary && typeof summary === 'object' ? summary : null;
      if (!src) {
        summaryBox.appendChild(h('p', { class: 'list-empty', text: '暂无结果阶段统计。' }));
        return;
      }
      var row = h('div', { class: 'banner-actions evidence-stage-row' });
      EVIDENCE_STAGE_KEYS.forEach(function (stage) {
        var button = h('button', {
          type: 'button', class: 'btn btn--sm evidence-stage-badge evidence-stage-' + stage,
          text: EVIDENCE_STAGE_LABELS[stage] + ' ' + String(safeEvidenceCount(src[stage])),
          onclick: function () {
            stageFilter = stageFilter === stage ? '' : stage;
            paintSelection();
          }
        });
        phaseButtons.push(button);
        row.appendChild(button);
      });
      summaryBox.appendChild(row);
      var total = safeEvidenceCount(src.total_count);
      var verifiedCount = safeEvidenceCount(src.verified_count);
      var unverifiedCount = safeEvidenceCount(src.unverified_count);
      summaryBox.appendChild(h('div', {
        class: 'row-hint evidence-summary-totals',
        text: '合计 ' + total + ' · 已核验回执 ' + verifiedCount + ' · 未核验 ' + unverifiedCount
      }));
    }

    function paintInvocations(list) {
      recent = Array.isArray(list) ? list.slice(0, 20).filter(function (v) { return v && typeof v === 'object'; }) : [];
      paintSelection();
    }

    function invocationStage(item) {
      return EVIDENCE_STAGE_KEYS.indexOf(item.stage) >= 0 ? item.stage : 'unknown';
    }

    function paintSelection() {
      phaseButtons.forEach(function (button, i) {
        button.setAttribute('aria-pressed', String(stageFilter === EVIDENCE_STAGE_KEYS[i]));
      });
      var tools = new Map();
      var entries = recent.filter(function (item) {
        var name = escText(item.tool_name || 'unknown_tool');
        var group = tools.get(name) || { total: 0, unverified: 0, failed: 0 };
        group.total++;
        if (item.verified !== true) group.unverified++;
        if (invocationStage(item) === 'failed') group.failed++;
        tools.set(name, group);
        return (!toolFilter || toolFilter === name) && (!stageFilter || stageFilter === invocationStage(item)) &&
          (!pendingOnly || item.verified !== true);
      });
      triage.textContent = '';
      var toolButtons = h('div', { class: 'banner-actions evidence-tools' });
      Array.from(tools.entries()).sort(function (a, b) {
        return b[1].failed - a[1].failed || b[1].unverified - a[1].unverified;
      }).forEach(function (pair) {
        var name = pair[0], group = pair[1];
        toolButtons.appendChild(h('button', {
          type: 'button', class: 'btn btn--sm evidence-tool-filter',
          'aria-pressed': String(toolFilter === name),
          text: name + ' · ' + group.total + ' 次 / ' + group.failed + ' 失败 / ' + group.unverified + ' 未核验',
          onclick: function () { toolFilter = toolFilter === name ? '' : name; paintSelection(); }
        }));
      });
      triage.appendChild(toolButtons);
      triage.appendChild(h('div', { class: 'banner-actions' }, [
        h('button', {
          type: 'button', class: 'btn btn--sm evidence-pending', 'aria-pressed': String(pendingOnly),
          text: '只看未核验', onclick: function () { pendingOnly = !pendingOnly; paintSelection(); }
        }),
        h('button', {
          type: 'button', class: 'btn btn--sm btn--text evidence-reset', text: '清除筛选',
          onclick: function () { stageFilter = toolFilter = ''; pendingOnly = false; paintSelection(); }
        }),
        h('span', { class: 'row-hint', role: 'status', text: '最近调用中匹配 ' + entries.length + ' / ' + recent.length })
      ]));
      invocationsBox.textContent = '';
      if (!entries.length) {
        invocationsBox.appendChild(h('p', { class: 'list-empty', text: recent.length ? '最近调用中没有匹配项。' : '暂无最近工具调用记录。' }));
        return;
      }
      entries.forEach(function (item) {
        if (!item || typeof item !== 'object') return;
        var toolName = escText(item.tool_name || 'unknown_tool');
        var stage = invocationStage(item);
        var reason = escText(item.reason || 'unclassified');
        var status = escText(item.status || stage);
        var verified = item.verified === true;
        invocationsBox.appendChild(h('div', { class: 'memory-item evidence-invocation-item' }, [
          h('div', { class: 'memory-meta' }, [
            h('b', { class: 'evidence-invocation-tool', text: toolName }),
            h('span', {
              class: 'badge evidence-invocation-stage',
              dataset: { tone: verified ? 'ok' : (stage === 'failed' ? 'bad' : 'warn') },
              text: EVIDENCE_STAGE_LABELS[stage] + ' · ' + (verified ? '已核验' : '未核验')
            })
          ]),
          h('div', {
            class: 'row-hint evidence-invocation-meta',
            text: '状态：' + status + ' · 原因：' + reason
          })
        ]));
      });
    }

    function paintLimitations(list) {
      limitationsBox.textContent = '';
      var entries = Array.isArray(list) ? list.slice(0, 12) : [];
      if (!entries.length) {
        limitationsBox.appendChild(h('li', { class: 'list-empty', text: '未上报额外边界限制。' }));
        return;
      }
      entries.forEach(function (code) {
        var key = escText(code);
        var label = EVIDENCE_LIMITATION_LABELS[key] || key;
        limitationsBox.appendChild(h('li', { class: 'row-hint evidence-limitation-item', text: label + ' (' + key + ')' }));
      });
    }

    function applySnapshot(payload) {
      if (!payload || payload.ok !== true) {
        sourceBadge.textContent = '来源模式：不可用';
        activeValue.textContent = '—';
        waitingValue.textContent = '—';
        unknownValue.textContent = '—';
        paintVerification(false, false);
        paintOutcomeSummary(null);
        paintInvocations([]);
        paintLimitations(['cursor_existence_is_not_independent_verification', 'no_cross_process_replay_enabled']);
        statusEl.dataset.tone = 'warn';
        statusEl.textContent = '证据端点未返回有效快照。';
        return;
      }
      var mode = payload.source_mode === 'detached' ? 'detached' : (payload.source_mode === 'standard' ? 'standard' : 'unknown');
      sourceBadge.textContent = '来源模式：' + mode;
      activeValue.textContent = String(safeEvidenceCount(payload.active_run_count));
      waitingValue.textContent = String(safeEvidenceCount(payload.waiting_approval_count));
      unknownValue.textContent = String(safeEvidenceCount(payload.unresolved_unknown_count));
      paintVerification(payload.receipt_cursor_present, payload.verified_independently);
      paintOutcomeSummary(payload.outcome_summary);
      paintInvocations(payload.recent_invocations);
      paintLimitations(payload.limitations);
      statusEl.dataset.tone = 'ok';
      statusEl.textContent = payload.session_id
        ? ('已读取会话 ' + escText(payload.session_id) + ' 的只读证据')
        : '已读取全部会话的只读运行证据';
    }

    async function refresh() {
      var filter = String(sessionInp.value || '').trim();
      if (!isSafeEvidenceSessionFilter(filter)) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '会话 ID 格式无效（禁止路径分隔符或 ..）';
        return;
      }
      if (activeRequest && activeRequest.controller) {
        activeRequest.controller.abort();
      }
      var current = { controller: typeof AbortController === 'function' ? new AbortController() : null };
      activeRequest = current;
      refreshBtn.disabled = true;
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '正在读取运行证据…';
      var path = filter ? ('/api/evidence?sessionId=' + encodeURIComponent(filter)) : '/api/evidence';
      try {
        var payload = await api(path, { method: 'GET', timeout: 9000, controller: current.controller });
        if (activeRequest !== current) return;
        loaded = true;
        applySnapshot(payload);
      } catch (err) {
        if (activeRequest !== current) return;
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '读取证据失败：' + errorText(err);
      } finally {
        if (activeRequest === current) {
          activeRequest = null;
          refreshBtn.disabled = false;
        }
      }
    }

    function dispose() {
      if (activeRequest && activeRequest.controller) {
        activeRequest.controller.abort();
      }
      activeRequest = null;
    }

    refreshBtn.addEventListener('click', refresh);
    sessionInp.addEventListener('keydown', function (e) {
      if (e && e.key === 'Enter') {
        if (typeof e.preventDefault === 'function') e.preventDefault();
        refresh();
      }
    });

    panel.appendChild(h('div', { class: 'task-workbench-head evidence-head' }, [
      h('div', { class: 'task-workbench-heading' }, [
        h('span', { class: 'task-eyebrow', text: 'RUNTIME EVIDENCE' }),
        h('h2', { class: 'task-workbench-title', text: '运行与验证证据（只读）' }),
        h('p', { class: 'task-workbench-description', text: '汇总检查点、回执与结果核验计数，不含提示词、参数、输出正文或密钥。' })
      ]),
      h('div', { class: 'banner-actions' }, [sourceBadge, refreshBtn])
    ]));
    panel.appendChild(h('div', { class: 'field evidence-filter' }, [sessionInp]));
    panel.appendChild(verificationBanner);
    panel.appendChild(metrics);
    panel.appendChild(h('h3', { class: 'group-title', text: '结果阶段分布' }));
    panel.appendChild(summaryBox);
    panel.appendChild(h('h3', { class: 'group-title', text: '最近调用（已脱敏，最多 20 条）' }));
    panel.appendChild(triage);
    panel.appendChild(invocationsBox);
    panel.appendChild(h('h3', { class: 'group-title', text: '未验证边界与限制' }));
    panel.appendChild(limitationsBox);
    panel.appendChild(statusEl);

    paintVerification(false, false);
    paintOutcomeSummary(null);
    paintInvocations([]);
    paintLimitations(['cursor_existence_is_not_independent_verification', 'no_cross_process_replay_enabled']);

    return {
      element: panel,
      refresh: refresh,
      dispose: dispose,
      get loaded() { return loaded; }
    };
  }

  /* ---------------- 本机桥（临时终端） ---------------- */
  function generateBridgeToken() {
    if (typeof crypto === 'undefined' || !crypto || typeof crypto.getRandomValues !== 'function') {
      return '';
    }
    var bytes = new Uint8Array(16);
    crypto.getRandomValues(bytes);
    var out = '';
    for (var i = 0; i < bytes.length; i++) {
      out += bytes[i].toString(16).padStart(2, '0');
    }
    return out;
  }

  function safeBridgeOrigin() {
    var candidate = '';
    if (typeof location !== 'undefined' && location) {
      if (typeof location.origin === 'string' && location.origin && location.origin !== 'null') {
        candidate = location.origin;
      } else if (location.protocol && location.host) {
        candidate = location.protocol + '//' + location.host;
      }
    }
    return /^https?:\/\/[A-Za-z0-9.\[\]:-]+$/.test(candidate) ? candidate : '';
  }

  function safeBridgePort(raw) {
    var n = parseInt(String(raw || '').trim(), 10);
    return (isFinite(n) && n >= 1 && n <= 65535) ? n : 18765;
  }

  var BRIDGE_SCRIPT_SHA256 = {
    py: 'ddbf3dd8ef71e240ef1986bd849ca7e6334ea195397eeab7833dac30b1eeb535',
    ps: 'bd863ffdb2e1e2939bb04e6025a9ae4787ff41d694aee9491de6766d15232c4b'
  };

  function buildBridgeCommands(origin, port, token) {
    if (!token || !/^[0-9a-f]{32}$/.test(token)) {
      return {
        py: '（未生成一次性配对码，请展开卡片或点击「重新生成配对码」）',
        ps: '（未生成一次性配对码，请展开卡片或点击「重新生成配对码」）'
      };
    }
    var safeOrigin = /^https?:\/\/[A-Za-z0-9.\[\]:-]+$/.test(origin || '') ? origin : '';
    var safePort = safeBridgePort(port);
    var baseUrl = safeOrigin || 'http://<WATCH_IP>:<PORT>';
    var pyArgs = ["'bridge.py'", "'--port'", "'" + safePort + "'", "'--root'", "'.'", "'--token'", "'" + token + "'"];
    if (safeOrigin) {
      pyArgs.push("'--origin'", "'" + safeOrigin + "'");
    }
    var py = 'python3 -c "import hashlib,urllib.request,sys;s=urllib.request.urlopen(\'' + baseUrl +
      '/bridge.py\').read();hashlib.sha256(s).hexdigest()==\'' + BRIDGE_SCRIPT_SHA256.py +
      '\' or sys.exit(\'bridge.py integrity check failed\');sys.argv=[' + pyArgs.join(',') +
      '];exec(compile(s.decode(\'utf-8\'),\'bridge.py\',\'exec\'),{\'__name__\':\'__main__\'})"';
    var ps = "$tmp=Join-Path $env:TEMP ('krono-bridge-'+[guid]::NewGuid().ToString('N')+'.ps1');try{Invoke-WebRequest -Uri '" + baseUrl +
      "/bridge.ps1' -OutFile $tmp;$sha=[Security.Cryptography.SHA256]::Create();try{$actual=[BitConverter]::ToString($sha.ComputeHash([IO.File]::ReadAllBytes($tmp))).Replace('-','').ToLowerInvariant()}finally{$sha.Dispose()};if($actual -ne '" +
      BRIDGE_SCRIPT_SHA256.ps + "'){throw 'bridge.ps1 integrity check failed'};&([scriptblock]::Create([IO.File]::ReadAllText($tmp))) -Port " + safePort +
      " -Root '.' -Token '" + token + "'" +
      (safeOrigin ? " -Origin '" + safeOrigin + "'" : '') +
      '}finally{Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue}';
    return { py: py, ps: ps };
  }

  function renderBridgeCard() {
    var bridgeToken = '';
    var connected = false;
    var portInput = h('input', {
      type: 'number',
      min: '1',
      max: '65535',
      value: '18765',
      class: 'input input--sm bridge-port',
      'aria-label': '本机桥端口'
    });
    var statusEl = h('span', { class: 'bridge-status', dataset: { tone: 'idle' }, text: '未连接' });
    var noticeEl = h('p', {
      class: 'bridge-notice',
      text: '启动前检查下载脚本是否与此页面版本一致；此摘要由同一控制台页面提供，不验证来源。关掉终端立刻失效。一次性配对码仅驻留当前页面内存，绝不写入浏览器存储。'
    });
    var pyCode = h('code', { class: 'bridge-cmd-py', text: '' });
    var psCode = h('code', { class: 'bridge-cmd-ps', text: '' });
    var copyPyBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm', text: '复制 Python 命令' });
    var copyPsBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm', text: '复制 PowerShell 命令' });
    var regenBtn = h('button', { type: 'button', class: 'btn btn--text btn--sm', text: '重新生成配对码' });
    var connectBtn = h('button', { type: 'button', class: 'btn btn--filled btn--sm bridge-connect-btn', text: '连接本机桥' });
    var disconnectBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm bridge-disconnect-btn', text: '断开' });
    var pathInput = h('input', {
      type: 'text',
      class: 'input input--sm bridge-path',
      placeholder: '相对路径（留空列根目录，如 note.txt）',
      'aria-label': '工作目录相对路径',
      spellcheck: 'false',
      autocomplete: 'off'
    });
    var fileArea = h('textarea', {
      class: 'textarea bridge-file-content',
      rows: '6',
      placeholder: '文件内容（UTF-8，上限 256KB）',
      'aria-label': '文件内容',
      spellcheck: 'false'
    });
    var cmdInput = h('input', {
      type: 'text',
      class: 'input input--sm bridge-exec-input',
      placeholder: '在授权工作目录内执行命令',
      'aria-label': '终端命令',
      spellcheck: 'false',
      autocomplete: 'off'
    });
    var listBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm', text: '列目录' });
    var readBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm', text: '读文件' });
    var writeBtn = h('button', { type: 'button', class: 'btn btn--outlined btn--sm', text: '写文件' });
    var execBtn = h('button', { type: 'button', class: 'btn btn--tonal btn--sm', text: '运行命令' });
    var outputEl = h('pre', { class: 'bridge-output', text: '' });
    var workspace = h('div', { class: 'bridge-workspace', hidden: true }, [
      h('div', { class: 'bridge-row' }, [pathInput, listBtn, readBtn, writeBtn]),
      fileArea,
      h('div', { class: 'bridge-row' }, [cmdInput, execBtn]),
      outputEl
    ]);

    function paintCommands() {
      var cmds = buildBridgeCommands(safeBridgeOrigin(), portInput.value, bridgeToken);
      pyCode.textContent = cmds.py;
      psCode.textContent = cmds.ps;
    }

    function ensureToken() {
      if (bridgeToken) return true;
      var generated = generateBridgeToken();
      if (!generated) {
        statusEl.dataset.tone = 'bad';
        statusEl.textContent = '当前环境不支持安全随机数';
        paintCommands();
        return false;
      }
      bridgeToken = generated;
      paintCommands();
      return true;
    }

    function setConnected(flag, label) {
      connected = !!flag;
      workspace.hidden = !connected;
      statusEl.dataset.tone = connected ? 'ok' : 'idle';
      statusEl.textContent = label || (connected ? '已连接' : '未连接');
    }

    function resetBridgeState() {
      bridgeToken = '';
      connected = false;
      workspace.hidden = true;
      fileArea.value = '';
      cmdInput.value = '';
      outputEl.textContent = '';
      statusEl.dataset.tone = 'idle';
      statusEl.textContent = '已断开（内存配对码已清空）';
      paintCommands();
    }

    async function copyText(text, label) {
      if (!bridgeToken) {
        showToast('请先展开卡片生成配对码', 'warn');
        return;
      }
      try {
        if (typeof navigator !== 'undefined' && navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
          await navigator.clipboard.writeText(text);
          showToast('已复制 ' + label);
          return;
        }
      } catch (e) { /* 回退到提示 */ }
      showToast('请手动选中命令复制', 'warn');
    }

    async function bridgeFetch(path, opts) {
      opts = opts || {};
      if (!bridgeToken) throw new Error('未生成一次性配对码');
      var port = safeBridgePort(portInput.value);
      var headers = { Accept: 'application/json', 'X-Bridge-Token': bridgeToken };
      var body;
      if (opts.json !== undefined) {
        headers['Content-Type'] = 'application/json; charset=utf-8';
        body = JSON.stringify(opts.json);
      }
      var res = await fetch('http://127.0.0.1:' + port + path, {
        method: opts.method || 'GET',
        headers: headers,
        body: body,
        mode: 'cors',
        credentials: 'omit',
        cache: 'no-store'
      });
      var raw = await res.text();
      var data = raw ? JSON.parse(raw) : null;
      if (!res.ok) throw new Error((data && data.error) ? String(data.error) : ('HTTP ' + res.status));
      return data;
    }

    var details = h('details', { class: 'bridge-card' }, [
      h('summary', { class: 'bridge-summary' }, [
        h('span', { class: 'bridge-title', text: '本机桥（临时终端）' }),
        statusEl
      ]),
      h('div', { class: 'bridge-body' }, [
        noticeEl,
        h('div', { class: 'bridge-row' }, [
          h('label', { class: 'bridge-label', text: '端口' }),
          portInput,
          regenBtn,
          connectBtn,
          disconnectBtn
        ]),
        h('div', { class: 'bridge-cmd-block' }, [
          h('div', { class: 'bridge-cmd-head' }, [h('span', { text: 'Python 3 一行启动' }), copyPyBtn]),
          h('pre', { class: 'bridge-cmd-pre' }, [pyCode])
        ]),
        h('div', { class: 'bridge-cmd-block' }, [
          h('div', { class: 'bridge-cmd-head' }, [h('span', { text: 'Windows PowerShell 一行启动' }), copyPsBtn]),
          h('pre', { class: 'bridge-cmd-pre' }, [psCode])
        ]),
        workspace
      ])
    ]);

    details.addEventListener('toggle', function () {
      if (details.open) {
        ensureToken();
      }
    });
    portInput.addEventListener('input', paintCommands);
    regenBtn.addEventListener('click', function () {
      bridgeToken = '';
      setConnected(false, '未连接');
      ensureToken();
    });
    copyPyBtn.addEventListener('click', function () { return copyText(pyCode.textContent, 'Python 命令'); });
    copyPsBtn.addEventListener('click', function () { return copyText(psCode.textContent, 'PowerShell 命令'); });
    disconnectBtn.addEventListener('click', resetBridgeState);
    connectBtn.addEventListener('click', async function () {
      if (!ensureToken()) return;
      statusEl.dataset.tone = 'running';
      statusEl.textContent = '连接中…';
      try {
        var info = await bridgeFetch('/health');
        var name = (info && info.rootName) ? (' · ' + String(info.rootName)) : '';
        setConnected(true, '已连接' + name);
      } catch (err) {
        setConnected(false, '连接失败：' + (err && err.message ? err.message : '无法访问本机桥'));
      }
    });
    listBtn.addEventListener('click', async function () {
      try {
        var res = await bridgeFetch('/files?path=' + encodeURIComponent(String(pathInput.value || '').trim()));
        outputEl.textContent = JSON.stringify(res.entries || [], null, 2);
      } catch (err) {
        outputEl.textContent = '列目录失败：' + (err && err.message ? err.message : 'error');
      }
    });
    readBtn.addEventListener('click', async function () {
      try {
        var res = await bridgeFetch('/file?path=' + encodeURIComponent(String(pathInput.value || '').trim()));
        fileArea.value = typeof res.content === 'string' ? res.content : '';
        outputEl.textContent = '已读取 ' + (res.path || '') + ' (' + (res.bytes || 0) + ' B)';
      } catch (err) {
        outputEl.textContent = '读文件失败：' + (err && err.message ? err.message : 'error');
      }
    });
    writeBtn.addEventListener('click', async function () {
      try {
        var res = await bridgeFetch('/file', {
          method: 'PUT',
          json: { path: String(pathInput.value || '').trim(), content: String(fileArea.value || '') }
        });
        outputEl.textContent = '已写入 ' + (res.path || '') + ' (' + (res.bytes || 0) + ' B)';
      } catch (err) {
        outputEl.textContent = '写文件失败：' + (err && err.message ? err.message : 'error');
      }
    });
    execBtn.addEventListener('click', async function () {
      var cmd = String(cmdInput.value || '').trim();
      if (!cmd) return;
      try {
        var res = await bridgeFetch('/exec', { method: 'POST', json: { cmd: cmd, timeoutSec: 15 } });
        outputEl.textContent = 'exitCode=' + res.exitCode +
          (res.timedOut ? ' [TIMED OUT]' : '') +
          (res.truncated ? ' [TRUNCATED]' : '') +
          '\n' + (res.stdout || '') + (res.stderr ? ('\n[stderr]\n' + res.stderr) : '');
      } catch (err) {
        outputEl.textContent = '执行失败：' + (err && err.message ? err.message : 'error');
      }
    });

    paintCommands();
    return details;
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
    if (opts.keepPage && state.rendered) {
      syncAll();
      if (state.page === 'tasks' && resumeTaskSync) resumeTaskSync();
    } else renderPage();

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
    window.addEventListener('online', function () {
      load({ silent: true, keepPage: state.page === 'tasks' });
    });

    load({ silent: false });
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', boot);
  else boot();
})();
