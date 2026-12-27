import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import Antd, { message } from 'ant-design-vue';
import { ds2Client } from '@/api/ds2';
import type { DS2TransportRequest } from '@/api/client';
import { useSceneStore } from '@/stores/scene';
import PeersView from '@/views/peers/PeersView.vue';
import { loadLabPeers } from '@/views/lab/labData';

const base = { name: '上级甲', role: 'GB_UPPER', source: 'LOCAL' };
const config = { ...base, passwordConfigured: true, credentialReady: true, credentialRef: 'ok',
  gbId: '34020000002000000001', network: { mode: 'SHARED_IP', sipPort: 5060, bindIp: '127.0.0.1' } };
const status = { ...base, sceneId: 'S', peerId: 'P', state: 'READY', associations: [], registeredCount: 1 };
const peer = { saved: config, active: config, status, revision: 3, activeRevision: 3, applyState: 'ACTIVE' };
const operation = { operationId: 'op', state: 'SUCCEEDED', effect: 'APPLIED', results: [{ target: { kind: 'PEER', id: 'P', sceneId: 'S' } }] };
const plan = { planId: 'plan', executable: true, expiresAt: '2099-01-01T00:00:00Z', changes: [], issues: [], warnings: [] };
const reply = (json: unknown, status = 200) => ({ status, headers: {}, json });
const page = (...items: unknown[]) => reply({ items, total: items.length });
const calls: DS2TransportRequest[] = [];
const sent = (name: string) => calls.filter(r => r.operation.operationId === name);
const body = (req: DS2TransportRequest) => JSON.parse(req.bodyText!);
const el = <T extends HTMLElement = HTMLButtonElement>(selector: string): T => {
  const node = document.querySelector<T>(selector);
  expect(node, selector).not.toBeNull();
  return node!;
};
async function click(selector: string) {
  el(selector).click();
  await flushPromises();
}
async function fill(selector: string, value: string) {
  const input = el<HTMLInputElement>(selector);
  input.value = value;
  input.dispatchEvent(new Event('input', { bubbles: true }));
  await flushPromises();
}
const confirm = '.ant-modal-footer .ant-btn-primary';
const nameField = '[data-testid="peer-name"]';
const openEdit = () => click('[data-testid="peer-edit-P"]');
const preview = () => click('[data-testid="peer-preview"]');
const radio = (value: string) => click('input[value="' + value + '"]');

async function render(handler?: (action: string, request: DS2TransportRequest) => ReturnType<typeof reply> | undefined) {
  const pinia = createPinia();
  setActivePinia(pinia);
  useSceneStore().currentSceneId = 'S';
  ds2Client.setTransport(async req => {
    calls.push(req);
    const action = req.operation.operationId;
    const response = handler?.(action, req);
    if (response) return response;
    if (action === 'peers') return page(peer);
    if (action === 'peer') return reply(peer);
    if (action === 'credentials') return page(
      { credentialRef: 'ok', alias: '已就绪', protocol: 'GB28181', scope: 'LOCAL', ready: true },
      { credentialRef: 'bad', alias: '失效', protocol: 'ANY', scope: 'ANY', ready: false });
    if (action === 'operation') return reply(operation);
    if (req.headers['X-DS-Mode'] === 'PREVIEW') return reply(plan);
    if (req.operation.isWrite) return reply({ operationId: 'op', state: 'ACCEPTED' }, 202);
    return page();
  });
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/peers', component: PeersView }, { path: '/lab', component: { template: '<div />' } },
    { path: '/settings', component: { template: '<div />' } },
  ] });
  await router.push('/peers');
  const wrapper = mount(PeersView, { attachTo: document.body, global: { plugins: [pinia, router, Antd] } });
  await flushPromises();
  return { wrapper, router };
}

enableAutoUnmount(afterEach);
beforeEach(() => {
  calls.length = 0;
  for (const kind of ['warning', 'success', 'error'] as const) vi.spyOn(message, kind).mockImplementation(() => (() => {}) as never);
});
afterEach(() => {
  ds2Client.setTransport(null);
  vi.restoreAllMocks();
  document.body.innerHTML = '';
});

