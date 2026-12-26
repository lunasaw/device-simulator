import Antd from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { DS2ApiError, type DS2Transport, type DS2TransportRequest } from '@/api/client';
import { ds2Client } from '@/api/ds2';
import type { DS2Scene } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';
import TestCenterView from '@/views/test-center/TestCenterView.vue';
import {
  PRESSURE_PREVIEW_TIMEOUT_MS,
  describeTestCenterError,
  resolvePressureBlocker,
  type PressureReadinessInput,
} from '@/views/test-center/pressureReadiness';

const ready: PressureReadinessInput = {
  entryMode: 'v2',
  offlineMock: false,
  instanceLoading: false,
  instanceReady: true,
  instanceError: null,
  sceneLoading: false,
  sceneError: null,
  sceneId: 'scene-a',
  source: 'EXISTING',
  sceneDeviceCount: 3,
};

describe('test center pressure readiness (pure)', () => {
  it('blocks with V2_UNMOUNTED on the console entry without offline mock', () => {
    expect(resolvePressureBlocker({ ...ready, entryMode: 'console', sceneId: '' })?.code).toBe('V2_UNMOUNTED');
    expect(resolvePressureBlocker({ ...ready, entryMode: 'console', offlineMock: true })).toBeNull();
  });

  it('reports instance failure and loading before scene checks', () => {
    expect(resolvePressureBlocker({ ...ready, instanceError: 'HTTP 503', instanceReady: false })?.code).toBe(
      'INSTANCE_UNAVAILABLE',
    );
    expect(resolvePressureBlocker({ ...ready, instanceLoading: true })?.code).toBe('INSTANCE_LOADING');
    expect(resolvePressureBlocker({ ...ready, instanceReady: false })?.code).toBe('INSTANCE_LOADING');
  });

  it('reports scene errors, loading and empty scene list', () => {
    expect(resolvePressureBlocker({ ...ready, sceneError: 'boom' })?.code).toBe('SCENE_UNAVAILABLE');
    expect(resolvePressureBlocker({ ...ready, sceneId: '', sceneLoading: true })?.code).toBe('SCENE_LOADING');
    expect(resolvePressureBlocker({ ...ready, sceneId: '' })?.code).toBe('NO_SCENE');
  });

  it('blocks EXISTING only when the scene has zero configured devices', () => {
    expect(resolvePressureBlocker({ ...ready, sceneDeviceCount: 0 })?.code).toBe('NO_EXISTING_DEVICES');
    expect(resolvePressureBlocker({ ...ready, sceneDeviceCount: 0, source: 'TEMPORARY' })).toBeNull();
    expect(resolvePressureBlocker({ ...ready, sceneDeviceCount: null })).toBeNull();
    expect(resolvePressureBlocker(ready)).toBeNull();
  });

  it('describes API, network and timeout errors with code, field and request id', () => {
    const api = new DS2ApiError(422, 'DS2 startPressure failed with HTTP 422', {
      requestId: 'req-1',
      error: {
        code: 'SCHEMA_INVALID',
        message: '请求体不符合契约',
        issues: [{ field: '/pressure/peerId', message: '缺少 peerId' }],
      },
    } as never);
    expect(describeTestCenterError(api, 'x')).toBe(
      '请求体不符合契约：[/pressure/peerId] 缺少 peerId（SCHEMA_INVALID · HTTP 422 · 请求 req-1）',
    );
    expect(describeTestCenterError(new TypeError('Failed to fetch'), 'x')).toContain('无法连接本地 Device Simulator 服务');
    expect(describeTestCenterError(new Error('aborted'), 'x', true)).toContain(
      `${PRESSURE_PREVIEW_TIMEOUT_MS / 1000} 秒内未返回`,
    );
  });
});

function scene(deviceCount: number): DS2Scene {
  return { sceneId: 'scene-a', name: 'A', revision: 1, autoStart: false, demo: false, state: 'STOPPED', deviceCount, peerCount: 1 };
}

function defaultMetaResponse(req: DS2TransportRequest, devCount = 2) {
  switch (req.operation.operationId) {
    case 'peers':
      return {
        status: 200,
        headers: {},
        json: {
          items: [
            {
              saved: { name: '本地上级', source: 'LOCAL', role: 'GB_UPPER' },
              active: { name: '本地上级', source: 'LOCAL', role: 'GB_UPPER' },
              status: { peerId: 'P1', sceneId: 'scene-a', name: '本地上级', source: 'LOCAL', role: 'GB_UPPER', state: 'READY' },
            },
          ],
        },
      };
    case 'devices':
      return {
        status: 200,
        headers: {},
        json: {
          items: Array.from({ length: devCount }, (_, idx) => ({
            saved: { name: `IPC-${idx + 1}`, kind: 'IPC' },
            active: { name: `IPC-${idx + 1}`, kind: 'IPC' },
            status: { deviceId: `D${idx + 1}`, sceneId: 'scene-a', name: `IPC-${idx + 1}`, kind: 'IPC', power: 'ON' },
          })),
        },
      };
    case 'groups':
      return { status: 200, headers: {}, json: { items: [] } };
    case 'templates':
      return {
        status: 200,
        headers: {},
        json: {
          items: [
            {
              templateId: 'ptz',
              name: '云台球机',
              revision: 1,
              builtIn: true,
              value: { type: 'DEVICE', kind: 'IPC', channelCount: 1 },
            },
          ],
        },
      };
    default:
      return { status: 200, headers: {}, json: { items: [] } };
  }
}

