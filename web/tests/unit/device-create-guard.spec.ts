import Antd, { message } from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { defineComponent, h } from 'vue';
import { ds2Client } from '@/api/ds2';
import { DS2ApiError, type DS2Transport } from '@/api/client';
import type { DS2Operation } from '@/api/types';
import { createOfflineMockTransport } from '@/api/mock-transport';
import DeviceCreateDrawer from '@/components/DeviceCreateDrawer.vue';
import { describeCreateDeviceError, describeCreateDeviceOutcome } from '@/components/deviceCreateOutcome';
import { resolveSceneBlocker } from '@/composables/useSceneRequirement';
import { useInstanceStore } from '@/stores/instance';

const base = { entryMode: 'v2', offlineMock: false, instanceError: null, sceneLoading: false, sceneError: null, sceneId: '' };

function op(state: string, extra: Partial<DS2Operation> = {}): DS2Operation {
  return {
    runId: 'run-1',
    operationId: 'op-9',
    requestId: 'req-9',
    action: 'createDevice',
    state,
    effect: 'APPLIED',
    acceptedAt: '2026-12-26T00:00:00Z',
    targets: [],
    stages: [],
    results: [],
    ...extra,
  };
}

function makeRouter() {
  const Empty = defineComponent({ render: () => h('div') });
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: Empty },
      { path: '/devices', component: Empty },
      { path: '/scenes', component: Empty },
    ],
  });
}

async function mountDrawer(sceneId: string) {
  const router = makeRouter();
  await router.push('/devices');
  const wrapper = mount(DeviceCreateDrawer, {
    props: { open: false, sceneId },
    global: { plugins: [Antd, router] },
    attachTo: document.body,
  });
  await wrapper.setProps({ open: true });
  await flushPromises();
  return { wrapper, router };
}

function bodyEl<T extends Element = HTMLElement>(sel: string): T | null {
  return document.body.querySelector<T>(sel);
}

async function fillName(value: string) {
  const input = bodyEl<HTMLInputElement>('[data-testid="create-device-name"]')!;
  input.value = value;
  input.dispatchEvent(new Event('input'));
  await flushPromises();
}

describe('device creation scene requirement (pure)', () => {
  it('explains the unmounted DS2 control plane in console entry mode', () => {
    const b = resolveSceneBlocker({ ...base, entryMode: 'console' });
    expect(b?.reason).toBe('CONTROL_PLANE_UNAVAILABLE');
    expect(b?.detail).toContain('DS_V2_ENABLED=1');
    expect(b?.canManageScenes).toBe(false);
  });

  it('distinguishes control-plane error, loading, scene load failure and empty scene list', () => {
    expect(resolveSceneBlocker({ ...base, instanceError: 'boom' })?.reason).toBe('CONTROL_PLANE_UNAVAILABLE');
    expect(resolveSceneBlocker({ ...base, sceneLoading: true })?.reason).toBe('LOADING');
    expect(resolveSceneBlocker({ ...base, sceneError: 'HTTP 500' })?.detail).toBe('HTTP 500');
    const none = resolveSceneBlocker(base);
    expect(none?.reason).toBe('NO_SCENE');
    expect(none?.canManageScenes).toBe(true);
  });

  it('does not block when a scene is selected; offline mock overrides console mode', () => {
    expect(resolveSceneBlocker({ ...base, sceneId: 'scene-1' })).toBeNull();
    expect(resolveSceneBlocker({ ...base, entryMode: 'console', offlineMock: true, sceneId: 'scene-1' })).toBeNull();
  });
});

describe('createDevice outcome interpretation (pure)', () => {
  it('only SUCCEEDED reports plain success', () => {
    expect(describeCreateDeviceOutcome(op('SUCCEEDED'), true)).toMatchObject({ level: 'success', created: true, message: '设备已创建并启动' });
    expect(describeCreateDeviceOutcome(op('SUCCEEDED'), false).message).toBe('设备配置已保存（保持关机）');
  });

  it('PARTIAL keeps the device but warns with the issue', () => {
    const o = describeCreateDeviceOutcome(op('PARTIAL', { issue: { message: '开机失败' } }), true);
    expect(o).toMatchObject({ level: 'warning', created: true });
    expect(o.message).toContain('开机失败');
  });

  it('FAILED surfaces issue and operation id; non-terminal warns against resubmitting', () => {
    const f = describeCreateDeviceOutcome(op('FAILED', { issue: { message: '端口占用', hint: '改用自动端口' } }), true);
    expect(f.level).toBe('error');
    expect(f.created).toBe(false);
    expect(f.message).toContain('端口占用；改用自动端口');
    expect(f.message).toContain('op-9');
    const p = describeCreateDeviceOutcome(op('RUNNING'), true);
    expect(p.level).toBe('warning');
    expect(p.message).toContain('请勿重复提交');
  });

  it('maps unmounted 404, validation issues and network failures to readable errors', () => {
    expect(describeCreateDeviceError(new DS2ApiError(404, 'DS2 createDevice failed with HTTP 404'))).toContain('/sim/v2');
    const v = new DS2ApiError(400, 'x', { error: { code: 'VALIDATION', message: '参数错误', issues: [{ field: '/name', message: '名称过长' }] } } as never);
    expect(describeCreateDeviceError(v)).toBe('参数错误：名称过长');
    expect(describeCreateDeviceError(new TypeError('Failed to fetch'))).toBe('无法连接控制面：Failed to fetch');
  });
});

