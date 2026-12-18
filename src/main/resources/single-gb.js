'use strict';
const label = {
  registered: '注册已确认',
  unregistered: '未注册',
  reconnecting: '正在重连',
  unconfirmed: '结果未确认',
  ack: '上级已确认',
  rejected: '上级拒绝',
  no_final_response: '未收到最终应答',
  no_confirmation: '操作结果未确认',
  not_registered: '尚未注册',
  local_error: '本地操作失败',
  busy: '另一个操作正在执行',
  offline: '设备未在线',
  ready: '等待平台点播',
  playing: '正在推流',
  disabled: '仅信令',
};
const byId = (id) => document.getElementById(id);
const buttons = [...document.querySelectorAll('button[data-action]')];
const clock = new Intl.DateTimeFormat('zh-CN', {
  hourCycle: 'h23',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
});
const duration = (ms) =>
  [ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60]
    .map((n) => String(Math.floor(n)).padStart(2, '0'))
    .join(':');
function put(id, value, status = '') {
  const el = byId(id);
  if (el.textContent !== value) el.textContent = value;
  el.dataset.status = status;
}

const video = byId('video');
const toggle = byId('toggle');
let request, objectUrl, streamTime;
function releasePreview() {
  request?.abort();
  request = undefined;
  if (objectUrl) {
    video.pause();
    video.removeAttribute('src');
    video.load();
    URL.revokeObjectURL(objectUrl);
    objectUrl = undefined;
  }
  toggle.hidden = video.hidden = true;
  byId('placeholder').hidden = false;
}
function syncVideo() {
  if (Number.isFinite(video.duration) && video.duration > 0) {
    const offset = (streamTime / 1000) % video.duration;
    if (Math.abs(offset - video.currentTime) > 1.5) video.currentTime = offset;
  }
}
function previewError() {
  video.hidden = true;
  byId('placeholder').hidden = toggle.hidden = false;
  put('emptyVideo', '本机预览暂时不可用，推流状态见上方指标');
  put('toggle', '重试预览');
}
async function preview(media, elapsed) {
  if (media !== 'playing') {
    releasePreview();
    put(
      'emptyVideo',
      {
        ready: '等待上级平台发起点播',
        disabled: '当前上级仅支持信令',
        offline: '设备注册并收到点播后显示画面',
      }[media] || '状态中断，预览已停止',
    );
    return;
  }
  if (elapsed < streamTime) releasePreview();
  streamTime = elapsed;
  if (request) {
    if (!video.paused) syncVideo();
    return;
  }
  const controller = (request = new AbortController());
  put('emptyVideo', '正在加载本机视频源…');
  try {
    const response = await fetch('api/preview.mp4', { cache: 'no-store', signal: controller.signal });
    if (!response.ok) throw new Error('preview unavailable');
    const blob = await response.blob();
    if (controller !== request) return;
    video.src = objectUrl = URL.createObjectURL(blob);
    await video.play();
  } catch (error) {
    if (controller === request && error.name !== 'NotAllowedError') previewError();
  }
}
video.addEventListener('loadedmetadata', () => {
  if (objectUrl) syncVideo();
});
video.addEventListener('loadeddata', () => {
  if (!objectUrl) return;
  video.hidden = toggle.hidden = false;
  byId('placeholder').hidden = true;
  put('toggle', video.paused ? '播放预览' : '暂停预览');
});
video.addEventListener('error', () => {
  if (objectUrl) previewError();
});
toggle.addEventListener('click', async () => {
  if (video.hidden) {
    releasePreview();
    await preview('playing', streamTime);
  } else if (video.paused) {
    const current = request;
    syncVideo();
    try {
      await video.play();
      if (current === request) put('toggle', '暂停预览');
    } catch {
      if (current === request) previewError();
    }
  } else {
    video.pause();
    put('toggle', '继续预览');
  }
});

