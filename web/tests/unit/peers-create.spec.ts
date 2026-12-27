import Antd, { message } from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import PeersView from '@/views/peers/PeersView.vue';
import { draftFor, writeConfig } from '@/views/peers/peerConfig';
import { ds2Client } from '@/api/ds2';
import type { DS2TransportRequest, DS2TransportResponse } from '@/api/client';
import { useSceneStore } from '@/stores/scene';

/**
 * Regression for the manual report: /peers with no scene, "新建测试端" → create did nothing
 * (unhandled "Missing required path parameter sceneId"), dialog stayed open with no feedback.
 * Also locks PeersView to the frozen OpenAPI shapes (DS2PeerState, createPeer network.sipPort,
 * peerPower lifecycle READY/STOPPED, discover {targetRef, timeoutMs}, DS2Relation empty hints).
 */
type Handler = (req: DS2TransportRequest) => DS2TransportResponse;

const json = (status: number, body: unknown): DS2TransportResponse => ({ status, headers: {}, json: body });

function installTransport(handler: Handler) {
  const calls: DS2TransportRequest[] = [];
  ds2Client.setTransport(async (req) => {
    calls.push(req);
    return handler(req);
  });
  return calls;
}

async function mountView() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/peers', component: PeersView },
      { path: '/scenes', component: { template: '<div />' } },
      { path: '/lab', component: { template: '<div />' } },
    ],
  });
  await router.push('/peers');
  await router.isReady();
  const wrapper = mount(PeersView, { global: { plugins: [Antd, router] }, attachTo: document.body });
  await flushPromises();
  return wrapper;
}

function modalOkButton(): HTMLButtonElement | null {
  return document.body.querySelector('.ant-modal-footer .ant-btn-primary');
}

async function fillNameAndSubmit(name: string) {
  const input = document.body.querySelector<HTMLInputElement>('.ant-modal input[placeholder="例如：本地测试上级乙"]');
  expect(input).not.toBeNull();
  input!.value = name;
  input!.dispatchEvent(new Event('input'));
  await flushPromises();
  modalOkButton()!.click();
  await flushPromises();
  await new Promise((r) => setTimeout(r, 0));
  await flushPromises();
}

function spyMessage(kind: 'warning' | 'error' | 'success') {
  return vi.spyOn(message, kind).mockImplementation(() => (() => {}) as never);
}

