import Antd, { message } from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { defineComponent, h } from 'vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import { DS2ApiError, type DS2Transport } from '@/api/client';
import { createOfflineMockTransport } from '@/api/mock-transport';
import type { DS2Device, DS2Template } from '@/api/types';
import TemplateManagerDrawer from '@/components/TemplateManagerDrawer.vue';
import {
  buildApplyTemplateRequest,
  buildCreateTemplateRequest,
  DEVICE_TEMPLATE_PRESETS,
  requireTemplateSucceeded,
} from '@/components/templateContract';
import DevicesView from '@/views/devices/DevicesView.vue';
import { useSceneStore } from '@/stores/scene';

function makeRouter() {
  const Empty = defineComponent({ render: () => h('div') });
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: Empty },
      { path: '/devices', component: Empty },
      { path: '/scenes', component: Empty },
      { path: '/lab', component: Empty },
    ],
  });
}

function bodyEl<T extends Element = HTMLElement>(sel: string): T | null {
  return document.body.querySelector<T>(sel);
}

async function waitForAsyncOp() {
  await flushPromises();
  await new Promise((r) => setTimeout(r, 150));
  await flushPromises();
}

describe('templateContract (pure OpenAPI alignment)', () => {
  it('builds strict DS2CreateTemplateInput for all 6 DEVICE presets with media/archive/clock defaults', () => {
    for (const preset of DEVICE_TEMPLATE_PRESETS) {
      const res = buildCreateTemplateRequest({ name: `模板-${preset.key}`, kind: 'DEVICE', devicePreset: preset.key });
      expect(res.ok).toBe(true);
      if (!res.ok) continue;
      expect(Object.keys(res.body).sort()).toEqual(['name', 'value']);
      expect(res.body.value.type).toBe('DEVICE');
      expect(res.body.value.kind).toBe(preset.kind);
      expect(res.body.value.channelCount).toBe(preset.channelCount);
      const defs = res.body.value.defaults as Record<string, unknown>;
      expect(defs.protocols).toEqual(['GB28181', 'ONVIF']);
      expect(defs.profiles).toEqual(['S']);
      expect((defs.channels as unknown[]).length).toBe(preset.channelCount);
      expect(defs.media).toBeTruthy();
      expect(defs.archive).toBeTruthy();
      expect(defs.clock).toBeTruthy();
      if (preset.mobile) expect(defs.track).toBeTruthy();
    }
  });

  it('builds strict TRACK and FAULT template bodies and rejects invalid names', () => {
    const tr = buildCreateTemplateRequest({ name: '巡逻', kind: 'TRACK' });
    expect(tr.ok).toBe(true);
    if (tr.ok) {
      expect(Object.keys(tr.body).sort()).toEqual(['name', 'value']);
      expect(tr.body.value.type).toBe('TRACK');
      expect((tr.body.value.track as { mode: string; points: unknown[] }).points.length).toBeGreaterThanOrEqual(2);
    }

    const ft = buildCreateTemplateRequest({ name: '心跳暂停', kind: 'FAULT' });
    expect(ft.ok).toBe(true);
    if (ft.ok) {
      expect(Object.keys(ft.body).sort()).toEqual(['name', 'value']);
      expect(ft.body.value).toEqual({
        type: 'FAULT',
        fault: { type: 'HEARTBEAT_PAUSE', durationSeconds: 60, schedule: { trigger: 'MANUAL' } },
      });
    }

    expect(buildCreateTemplateRequest({ name: '   ', kind: 'DEVICE' }).ok).toBe(false);
    expect(buildCreateTemplateRequest({ name: 'a'.repeat(97), kind: 'DEVICE' }).ok).toBe(false);
  });

  it('builds applyTemplate body and rejects non-SUCCEEDED terminal operations', () => {
    const tpl: DS2Template = { templateId: 'T1', name: 'x', revision: 2, builtIn: false, value: { type: 'DEVICE' } };
    expect(buildApplyTemplateRequest(tpl)).toEqual({ templateId: 'T1', templateRevision: 2, apply: 'NOW' });
    expect(() =>
      requireTemplateSucceeded(
        {
          runId: 'r',
          operationId: 'op-1',
          requestId: 'req-1',
          action: 'createTemplate',
          state: 'FAILED',
          effect: 'NONE',
          acceptedAt: '2026-12-26T00:00:00Z',
          targets: [],
          stages: [],
          results: [],
          issue: { message: '磁盘写入失败' },
        },
        '保存模板',
      ),
    ).toThrow('磁盘写入失败');
  });
});

