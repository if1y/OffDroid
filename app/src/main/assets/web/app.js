(() => {
  'use strict';

  const TOKEN_KEY = 'offdroid_token';
  const DAYS = [[1, '一'], [2, '二'], [3, '三'], [4, '四'], [5, '五'], [6, '六'], [7, '日']];
  const STATUS_TEXT = {
    downloading: '下载中',
    saving: '正在保存',
    queued: '排队中',
    paused: '已暂停',
    waiting_window: '等待时段',
    waiting_network: '等待网络',
    retrying: '等待重试',
    completed: '已完成',
    failed: '失败'
  };

  const $ = (id) => document.getElementById(id);

  let token = localStorage.getItem(TOKEN_KEY) || '';
  let state = null;
  let pollTimer = null;
  let toastTimer = null;
  let settingsDirty = false;
  let lastSettingsKey = '';
  let windowsDraft = [];
  let pendingDelete = null;
  let connected = false;
  let lastError = '';
  const taskCache = new Map();

  function adoptHashToken() {
    const hash = location.hash || '';
    if (!hash.startsWith('#t=')) return;
    try {
      token = decodeURIComponent(hash.slice(3));
    } catch (_) {
      token = hash.slice(3);
    }
    if (token) localStorage.setItem(TOKEN_KEY, token);
    history.replaceState(null, '', location.pathname + location.search);
  }

  async function api(path, options = {}) {
    const headers = Object.assign({ 'X-OffDroid-Token': token }, options.headers || {});
    if (options.body) headers['Content-Type'] = 'application/json';
    const response = await fetch(path, {
      method: options.method || 'GET',
      headers,
      body: options.body,
      cache: 'no-store'
    });
    let data = null;
    try { data = await response.json(); } catch (_) { data = null; }
    if (!response.ok) {
      const message = (data && data.error && data.error.message) || ('请求失败（HTTP ' + response.status + '）');
      const error = new Error(message);
      error.status = response.status;
      throw error;
    }
    return data;
  }

  function schedulePoll() {
    clearTimeout(pollTimer);
    pollTimer = setTimeout(poll, 1000);
  }

  async function poll() {
    clearTimeout(pollTimer);
    if (document.visibilityState !== 'visible') return;
    try {
      const next = await api('/api/v1/state');
      state = next;
      connected = true;
      lastError = '';
      hideGate();
      renderAll();
      schedulePoll();
    } catch (error) {
      if (error.status === 401) {
        connected = false;
        showGate('需要访问密码（可在手机 OffDroid 页面设置/查看）。如果已关闭密码，请清空后重试。');
        renderConnection();
        return;
      }
      connected = false;
      lastError = error.message || '网络错误';
      renderConnection();
      schedulePoll();
    }
  }

  function pollNow() {
    clearTimeout(pollTimer);
    poll();
  }

  function showGate(message) {
    token = '';
    localStorage.removeItem(TOKEN_KEY);
    clearTimeout(pollTimer);
    $('tokenGate').classList.remove('hidden');
    if (message) $('gateMessage').textContent = message;
    $('tokenInput').value = '';
    $('tokenInput').placeholder = '访问密码（无密码可留空）';
    setTimeout(() => $('tokenInput').focus(), 60);
  }

  function hideGate() {
    $('tokenGate').classList.add('hidden');
  }

  function handleError(error) {
    if (error.status === 401) {
      connected = false;
      showGate('访问密码无效或已更换，请重新输入。');
      renderConnection();
      return;
    }
    toast(error.message || '操作失败', true);
  }

  function renderAll() {
    renderConnection();
    renderHero();
    renderTasks();
    renderSettings();
  }

  function renderConnection() {
    const pill = $('connPill');
    const text = $('connText');
    pill.classList.remove('online', 'waiting', 'offline');
    if (!token) {
      pill.classList.add('offline');
      text.textContent = '未连接';
    } else if (!connected) {
      pill.classList.add('offline');
      text.textContent = '已断开';
    } else if (state && !state.windowActive) {
      pill.classList.add('waiting');
      text.textContent = '等待时段';
    } else {
      pill.classList.add('online');
      text.textContent = '运行中';
    }
    const banner = $('banner');
    if (!connected && token && lastError) {
      banner.textContent = '无法连接 OffDroid：' + lastError + '。请确认手机服务仍在运行，且本设备与手机在同一局域网。';
      banner.classList.remove('hidden');
    } else {
      banner.classList.add('hidden');
    }
  }

  function renderHero() {
    if (!state) return;
    $('curSpeed').textContent = formatSpeed(state.currentBps);
    $('limitHint').textContent = state.settings.maxBps > 0 ? '上限 ' + formatSpeed(state.settings.maxBps) : '不限速';
    $('windowState').textContent = state.windowActive ? '进行中' : '等待中';
    $('activeCount').textContent = String(state.tasks.filter((t) => t.status === 'downloading' || t.status === 'saving').length);
    $('totalCount').textContent = String(state.tasks.length);

    const next = state.nextBoundaryEpochMs;
    if (next == null) {
      $('windowText').textContent = (state.settings.windows || []).length === 0
        ? '未设置下载时段 · 全天可下载'
        : (state.windowActive ? '下载时段进行中' : '等待下载时段');
    } else {
      const remaining = Math.max(0, next - state.nowEpochMs);
      $('windowText').textContent = (state.windowActive ? '下载时段进行中 · ' : '当前不在下载时段 · ')
        + formatDuration(remaining) + (state.windowActive ? ' 后结束' : ' 后开始');
    }
  }

  function renderTasks() {
    const tasks = state ? state.tasks : [];
    const container = $('tasks');
    const empty = $('emptyState');
    $('taskMeta').textContent = tasks.length ? tasks.length + ' 个任务' : '';
    if (!tasks.length) {
      for (const entry of taskCache.values()) entry.node.remove();
      taskCache.clear();
      container.innerHTML = '';
      empty.classList.remove('hidden');
      return;
    }
    empty.classList.add('hidden');

    const seen = new Set();
    tasks.forEach((task, index) => {
      seen.add(task.id);
      let entry = taskCache.get(task.id);
      if (!entry) {
        entry = createTaskNode();
        taskCache.set(task.id, entry);
      }
      updateTaskNode(entry, task);
      if (container.children[index] !== entry.node) container.appendChild(entry.node);
    });
    for (const [id, entry] of Array.from(taskCache.entries())) {
      if (!seen.has(id)) {
        entry.node.remove();
        taskCache.delete(id);
      }
    }
  }

  function createTaskNode() {
    const node = document.createElement('article');
    node.className = 'task';
    node.innerHTML =
      '<div class="task-top">'
      + '<div class="task-title-wrap">'
      + '<h3 class="task-title" data-role="title"></h3>'
      + '<div class="task-url" data-role="url"></div>'
      + '</div>'
      + '<span class="status" data-role="status"></span>'
      + '</div>'
      + '<div class="progress-wrap">'
      + '<div class="progress-track" data-role="track"><div class="progress-fill" data-role="fill"></div></div>'
      + '<div class="progress-meta"><div class="left" data-role="left"></div><div class="right" data-role="right"></div></div>'
      + '</div>'
      + '<div class="error-line hidden" data-role="error"></div>'
      + '<div class="task-actions" data-role="actions"></div>';
    const find = (role) => node.querySelector('[data-role="' + role + '"]');
    return {
      node: node,
      title: find('title'),
      url: find('url'),
      status: find('status'),
      track: find('track'),
      fill: find('fill'),
      left: find('left'),
      right: find('right'),
      error: find('error'),
      actions: find('actions'),
      actionKey: ''
    };
  }

  function updateTaskNode(entry, task) {
    const status = STATUS_TEXT[task.status] ? task.status : 'queued';
    const statusText = STATUS_TEXT[status] || task.status;
    const completed = task.status === 'completed';
    const known = task.totalBytes > 0 || (completed && task.totalBytes === 0);
    const failed = task.status === 'failed';
    const active = task.status === 'downloading' || task.status === 'saving';
    const indeterminate = !known && active;
    let percent = 0;
    if (completed) percent = 100;
    else if (known) percent = Math.max(0, Math.min(100, (task.bytesDownloaded / task.totalBytes) * 100));

    const fillClass = completed ? 'progress-fill complete' : (failed ? 'progress-fill failed' : 'progress-fill');
    const trackClass = indeterminate ? 'progress-track indeterminate' : 'progress-track';
    const fillWidth = indeterminate ? 34 : percent;

    const left = [];
    if (known) {
      left.push('<span>' + esc(formatBytes(task.bytesDownloaded)) + ' / ' + esc(formatBytes(task.totalBytes)) + '</span>');
      if (!completed && !failed) left.push('<span>' + percent.toFixed(1) + '%</span>');
    } else {
      left.push('<span>' + esc(formatBytes(task.bytesDownloaded)) + ' · 大小未知</span>');
    }
    if (task.segmentsTotal > 1) left.push('<span class="chip">' + task.segmentsTotal + ' 线程</span>');
    if (active && task.segmentsTotal > 1) left.push('<span class="chip">' + task.segmentsDone + '/' + task.segmentsTotal + ' 段</span>');
    if (completed && task.finalName) left.push('<span class="chip">已保存为 ' + esc(task.finalName) + '</span>');

    const right = [];
    if (task.status === 'downloading') {
      if (task.speedBps > 0) right.push('<span>' + esc(formatSpeed(task.speedBps)) + '</span>');
      if (known && task.speedBps > 0) {
        const remaining = Math.max(0, task.totalBytes - task.bytesDownloaded);
        right.push('<span>剩余 ' + esc(formatDuration((remaining / task.speedBps) * 1000)) + '</span>');
      }
    } else if (task.status === 'saving') {
      right.push('<span>正在写入下载目录…</span>');
    } else if (task.status === 'retrying' && task.retryAtEpochMs && state) {
      right.push('<span>约 ' + esc(formatDuration(Math.max(0, task.retryAtEpochMs - state.nowEpochMs))) + ' 后重试</span>');
    }

    entry.title.textContent = task.fileName;
    entry.url.textContent = task.url;
    entry.url.title = task.url;
    entry.status.className = 'status status-' + status;
    entry.status.textContent = statusText;
    entry.track.className = trackClass;
    entry.fill.className = fillClass;
    entry.fill.style.width = fillWidth.toFixed(2) + '%';
    entry.left.innerHTML = left.join('');
    entry.right.innerHTML = right.join('');

    if (task.error) {
      entry.error.textContent = task.error;
      entry.error.classList.remove('hidden');
    } else {
      entry.error.textContent = '';
      entry.error.classList.add('hidden');
    }

    const actionKey = task.status + '|' + task.id;
    if (entry.actionKey !== actionKey) {
      entry.actions.innerHTML = taskActionsHtml(task);
      entry.actionKey = actionKey;
    }
  }

  function taskActionsHtml(task) {
    let actions = '';
    if (['downloading', 'queued', 'waiting_window', 'waiting_network', 'retrying'].includes(task.status)) {
      actions += actionButton(task.id, 'pause', '暂停', 'btn-secondary');
    } else if (task.status === 'paused') {
      actions += actionButton(task.id, 'resume', '继续', 'btn-primary');
    } else if (task.status === 'failed') {
      actions += actionButton(task.id, 'retry', '重试', 'btn-primary');
    } else if (task.status === 'saving') {
      actions += '<span class="muted" style="font-size:12px;padding:6px 2px;">正在保存…</span>';
    }
    actions += '<span class="spacer"></span>';
    actions += '<button type="button" class="btn btn-icon-danger" data-action="delete" data-id="' + esc(task.id) + '">删除</button>';
    return actions;
  }

  function actionButton(id, action, label, style) {
    return '<button type="button" class="btn ' + style + '" data-action="' + action + '" data-id="' + esc(id) + '">' + esc(label) + '</button>';
  }

  function renderSettings() {
    if (!state) return;
    const key = JSON.stringify(state.settings);
    if (settingsDirty || key === lastSettingsKey) return;
    lastSettingsKey = key;
    const settings = state.settings;
    const useMb = settings.maxBps >= 1024 * 1024;
    const unit = useMb ? 'mb' : 'kb';
    $('limitUnit').value = unit;
    $('limitInput').value = formatNumber(settings.maxBps / (useMb ? 1024 * 1024 : 1024));
    $('connections').value = String(settings.connectionsPerTask);
    windowsDraft = (settings.windows || []).map((window) => ({
      days: Array.from(new Set(window.days)).sort((a, b) => a - b),
      startMinute: window.startMinute,
      endMinute: window.endMinute
    }));
    renderWindows();
  }

  function renderWindows() {
    const container = $('windows');
    if (!windowsDraft.length) {
      container.innerHTML = '<div class="empty-inline">未设置时段 · 全天可下载</div>';
      return;
    }
    container.innerHTML = windowsDraft.map((window, index) => {
      const chips = DAYS.map(([day, label]) =>
        '<button type="button" class="day-chip' + (window.days.includes(day) ? ' active' : '')
        + '" data-day="' + day + '" data-index="' + index + '" aria-pressed="' + (window.days.includes(day) ? 'true' : 'false') + '">'
        + label + '</button>'
      ).join('');
      return '<div class="window-row" data-index="' + index + '">'
        + '<div class="window-days">' + chips + '</div>'
        + '<div class="window-times">'
        + '<input type="time" data-field="start" data-index="' + index + '" value="' + minutesToTime(window.startMinute) + '" aria-label="开始时间">'
        + '<span>至</span>'
        + '<input type="time" data-field="end" data-index="' + index + '" value="' + minutesToTime(window.endMinute) + '" aria-label="结束时间">'
        + '<button type="button" class="remove-window" data-remove="' + index + '" aria-label="删除时段">×</button>'
        + '</div>'
        + '</div>';
    }).join('');
  }

  function collectSettings() {
    const value = Number($('limitInput').value);
    if (!Number.isFinite(value) || value < 0) throw new Error('限速请输入不小于 0 的数字');
    const multiplier = $('limitUnit').value === 'mb' ? 1024 * 1024 : 1024;
    const maxBps = Math.round(value * multiplier);
    if (maxBps > 10 * 1024 * 1024 * 1024) throw new Error('限速数值过大');
    const connections = Number($('connections').value);
    if (!Number.isInteger(connections) || connections < 1 || connections > 8) throw new Error('线程数不正确');
    const windows = windowsDraft.map((window) => {
      if (!window.days.length) throw new Error('请为每个时段选择至少一天');
      if (window.startMinute === window.endMinute) throw new Error('开始时间和结束时间不能相同');
      return {
        days: window.days.slice().sort((a, b) => a - b),
        startMinute: window.startMinute,
        endMinute: window.endMinute
      };
    });
    return { maxBps: maxBps, connectionsPerTask: connections, windows: windows };
  }

  async function saveSettings() {
    if (!state) {
      toast('尚未连接到 OffDroid，请稍候', true);
      return;
    }
    let payload;
    try {
      payload = collectSettings();
    } catch (error) {
      toast(error.message, true);
      return;
    }
    $('saveSpeed').disabled = true;
    $('saveWindows').disabled = true;
    try {
      const updated = await api('/api/v1/settings', { method: 'POST', body: JSON.stringify(payload) });
      state = updated;
      settingsDirty = false;
      lastSettingsKey = '';
      toast('设置已保存');
      renderAll();
      pollNow();
    } catch (error) {
      handleError(error);
    } finally {
      $('saveSpeed').disabled = false;
      $('saveWindows').disabled = false;
    }
  }

  function openDelete(task) {
    if (!task) return;
    pendingDelete = task;
    $('deleteText').textContent = '确定删除“' + task.fileName + '”吗？未完成任务的临时文件会一并清除。';
    const row = $('deleteFileRow');
    if (task.status === 'completed') {
      row.classList.remove('hidden');
      $('deleteFile').checked = false;
    } else {
      row.classList.add('hidden');
      $('deleteFile').checked = false;
    }
    const dialog = $('deleteDialog');
    if (typeof dialog.showModal === 'function') {
      dialog.showModal();
    } else if (confirm('确定删除“' + task.fileName + '”吗？')) {
      confirmDelete();
    }
  }

  async function confirmDelete() {
    if (!pendingDelete) return;
    const task = pendingDelete;
    const removeFile = task.status === 'completed' && $('deleteFile').checked;
    const button = $('confirmDelete');
    button.disabled = true;
    try {
      await api('/api/v1/tasks/' + encodeURIComponent(task.id) + '?deleteFile=' + (removeFile ? 'true' : 'false'), { method: 'DELETE' });
      const dialog = $('deleteDialog');
      if (dialog.open) dialog.close();
      pendingDelete = null;
      toast(removeFile ? '任务和文件已删除' : '任务已删除');
      pollNow();
    } catch (error) {
      handleError(error);
    } finally {
      button.disabled = false;
    }
  }

  async function onTaskAction(event) {
    const button = event.target.closest('button[data-action]');
    if (!button) return;
    const action = button.dataset.action;
    const id = button.dataset.id;
    const task = state ? state.tasks.find((item) => item.id === id) : null;
    if (action === 'delete') {
      openDelete(task);
      return;
    }
    button.disabled = true;
    try {
      await api('/api/v1/tasks/' + encodeURIComponent(id) + '/' + action, { method: 'POST' });
      pollNow();
    } catch (error) {
      handleError(error);
    } finally {
      button.disabled = false;
    }
  }

  async function addTask(event) {
    event.preventDefault();
    const input = $('urlInput');
    const url = input.value.trim();
    if (!url) return;
    const button = $('addBtn');
    button.disabled = true;
    try {
      await api('/api/v1/tasks', { method: 'POST', body: JSON.stringify({ url: url }) });
      input.value = '';
      toast('已添加下载任务');
      pollNow();
    } catch (error) {
      handleError(error);
    } finally {
      button.disabled = false;
    }
  }

  function toast(message, isError = false) {
    const element = $('toast');
    element.textContent = message;
    element.classList.toggle('error', isError);
    element.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => element.classList.add('hidden'), 2800);
  }

  function formatBytes(bytes) {
    if (!Number.isFinite(bytes) || bytes < 0) return '--';
    if (bytes < 1024) return Math.round(bytes) + ' B';
    const units = ['KB', 'MB', 'GB', 'TB'];
    let value = bytes / 1024;
    let index = 0;
    while (value >= 1024 && index < units.length - 1) {
      value /= 1024;
      index += 1;
    }
    const digits = value >= 100 ? 0 : (value >= 10 ? 1 : 2);
    return value.toFixed(digits) + ' ' + units[index];
  }

  function formatSpeed(bytesPerSecond) {
    return formatBytes(Math.max(0, bytesPerSecond || 0)) + '/s';
  }

  function formatDuration(ms) {
    let seconds = Math.max(0, Math.round(ms / 1000));
    if (seconds < 60) return seconds + ' 秒';
    const minutes = Math.floor(seconds / 60);
    seconds %= 60;
    if (minutes < 60) return minutes + ' 分 ' + seconds + ' 秒';
    const hours = Math.floor(minutes / 60);
    const restMinutes = minutes % 60;
    if (hours < 24) return hours + ' 小时 ' + restMinutes + ' 分';
    const days = Math.floor(hours / 24);
    return days + ' 天 ' + (hours % 24) + ' 小时';
  }

  function formatNumber(value) {
    if (!Number.isFinite(value)) return '0';
    return String(Number(value.toFixed(3)));
  }

  function minutesToTime(minutes) {
    const value = ((Math.round(minutes) % 1440) + 1440) % 1440;
    const h = Math.floor(value / 60);
    const m = value % 60;
    return String(h).padStart(2, '0') + ':' + String(m).padStart(2, '0');
  }

  function parseTime(value) {
    const match = /^(\d{1,2}):(\d{2})/.exec(value || '');
    if (!match) return null;
    const h = Number(match[1]);
    const m = Number(match[2]);
    if (h < 0 || h > 23 || m < 0 || m > 59) return null;
    return h * 60 + m;
  }

  function esc(value) {
    return String(value == null ? '' : value).replace(/[&<>"']/g, (char) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
    }[char]));
  }

  function bindEvents() {
    $('addForm').addEventListener('submit', addTask);
    $('tasks').addEventListener('click', onTaskAction);
    $('saveSpeed').addEventListener('click', saveSettings);
    $('saveWindows').addEventListener('click', saveSettings);
    $('limitInput').addEventListener('input', () => { settingsDirty = true; });
    $('limitUnit').addEventListener('change', () => { settingsDirty = true; });
    $('connections').addEventListener('change', () => { settingsDirty = true; });

    $('addWindow').addEventListener('click', () => {
      if (windowsDraft.length >= 16) {
        toast('最多设置 16 个下载时段', true);
        return;
      }
      windowsDraft.push({ days: [1, 2, 3, 4, 5, 6, 7], startMinute: 60, endMinute: 360 });
      settingsDirty = true;
      renderWindows();
    });

    $('windows').addEventListener('click', (event) => {
      const dayButton = event.target.closest('button[data-day]');
      if (dayButton) {
        const index = Number(dayButton.dataset.index);
        const day = Number(dayButton.dataset.day);
        const window = windowsDraft[index];
        if (!window) return;
        const position = window.days.indexOf(day);
        if (position >= 0) window.days.splice(position, 1);
        else window.days.push(day);
        window.days.sort((a, b) => a - b);
        settingsDirty = true;
        renderWindows();
        return;
      }
      const removeButton = event.target.closest('button[data-remove]');
      if (removeButton) {
        const index = Number(removeButton.dataset.remove);
        windowsDraft.splice(index, 1);
        settingsDirty = true;
        renderWindows();
      }
    });

    $('windows').addEventListener('change', (event) => {
      const input = event.target.closest('input[data-field]');
      if (!input) return;
      const index = Number(input.dataset.index);
      const window = windowsDraft[index];
      if (!window) return;
      const minutes = parseTime(input.value);
      if (minutes == null) {
        renderWindows();
        return;
      }
      if (input.dataset.field === 'start') window.startMinute = minutes;
      else window.endMinute = minutes;
      settingsDirty = true;
    });

    $('confirmDelete').addEventListener('click', confirmDelete);
    $('cancelDelete').addEventListener('click', () => {
      const dialog = $('deleteDialog');
      if (dialog.open) dialog.close();
    });
    $('deleteDialog').addEventListener('close', () => { pendingDelete = null; });

    $('tokenForm').addEventListener('submit', (event) => {
      event.preventDefault();
      const value = $('tokenInput').value.trim();
      if (value) {
        token = value;
        localStorage.setItem(TOKEN_KEY, token);
      } else {
        token = '';
        localStorage.removeItem(TOKEN_KEY);
      }
      connected = false;
      state = null;
      settingsDirty = false;
      lastSettingsKey = '';
      hideGate();
      pollNow();
    });

    $('forgetToken').addEventListener('click', () => {
      clearTimeout(pollTimer);
      state = null;
      connected = false;
      lastError = '';
      settingsDirty = false;
      lastSettingsKey = '';
      $('tasks').innerHTML = '';
      $('emptyState').classList.remove('hidden');
      renderConnection();
      showGate('已清除本机保存的密码。若服务器设置了密码请输入；若未设置可留空直接连接。');
    });

    document.addEventListener('visibilitychange', () => {
      if (document.visibilityState === 'visible') {
        if (token) pollNow();
      } else {
        clearTimeout(pollTimer);
      }
    });
  }

  function init() {
    adoptHashToken();
    bindEvents();
    renderAll();
    hideGate();
    pollNow();
  }

  init();
})();