describe('上级配置与只写凭据', () => {
  it('新建时 OPEN 和 DIGEST 独立，ALLOWLIST 需要清单，NONE 与密码冲突', async () => {
    await render();
    await click('[data-testid="create-peer-btn"]');
    await fill(nameField, '新上级');
    expect(el<HTMLInputElement>('input[value="OPEN"]').checked).toBe(true);
    expect(el<HTMLInputElement>('input[value="DIGEST"]').checked).toBe(true);
    await radio('ALLOWLIST');
    await click(confirm);
    expect(sent('createPeer')).toHaveLength(0);
    await fill('[data-testid="peer-allowlist"]', 'list-a');
    await fill('input[type=password]', 'test-only');
    await radio('NONE');
    await click(confirm);
    expect(sent('createPeer')).toHaveLength(0);
    await radio('DIGEST');
    await click(confirm);
    expect(body(sent('createPeer')[0])).toMatchObject({ registrationPolicy: 'ALLOWLIST', authMode: 'DIGEST',
      allowlistRef: 'list-a', password: 'test-only', source: 'LOCAL', role: 'GB_UPPER' });
  });
  it('编辑读取详情，不允许换角色。保留旧密码，LATER 预览与确认使用同一正文和版本', async () => {
    await render();
    await openEdit();
    expect(document.querySelector('input[value=EXTERNAL]')).toBeNull();
    expect(document.querySelector('input[type=password]')?.getAttribute('value') || '').toBe('');
    await fill(nameField, '修改');
    await radio('LATER');
    await preview();
    const [req] = sent('configurePeer');
    expect(req.headers).toMatchObject({ 'If-Match': '"3"', 'X-DS-Mode': 'PREVIEW' });
    expect(body(req)).toMatchObject({ apply: 'LATER', config: { name: '修改', gbId: config.gbId, credentialRef: 'ok' } });
    expect(req.bodyText).not.toMatch(/password|credentialReady|clearPassword/i);
    expect(sent('configurePeer')).toHaveLength(1);
    await click(confirm);
    const exec = sent('configurePeer')[1];
    expect(exec.bodyText).toBe(req.bodyText);
    expect(exec.headers).toMatchObject({ 'If-Match': '"3"', 'X-DS-Mode': 'EXECUTE', 'X-DS-Plan': 'plan' });
    expect(sent('operation')).toHaveLength(1);
    expect(sent('peer').length).toBeGreaterThanOrEqual(2);
  });
  it('不能提交掩码。替换后清除仅发送 clearPassword，保留别名', async () => {
    await render();
    await openEdit();
    await radio('REPLACE');
    await fill('input[type=password]', '******');
    await preview();
    expect(sent('configurePeer')).toHaveLength(0);
    await fill('input[type=password]', 'replacement-only');
    await radio('CLEAR');
    await preview();
    const submitted = body(sent('configurePeer')[0]).config;
    expect(submitted).toMatchObject({ clearPassword: true, credentialRef: 'ok' });
    expect(submitted).not.toHaveProperty('password');
  });
  it('无效别名需要检查设置，不能降级或提交', async () => {
    await render(a => a === 'peer' ? reply({ ...peer, saved: { ...config, credentialRef: 'bad' } }) : undefined);
    await openEdit();
    await preview();
    expect(document.body.textContent).toContain('检查设置');
    expect(sent('configurePeer')).toHaveLength(0);
  });
  it('冲突脱敏、保留草稿，重新读取并按新版本重新预览', async () => {
    let stale = true;
    await render(a => {
      if (a === 'peer' && !stale) return reply({ ...peer, revision: 4, saved: { ...config, realm: 'realm-4' } });
      if (a === 'configurePeer' && stale) return reply({ error: { code: 'STALE_REVISION', currentRevision: 4,
        changes: [{ path: '/password', after: 'NEVER-SHOW' }, { path: '/realm', after: 'realm-4' }] } }, 412);
    });
    await openEdit();
    await fill(nameField, '保留草稿');
    await preview();
    expect(document.body.textContent).not.toContain('NEVER-SHOW');
    expect(document.body.textContent).toContain('/realm');
    stale = false;
    await click(confirm);
    expect(el<HTMLInputElement>(nameField).value).toBe('保留草稿');
    await preview();
    const req = sent('configurePeer')[1];
    expect(req.headers['If-Match']).toBe('"4"');
    expect(body(req).config.realm).toBe('realm-4');
    expect(req.headers['X-DS-Mode']).toBe('PREVIEW');
  });
  it('执行失败回退时读回状态，保留草稿并禁止重用旧计划', async () => {
    await render(a => a === 'operation' ? reply({ ...operation, state: 'FAILED', effect: 'ROLLED_BACK',
      issue: { code: 'APPLY_FAILED', message: '启动失败' } }) : undefined);
    await openEdit();
    await fill(nameField, '重试草稿');
    await preview();
    await click(confirm);
    expect(document.body.textContent).toContain('已回退');
    expect(el<HTMLInputElement>(nameField).value).toBe('重试草稿');
    expect(sent('peer').length).toBeGreaterThanOrEqual(2);
    await preview();
    expect(sent('configurePeer')[2].headers['X-DS-Mode']).toBe('PREVIEW');
  });
});