function drawBeats(samples) {
  const latest = samples.at(-1);
  put('latency', latest ? (latest.ok ? latest.elapsedMs + ' ms' : '未确认') : '—');
  put('lastBeat', latest ? '最近一次 ' + clock.format(latest.at) : '每 10 秒一次');
  const graph = byId('trend');
  graph.replaceChildren();
  byId('chartEmpty').hidden = !!latest;
  if (!latest) {
    put('summary', '等待采样');
    put('firstTime', '每 10 秒一次');
    put('peak', '最近 30 次');
    return;
  }
  const good = samples.filter((s) => s.ok);
  const max = Math.max(0, ...good.map((s) => s.elapsedMs));
  put('summary', good.length + ' 次成功 · ' + (samples.length - good.length) + ' 次异常');
  put('firstTime', clock.format(samples[0].at) + ' – ' + clock.format(latest.at));
  put('peak', good.length ? '最高 ' + max + ' ms' : '无成功样本');
  function add(name, attrs) {
    const node = document.createElementNS('http://www.w3.org/2000/svg', name);
    for (const [key, val] of Object.entries(attrs)) node.setAttribute(key, val);
    graph.append(node);
    return node;
  }
  let prev;
  samples.forEach((s, i) => {
    const x = 6 + (408 * i) / Math.max(1, samples.length - 1);
    const y = s.ok ? 90 - (75 * s.elapsedMs) / Math.max(1, max) : 90;
    if (s.ok && prev && s.at - prev.at < 16000)
      add('line', { x1: prev.x, y1: prev.y, x2: x, y2: y, stroke: 'currentColor', 'stroke-width': 2 });
    const point = add('circle', { cx: x, cy: y, r: 4, fill: s.ok ? 'currentColor' : '#ad4134' });
    const title = document.createElementNS(graph.namespaceURI, 'title');
    title.textContent = clock.format(s.at) + ' · ' + (s.ok ? s.elapsedMs + ' ms' : '未确认');
    point.append(title);
    prev = s.ok ? { x, y, at: s.at } : null;
  });
}
let events = [],
  expanded = false;
const details = {
  register: '注册 / 续期',
  logout: '注销',
  Keepalive: '心跳',
  MobilePosition: '位置上报',
  Catalog: '通道目录',
  DeviceStatus: '设备状态',
  INVITE: '发起点播',
  ACK: '点播确认',
  BYE: '结束点播',
  CANCEL: '取消点播',
};
// A successful Digest retry resolves the immediately preceding challenge.
function abnormal(e) {
  if (!e.code) return e.direction === 'out';
  if (e.method === 'REGISTER' && [401, 407].includes(e.code)) {
    const next = events[events.indexOf(e) - 1];
    if (next?.method === 'REGISTER' && next.detail === e.detail && next.code >= 200 && next.code < 300)
      return false;
  }
  return e.code >= 300;
}
function renderEvents() {
  const filter = byId('filter').value;
  const rows = events.filter(
    (e) =>
      filter === 'all' ||
      (filter === 'media' && e.detail === 'media') ||
      (filter === 'register' && e.method === 'REGISTER') ||
      (filter === 'heartbeat' && e.detail === 'Keepalive') ||
      (filter === 'error' && abnormal(e)),
  );
  const body = byId('events');
  body.replaceChildren();
  byId('emptyLog').hidden = rows.length > 0;
  byId('more').hidden = rows.length <= 8;
  put('more', expanded ? '收起记录' : '查看全部 ' + rows.length + ' 条');
  for (const e of rows.slice(0, expanded ? rows.length : 8)) {
    const row = body.insertRow();
    row.toggleAttribute('data-error', abnormal(e));
    const result = e.code ? 'SIP ' + e.code : e.direction === 'in' ? '已收到' : '未确认';
    for (const text of [
      clock.format(e.at),
      e.method,
      { in: '接收', out: '发送', reply: '应答' }[e.direction],
      details[e.detail] || details[e.method],
      result + (e.elapsedMs === null ? '' : ' · ' + e.elapsedMs + ' ms'),
    ])
      row.insertCell().textContent = text;
  }
}
byId('filter').onchange = () => {
  expanded = false;
  renderEvents();
};
byId('more').onclick = () => {
  expanded = !expanded;
  renderEvents();
};

let state, lastHistory;
let busy = false,
  polling = false,
  revision = 0;