async function mountView() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/test-center', component: TestCenterView }],
  });
  await router.push('/test-center?tab=pressure');
  await router.isReady();
  const wrapper = mount(TestCenterView, {
    global: { plugins: [Antd, router], stubs: { LegacyBaselinePanel: true, PlanConfirmModal: true } },
  });
  await flushPromises();
  return wrapper;
}

async function chooseExisting(wrapper: Awaited<ReturnType<typeof mountView>>) {
  await wrapper.find('[data-testid="pressure-source-radio"] input[value="EXISTING"]').setValue(true);
  await flushPromises();
}

describe('TestCenterView pressure preview feedback', () => {
  let calls: DS2TransportRequest[];

  function useTransport(handler: (req: DS2TransportRequest) => ReturnType<DS2Transport>) {
    ds2Client.setTransport((req) => {
      calls.push(req);
      return handler(req);
    });
  }

  beforeEach(() => {
    setActivePinia(createPinia());
    calls = [];
    useTransport(async (req) => defaultMetaResponse(req));
  });

  afterEach(() => {
    vi.useRealTimers();
    ds2Client.setTransport(null);
  });

  it('console entry: shows why preview is unavailable, disables the button and sends no request', async () => {
    useInstanceStore().entryMode = 'console';
    const wrapper = await mountView();
    await chooseExisting(wrapper);

    expect(wrapper.find('[data-testid="pressure-blocker-V2_UNMOUNTED"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="pressure-preview-btn"]').attributes('disabled')).toBeDefined();
    expect(wrapper.find('[data-testid="pressure-task-empty"]').text()).toContain('未挂载设备实例接口');
    await wrapper.find('[data-testid="pressure-preview-btn"]').trigger('click');
    await flushPromises();
    expect(calls).toHaveLength(0);
  });

  it('v2 entry with no scene: explains that a scene is required', async () => {
    useInstanceStore().instance = { runId: 'run-1' } as never;
    const wrapper = await mountView();
    expect(wrapper.find('[data-testid="pressure-blocker-NO_SCENE"]').exists()).toBe(true);
    expect(calls.filter((c) => c.operation.operationId === 'startPressure')).toHaveLength(0);
  });

  it('v2 entry, EXISTING source, scene without devices: blocks with a device hint', async () => {
    useInstanceStore().instance = { runId: 'run-1' } as never;
    useTransport(async (req) => defaultMetaResponse(req, 0));
    const scenes = useSceneStore();
    scenes.scenes = [scene(0)];
    scenes.currentSceneId = 'scene-a';
    const wrapper = await mountView();
    expect(wrapper.find('[data-testid="pressure-blocker-NO_EXISTING_DEVICES"]').exists()).toBe(false);
    await chooseExisting(wrapper);
    expect(wrapper.find('[data-testid="pressure-blocker-NO_EXISTING_DEVICES"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="pressure-preview-btn"]').attributes('disabled')).toBeDefined();
  });

  it('v2 entry: a rejected preview stays visible inline with code and request id', async () => {
    useInstanceStore().instance = { runId: 'run-1' } as never;
    const scenes = useSceneStore();
    scenes.scenes = [scene(2)];
    scenes.currentSceneId = 'scene-a';
    useTransport(async (req) =>
      req.operation.operationId === 'startPressure'
        ? {
            status: 400,
            headers: {},
            json: { requestId: 'req-9', error: { code: 'SCHEMA_INVALID', message: '请求体不符合契约' } },
          }
        : defaultMetaResponse(req, 2),
    );
    const wrapper = await mountView();
    await chooseExisting(wrapper);
    await wrapper.find('[data-testid="pressure-select-all-devices-btn"]').trigger('click');
    await flushPromises();
    await wrapper.find('[data-testid="pressure-preview-btn"]').trigger('click');
    await flushPromises();

    const preview = calls.find((c) => c.operation.operationId === 'startPressure');
    expect(preview?.headers['X-DS-Mode']).toBe('PREVIEW');
    expect(preview?.url).toContain('/sim/v2/scenes/scene-a/pressure');
    expect(JSON.parse(preview?.bodyText || '{}')).toEqual({
      pressure: {
        devices: { source: 'EXISTING', selection: { deviceIds: ['D1', 'D2'] } },
        peerId: 'P1',
        protocol: 'GB28181',
        version: '2016',
        role: 'GB_DEVICE',
        load: { mode: 'ACTIVE', action: 'REGISTER', concurrency: 16, ratePerSecond: 10, durationSeconds: 30 },
      },
    });
    const err = wrapper.find('[data-testid="pressure-preview-error"]');
    expect(err.exists()).toBe(true);
    expect(err.text()).toContain('请求体不符合契约');
    expect(err.text()).toContain('SCHEMA_INVALID · HTTP 400 · 请求 req-9');
  });

  it('v2 entry: a hanging preview times out with an inline message instead of waiting forever', async () => {
    useInstanceStore().instance = { runId: 'run-1' } as never;
    const scenes = useSceneStore();
    scenes.scenes = [scene(2)];
    scenes.currentSceneId = 'scene-a';
    useTransport((req) =>
      req.operation.operationId === 'startPressure'
        ? new Promise((_, reject) => {
            req.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
          })
        : Promise.resolve(defaultMetaResponse(req, 2)),
    );
    const wrapper = await mountView();
    vi.useFakeTimers();
    await wrapper.find('[data-testid="pressure-preview-btn"]').trigger('click');
    await flushPromises();
    expect(wrapper.find('[data-testid="pressure-preview-btn"]').classes()).toContain('ant-btn-loading');
    await vi.advanceTimersByTimeAsync(PRESSURE_PREVIEW_TIMEOUT_MS + 10);
    await flushPromises();
    expect(wrapper.find('[data-testid="pressure-preview-error"]').text()).toContain('秒内未返回');
  });
});