describe('处理待生效和删除', () => {
  it.each(['APPLY', 'DISCARD'])('%s 必须绑定版本并预览', async action => {
    const pending = { ...peer, applyState: 'PENDING', activeRevision: 2 };
    await render(a => a === 'peers' ? page(pending) : a === 'peer' ? reply(pending) : undefined);
    await click('[data-testid="peer-' + action + '-P"]');
    expect(body(sent('applyPeer')[0])).toEqual({ action, revision: 3 });
    await click(confirm);
    expect(sent('applyPeer')[1].headers).toMatchObject({ 'X-DS-Mode': 'EXECUTE', 'If-Match': '"3"', 'X-DS-Plan': 'plan' });
  });
  it('删除前检查引用，要求 DELETE 二次确认', async () => {
    await render();
    await click('[data-testid="peer-delete-P"]');
    expect(sent('relations').some(r => r.url.includes('peerId=P'))).toBe(true);
    expect(el(confirm).disabled).toBe(true);
    await fill('[data-testid="plan-confirm-input"]', 'DELETE');
    await click(confirm);
    const [check, exec] = sent('deletePeer');
    expect(check.headers['X-DS-Mode']).toBe('PREVIEW');
    expect(body(exec)).toEqual({ confirm: 'DELETE' });
    expect(exec.headers).toMatchObject({ 'If-Match': '"3"', 'X-DS-Confirm': 'YES', 'X-DS-Plan': 'plan' });
  });
  it('已有引用或计划不可执行时禁止删除', async () => {
    await render(a => a === 'deletePeer' ? reply({ ...plan, executable: false, issues: [{ message: '设备仍在引用' }] }) : undefined);
    await click('[data-testid="peer-delete-P"]');
    await fill('[data-testid="plan-confirm-input"]', 'DELETE');
    expect(document.body.textContent).toContain('设备仍在引用');
    expect(el(confirm).disabled).toBe(true);
    expect(sent('deletePeer')).toHaveLength(1);
  });
});