describe('DeviceCreateDrawer feedback (offline contract replay)', () => {
  let mock: ReturnType<typeof createOfflineMockTransport>;

  beforeEach(() => {
    setActivePinia(createPinia());
    mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
  });

  afterEach(async () => {
    message.destroy();
    await flushPromises();
    document.body.innerHTML = '';
  });

  it('without a scene in console entry mode shows the reason, disables submit and sends no request', async () => {
    useInstanceStore().entryMode = 'console';
    const { wrapper } = await mountDrawer('');
    const blocker = bodyEl('[data-testid="create-device-blocker"]');
    expect(blocker?.textContent).toContain('未启用 DS2 控制面');
    const submit = bodyEl<HTMLButtonElement>('[data-testid="create-device-submit"]')!;
    expect(submit.disabled).toBe(true);
    submit.click();
    await flushPromises();
    expect(mock.requestLog.filter((r) => r.operationId === 'createDevice')).toHaveLength(0);
    expect(wrapper.emitted('update:open')).toBeUndefined();
    wrapper.unmount();
  });

  it('without a scene in v2 mode points to scene management', async () => {
    const { wrapper, router } = await mountDrawer('');
    expect(bodyEl('[data-testid="create-device-blocker"]')?.textContent).toContain('请先创建或选择场景');
    bodyEl<HTMLButtonElement>('[data-testid="create-device-go-scenes"]')!.click();
    await flushPromises();
    expect(router.currentRoute.value.path).toBe('/scenes');
    expect(wrapper.emitted('update:open')?.at(-1)).toEqual([false]);
    wrapper.unmount();
  });

  it('creates the reported device (dual protocol, auto start, no upper) and closes the drawer', async () => {
    const { wrapper } = await mountDrawer('scene-empty');
    expect(bodyEl('[data-testid="create-device-blocker"]')).toBeNull();
    await fillName('Skydive测试设备');
    bodyEl<HTMLButtonElement>('[data-testid="create-device-submit"]')!.click();
    await flushPromises();
    await new Promise((r) => setTimeout(r, 50));
    await flushPromises();

    const req = mock.requestLog.find((r) => r.operationId === 'createDevice');
    expect(req?.method).toBe('POST');
    expect(req?.url).toContain('/sim/v2/scenes/scene-empty/devices');
    expect(req?.headers['X-DS-Mode']).toBe('EXECUTE');
    expect(req?.headers['X-DS-Plan']).toBeUndefined();
    expect(req?.body).toEqual({
      templateId: 'ptz',
      templateRevision: 1,
      overrides: { name: 'Skydive测试设备' },
      startNow: true,
    });
    expect(wrapper.emitted('update:open')?.at(-1)).toEqual([false]);
    expect(wrapper.emitted('created')).toHaveLength(1);

    const list = await ds2Client.invoke<{ items: Array<{ saved: { name: string; kind: string; profiles: string[] }; status: { deviceId: string; power: string } }> }>('devices', {
      pathParams: { sceneId: 'scene-empty' },
    });
    const created = list.items.find((d) => d.saved.name === 'Skydive测试设备');
    expect(created?.status.deviceId).toBeTruthy();
    expect(created?.status.power).toBe('ON');
    expect(created?.saved.kind).toBe('IPC');
    expect(created?.saved.profiles).toEqual(['S']);
    wrapper.unmount();
  });

  it('keeps the drawer open with an inline error when the operation ends FAILED', async () => {
    const failing: DS2Transport = async (req) => {
      const res = await mock.transport(req);
      if (req.operation.operationId === 'operation') {
        return { ...res, json: { ...(res.json as object), state: 'FAILED', issue: { code: 'PORT_IN_USE', message: 'SIP 端口已被占用' } } };
      }
      return res;
    };
    ds2Client.setTransport(failing);
    const { wrapper } = await mountDrawer('scene-empty');
    await fillName('Skydive测试设备');
    bodyEl<HTMLButtonElement>('[data-testid="create-device-submit"]')!.click();
    await flushPromises();
    await new Promise((r) => setTimeout(r, 50));
    await flushPromises();

    expect(bodyEl('[data-testid="create-device-error"]')?.textContent).toContain('SIP 端口已被占用');
    expect(wrapper.emitted('update:open')).toBeUndefined();
    wrapper.unmount();
  });
});