describe('Peers create flow, contract shapes & scene precondition', () => {
  it('lets the deployment assign local SIP ports and supports explicit TCP uppers', () => {
    const local = draftFor();
    expect(local.network.sipPort).toBeUndefined();
    local.name = '本地上级';
    local.network.transport = 'TCP';
    expect(writeConfig(local).network).toMatchObject({ transport: 'TCP' });
    const remote = draftFor(undefined, 'EXTERNAL', 'GB_UPPER');
    remote.name = '内网上级';
    remote.targetMode = 'ADDRESS';
    remote.address = { ip: '127.0.0.1', port: 19060 };
    remote.transport = 'TCP';
    expect(writeConfig(remote).transport).toBe('TCP');
  });

  let warn: ReturnType<typeof spyMessage>;
  let err: ReturnType<typeof spyMessage>;
  let ok: ReturnType<typeof spyMessage>;

  beforeEach(() => {
    setActivePinia(createPinia());
    warn = spyMessage('warning');
    err = spyMessage('error');
    ok = spyMessage('success');
  });

  afterEach(() => {
    vi.restoreAllMocks();
    ds2Client.setTransport(null);
    document.body.innerHTML = '';
  });

  it('without a scene: create is refused with explicit guidance and no request is sent; graph explains emptiness', async () => {
    const calls = installTransport(() => json(500, {}));
    const wrapper = await mountView();

    expect(wrapper.find('[data-testid="peer-no-scene"]').exists()).toBe(true);
    await wrapper.find('[data-testid="create-peer-btn"]').trigger('click');
    await flushPromises();

    expect(warn).toHaveBeenCalledWith(expect.stringContaining('当前没有场景'));
    expect(modalOkButton()).toBeNull(); // dialog not opened
    expect(calls).toHaveLength(0);

    // switch to relation graph tab
    const graphTab = [...wrapper.findAll('.ant-segmented-item')].find((n) => n.text() === '连接关系图');
    await graphTab!.find('input').trigger('change');
    await flushPromises();
    expect(wrapper.find('[data-testid="peer-graph-empty"]').text()).toContain('当前没有场景');
    wrapper.unmount();
  });

  it('without a scene due to scene load error: surfaces the underlying failure reason', async () => {
    installTransport(() => json(500, {}));
    const scene = useSceneStore();
    scene.error = 'DS2 scenes failed with HTTP 404';
    const wrapper = await mountView();

    expect(wrapper.find('[data-testid="peer-no-scene"]').text()).toContain('DS2 scenes failed with HTTP 404');
    await wrapper.find('[data-testid="create-peer-btn"]').trigger('click');
    await flushPromises();
    expect(warn).toHaveBeenCalledWith(expect.stringContaining('DS2 scenes failed with HTTP 404'));
    wrapper.unmount();
  });

  it('with a scene: POSTs OpenAPI createPeer payload (network.sipPort, no top-level port), renders DS2PeerState, toggles READY/STOPPED, and explains empty graph', async () => {
    const saved: Array<Record<string, unknown>> = [];
    const calls = installTransport((req) => {
      if (req.method === 'POST' && req.url === '/sim/v2/scenes/S1/peers') {
        const body = JSON.parse(req.bodyText || '{}');
        // Mirror backend PeerService.toPeerView: identity/state live under status, not top level.
        saved.push({
          saved: body,
          active: body,
          revision: 1,
          activeRevision: 1,
          applyState: 'ACTIVE',
          status: {
            peerId: 'P1',
            sceneId: 'S1',
            name: body.name,
            source: body.source,
            role: body.role,
            state: 'STOPPED',
            associations: [],
          },
        });
        return json(202, { operationId: 'op-1', state: 'ACCEPTED' });
      }
      if (req.method === 'POST' && req.url === '/sim/v2/scenes/S1/peers/P1/lifecycle') {
        const body = JSON.parse(req.bodyText || '{}');
        (saved[0].status as Record<string, unknown>).state = body.action === 'START' ? 'READY' : 'STOPPED';
        return json(202, { operationId: 'op-power', state: 'ACCEPTED' });
      }
      if (req.url === '/sim/v2/operations/op-1') {
        return json(200, { operationId: 'op-1', state: 'SUCCEEDED', effect: 'SAVED', peerId: 'P1', sceneId: 'S1' });
      }
      if (req.url === '/sim/v2/operations/op-power') {
        return json(200, { operationId: 'op-power', state: 'SUCCEEDED', effect: 'APPLIED', peerId: 'P1' });
      }
      if (req.url.startsWith('/sim/v2/scenes/S1/peers')) {
        // Clone items just like JSON.parse in real fetch so Vue reactivity matches production.
        return json(200, { items: JSON.parse(JSON.stringify(saved)) });
      }
      if (req.url.startsWith('/sim/v2/scenes/S1/relations')) return json(200, { items: [] });
      return json(404, { error: { code: 'NOT_FOUND', message: req.url } });
    });
    const scene = useSceneStore();
    scene.scenes = [{ sceneId: 'S1', name: 'Scene 1' } as never];
    scene.currentSceneId = 'S1';
    const wrapper = await mountView();

    expect(wrapper.find('[data-testid="peer-list-empty"]').text()).toContain('当前场景暂无测试端');

    await wrapper.find('[data-testid="create-peer-btn"]').trigger('click');
    await flushPromises();
    const port = document.querySelector<HTMLInputElement>('input[data-testid="peer-sip-port"]')!;
    expect(port.value).toBe('');
    port.value = '20101';
    port.dispatchEvent(new Event('input'));
    await flushPromises();
    await fillNameAndSubmit('Skydive测试上级');

    const post = calls.find((c) => c.method === 'POST' && c.url === '/sim/v2/scenes/S1/peers');
    expect(post).toBeDefined();
    expect(JSON.parse(post!.bodyText!)).toEqual({
      name: 'Skydive测试上级',
      source: 'LOCAL',
      role: 'GB_UPPER',
      network: { mode: 'SHARED_IP', sipPort: 20101 },
    });
    expect(post!.headers['Idempotency-Key']).toBeTruthy();
    expect(ok).toHaveBeenCalledWith(expect.stringContaining('Skydive测试上级'));
    expect(err).not.toHaveBeenCalled();
    expect(wrapper.text()).toContain('Skydive测试上级');
    expect(wrapper.text()).toContain('127.0.0.1:20101');
    expect(wrapper.text()).toContain('STOPPED');
    expect(calls.filter((c) => c.method === 'POST' && c.url === '/sim/v2/scenes/S1/peers')).toHaveLength(1);

    // Toggle STOPPED -> READY using status.peerId
    const startBtn = wrapper.findAll('button').find((b) => b.text().trim() === '启动');
    expect(startBtn).toBeDefined();
    await startBtn!.trigger('click');
    await flushPromises();
    await new Promise((r) => setTimeout(r, 0));
    await flushPromises();
    const powerCall = calls.find((c) => c.url === '/sim/v2/scenes/S1/peers/P1/lifecycle');
    expect(powerCall).toBeDefined();
    expect(JSON.parse(powerCall!.bodyText!)).toEqual({ action: 'START' });
    expect(wrapper.text()).toContain('READY');
    expect(wrapper.text()).toContain('停止');

    // Graph explains why there are no edges when peers exist without device bindings
    const graphTab = [...wrapper.findAll('.ant-segmented-item')].find((n) => n.text() === '连接关系图');
    await graphTab!.find('input').trigger('change');
    await flushPromises();
    expect(wrapper.find('[data-testid="peer-graph-empty"]').text()).toContain('有 1 个测试端，但还没有设备与其建立关系');
    wrapper.unmount();
  });

  it('server rejection is surfaced and the dialog stays open for correction', async () => {
    installTransport((req) => {
      if (req.method === 'POST') {
        return json(422, { error: { code: 'INVALID_INPUT', message: '测试端名称不能为空白', issues: [{ field: '/name' }] } });
      }
      return json(200, { items: [] });
    });
    const scene = useSceneStore();
    scene.scenes = [{ sceneId: 'S1', name: 'Scene 1' } as never];
    scene.currentSceneId = 'S1';
    const wrapper = await mountView();

    await wrapper.find('[data-testid="create-peer-btn"]').trigger('click');
    await flushPromises();
    await fillNameAndSubmit('x');

    expect(err).toHaveBeenCalledWith(expect.stringContaining('测试端名称不能为空白'));
    expect(err).toHaveBeenCalledWith(expect.stringContaining('INVALID_INPUT'));
    expect(ok).not.toHaveBeenCalled();
    expect(modalOkButton()).not.toBeNull();
    wrapper.unmount();
  });

  it('terminal FAILED operation is reported as failure, not success', async () => {
    installTransport((req) => {
      if (req.method === 'POST') return json(202, { operationId: 'op-2', state: 'ACCEPTED' });
      if (req.url === '/sim/v2/operations/op-2') {
        return json(200, { operationId: 'op-2', state: 'FAILED', issue: { code: 'NOT_FOUND', message: '场景不存在' } });
      }
      return json(200, { items: [] });
    });
    const scene = useSceneStore();
    scene.scenes = [{ sceneId: 'S1', name: 'Scene 1' } as never];
    scene.currentSceneId = 'S1';
    const wrapper = await mountView();

    await wrapper.find('[data-testid="create-peer-btn"]').trigger('click');
    await flushPromises();
    await fillNameAndSubmit('Skydive测试上级');

    expect(err).toHaveBeenCalledWith(expect.stringContaining('场景不存在'));
    expect(ok).not.toHaveBeenCalled();
    wrapper.unmount();
  });

  it('EXTERNAL peer requires explicit targetRef instead of fabricating one', async () => {
    const calls = installTransport(() => json(200, { items: [] }));
    const scene = useSceneStore();
    scene.scenes = [{ sceneId: 'S1', name: 'Scene 1' } as never];
    scene.currentSceneId = 'S1';
    const wrapper = await mountView();

    await wrapper.find('[data-testid="create-peer-btn"]').trigger('click');
    await flushPromises();
    const extRadio = [...document.body.querySelectorAll<HTMLInputElement>('.ant-modal input[type="radio"]')].find(
      (r) => r.value === 'EXTERNAL',
    );
    expect(extRadio).toBeDefined();
    extRadio!.click();
    extRadio!.dispatchEvent(new Event('change'));
    await flushPromises();
    await fillNameAndSubmit('外部上级');

    expect(warn).toHaveBeenCalledWith(expect.stringContaining('targetRef'));
    expect(calls.filter((c) => c.method === 'POST')).toHaveLength(0);
    wrapper.unmount();
  });

  it('ONVIF_CLIENT discover sends OpenAPI {targetRef, timeoutMs} and resolves peer names in FAILED relations', async () => {
    const calls = installTransport((req) => {
      if (req.url === '/sim/v2/endpoints') {
        return json(200, { items: [{ targetRef: 'onvif-cam-1', role: 'ONVIF_DEVICE' }], total: 1, asOf: '2026-12-26T00:00:00Z' });
      }
      if (req.method === 'POST' && req.url === '/sim/v2/scenes/S1/peers/P-OC/discovery') {
        return json(202, { operationId: 'op-disc', state: 'ACCEPTED' });
      }
      if (req.url === '/sim/v2/operations/op-disc') {
        return json(200, { operationId: 'op-disc', state: 'SUCCEEDED', effect: 'APPLIED', peerId: 'P-OC' });
      }
      if (req.url.startsWith('/sim/v2/scenes/S1/peers')) {
        return json(200, {
          items: [
            {
              saved: { name: '本地ONVIF客户端', source: 'LOCAL', role: 'ONVIF_CLIENT' },
              active: { name: '本地ONVIF客户端', source: 'LOCAL', role: 'ONVIF_CLIENT' },
              revision: 1,
              activeRevision: 1,
              applyState: 'ACTIVE',
              status: { peerId: 'P-OC', sceneId: 'S1', name: '本地ONVIF客户端', source: 'LOCAL', role: 'ONVIF_CLIENT', state: 'READY', associations: [] },
            },
          ],
        });
      }
      if (req.url.startsWith('/sim/v2/scenes/S1/relations')) {
        return json(200, {
          items: [
            {
              relationId: 'REL-1',
              source: 'LOCAL',
              state: 'FAILED',
              eligible: true,
              pair: {
                protocol: 'ONVIF',
                initiator: { kind: 'PEER', id: 'P-OC', sceneId: 'S1' },
                responder: { kind: 'DEVICE', id: 'D1', sceneId: 'S1' },
              },
            },
          ],
        });
      }
      return json(404, {});
    });
    const scene = useSceneStore();
    scene.scenes = [{ sceneId: 'S1', name: 'Scene 1' } as never];
    scene.currentSceneId = 'S1';
    const wrapper = await mountView();

    const discoverBtn = wrapper.findAll('button').find((b) => b.text().trim() === '发现设备');
    expect(discoverBtn).toBeDefined();
    await discoverBtn!.trigger('click');
    await flushPromises();
    await new Promise((r) => setTimeout(r, 0));
    await flushPromises();

    const discCall = calls.find((c) => c.url === '/sim/v2/scenes/S1/peers/P-OC/discovery');
    expect(discCall).toBeDefined();
    expect(JSON.parse(discCall!.bodyText!)).toEqual({ targetRef: 'onvif-cam-1', timeoutMs: 2000 });
    expect(ok).toHaveBeenCalledWith(expect.stringContaining('onvif-cam-1'));

    const graphTab = [...wrapper.findAll('.ant-segmented-item')].find((n) => n.text() === '连接关系图');
    await graphTab!.find('input').trigger('change');
    await flushPromises();
    const graph = wrapper.find('[data-testid="peer-relation-graph"]');
    expect(graph.text()).toContain('本地ONVIF客户端');
    expect(graph.find('svg.w-full line').attributes('stroke')).toBe('#dc2626');
    wrapper.unmount();
  });

  it('peer card displays actual /sim/v2/runtime/ports binding when READY and inherited settings.active.network.bindIp when STOPPED', async () => {
    installTransport((req) => {
      if (req.url.startsWith('/sim/v2/scenes/S1/peers')) {
        return json(200, {
          items: [
            {
              saved: {
                name: '继承默认地址上级-运行中',
                source: 'LOCAL',
                role: 'GB_UPPER',
                network: { mode: 'SHARED_IP', bindIp: '127.0.0.1', sipPort: 25064, transport: 'UDP' },
              },
              active: {
                name: '继承默认地址上级-运行中',
                source: 'LOCAL',
                role: 'GB_UPPER',
                network: { mode: 'SHARED_IP', sipPort: 25064, transport: 'UDP' },
              },
              revision: 2,
              activeRevision: 1,
              applyState: 'PENDING',
              status: { peerId: 'P1', sceneId: 'S1', name: '继承默认地址上级-运行中', source: 'LOCAL', role: 'GB_UPPER', state: 'READY', associations: [] },
            },
            {
              saved: {
                name: '继承默认地址上级-已停止',
                source: 'LOCAL',
                role: 'GB_UPPER',
                network: { mode: 'SHARED_IP', sipPort: 25066, transport: 'UDP' },
              },
              active: {
                name: '继承默认地址上级-已停止',
                source: 'LOCAL',
                role: 'GB_UPPER',
                network: { mode: 'SHARED_IP', sipPort: 25066, transport: 'UDP' },
              },
              revision: 1,
              activeRevision: 1,
              applyState: 'ACTIVE',
              status: { peerId: 'P2', sceneId: 'S1', name: '继承默认地址上级-已停止', source: 'LOCAL', role: 'GB_UPPER', state: 'STOPPED', associations: [] },
            },
            {
              saved: {
                name: '固定回环上级',
                source: 'LOCAL',
                role: 'GB_UPPER',
                network: { mode: 'SHARED_IP', bindIp: '127.0.0.1', sipPort: 25068, transport: 'UDP' },
              },
              active: {
                name: '固定回环上级',
                source: 'LOCAL',
                role: 'GB_UPPER',
                network: { mode: 'SHARED_IP', bindIp: '127.0.0.1', sipPort: 25068, transport: 'UDP' },
              },
              revision: 1,
              activeRevision: 1,
              applyState: 'ACTIVE',
              status: { peerId: 'P3', sceneId: 'S1', name: '固定回环上级', source: 'LOCAL', role: 'GB_UPPER', state: 'STOPPED', associations: [] },
            },
            {
              saved: {
                name: '动态端口上级',
                source: 'LOCAL',
                role: 'GB_UPPER',
                network: { mode: 'SHARED_IP', transport: 'UDP' },
              },
              active: {
                name: '动态端口上级',
                source: 'LOCAL',
                role: 'GB_UPPER',
                network: { mode: 'SHARED_IP', transport: 'UDP' },
              },
              revision: 1,
              activeRevision: 1,
              applyState: 'ACTIVE',
              status: { peerId: 'P4', sceneId: 'S1', name: '动态端口上级', source: 'LOCAL', role: 'GB_UPPER', state: 'READY', associations: [] },
            },
          ],
        });
      }
      if (req.url.startsWith('/sim/v2/scenes/S1/relations')) return json(200, { items: [] });
      if (req.url.startsWith('/sim/v2/runtime/ports')) {
        return json(200, {
          items: [
            {
              ip: '192.168.1.102',
              port: 25064,
              transport: 'UDP',
              shared: false,
              purpose: 'SIP_PEER',
              state: 'RESERVED',
              owners: [{ kind: 'PEER', id: 'P1', sceneId: 'S1' }],
            },
            {
              ip: '192.168.1.102',
              port: 54321,
              transport: 'UDP',
              shared: false,
              purpose: 'SIP_PEER',
              state: 'RESERVED',
              owners: [{ kind: 'PEER', id: 'P4', sceneId: 'S1' }],
            },
          ],
        });
      }
      if (req.url === '/sim/v2/settings') {
        return json(200, {
          active: { network: { mode: 'SHARED_IP', bindIp: '192.168.1.102' } },
          saved: { network: { mode: 'SHARED_IP', bindIp: '192.168.1.102' } },
          revision: 2,
          activeRevision: 2,
          applyState: 'ACTIVE',
        });
      }
      return json(404, {});
    });

    const scene = useSceneStore();
    scene.scenes = [{ sceneId: 'S1', name: 'Scene 1' } as never];
    scene.currentSceneId = 'S1';
    const wrapper = await mountView();

    expect(wrapper.text()).toContain('监听: 192.168.1.102:25064');
    expect(wrapper.text()).toContain('监听: 192.168.1.102:25066');
    expect(wrapper.text()).toContain('监听: 127.0.0.1:25068');
    expect(wrapper.text()).toContain('监听: 192.168.1.102:54321');
    expect(wrapper.text()).not.toContain('监听: 127.0.0.1:25064');
    wrapper.unmount();
  });
});