describe('按来源和协议提交', () => {
  it.each(['GB_UPPER', 'GB_DEVICE', 'GB_LOWER', 'ONVIF_DEVICE', 'ONVIF_CLIENT'])('外部 %s 仅维护档案和获准别名', async role => {
    const ext = { ...base, role, source: 'EXTERNAL', targetRef: 'external-test' };
    const item = { ...peer, status: { ...status, ...ext, state: 'EXTERNAL' }, active: ext, saved: ext };
    await render(a => a === 'peers' ? page(item) : a === 'peer' ? reply(item) : undefined);
    expect(document.querySelector('[data-peer-source=EXTERNAL]')?.textContent).not.toMatch(/启动|停止|发现设备/);
    await openEdit();
    await fill(nameField, '外部甲');
    await preview();
    const actual = body(sent('configurePeer')[0]).config;
    expect(actual).toMatchObject({ source: 'EXTERNAL', role, targetRef: 'external-test', name: '外部甲' });
    expect(actual).not.toHaveProperty('network');
    expect(actual).not.toHaveProperty('address');
  });
  it('ONVIF 直连保留 address.ip、端口、路径与 Profile，禁用通配目标', async () => {
    const address = { ip: '127.0.0.7', port: 18080, scheme: 'HTTP', path: '/onvif/device_service' };
    const ext = { ...base, role: 'ONVIF_DEVICE', source: 'EXTERNAL', address, profiles: ['S', 'G'] };
    const item = { ...peer, status: { ...status, ...ext, state: 'EXTERNAL' }, active: ext, saved: ext };
    await render(a => a === 'peers' ? page(item) : a === 'peer' ? reply(item) : undefined);
    await openEdit();
    expect(document.body.textContent).not.toContain('注册准入');
    await fill('[data-testid="peer-address-ip"]', '0.0.0.0');
    await preview();
    expect(sent('configurePeer')).toHaveLength(0);
    await fill('[data-testid="peer-address-ip"]', '127.0.0.8');
    await preview();
    expect(body(sent('configurePeer')[0]).config).toEqual({ ...ext, address: { ...address, ip: '127.0.0.8' } });
  });
  it('下级改名不扩大权限，保留多上级和每个共享编码', async () => {
    const lower = { ...base, role: 'GB_LOWER', sharedSources: [
      { channelId: 'L1', deviceId: 'D2', sourceChannelId: 'C2', gbId: '34020000001320000004' }],
      uppers: [{ peerId: 'A' }, { peerId: 'B', grants: [] }, { peerId: 'C', grants: [
        { channelId: 'L1', gbId: '34020000001320000003' }] }] };
    const item = { ...peer, status: { ...status, ...lower }, active: lower, saved: lower };
    await render(a => a === 'peers' ? page(item) : a === 'peer' ? reply(item) : undefined);
    await openEdit();
    await fill(nameField, '下级乙');
    await preview();
    expect(body(sent('configurePeer')[0]).config).toMatchObject({ ...lower, name: '下级乙' });
  });
  it('能力明确拒绝时不能保存配置', async () => {
    await render(a => a === 'capabilities' ? page({ action: 'configurePeer', available: false, reason: '目标不允许修改' }) : undefined);
    await openEdit();
    expect(document.body.textContent).toContain('目标不允许修改');
    expect(el('[data-testid="peer-preview"]').disabled).toBe(true);
    expect(sent('configurePeer')).toHaveLength(0);
  });
  it('响应丢失使用原幂等键查询，不能重复执行写入', async () => {
    await render(a => {
      if (a === 'createPeer') throw new TypeError('offline');
      if (a === 'byRequest') return reply(operation);
    });
    await click('[data-testid="create-peer-btn"]');
    await fill(nameField, '请求找回');
    await click(confirm);
    expect(sent('createPeer')).toHaveLength(1);
    expect(sent('byRequest')[0].url).toBe('/sim/v2/requests/' + sent('createPeer')[0].headers['Idempotency-Key']);
    expect(message.success).toHaveBeenCalled();
  });
});

