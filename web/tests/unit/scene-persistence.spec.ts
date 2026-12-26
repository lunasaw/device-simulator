import Antd from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import { ds2Client } from '@/api/ds2';
import type { DS2Instance, DS2Scene } from '@/api/types';
import AppLayout from '@/layouts/AppLayout.vue';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';

const STORAGE_KEY = 'ds.v2.currentScene';

function makeInstance(overrides: Partial<DS2Instance> = {}): DS2Instance {
  return {
    instanceId: 'inst-A',
    runId: 'run-1',
    version: '0.1.0',
    contractVersion: '2.0.0-rc.3',
    startedAt: '2026-12-26T00:00:00Z',
    defaultSceneId: 'S1',
    supportedActions: [],
    historyFrom: '2026-12-26T00:00:00Z',
    requestRetentionSeconds: 86400,
    ...overrides,
  };
}

function makeScene(sceneId: string, name = sceneId): DS2Scene {
  return {
    sceneId,
    name,
    revision: 1,
    autoStart: false,
    demo: sceneId === 'S6',
    state: 'STOPPED',
    deviceCount: 0,
    peerCount: 0,
  };
}

function mockServer(getInstance: () => DS2Instance, getScenes: () => DS2Scene[], failScenes?: () => boolean) {
  ds2Client.setTransport(async (req) => {
    const id = req.operation.operationId;
    if (id === 'instance') return { status: 200, headers: {}, json: getInstance() };
    if (id === 'capabilities') return { status: 200, headers: {}, json: { protocols: [] } };
    if (id === 'scenes') {
      if (failScenes?.()) return { status: 500, headers: {}, json: { error: { code: 'INTERNAL', message: 'boom' } } };
      return { status: 200, headers: {}, json: { items: getScenes() } };
    }
    return { status: 200, headers: {}, json: { items: [] } };
  });
}

