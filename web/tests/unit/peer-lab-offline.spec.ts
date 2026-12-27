import { flushPromises, mount, type VueWrapper } from '@vue/test-utils';
import Antd, { message } from 'ant-design-vue';
import { createPinia, setActivePinia } from 'pinia';
import { afterEach, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter, RouterView } from 'vue-router';
import { ds2Client } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import type { DS2Lab, DS2Preview, DS2Relation, DS2Session } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';
import { useLabStore } from '@/stores/lab';
import { useSceneStore } from '@/stores/scene';
import ProtocolLabView from '@/views/lab/ProtocolLabView.vue';
import PeersView from '@/views/peers/PeersView.vue';

const sceneId = 'scene-default';
const viewId = 'offline-view';
const channelId = 'ch-dev-nvr-003-05';
const selected = '/lab?deviceId=dev-nvr-003&controllerPeerId=peer-gb-upper-local&channelId=' + channelId;

let wrapper: VueWrapper;
afterEach(async () => {
  wrapper?.unmount();
  await flushPromises();
  message.destroy();
  ds2Client.setTransport(null);
  document.body.innerHTML = '';
});

async function render(url: string, scene = sceneId) {
  const pinia = createPinia();
  setActivePinia(pinia);
  const mock = createOfflineMockTransport();
  ds2Client.setTransport(mock.transport);
  useInstanceStore().offlineMock = true;
  useInstanceStore().viewId = viewId;
  useSceneStore().currentSceneId = scene;
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/peers', component: PeersView }, { path: '/lab', component: ProtocolLabView }],
  });
  await router.push(url);
  wrapper = mount(RouterView, { attachTo: document.body, global: { plugins: [pinia, router, Antd] } });
  await flushPromises();
  return mock.requestLog;
}

it('opens the bound lower and upper from flat peer rows without substituting a device or channel', async () => {
  const requests = await render('/peers', 'scene-cascade');
  await wrapper.get('[data-testid="peer-lab-peer-gb-lower-local"]').trigger('click');
  await vi.waitFor(() => expect(useLabStore().activeTab?.lab.pair).toEqual({
    protocol: 'GB28181',
    initiator: { kind: 'PEER', sceneId: 'scene-cascade', id: 'peer-gb-lower-local' },
    responder: { kind: 'PEER', sceneId: 'scene-cascade', id: 'peer-gb-upper-cascade' },
  }));
  expect(wrapper.get('[data-testid="lab-left-pane"]').text()).toContain('本地模拟下级平台');
  expect(wrapper.get('[data-testid="lab-right-pane"]').text()).toContain('级联上级');
  expect(requests.filter(r => r.method === 'POST').map(r => r.operationId)).toEqual(['openLab']);
});

it('allows registration from the local device without delegating external upper actions', async () => {
  const requests = await render('/lab?deviceId=dev-ipc-001&controllerPeerId=peer-ext-voglander');
  const lab = useLabStore();
  await vi.waitFor(() => expect(lab.activeLabId).toBeTruthy());
  const register = wrapper.get('[data-testid="lab-left-pane"]').findAll('button').find(b => b.text().includes('发送注册'))!;
  await vi.waitFor(() => expect(register.attributes('disabled')).toBeUndefined());
  await register.trigger('click');
  await vi.waitFor(() => expect(lab.events.some(e => e.phase === 'REGISTER')).toBe(true));
  expect(requests.find(r => r.operationId === 'registration')).toMatchObject({
    url: '/sim/v2/scenes/scene-default/devices/dev-ipc-001/bindings/bind-ipc-2/registration',
    body: { action: 'REGISTER', labId: lab.activeLabId },
  });
  expect(wrapper.find('[data-testid="lab-play-btn"]').exists()).toBe(false);
  expect(requests.some(r => ['query', 'play', 'remotePtz'].includes(r.operationId))).toBe(false);
});

it('recovers the same lab fault and displays only the selected receiver’s simulated timeout', async () => {
  const requests = await render(selected);
  const lab = useLabStore();
  await vi.waitFor(() => expect(wrapper.get('[data-testid="lab-play-btn"]').attributes('disabled')).toBeUndefined());
  const labId = lab.activeLabId;
  expect(lab.activeTab?.lab.pair.channelId).toBe(channelId);
  const button = wrapper.get('[data-testid="lab-right-pane"]').findAll('button').find(b => b.text().includes('验证首包超时'))!;
  await button.trigger('click');
  await vi.waitFor(() => expect(requests.some(r => r.operationId === 'recoverFault')).toBe(true));
  expect(requests.find(r => r.operationId === 'recoverFault')?.body).toEqual({ action: 'RECOVER', labId });
  const current = await ds2Client.invoke<DS2Lab>('labView', { pathParams: { sceneId, labId } });
  expect(current.activeFaultIds).toEqual([]);
  expect(current.sessionIds).toHaveLength(1);
  const sessionId = current.sessionIds[0];
  const session = await ds2Client.invoke<DS2Session>('session', { pathParams: { sceneId, sessionId } });
  expect(session.target).toMatchObject({ id: channelId, deviceId: 'dev-nvr-003' });
  expect(session.stages).toContainEqual(expect.objectContaining({
    phase: 'FIRST_PACKET', state: 'TIMEOUT', windowMs: 2000, elapsedMs: 2000,
    observer: { kind: 'PEER', id: 'peer-gb-upper-local', sceneId },
  }));
  expect(session).toMatchObject({ state: 'FAILED', receiverObservation: 'OBSERVED', issue: { code: 'TIMEOUT' } });
  expect(session.stages.slice(-2).map(s => s.state)).toEqual(['NOT_STARTED', 'NOT_STARTED']);
  await vi.waitFor(() => expect(wrapper.get('[data-preview-mode="RECEIVER"]').text()).toContain('接收首包超时'));
  expect(requests.some(r => r.operationId === 'openPreview')).toBe(false);
  await wrapper.get('[data-testid="lab-play-btn"]').trigger('click');
  await vi.waitFor(() => expect(lab.sessions).toHaveLength(2));
  expect(wrapper.get('[data-preview-mode="RECEIVER"]').text()).toContain('接收端结果未确认');
  expect(lab.sessions.find(s => s.sessionId !== sessionId)?.receiver).toBeUndefined();
});