describe('状态分页、入口和能力边界', () => {
  it.each([
    { ...status, source: 'EXTERNAL', state: 'EXTERNAL' },
    { ...status, role: 'GB_LOWER' },
  ])('扁平列表与详情的来源或角色冲突时，不开放本地操作或实验室配对 $source $role', async listed => {
    const { wrapper } = await render(action => action === 'peers' ? page(listed) : undefined);
    expect(wrapper.text()).toContain('配置回读失败');
    expect(wrapper.findAll('button').some(button => button.text().includes('停止'))).toBe(false);
    expect(wrapper.get('[data-testid="peer-lab-P"]').attributes('disabled')).toBeDefined();
    await expect(loadLabPeers('S')).rejects.toThrow(/角色|来源/);
    expect(calls.some(req => req.operation.isWrite)).toBe(false);
  });

  it('分页读状态并按稳定 ID 取完整配置，按唯一绑定打开双 PEER，不借用设备或通道', async () => {
    const lower = { ...status, peerId: 'L', name: '下级一', role: 'GB_LOWER' };
    const cfg = { name: lower.name, source: 'LOCAL', role: lower.role, uppers: [{ peerId: 'P' }] };
    const { wrapper, router } = await render((action, req) => {
      if (action === 'peers') return req.url.includes('cursor=next') ? page(lower) : reply({ items: [status], nextCursor: 'next' });
      if (action === 'peer' && req.url.endsWith('/L')) return reply({ ...peer, status: lower, saved: cfg, active: cfg });
    });
    expect(sent('peer')).toHaveLength(2);
    expect(wrapper.text()).toContain('下级一');
    await click('[data-testid="peer-lab-L"]');
    expect(router.currentRoute.value.query).toMatchObject({
      managedPeerId: 'L', controllerPeerId: 'P', peerId: 'L', protocol: 'GB28181', role: 'GB_LOWER',
    });
    expect(router.currentRoute.value.query).not.toHaveProperty('channelId');
    expect(router.currentRoute.value.query).not.toHaveProperty('deviceId');
  });
  it('多个上级仅预填下级，不默认选择任何上级', async () => {
    const cfg = { ...base, role: 'GB_LOWER', uppers: [{ peerId: 'P' }, { peerId: 'A' }] };
    const { router } = await render(a => a === 'peers' ? page(peer, { ...peer, status: { ...status, peerId: 'A' } },
      { ...peer, saved: cfg, active: cfg, status: { ...status, peerId: 'L', role: cfg.role } }) : undefined);
    await click('[data-testid="peer-lab-L"]');
    expect(router.currentRoute.value.query).toMatchObject({ managedPeerId: 'L', openModal: '1', role: 'GB_LOWER' });
    expect(router.currentRoute.value.query.controllerPeerId).toBeUndefined();
  });
  it('发现操作只选已批准 ONVIF 设备，有多个时等待选择', async () => {
    const cfg = { ...base, role: 'ONVIF_CLIENT' };
    const { wrapper } = await render(a => {
      if (a === 'peers') return page({ ...peer, active: cfg, saved: cfg, status: { ...status, role: cfg.role } });
      if (a === 'endpoints') return page({ role: 'GB_UPPER', targetRef: 'other' },
        { role: 'ONVIF_DEVICE', targetRef: 'cam1' }, { role: 'ONVIF_DEVICE', targetRef: 'cam2' });
    });
    await wrapper.findAll('button').find(b => b.text().includes('发现设备'))!.trigger('click');
    await flushPromises();
    expect(sent('discover')).toHaveLength(0);
    await radio('cam2');
    await click(confirm);
    expect(body(sent('discover')[0])).toEqual({ targetRef: 'cam2', timeoutMs: 2000 });
  });
});

