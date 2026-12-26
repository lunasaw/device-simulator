import Antd from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import { ds2Client } from '@/api/ds2';
import type { DS2TransportRequest, DS2TransportResponse } from '@/api/client';
import AppLayout from '@/layouts/AppLayout.vue';
import { useInstanceStore } from '@/stores/instance';
import RuntimeView from '@/views/runtime/RuntimeView.vue';

const RUNTIME_OPS = new Set(['runtime', 'ports', 'streams', 'logs']);

const CONTRACT_RUNTIME = {
  runId: 'run-live-1',
  sampleAt: '2026-12-26T00:50:00Z',
  resources: { cpuPercent: 5, memoryBytes: 52428800, bandwidthKbps: 0, activeStreams: 0, portsUsed: 0, warnings: [] },
  checks: [{ state: 'SUCCEEDED', effect: 'NONE', target: { kind: 'INSTANCE', id: 'inst-1' } }],
  services: [{ name: 'control-plane-v2', state: 'READY', owner: { kind: 'INSTANCE', id: 'inst-1' } }],
};

const EMPTY_PAGE = { items: [], total: 0, asOf: '2026-12-26T00:50:00Z' };

function setMeta(name: string, content: string) {
  let el = document.head.querySelector(`meta[name="${name}"]`);
  if (!el) {
    el = document.createElement('meta');
    el.setAttribute('name', name);
    document.head.appendChild(el);
  }
  el.setAttribute('content', content);
}

function clearMeta() {
  document.head.querySelectorAll('meta[name="ds-entry-mode"], meta[name="ds-page-token"]').forEach((el) => el.remove());
}

function deferred<T>() {
  let resolve!: (v: T) => void;
  let reject!: (e: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

async function mountRuntimeUnderLayout() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      {
        path: '/',
        component: AppLayout,
        children: [{ path: 'runtime', name: 'runtime', component: RuntimeView }],
      },
    ],
  });
  await router.push('/runtime');
  await router.isReady();
  const wrapper = mount(
    { template: '<router-view />' },
    { global: { plugins: [Antd, router] } },
  );
  return wrapper;
}