it('releases an unavailable offline preview without requesting content or stopping the lab', async () => {
  const requests = await render(selected);
  await vi.waitFor(() => expect(wrapper.find('[data-preview-mode="LOCAL"]').exists()).toBe(true));
  const source = wrapper.get('[data-preview-mode="LOCAL"]');
  await source.get('button').trigger('click');
  await vi.waitFor(() => expect(source.text()).toContain('预览未打开'));
  const labId = useLabStore().activeLabId;
  const current = await ds2Client.invoke<DS2Lab>('labView', { pathParams: { sceneId, labId } });
  const previewId = current.previewIds![0];
  expect(previewId).toBeTruthy();
  const preview = await ds2Client.invoke<DS2Preview>('preview', { pathParams: { sceneId, previewId }, query: { viewId } });
  expect(preview).toMatchObject({ labId, state: 'RELEASED', source: { source: 'LOCAL', channelId } });
  expect(source.text()).toContain('未确认');
  expect(source.attributes('data-media-rendered')).toBe('false');
  expect(requests.some(r => ['previewContent', 'stopSession', 'closeLab'].includes(r.operationId))).toBe(false);
});

it.each([
  ['scene-default', 'peer-gb-upper-local', 'DEVICE', 'dev-ipc-001'],
  ['scene-cascade', 'peer-gb-upper-cascade', 'PEER', 'peer-gb-lower-local'],
])('opens a local %s registration from the upper drawer after re-reading its lease', async (sceneId, peerId, kind, id) => {
  const requests = await render('/peers', sceneId);
  await wrapper.get('[data-testid="peer-details-' + peerId + '"]').trigger('click');
  await flushPromises();
  const { items } = await ds2Client.invoke<{ items: { target: { id: string }; state: { bindingId: string }; leaseId?: string }[] }>(
    'registrations', { pathParams: { sceneId, peerId } });
  const registration = items.find(r => r.target.id === id)!;
  expect(registration.leaseId).toBeTruthy();
  const before = requests.length;
  document.querySelector<HTMLButtonElement>('[data-testid="registration-lab-' + registration.state.bindingId + '"]')!.click();
  await flushPromises();
  await flushPromises();
  const pair = { protocol: 'GB28181', initiator: { kind, id, sceneId }, responder: { kind: 'PEER', id: peerId, sceneId } };
  expect(useLabStore().activeTab?.lab.pair).toEqual(pair);
  expect(requests.slice(before).some(r => r.operationId === 'registrations' && r.url.includes('/peers/' + peerId + '/'))).toBe(true);
  expect(requests.filter(r => r.method === 'POST').map(r => [r.operationId, r.body])).toEqual([['openLab', { viewId, pair }]]);
});

it('does not reuse a stale drawer link after unregistering and registering the same device again', async () => {
  const requests = await render('/peers');
  const peerId = 'peer-gb-upper-local';
  await wrapper.get('[data-testid="peer-details-' + peerId + '"]').trigger('click');
  await flushPromises();
  const pathParams = { sceneId, deviceId: 'dev-ipc-001', bindingId: 'bind-ipc-1' };
  for (const action of ['UNREGISTER', 'REGISTER']) {
    await ds2Client.executeAndWait('registration', { pathParams, body: { action } });
  }
  const before = requests.length;
  document.querySelector<HTMLButtonElement>('[data-testid="registration-lab-bind-ipc-1"]')!.click();
  await flushPromises();
  await flushPromises();
  expect(requests.slice(before).some(r => r.operationId === 'registrations')).toBe(true);
  expect(requests.some(r => r.operationId === 'openLab')).toBe(false);
  expect(useLabStore().activeTab).toBeNull();
});

it.each([false, true])('checks the lease on the clicked graph edge after re-registration=%s', async renewed => {
  const requests = await render('/peers');
  const { items } = await ds2Client.invoke<{ items: DS2Relation[] }>('relations', { pathParams: { sceneId } });
  const index = items.findIndex(row => row.bindingId === 'bind-dev-ptz-002-1');
  const row = items[index];
  expect(row.leaseId).toBeTruthy();
  await wrapper.findAll('label').find(label => label.text() === '连接关系图')!.trigger('click');
  const graph = wrapper.get('[data-testid="peer-relation-graph"]');
  await graph.findAll('svg g.cursor-pointer')[index].trigger('click');
  if (renewed) {
    const pathParams = { sceneId, deviceId: 'dev-ptz-002', bindingId: row.bindingId! };
    for (const action of ['UNREGISTER', 'REGISTER']) {
      await ds2Client.executeAndWait('registration', { pathParams, body: { action } });
    }
  }
  const before = requests.length;
  await graph.findAll('button').find(b => b.text().includes('沿此关系进入实验室'))!.trigger('click');
  await flushPromises();
  await flushPromises();
  const opened = requests.slice(before);
  expect(opened.some(r => r.operationId === 'relations')).toBe(true);
  expect(opened.filter(r => r.method === 'POST').map(r => [r.operationId, r.body])).toEqual(
    renewed ? [] : [['openLab', { viewId, pair: row.pair }]]);
  expect(useLabStore().activeTab?.lab.pair).toEqual(renewed ? undefined : row.pair);
});