describe('Strict offline mock contract for templates & deleteDevice', () => {
  let mock: ReturnType<typeof createOfflineMockTransport>;

  beforeEach(() => {
    setActivePinia(createPinia());
    mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
  });

  it('rejects legacy createTemplate body, copy without/stale If-Match, and built-in/bad deleteTemplate', async () => {
    await expect(
      ds2Client.invoke('createTemplate', {
        body: { name: 'bad', kind: 'DEVICE', value: { kind: 'PTZ_DOME', protocols: ['GB28181'] } },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.invoke('copyTemplate', {
        pathParams: { templateId: 'ptz' },
        body: { name: '副本' },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.invoke('copyTemplate', {
        pathParams: { templateId: 'ptz' },
        revision: 99,
        body: { name: '副本' },
      }),
    ).rejects.toMatchObject({ status: 412 });

    await expect(
      ds2Client.preview('deleteTemplate', {
        pathParams: { templateId: 'ptz' },
        revision: 1,
        body: { confirm: 'DELETE' },
      }),
    ).rejects.toMatchObject({ status: 403 });

    const created = buildCreateTemplateRequest({ name: '临时模板', kind: 'DEVICE', devicePreset: 'IPC_PTZ' });
    expect(created.ok).toBe(true);
    if (!created.ok) return;
    await ds2Client.executeAndWait('createTemplate', { body: created.body });
    const list = await ds2Api.templates<{ items: DS2Template[] }>({ query: { type: 'DEVICE' } });
    const custom = list.items.find((t) => t.name === '临时模板')!;
    expect(custom).toBeTruthy();

    await expect(
      ds2Client.preview('deleteTemplate', { pathParams: { templateId: custom.templateId }, revision: custom.revision, body: {} }),
    ).rejects.toMatchObject({ status: 400 });

    const delPlan = await ds2Client.preview('deleteTemplate', {
      pathParams: { templateId: custom.templateId },
      revision: custom.revision,
      body: { confirm: 'DELETE' },
    });
    await expect(
      ds2Client.executeAndWait('deleteTemplate', {
        pathParams: { templateId: custom.templateId },
        revision: custom.revision,
        planId: delPlan.planId,
        confirm: 'DELETE',
        body: { confirm: 'DELETE' },
      }),
    ).rejects.toMatchObject({ status: 400 });
  });

  it('enforces applyTemplate and deleteDevice contract headers/bodies', async () => {
    await expect(
      ds2Client.preview('deleteDevice', {
        pathParams: { sceneId: 'scene-default', deviceId: 'dev-ipc-001' },
        revision: 1,
        body: {},
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.preview('applyTemplate', {
        pathParams: { sceneId: 'scene-default', deviceId: 'dev-ipc-001' },
        revision: 1,
        body: { templateId: 'ptz', templateRevision: 1, apply: 'NOW', faultScope: { scope: 'DEVICE' } },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.preview('applyTemplate', {
        pathParams: { sceneId: 'scene-default', deviceId: 'dev-ipc-001' },
        revision: 1,
        body: { templateId: 'fault-heartbeat', templateRevision: 1, apply: 'NOW' },
      }),
    ).rejects.toMatchObject({ status: 400 });
  });
});

describe('TemplateManagerDrawer & DevicesView full template lifecycle', () => {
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

  it('creates, reads back, copies (with If-Match), and deletes (PREVIEW + PlanConfirmModal + X-DS-Confirm: YES)', async () => {
    const wrapper = mount(TemplateManagerDrawer, {
      props: { open: false, kind: 'DEVICE' },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await wrapper.setProps({ open: true });
    await flushPromises();

    // Blank name negative check
    bodyEl<HTMLButtonElement>('[data-testid="template-create-submit"]')!.click();
    await flushPromises();
    expect(bodyEl('[data-testid="template-manager-error"]')?.textContent).toContain('请输入模板名称');
    expect(mock.requestLog.filter((r) => r.operationId === 'createTemplate')).toHaveLength(0);

    // Create custom DEVICE template
    const nameInput = bodyEl<HTMLInputElement>('[data-testid="template-create-name"]')!;
    nameInput.value = '自定义球机模板';
    nameInput.dispatchEvent(new Event('input'));
    await flushPromises();
    bodyEl<HTMLButtonElement>('[data-testid="template-create-submit"]')!.click();
    await waitForAsyncOp();

    const createReq = mock.requestLog.find((r) => r.operationId === 'createTemplate');
    expect(createReq?.body).toMatchObject({ name: '自定义球机模板', value: { type: 'DEVICE', kind: 'IPC', channelCount: 1 } });
    expect(createReq?.body).not.toHaveProperty('kind');

    const listed = await ds2Api.templates<{ items: DS2Template[] }>({ query: { type: 'DEVICE' } });
    const created = listed.items.find((t) => t.name === '自定义球机模板')!;
    expect(created).toBeTruthy();
    expect(bodyEl(`[data-testid="template-item-${created.templateId}"]`)).toBeTruthy();

    // Copy template sends If-Match
    bodyEl<HTMLButtonElement>(`[data-testid="template-copy-${created.templateId}"]`)!.click();
    await waitForAsyncOp();
    const copyReq = mock.requestLog.find((r) => r.operationId === 'copyTemplate');
    expect(copyReq?.headers['If-Match']).toBe(`"${created.revision}"`);
    expect(copyReq?.body).toEqual({ name: '自定义球机模板 副本' });

    // Delete custom template via PREVIEW + PlanConfirmModal confirm
    bodyEl<HTMLButtonElement>(`[data-testid="template-delete-${created.templateId}"]`)!.click();
    await waitForAsyncOp();
    const confirmInput = bodyEl<HTMLInputElement>('[data-testid="plan-confirm-input"]')!;
    expect(confirmInput).toBeTruthy();
    confirmInput.value = 'DELETE';
    confirmInput.dispatchEvent(new Event('input'));
    await flushPromises();
    const okBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('.ant-modal-footer button'))
      .find((b) => b.textContent?.includes('确认执行'))!;
    okBtn.click();
    await waitForAsyncOp();

    const delCalls = mock.requestLog.filter((r) => r.operationId === 'deleteTemplate');
    expect(delCalls.map((c) => c.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'EXECUTE']);
    expect(delCalls[0].headers['If-Match']).toBe(`"${created.revision}"`);
    expect(delCalls[0].body).toEqual({ confirm: 'DELETE' });
    expect(delCalls[1].headers['X-DS-Confirm']).toBe('YES');
    expect(delCalls[1].headers['X-DS-Plan']).toBeTruthy();
    expect(delCalls[1].body).toEqual({ confirm: 'DELETE' });
    expect(bodyEl(`[data-testid="template-item-${created.templateId}"]`)).toBeNull();
    wrapper.unmount();
  });

  it('surfaces inline error when template load fails', async () => {
    const failing: DS2Transport = async (req) => {
      if (req.operation.operationId === 'templates') throw new DS2ApiError(500, '模板接口故障');
      return mock.transport(req);
    };
    ds2Client.setTransport(failing);
    const wrapper = mount(TemplateManagerDrawer, {
      props: { open: false, kind: 'DEVICE' },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await wrapper.setProps({ open: true });
    await flushPromises();
    expect(bodyEl('[data-testid="template-manager-error"]')?.textContent).toContain('模板接口故障');
    wrapper.unmount();
  });

  it('DevicesView applies selected template via PREVIEW -> EXECUTE and deletes device with X-DS-Confirm: YES + body.confirm=DELETE', async () => {
    // Seed a real-contract device in scene-empty
    await ds2Client.executeAndWait('createDevice', {
      pathParams: { sceneId: 'scene-empty' },
      mode: 'EXECUTE',
      body: { templateId: 'ptz', templateRevision: 1, overrides: { name: '目标设备' }, startNow: true },
    });
    const listRes = await ds2Client.invoke<{ items: DS2Device[] }>('devices', { pathParams: { sceneId: 'scene-empty' } });
    expect(listRes.items[0].status.deviceId).toBe('D1');

    const sceneStore = useSceneStore();
    sceneStore.scenes = [{ sceneId: 'scene-empty', name: '空场景', revision: 1, autoStart: false, demo: false, state: 'STOPPED', deviceCount: 1, peerCount: 0 }];
    sceneStore.currentSceneId = 'scene-empty';

    const router = makeRouter();
    await router.push('/devices');
    const wrapper = mount(DevicesView, {
      global: { plugins: [Antd, router], stubs: { PreviewPlayer: true } },
      attachTo: document.body,
    });
    await waitForAsyncOp();

    // Open TemplateManagerDrawer and apply built-in `fixed`
    await wrapper.find('[data-testid="device-templates-btn"]').trigger('click');
    await waitForAsyncOp();
    bodyEl<HTMLButtonElement>('[data-testid="template-select-fixed"]')!.click();
    await waitForAsyncOp();

    bodyEl<HTMLButtonElement>('[data-testid="apply-template-preview-btn"]')!.click();
    await waitForAsyncOp();
    bodyEl<HTMLButtonElement>('[data-testid="apply-template-confirm-btn"]')!.click();
    await waitForAsyncOp();

    const applyCalls = mock.requestLog.filter((r) => r.operationId === 'applyTemplate');
    expect(applyCalls.map((c) => c.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'EXECUTE']);
    expect(applyCalls[0].headers['If-Match']).toBe('"1"');
    expect(applyCalls[1].headers['X-DS-Plan']).toBeTruthy();
    expect(applyCalls[1].headers['X-DS-Confirm']).toBeUndefined();
    expect(applyCalls[1].body).toEqual({ templateId: 'fixed', templateRevision: 1, apply: 'NOW' });

    // Delete device with confirmWord DELETE -> X-DS-Confirm: YES + body.confirm: DELETE
    await wrapper.find('button[title="删除设备"]').trigger('click');
    await waitForAsyncOp();
    const confirmInput = bodyEl<HTMLInputElement>('[data-testid="plan-confirm-input"]')!;
    confirmInput.value = 'DELETE';
    confirmInput.dispatchEvent(new Event('input'));
    await flushPromises();
    const delOk = Array.from(document.body.querySelectorAll<HTMLButtonElement>('.ant-modal-footer button'))
      .find((b) => b.textContent?.includes('确认执行'))!;
    delOk.click();
    await waitForAsyncOp();

    const delCalls = mock.requestLog.filter((r) => r.operationId === 'deleteDevice');
    expect(delCalls.map((c) => c.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'EXECUTE']);
    expect(delCalls[0].body).toEqual({ confirm: 'DELETE' });
    expect(delCalls[1].headers['X-DS-Confirm']).toBe('YES');
    expect(delCalls[1].headers['If-Match']).toBe('"2"');
    expect(delCalls[1].body).toEqual({ confirm: 'DELETE' });
    wrapper.unmount();
    await flushPromises();
  });
});