function controls() {
  for (const b of buttons) {
    b.disabled =
      busy ||
      !state ||
      (b.dataset.action === 'position' && state !== 'registered') ||
      (b.dataset.action === 'unregister' && state === 'unregistered');
  }
}
async function syncNative() {
  const badge = byId('native-summary');
  try {
    const response = await fetch('/api/native/status', {
      cache: 'no-store',
      signal: AbortSignal.timeout(4500),
    });
    if (response.status === 404) return;
    if (!response.ok) throw new Error();
    const task = await response.json();
    if (!task.configured) return;
    const states = {
      IDLE: '待启动',
      COMPLETE: '已完成',
      FAILED: '失败',
      CANCELLED: '已取消',
      UNKNOWN: '待复核',
      COOLDOWN: '空载观察',
      DRAINING: '注销中',
    };
    const progress = task.progress;
    put(
      'native-summary',
      '原生压测 · ' + (states[task.state] || '运行中 ' + progress.round + '/' + progress.totalRounds),
    );
    badge.hidden = false;
  } catch {
    put('native-summary', '原生压测 · 连接中断');
  }
  setTimeout(syncNative, document.hidden ? 10000 : 3000);
}
function deviceHint(state, media, demo) {
  if (state === 'rejected') return '认证被拒绝，请检查上级配置后重新注册。';
  if (state === 'unconfirmed') return '未收到有效确认，请核对上级状态和信令记录。';
  if (state === 'reconnecting')
    return demo
      ? '正在自动重连，恢复注册后测试上级将重新点播。'
      : '正在自动重连。恢复注册后，请在上级平台重新点播。';
  if (media === 'disabled') return '当前配置仅支持信令。直播需要本机回环上级。';
  if (media === 'playing')
    return demo
      ? '测试上级正在点播。切换到压测页面不会中断直播，注销可停止推流。'
      : '正在持续发送合成视频。在上级平台停止点播后，可再次点播此通道。';
  if (state === 'registered')
    return demo
      ? '已注册，等待本机测试上级自动点播。'
      : '设备已上线，等待上级平台点播。设备将自动续期，掉线后自动重连。';
  return demo
    ? '点击「注册 / 续期」后，本机测试上级会自动点播。注销可停止直播和重连。'
    : '点击「注册 / 续期」上线。成功后自动续期，掉线后自动重连，主动注销会停止直播和重连。';
}
let watchingNative = false;
function render(data) {
  if (data.mounted && !watchingNative) {
    watchingNative = true;
    syncNative();
  }
  const { upstream, stream, media } = data;
  state = data.registration;
  byId('workspace').hidden = !data.mounted;
  byId('standalone').hidden = data.mounted;
  put('sync', '本机状态已同步');
  put('device', data.device);
  put('channel', data.channel);
  put('state', label[state], state);
  put('media', label[media], media);
  put('address', upstream.host + ':' + upstream.port);
  put('server', upstream.serverId);
  put('command', String(upstream.commandPort));
  put('auth', data.demo ? '回环演示 · 免认证' : upstream.authConfigured ? '已配置 · 不回显' : '未配置');
  put('position', '经度 ' + data.longitude + '° · 纬度 ' + data.latitude + '°');
  put('online', state === 'registered' ? duration(data.onlineMs) : '—');
  put('reconnects', '自动重连 ' + data.reconnects + ' 次');
  put('elapsed', media === 'playing' ? duration(stream.elapsedMs) : '—');
  put(
    'bytes',
    media === 'playing' ? 'RTP 已发 ' + (stream.bytesSent / 1048576).toFixed(2) + ' MiB' : 'RTP 未发送',
  );
  put('rate', media === 'playing' ? stream.kbps + ' kbps' : '—');
  put(
    'preview-note',
    data.demo
      ? '发送端预览 · 本机测试上级收到 ' + data.demoPackets.toLocaleString('zh-CN') + ' 个 RTP 包'
      : '预览发送端画面，平台接收情况请在上级确认。',
  );
  put('hint', deviceHint(state, media, data.demo));
  preview(media, stream.elapsedMs);
  const history = JSON.stringify([data.events, data.heartbeats]);
  if (lastHistory !== history) {
    events = data.events;
    drawBeats(data.heartbeats);
    renderEvents();
    lastHistory = history;
  }
}
async function refresh() {
  const current = ++revision;
  polling = true;
  try {
    const r = await fetch('api/status', { cache: 'no-store', signal: AbortSignal.timeout(5000) });
    if (!r.ok) throw new Error('status unavailable');
    const data = await r.json();
    if (current === revision) render(data);
  } catch {
    if (current !== revision) return;
    state = undefined;
    put('sync', '连接中断', 'error');
    put('state', '状态未知', 'error');
    put('media', '未知');
    for (const id of ['online', 'elapsed', 'rate', 'bytes']) put(id, '—');
    put('hint', '正在重新连接模拟器。配置、心跳和信令显示上次读取的记录。');
    preview('unknown');
  } finally {
    if (current === revision) {
      polling = false;
      controls();
    }
  }
}
for (const b of buttons)
  b.addEventListener('click', async () => {
    busy = true;
    revision++;
    controls();
    put('receipt', '等待上级应答…');
    try {
      const r = await fetch('api/' + b.dataset.action, {
        method: 'POST',
        headers: { 'X-Simulator-Action': '1' },
        signal: AbortSignal.timeout(12000),
      });
      const data = await r.json();
      const outcome = data.sipStatus === 503 ? '上级暂不可用' : (label[data.result] ?? '操作未确认');
      put(
        'receipt',
        '上次操作「' +
          b.textContent +
          '」' +
          outcome +
          (data.sipStatus ? '（SIP ' + data.sipStatus + '）' : ''),
        data.result === 'ack' ? 'ok' : 'error',
      );
    } catch {
      put('receipt', '连接异常，无法确认操作结果。', 'error');
    } finally {
      await refresh();
      busy = false;
      controls();
    }
  });
refresh();
setInterval(() => {
  if (!busy && !polling) refresh();
}, 1000);
