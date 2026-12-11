'use strict';
const label = {
  registered: '注册已确认', unregistered: '未注册', expired: '租约已过期',
  unconfirmed: '未确认，请核对上级', ack: '上级已确认', rejected: '上级拒绝',
  no_final_response: '等待超时或未收到最终应答', no_confirmation: '操作结果未确认',
  not_registered: '尚未注册', local_error: '本地操作失败', busy: '另一个操作正在执行'
};
const buttons = [...document.querySelectorAll('button[data-action]')];
const put = (id, value) => { document.getElementById(id).textContent = value; };
let state;
let busy = false;
function controls() {
  for (const b of buttons) {
    b.disabled = busy || !state ||
      (b.dataset.action === 'position' && state !== 'registered') ||
      (b.dataset.action === 'unregister' && state === 'unregistered');
  }
}
async function refresh() {
  const r = await fetch('/api/status', {cache: 'no-store'});
  if (!r.ok) throw new Error('status unavailable');
  const data = await r.json();
  state = data.registration;
  put('device', data.device);
  put('state', label[state] ?? state);
  put('position', '经度 ' + data.longitude + '°，纬度 ' + data.latitude + '°');
  controls();
}
for (const b of buttons) b.addEventListener('click', async () => {
  busy = true;
  controls();
  put('receipt', '等待上级应答…');
  try {
    const r = await fetch('/api/' + b.dataset.action, {method: 'POST', headers: {'X-Simulator-Action': '1'}});
    const data = await r.json();
    put('receipt', (label[data.result] ?? '操作未确认') + (data.sipStatus ? '（SIP ' + data.sipStatus + '）' : ''));
    await refresh();
  } catch (_) {
    state = undefined;
    put('receipt', '连接异常，无法确认操作结果。');
  } finally {
    busy = false;
    controls();
  }
});
const refreshStatus = () => refresh().catch(() => { state = undefined; put('state', '无法读取设备状态'); controls(); });
refreshStatus();
setInterval(() => { if (!busy) refreshStatus(); }, 5000);