describe('AppLayout bootstrap ordering before child /runtime mounts', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    ds2Client.configure({ token: '', runId: '' });
    clearMeta();
  });

  afterEach(() => {
    clearMeta();
    window.history.replaceState({}, '', '/');
    ds2Client.configure({ token: '', runId: '' });
    ds2Client.setTransport(null);
  });

  it('waits for v2 bootstrap (token + runId) before firing /sim/v2/runtime* requests on cold load', async () => {
    setMeta('ds-entry-mode', 'v2');
    setMeta('ds-page-token', 'tok-test-123');

    const instGate = deferred<DS2TransportResponse>();
    const runtimeRequests: Array<{ op: string; token?: string; runId?: string }> = [];

    ds2Client.setTransport(async (req: DS2TransportRequest): Promise<DS2TransportResponse> => {
      const op = req.operation.operationId;
      if (op === 'instance') {
        return instGate.promise;
      }
      if (op === 'capabilities') {
        return { status: 200, headers: {}, json: { protocols: [] } };
      }
      if (op === 'scenes') {
        return { status: 200, headers: {}, json: EMPTY_PAGE };
      }
      if (RUNTIME_OPS.has(op)) {
        const token = req.headers['X-DS-Token'];
        const runId = req.headers['X-DS-Run'];
        runtimeRequests.push({ op, token, runId });
        if (token !== 'tok-test-123' || runId !== 'run-live-1') {
          return {
            status: 403,
            headers: {},
            json: {
              requestId: `err-${op}`,
              error: { code: 'ORIGIN_DENIED', message: '缺少或无效的本机实例凭据 X-DS-Token' },
            },
          };
        }
        if (op === 'runtime') return { status: 200, headers: {}, json: CONTRACT_RUNTIME };
        return { status: 200, headers: {}, json: EMPTY_PAGE };
      }
      return { status: 200, headers: {}, json: EMPTY_PAGE };
    });

    const wrapper = await mountRuntimeUnderLayout();
    await flushPromises();

    // While /sim/v2/instance is in flight, no runtime request may fire yet.
    expect(wrapper.find('[data-testid="app-bootstrapping"]').exists()).toBe(true);
    expect(runtimeRequests).toHaveLength(0);

    instGate.resolve({
      status: 200,
      headers: {},
      json: { instanceId: 'inst-1', runId: 'run-live-1', defaultSceneId: 'S1' },
    });
    await flushPromises();
    await flushPromises();

    expect(wrapper.find('[data-testid="app-bootstrapping"]').exists()).toBe(false);
    expect(runtimeRequests.map((r) => r.op).sort()).toEqual(['logs', 'ports', 'runtime', 'streams']);
    for (const r of runtimeRequests) {
      expect(r.token).toBe('tok-test-123');
      expect(r.runId).toBe('run-live-1');
    }
    expect(wrapper.find('[data-testid="runtime-partial-failure"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="runtime-unmounted"]').exists()).toBe(false);
    expect(wrapper.findAll('[data-testid="runtime-check-row"]')).toHaveLength(1);
    expect(wrapper.findAll('[data-testid="runtime-service-row"]')).toHaveLength(1);
  });

  it('sets bootstrapped=true in console mode so /runtime mounts and reports unmounted 404', async () => {
    setMeta('ds-entry-mode', 'console');
    setMeta('ds-page-token', '');

    ds2Client.setTransport(async (req) => {
      if (RUNTIME_OPS.has(req.operation.operationId)) {
        return { status: 404, headers: {}, json: { error: 'NOT_FOUND' } };
      }
      throw new Error(`Unexpected call in console mode: ${req.operation.operationId}`);
    });

    const wrapper = await mountRuntimeUnderLayout();
    await flushPromises();
    await flushPromises();

    expect(wrapper.find('[data-testid="app-bootstrapping"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="runtime-unmounted"]').exists()).toBe(true);
  });

  it('sets bootstrapped=true when v2 bootstrap fails so the view never stays stuck on loading', async () => {
    setMeta('ds-entry-mode', 'v2');
    setMeta('ds-page-token', 'tok-test-123');

    ds2Client.setTransport(async (req) => {
      if (req.operation.operationId === 'instance') {
        return {
          status: 503,
          headers: {},
          json: { requestId: 'err-inst', error: { code: 'BUSY', message: '实例启动中' } },
        };
      }
      return {
        status: 503,
        headers: {},
        json: { requestId: 'err-rt', error: { code: 'BUSY', message: '实例启动中' } },
      };
    });

    const wrapper = await mountRuntimeUnderLayout();
    await flushPromises();
    await flushPromises();

    expect(wrapper.find('[data-testid="app-bootstrapping"]').exists()).toBe(false);
    expect(wrapper.text()).toContain('控制面连接异常');
    expect(wrapper.find('[data-testid="runtime-partial-failure"]').exists()).toBe(true);
  });

  it('deduplicates concurrent bootstrap calls and keeps bootstrapped=true across reconnect', async () => {
    setMeta('ds-entry-mode', 'v2');
    setMeta('ds-page-token', 'tok-test-123');

    let instanceCalls = 0;
    let currentRun = 'run-1';
    const gate = deferred<DS2TransportResponse>();

    ds2Client.setTransport(async (req) => {
      if (req.operation.operationId === 'instance') {
        instanceCalls += 1;
        if (instanceCalls === 1) return gate.promise;
        return { status: 200, headers: {}, json: { instanceId: 'inst-1', runId: currentRun } };
      }
      return { status: 200, headers: {}, json: { protocols: [] } };
    });

    const store = useInstanceStore();
    expect(store.bootstrapped).toBe(false);
    const p1 = store.bootstrap();
    const p2 = store.bootstrap();
    expect(instanceCalls).toBe(1);

    gate.resolve({ status: 200, headers: {}, json: { instanceId: 'inst-1', runId: currentRun } });
    await Promise.all([p1, p2]);
    expect(store.bootstrapped).toBe(true);
    expect(store.instance?.runId).toBe('run-1');

    currentRun = 'run-2';
    const reconnectPromise = store.reconnect();
    // Reconnect must not flip bootstrapped back to false (which would unmount forms/drafts).
    expect(store.bootstrapped).toBe(true);
    await reconnectPromise;
    expect(instanceCalls).toBe(2);
    expect(store.instance?.runId).toBe('run-2');
    expect(ds2Client.getState().runId).toBe('run-2');
  });

  it('sets bootstrapped=true in offlineMock (?mock=1) mode and mounts /runtime cleanly', async () => {
    setMeta('ds-entry-mode', 'console');
    setMeta('ds-page-token', '');
    window.history.replaceState({}, '', '/runtime?mock=1');

    const wrapper = await mountRuntimeUnderLayout();
    await flushPromises();
    await flushPromises();

    const store = useInstanceStore();
    expect(store.offlineMock).toBe(true);
    expect(store.bootstrapped).toBe(true);
    expect(wrapper.find('[data-testid="app-bootstrapping"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="runtime-unmounted"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="runtime-partial-failure"]').exists()).toBe(false);
    expect(wrapper.findAll('[data-testid="runtime-check-row"]').length).toBeGreaterThan(0);
  });
});