describe('详情与证据', () => {
  const device = { kind: 'DEVICE', id: 'D2', sceneId: 'S' };
  const upper = { kind: 'PEER', id: 'P', sceneId: 'S' };
  const binding = { bindingId: 'B2', generation: 2, peerId: 'P', gbId: '34020000001320000022',
    state: 'REGISTERED', heartbeat: 'FRESH', sharedChannels: [{ channelId: 'C2' }] };
  const registration = { target: device, origin: 'LOCAL_DEVICE', resolvedRole: 'GB_DEVICE',
    deviceGbId: binding.gbId, upperPeerId: 'P', authenticated: false, state: binding, leaseId: 'lease-2',
    remoteAddress: { ip: '127.0.0.9', port: 18009 }, transport: 'UDP', channelCount: 0 };
  const evidence = { sceneId: 'S', runId: 'R', seq: 2, evidenceId: 'E2', protocol: 'SIP', observation: 'RECEIVED',
    actor: device, recipient: upper, at: '2026-12-26T00:00:00Z', message: 'REGISTER 403',
    raw: 'REGISTER SIP/2.0\r\nAuthorization: Digest SECRET-HEADER\r\nrtsp://user:SECRET-URL@127.0.0.1/stream' };
  it('分开显示保存与生效状态、上级注册事实和实际地址，进入时锁定对象不选通道', async () => {
    const item = { ...peer, saved: { ...config, realm: 'next-realm', password: 'DO-NOT-READ' },
      active: { ...config, realm: 'active-realm' }, status: { ...status,
        listenAddress: { ip: '0.0.0.0', port: 5060 }, advertisedAddress: { ip: '127.0.0.7', port: 5060 } } };
    const { router } = await render(a => a === 'peer' ? reply(item) : a === 'registrations' ? page(registration) : undefined);
    await click('[data-testid="peer-details-P"]');
    const text = document.body.textContent!;
    for (const value of ['next-realm', 'active-realm', '127.0.0.7:5060', '0.0.0.0:5060', binding.gbId,
      '127.0.0.9:18009', 'lease-2', '未认证', '未查询']) expect(text).toContain(value);
    expect(text).not.toContain('DO-NOT-READ');
    await click('[data-testid="registration-lab-B2"]');
    expect(router.currentRoute.value.query).toMatchObject({ deviceId: 'D2', peerId: 'P', protocol: 'GB28181', controllerPeerId: 'P' });
    expect(router.currentRoute.value.query.channelId).toBeUndefined();
  });
  it('动态、过期与未识别租约不得产生持久引用或进入其他上级', async () => {
    await render(a => a === 'registrations' ? page({ ...registration, origin: 'DYNAMIC_EXTERNAL',
      target: { ...upper, id: 'dynamic1' }, resolvedRole: undefined }, {
      ...registration, state: { ...binding, state: 'EXPIRED', bindingId: 'expired' } }) : undefined);
    await click('[data-testid="peer-details-P"]');
    expect(document.body.textContent).toContain('角色待确认');
    expect(el('[data-testid="registration-lab-B2"]').disabled).toBe(true);
    expect(el('[data-testid="registration-lab-expired"]').disabled).toBe(true);
    expect(sent('createPeer')).toHaveLength(0);
    expect(sent('openLab')).toHaveLength(0);
  });
  it('Case 按上级过滤、按 nextAfter 续读、按 runId/sceneId/seq 去重且展开报文不泄露认证头和带密 URL', async () => {
    await render((a, req) => {
      if (a !== 'timeline') return;
      return reply({ nextAfter: 18, lastSeq: 18, history: 'COMPLETE', items: req.url.includes('after=17')
        ? [evidence, { ...evidence, runId: 'R2', message: 'REGISTER 486' }]
        : [evidence, { ...evidence, seq: 8, recipient: { ...upper, id: 'OTHER' }, message: '错上级' },
          { ...evidence, seq: 9, sceneId: 'other', message: '错场景' }], ...(!req.url.includes('after=17') && { nextAfter: 17 }) });
    });
    await click('[data-testid="peer-details-P"]');
    await click('[data-testid="peer-case-tab"]');
    expect(sent('timeline')[0].url).toContain('peerId=P');
    await click('[data-testid="peer-case-more"]');
    expect(sent('timeline')[1].url).toContain('after=17');
    expect(document.querySelectorAll('[data-testid="case-record"]')).toHaveLength(2);
    await click('[data-testid="case-record"] summary');
    const text = document.body.textContent!;
    expect(text).toContain('REGISTER 403');
    expect(text).toContain('REGISTER 486');
    expect(text).toContain('REGISTER SIP/2.0');
    expect(text).not.toMatch(/SECRET-|错上级|错场景|Authorization:/);
  });
  it('下级按准确 bindingId 发送动作并回读，不对其他上级发送', async () => {
    const lower = { ...base, role: 'GB_LOWER' };
    const item = { ...peer, saved: lower, active: lower, status: { ...status, ...lower, bindings: [
      { ...binding, bindingId: 'B1', peerId: 'A' }, { ...binding, peerId: 'B' }] } };
    await render(a => a === 'peers' ? page(item) : a === 'peer' ? reply(item) : a === 'capabilities' ?
      page({ action: 'lowerRegistration', available: true }) : undefined);
    await click('[data-testid="peer-details-P"]');
    await click('[data-testid="binding-B2-PAUSE_HEARTBEAT"]');
    const writes = sent('lowerRegistration');
    expect(writes).toHaveLength(1);
    expect(writes[0].url).toBe('/sim/v2/scenes/S/peers/P/bindings/B2/registration');
    expect(body(writes[0])).toEqual({ action: 'PAUSE_HEARTBEAT' });
    expect(sent('peer').length).toBeGreaterThanOrEqual(2);
  });
  it('外部 ONVIF 仅展示最近观测，不显示国标注册和 Case', async () => {
    const ext = { ...base, role: 'ONVIF_CLIENT', source: 'EXTERNAL', targetRef: 'monitor' };
    const item = { ...peer, saved: ext, active: ext, status: { ...status, ...ext, state: 'EXTERNAL', registeredCount: undefined } };
    await render(a => a === 'peers' ? page(item) : a === 'peer' ? reply(item) : undefined);
    await click('[data-testid="peer-details-P"]');
    expect(document.body.textContent).not.toMatch(/注册客户端|入站 Case|发送注册|暂停心跳/);
    expect(sent('registrations')).toHaveLength(0);
  });
});

