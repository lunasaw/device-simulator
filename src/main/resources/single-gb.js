'use strict';
const label = {
  registered: '注册已确认', unregistered: '未注册', reconnecting: '正在重连',
  unconfirmed: '未确认，请核对上级', ack: '上级已确认', rejected: '上级拒绝',
  no_final_response: '等待超时或未收到最终应答', no_confirmation: '操作结果未确认',
  not_registered: '尚未注册', local_error: '本地操作失败', busy: '另一个操作正在执行',
  offline: '设备未在线', ready: '等待平台点播', playing: '正在推流', disabled: '仅信令'
};
const buttons = [...document.querySelectorAll('button[data-action]')];
function put(id, value, status = '') {
  const el = document.getElementById(id);
  if (el.textContent !== value) el.textContent = value;
  el.dataset.status = status;
}
let state;
let busy = false;
let revision = 0;
function controls() {
  for (const b of buttons) {
    b.disabled = busy || !state ||
      (b.dataset.action === 'position' && state !== 'registered') ||
      (b.dataset.action === 'unregister' && state === 'unregistered');
  }
}
async function refresh() {
  const current = ++revision;
  try {
    const r = await fetch('api/status', {cache: 'no-store'});
    if (!r.ok) throw new Error('status unavailable');
    const data = await r.json();
    if (current !== revision) return;
    state = data.registration;
    put('device', data.device);
    put('channel', data.channel);
    put('state', label[state] ?? state, state);
    put('media', label[data.media] ?? data.media, data.media);
    put('position', '经度 ' + data.longitude + '°，纬度 ' + data.latitude + '°');
    put('hint', state === 'rejected' ? '认证被拒绝，请检查上级配置后重新注册。' :
      state === 'reconnecting' ? '正在尝试恢复注册。重新上线后，请在上级平台重新点播。' :
      data.media === 'disabled' ? '直播仅支持本机回环上级。' :
      data.media === 'playing' ? '正在发送合成视频。可在上级平台停止直播，再次点播。' :
      '设备上线后，在上级平台点播此通道即可查看合成视频。');
  } catch (_) {
    if (current !== revision) return;
    state = undefined;
    put('state', '无法读取设备状态');
    put('media', '未知');
    put('hint', '请检查模拟器连接。');
  }
  controls();
}
for (const b of buttons) b.addEventListener('click', async () => {
  busy = true;
  revision++;
  controls();
  put('receipt', '等待上级应答…');
  try {
    const r = await fetch('api/' + b.dataset.action, {method: 'POST', headers: {'X-Simulator-Action': '1'}});
    const data = await r.json();
    const outcome = data.sipStatus === 503 ? '上级暂不可用' : (label[data.result] ?? '操作未确认');
    put('receipt', '上次操作「' + b.textContent + '」' + outcome + (data.sipStatus ? '（SIP ' + data.sipStatus + '）' : ''));
  } catch (_) {
    put('receipt', '连接异常，无法确认操作结果。');
  } finally {
    await refresh();
    busy = false;
    controls();
  }
});
refresh();
setInterval(() => { if (!busy) refresh(); }, 1500);