describe('Scene selection persistence across reloads and instance changes', () => {
  beforeEach(() => {
    sessionStorage.clear();
    setActivePinia(createPinia());
  });

  it('restores the previously selected scene on reload within the same instanceId and runId', async () => {
    const inst = makeInstance({ instanceId: 'inst-A', runId: 'run-1', defaultSceneId: 'S1' });
    const list = [makeScene('S1', '默认场景'), makeScene('S6', 'ONVIF 体验')];
    mockServer(() => inst, () => list);

    // Tab session before reload selects S6
    const instStore1 = useInstanceStore();
    instStore1.instance = inst;
    const sceneStore1 = useSceneStore();
    await sceneStore1.loadScenes(undefined, { fallbackSceneId: inst.defaultSceneId });
    expect(sceneStore1.currentSceneId).toBe('S1');
    sceneStore1.selectScene('S6');
    expect(sceneStore1.currentSceneId).toBe('S6');
    expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY) || '{}')).toEqual({
      instanceId: 'inst-A',
      runId: 'run-1',
      sceneId: 'S6',
    });

    // Simulate browser reload (fresh Pinia store, same sessionStorage)
    setActivePinia(createPinia());
    const instStore2 = useInstanceStore();
    instStore2.instance = inst;
    const sceneStore2 = useSceneStore();
    await sceneStore2.loadScenes(undefined, { fallbackSceneId: inst.defaultSceneId });
    expect(sceneStore2.currentSceneId).toBe('S6');
  });

  it('prefers explicit preferredSceneId over persisted selection and updates storage', async () => {
    const inst = makeInstance();
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ instanceId: 'inst-A', runId: 'run-1', sceneId: 'S6' }));
    mockServer(() => inst, () => [makeScene('S1'), makeScene('S3'), makeScene('S6')]);

    const instStore = useInstanceStore();
    instStore.instance = inst;
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes('S3', { fallbackSceneId: 'S1' });

    expect(sceneStore.currentSceneId).toBe('S3');
    expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY) || '{}').sceneId).toBe('S3');
  });

  it('falls back to defaultSceneId (or first scene) when persisted scene was deleted', async () => {
    const inst = makeInstance({ defaultSceneId: 'S2' });
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ instanceId: 'inst-A', runId: 'run-1', sceneId: 'S6' }));
    mockServer(() => inst, () => [makeScene('S1'), makeScene('S2')]);

    const instStore = useInstanceStore();
    instStore.instance = inst;
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes(undefined, { fallbackSceneId: inst.defaultSceneId });

    expect(sceneStore.currentSceneId).toBe('S2');
    expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY) || '{}').sceneId).toBe('S2');
  });

  it('ignores corrupted JSON and invalid sceneId formats in sessionStorage', async () => {
    const inst = makeInstance({ defaultSceneId: 'S1' });
    mockServer(() => inst, () => [makeScene('S1'), makeScene('S6')]);

    for (const bad of ['{not-json', 'null', '"S6"', JSON.stringify({ instanceId: 'inst-A', runId: 'run-1', sceneId: '../S6' })]) {
      setActivePinia(createPinia());
      sessionStorage.setItem(STORAGE_KEY, bad);
      const instStore = useInstanceStore();
      instStore.instance = inst;
      const sceneStore = useSceneStore();
      await sceneStore.loadScenes(undefined, { fallbackSceneId: inst.defaultSceneId });
      expect(sceneStore.currentSceneId).toBe('S1');
      expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY) || '{}')).toEqual({
        instanceId: 'inst-A',
        runId: 'run-1',
        sceneId: 'S1',
      });
    }
  });

  it('clears currentSceneId and storage when the scene list is empty', async () => {
    const inst = makeInstance();
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ instanceId: 'inst-A', runId: 'run-1', sceneId: 'S6' }));
    mockServer(() => inst, () => []);

    const instStore = useInstanceStore();
    instStore.instance = inst;
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes(undefined, { fallbackSceneId: 'S1' });

    expect(sceneStore.currentSceneId).toBe('');
    expect(sessionStorage.getItem(STORAGE_KEY)).toBeNull();
  });

  it('falls back when runId changes (instance restart) even if the same sceneId exists', async () => {
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ instanceId: 'inst-A', runId: 'run-1', sceneId: 'S6' }));
    const restarted = makeInstance({ instanceId: 'inst-A', runId: 'run-2', defaultSceneId: 'S1' });
    mockServer(() => restarted, () => [makeScene('S1'), makeScene('S6')]);

    const instStore = useInstanceStore();
    instStore.instance = restarted;
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes(undefined, { fallbackSceneId: restarted.defaultSceneId });

    expect(sceneStore.currentSceneId).toBe('S1');
    expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY) || '{}')).toEqual({
      instanceId: 'inst-A',
      runId: 'run-2',
      sceneId: 'S1',
    });
  });

  it('drops in-memory and stored selection when instanceId changes', async () => {
    const instA = makeInstance({ instanceId: 'inst-A', runId: 'run-1', defaultSceneId: 'S1' });
    let curInst = instA;
    let curScenes = [makeScene('S1'), makeScene('S6')];
    mockServer(() => curInst, () => curScenes);

    const instStore = useInstanceStore();
    instStore.instance = instA;
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes(undefined, { fallbackSceneId: instA.defaultSceneId });
    sceneStore.selectScene('S6');
    expect(sceneStore.currentSceneId).toBe('S6');

    // Switch to another instance that happens to also contain S6
    curInst = makeInstance({ instanceId: 'inst-B', runId: 'run-9', defaultSceneId: 'S2' });
    curScenes = [makeScene('S2'), makeScene('S6')];
    instStore.instance = curInst;
    await sceneStore.loadScenes(undefined, { fallbackSceneId: curInst.defaultSceneId });

    expect(sceneStore.currentSceneId).toBe('S2');
    expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY) || '{}')).toEqual({
      instanceId: 'inst-B',
      runId: 'run-9',
      sceneId: 'S2',
    });
  });

  it('keeps existing selection and storage when scenes fetch fails transiently', async () => {
    const inst = makeInstance();
    let shouldFail = false;
    mockServer(() => inst, () => [makeScene('S1'), makeScene('S6')], () => shouldFail);

    const instStore = useInstanceStore();
    instStore.instance = inst;
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes(undefined, { fallbackSceneId: 'S1' });
    sceneStore.selectScene('S6');

    shouldFail = true;
    await sceneStore.loadScenes(undefined, { fallbackSceneId: 'S1' });
    expect(sceneStore.error).toBeTruthy();
    expect(sceneStore.currentSceneId).toBe('S6');
    expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY) || '{}').sceneId).toBe('S6');
  });

  it('selectScene ignores unknown scene IDs without overwriting storage', async () => {
    const inst = makeInstance();
    mockServer(() => inst, () => [makeScene('S1'), makeScene('S6')]);

    const instStore = useInstanceStore();
    instStore.instance = inst;
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes(undefined, { fallbackSceneId: 'S1' });
    sceneStore.selectScene('S6');
    sceneStore.selectScene('S999');

    expect(sceneStore.currentSceneId).toBe('S6');
    expect(JSON.parse(sessionStorage.getItem(STORAGE_KEY) || '{}').sceneId).toBe('S6');
  });

  it('tolerates sessionStorage throwing in restricted browser environments', async () => {
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('denied');
    });
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('denied');
    });
    try {
      const inst = makeInstance();
      mockServer(() => inst, () => [makeScene('S1'), makeScene('S6')]);
      const instStore = useInstanceStore();
      instStore.instance = inst;
      const sceneStore = useSceneStore();
      await sceneStore.loadScenes(undefined, { fallbackSceneId: 'S1' });
      sceneStore.selectScene('S6');
      expect(sceneStore.currentSceneId).toBe('S6');
    } finally {
      getSpy.mockRestore();
      setSpy.mockRestore();
    }
  });

  it('AppLayout restores persisted scene on /lab reload, honors ?sceneId, and resets on runId change', async () => {
    const inst = makeInstance({ instanceId: 'inst-A', runId: 'run-1', defaultSceneId: 'S1' });
    let curInst = inst;
    mockServer(() => curInst, () => [makeScene('S1'), makeScene('S3'), makeScene('S6')]);
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ instanceId: 'inst-A', runId: 'run-1', sceneId: 'S6' }));

    const makeRouter = async (path: string) => {
      const router = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: '/:p(.*)*', component: { template: '<div data-testid="stub-view" />' } }],
      });
      await router.push(path);
      await router.isReady();
      return router;
    };

    // 1. Plain /lab reload restores S6 instead of defaultSceneId S1
    const r1 = await makeRouter('/lab');
    const w1 = mount(AppLayout, { global: { plugins: [Antd, r1] } });
    await flushPromises();
    const s1 = useSceneStore();
    expect(s1.currentSceneId).toBe('S6');

    // 2. Restarting backend (new runId) resets selection back to defaultSceneId S1
    curInst = makeInstance({ instanceId: 'inst-A', runId: 'run-2', defaultSceneId: 'S1' });
    await useInstanceStore().reconnect();
    await flushPromises();
    expect(s1.currentSceneId).toBe('S1');
    w1.unmount();

    // 3. Explicit ?sceneId=S3 in URL overrides persisted S6
    setActivePinia(createPinia());
    curInst = inst;
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ instanceId: 'inst-A', runId: 'run-1', sceneId: 'S6' }));
    const r2 = await makeRouter('/lab?sceneId=S3');
    const w2 = mount(AppLayout, { global: { plugins: [Antd, r2] } });
    await flushPromises();
    expect(useSceneStore().currentSceneId).toBe('S3');
    w2.unmount();
  });
});