describe('配置和入口复查', () => {
  it('只展示非敏感变更，冲突与预览都屏蔽密码和认证数据', async () => {
    await render(a => a === 'configurePeer' ? reply({ ...plan, changes: [
      { path: '/config/password', before: 'OLD-SECRET', after: 'NEW-SECRET' },
      { path: '/config/realm', before: 'old-domain', after: 'new-domain' },
    ], warnings: ['Authorization: Digest PRIVATE'] }) : undefined);
    await openEdit();
    await radio('REPLACE');
    await fill('input[type=password]', 'NEW-SECRET');
    await preview();
    const modal = el<HTMLElement>('.ant-modal').textContent!;
    expect(modal).not.toMatch(/OLD-SECRET|NEW-SECRET|PRIVATE/);
    expect(modal).toContain('old-domain');
    expect(modal).toContain('new-domain');
  });
  it('待生效应用回退时直接回读最新版本，不提示成功', async () => {
    const pending = { ...peer, applyState: 'PENDING', activeRevision: 2 };
    await render(a => a === 'peers' ? page(pending) : a === 'peer' ? reply(pending) : a === 'operation'
      ? reply({ ...operation, state: 'FAILED', effect: 'ROLLED_BACK', issue: { code: 'APPLY_FAILED' } }) : undefined);
    await click('[data-testid="peer-APPLY-P"]');
    await click(confirm);
    expect(sent('peer').length).toBeGreaterThanOrEqual(2);
    expect(message.success).not.toHaveBeenCalled();
    expect(message.error).toHaveBeenCalledWith(expect.stringContaining('已回退'));
  });
  it('从明确的卡片链接进入时保留用户指定的通道和设备，不借用其他关联', async () => {
    const { router } = await render();
    await router.push('/peers?peerId=P&deviceId=D8&channelId=C2&protocol=GB28181&role=GB_UPPER');
    await click('[data-testid="peer-lab-P"]');
    expect(router.currentRoute.value.query).toMatchObject({
      controllerPeerId: 'P', peerId: 'P', deviceId: 'D8', channelId: 'C2', protocol: 'GB28181', role: 'GB_UPPER',
    });
  });
  it('修改监听绑定后不能沿用原预览计划确认', async () => {
    await render();
    await openEdit();
    await preview();
    await fill('[data-testid="peer-bind-ip"]', '127.0.0.8');
    expect(document.querySelector(confirm)).toBeNull();
    await preview();
    expect(sent('configurePeer').map(req => req.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'PREVIEW']);
  });
  it('能力查询明确禁止访问时不能提交更改', async () => {
    await render(a => a === 'capabilities' ? reply({ error: { code: 'TARGET_DENIED', message: '禁止访问该角色' } }, 403) : undefined);
    await openEdit();
    expect(el('[data-testid="peer-preview"]').disabled).toBe(true);
    expect(document.body.textContent).toContain('禁止访问该角色');
  });
  it('不能拿已失效代次的注册进实验室', async () => {
    await render(a => a === 'peer' ? reply({ ...peer, status: { ...status, generation: 4 } }) :
      a === 'registrations' ? page({ target: { kind: 'DEVICE', sceneId: 'S', id: 'D' }, origin: 'LOCAL_DEVICE',
        upperGeneration: 3, upperPeerId: 'P', channelCount: 1, authenticated: true,
        state: { bindingId: 'old', peerId: 'P', state: 'REGISTERED', generation: 1, heartbeat: 'FRESH' } }) : undefined);
    await click('[data-testid="peer-details-P"]');
    expect(el('[data-testid="registration-lab-old"]').disabled).toBe(true);
  });
});

it('409 幂等键冲突保留当前草稿，不把旧请求的回执显示为创建成功', async () => {
  await render(action => {
    if (action === 'createPeer') return reply({ error: { code: 'IDEMPOTENCY_CONFLICT', message: '请求内容已变化' } }, 409);
    if (action === 'byRequest') return reply(operation);
  });
  await click('[data-testid="create-peer-btn"]');
  await fill(nameField, '未成功创建');
  await click(confirm);
  expect(sent('createPeer')).toHaveLength(1);
  expect(sent('byRequest')).toHaveLength(0);
  expect(message.success).not.toHaveBeenCalled();
  expect(message.error).toHaveBeenCalledWith(expect.stringContaining('IDEMPOTENCY_CONFLICT'));
  expect(el<HTMLInputElement>(nameField).value).toBe('未成功创建');
});
