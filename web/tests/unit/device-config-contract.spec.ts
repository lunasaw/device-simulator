import Antd, { message } from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { defineComponent, h } from 'vue';
import { createMemoryHistory, createRouter } from 'vue-router';
import { DS2ApiError } from '@/api/client';
import { ds2Api, ds2Client } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import type { DS2Device, DS2Peer, DS2Template } from '@/api/types';
import ApplyTemplateModal from '@/components/ApplyTemplateModal.vue';
import DeviceConfigDrawer from '@/components/DeviceConfigDrawer.vue';
import RevisionConflictModal from '@/components/RevisionConflictModal.vue';
import TemplateManagerDrawer from '@/components/TemplateManagerDrawer.vue';
import { useSceneStore } from '@/stores/scene';
import DevicesView from '@/views/devices/DevicesView.vue';
import {
  buildConfigureDeviceRequest,
  buildTrackPayload,
  deviceSupportsTrack,
  loadDeviceConfigDraft,
} from '@/components/deviceConfigContract';
import {
  buildApplyTemplateRequest,
  buildCreateTemplateRequest,
  buildEditTemplateRequest,
  extractEditTemplateDraft,
} from '@/components/templateContract';

function bodyEl<T extends Element = HTMLElement>(sel: string): T | null {
  return document.body.querySelector<T>(sel);
}

async function waitForAsyncOp() {
  await flushPromises();
  await new Promise((r) => setTimeout(r, 150));
  await flushPromises();
}

function makeContractDevice(extra: Partial<DS2Device['saved']> = {}): DS2Device {
  const cfg: DS2Device['saved'] = {
    name: '合同设备',
    kind: 'IPC',
    identity: { serial: 'SN-1' },
    network: { mode: 'SHARED_IP', bindIp: '127.0.0.1' },
    protocols: ['GB28181', 'ONVIF'],
    uppers: [],
    profiles: ['S'],
    channels: [{ channelId: 'C1', name: '主通道', source: 'BUILTIN', capabilities: ['PTZ', 'POSITION'] }],
    media: { mode: 'ON_DEMAND' },
    archive: { enabled: true, health: 'HEALTHY', capacityBytes: 1024, windows: [], gaps: [] },
    clock: { timeZone: 'UTC', offsetMs: 0 },
    alarmRules: [],
    faultRules: [],
    groupIds: [],
    autoStart: false,
    ...extra,
  };
  return {
    saved: structuredClone(cfg),
    active: structuredClone(cfg),
    revision: 1,
    activeRevision: 1,
    applyState: 'ACTIVE',
    status: {
      deviceId: 'D1',
      sceneId: 'S1',
      power: 'ON',
      gb: 'READY',
      onvif: 'READY',
      bindings: [{ bindingId: 'B1', peerId: 'P1', state: 'REGISTERED' }] as unknown as DS2Device['status']['uppers'],
      channels: [{ channelId: 'C1', name: '主通道', source: 'BUILTIN', online: true, capabilities: ['PTZ', 'POSITION'], activeStreams: 0, recording: false }],
    },
  };
}

describe('deviceConfigContract & template edit/fault contracts (pure)', () => {
  it('matches changed SIP transport without resetting channel grants or unrelated uppers', () => {
    const dev = makeContractDevice({ uppers: [
      { peerId: 'P1', version: '2016', grants: [{ channelId: 'C1' }] },
      { peerId: 'P2', transport: 'TCP', version: '2016' },
    ] });
    const peers: DS2Peer[] = [{ revision: 1, activeRevision: 1, applyState: 'ACTIVE', status: { peerId: 'P1' },
      saved: { transport: 'TCP' }, active: { transport: 'TCP' } }];
    const result = buildConfigureDeviceRequest(loadDeviceConfigDraft(dev), dev, 'NOW', false, peers);
    expect(result.ok).toBe(true);
    if (result.ok) {
      expect(result.body.patch.uppers).toMatchObject([
        { peerId: 'P1', transport: 'TCP', grants: [{ channelId: 'C1' }] },
        { peerId: 'P2', transport: 'TCP' },
      ]);
    }
  });

  it('builds minimal DS2ConfigureDeviceInput without legacy keys and rejects no-op patches', () => {
    const dev = makeContractDevice();
    const draft = loadDeviceConfigDraft(dev);
    expect(buildConfigureDeviceRequest(draft, dev, 'NOW').ok).toBe(false);

    draft.name = '新名称';
    draft.mediaMode = 'CONTINUOUS';
    draft.clockTimeZone = 'Asia/Shanghai';
    draft.clockOffsetMs = 2500;
    draft.archiveHealth = 'FULL';
    draft.soapPort = 18080;
    draft.onvifProfiles = ['S', 'G'];
    draft.autoStart = true;

    const res = buildConfigureDeviceRequest(draft, dev, 'LATER');
    expect(res.ok).toBe(true);
    if (!res.ok) return;
    expect(res.body).toEqual({
      apply: 'LATER',
      patch: {
        name: '新名称',
        profiles: ['S', 'G'],
        network: { mode: 'SHARED_IP', bindIp: '127.0.0.1', soapPort: 18080 },
        media: { mode: 'CONTINUOUS' },
        archive: { health: 'FULL' },
        clock: { timeZone: 'Asia/Shanghai', offsetMs: 2500 },
        autoStart: true,
      },
    });
    expect(res.body).not.toHaveProperty('config');
    expect(res.body.patch.network).not.toHaveProperty('onvifPort');
    expect(res.body.patch.archive).not.toHaveProperty('retentionHours');
    expect(res.body.patch.clock).not.toHaveProperty('offsetSeconds');
  });

  it('builds valid DS2Track oneOf variants and detects POSITION capability even when kind=IPC', () => {
    const dev = makeContractDevice();
    expect(deviceSupportsTrack(dev)).toBe(true);
    const pts = [
      { longitude: 120.1, latitude: 30.2, altitudeM: 10, dwellSeconds: 2 },
      { longitude: 120.2, latitude: 30.3, altitudeM: 10, dwellSeconds: 2 },
    ];
    expect(buildTrackPayload({ trackMode: 'FIXED', trackRepeat: 'LOOP', trackSpeedMps: 5, trackRadiusM: 50, trackPoints: pts })).toEqual({
      mode: 'FIXED',
      points: [{ longitude: 120.1, latitude: 30.2, altitudeM: 10 }],
    });
    expect(buildTrackPayload({ trackMode: 'RANDOM', trackRepeat: 'LOOP', trackSpeedMps: 3, trackRadiusM: 120, trackPoints: pts })).toEqual({
      mode: 'RANDOM',
      points: [{ longitude: 120.1, latitude: 30.2, altitudeM: 10 }],
      speedMps: 3,
      radiusM: 120,
    });
    expect(buildTrackPayload({ trackMode: 'ROUTE', trackRepeat: 'PING_PONG', trackSpeedMps: 6, trackRadiusM: 50, trackPoints: pts })).toMatchObject({
      mode: 'ROUTE',
      repeat: 'PING_PONG',
      speedMps: 6,
    });
  });

  it('builds strict DS2EditTemplateInput and FAULT faultScope payloads', () => {
    const tplDev: DS2Template = {
      templateId: 'T1',
      name: '旧设备模板',
      revision: 1,
      builtIn: false,
      value: { type: 'DEVICE', kind: 'IPC', channelCount: 1, defaults: { media: { mode: 'ON_DEMAND' }, clock: { offsetMs: 0 } } },
    };
    const editDraft = extractEditTemplateDraft(tplDev);
    editDraft.name = '新设备模板';
    editDraft.mediaMode = 'CONTINUOUS';
    editDraft.clockOffsetMs = 500;
    const edited = buildEditTemplateRequest(editDraft, tplDev);
    expect(edited.ok).toBe(true);
    if (edited.ok) {
      expect(Object.keys(edited.body).sort()).toEqual(['name', 'value']);
      expect((edited.body.value.defaults as Record<string, { mode?: string }>).media.mode).toBe('CONTINUOUS');
      expect((edited.body.value.defaults as Record<string, { offsetMs?: number }>).clock.offsetMs).toBe(500);
    }

    const faultTpl: DS2Template = { templateId: 'F1', name: '故障', revision: 1, builtIn: true, value: { type: 'FAULT', fault: {} } };
    expect(buildApplyTemplateRequest(faultTpl, 'LATER', { scope: 'CHANNEL', channelId: 'C1' })).toEqual({
      templateId: 'F1',
      templateRevision: 1,
      apply: 'LATER',
      faultScope: { scope: 'CHANNEL', channelId: 'C1' },
    });
    expect(buildApplyTemplateRequest(tplDev, 'NOW', { scope: 'DEVICE' })).toEqual({
      templateId: 'T1',
      templateRevision: 1,
      apply: 'NOW',
    });
  });
});

describe('Strict offline mock rejections for configureDevice / applyDevice / copyDevice', () => {
  let mock: ReturnType<typeof createOfflineMockTransport>;

  beforeEach(() => {
    setActivePinia(createPinia());
    mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
  });

  it('rejects legacy config body, illegal keys, missing X-DS-Plan, and stale If-Match', async () => {
    await expect(
      ds2Client.invoke('configureDevice', {
        pathParams: { sceneId: 'scene-default', deviceId: 'dev-ipc-001' },
        revision: 1,
        mode: 'EXECUTE',
        body: { apply: 'NOW', config: { name: 'bad' } },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.preview('configureDevice', {
        pathParams: { sceneId: 'scene-default', deviceId: 'dev-ipc-001' },
        revision: 1,
        body: { apply: 'NOW', patch: { network: { mode: 'SHARED_IP', onvifPort: 8000 } } },
      }),
    ).rejects.toMatchObject({ status: 400 });

    await expect(
      ds2Client.invoke('configureDevice', {
        pathParams: { sceneId: 'scene-default', deviceId: 'dev-ipc-001' },
        revision: 1,
        mode: 'EXECUTE',
        body: { apply: 'NOW', patch: { name: '无计划' } },
      }),
    ).rejects.toMatchObject({ status: 428 });

    await expect(
      ds2Client.preview('configureDevice', {
        pathParams: { sceneId: 'scene-default', deviceId: 'dev-ipc-001' },
        revision: 99,
        body: { apply: 'NOW', patch: { name: '过期' } },
      }),
    ).rejects.toMatchObject({ status: 412 });

    await expect(
      ds2Client.preview('copyDevice', {
        pathParams: { sceneId: 'scene-default', deviceId: 'dev-ipc-001' },
        body: { name: '无版本' },
      }),
    ).rejects.toMatchObject({ status: 400 });
  });
});

describe('DeviceConfigDrawer, TemplateManagerDrawer edit & ApplyTemplateModal integration', () => {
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

  it('DeviceConfigDrawer saves LATER via PREVIEW -> EXECUTE, then DISCARDs pending via applyDevice', async () => {
    await ds2Client.executeAndWait('createDevice', {
      pathParams: { sceneId: 'scene-empty' },
      mode: 'EXECUTE',
      body: { templateId: 'ptz', templateRevision: 1, overrides: { name: '待改设备' }, startNow: true },
    });
    const list1 = await ds2Client.invoke<{ items: DS2Device[] }>('devices', { pathParams: { sceneId: 'scene-empty' } });
    const dev = list1.items[0];
    expect(dev.status.deviceId).toBe('D1');

    const wrapper = mount(DeviceConfigDrawer, {
      props: { open: false, sceneId: 'scene-empty', device: dev, peers: [] },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await wrapper.setProps({ open: true });
    await flushPromises();

    const nameInput = bodyEl<HTMLInputElement>('[data-testid="device-config-name"]')!;
    nameInput.value = '暂存新名称';
    nameInput.dispatchEvent(new Event('input'));
    bodyEl<HTMLInputElement>('[data-testid="device-config-apply-mode"] input[value="LATER"]')!.click();
    await flushPromises();

    bodyEl<HTMLButtonElement>('[data-testid="device-config-save-btn"]')!.click();
    await waitForAsyncOp();

    const cfgCalls = mock.requestLog.filter((r) => r.operationId === 'configureDevice');
    expect(cfgCalls.map((c) => c.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'EXECUTE']);
    expect(cfgCalls[1].headers['If-Match']).toBe('"1"');
    expect(cfgCalls[1].body).toEqual({ apply: 'LATER', patch: { name: '暂存新名称' } });

    const list2 = await ds2Client.invoke<{ items: DS2Device[] }>('devices', { pathParams: { sceneId: 'scene-empty' } });
    expect(list2.items[0].applyState).toBe('PENDING');
    await wrapper.setProps({ device: list2.items[0] });
    await flushPromises();
    expect(bodyEl('[data-testid="device-config-pending-banner"]')).toBeTruthy();

    bodyEl<HTMLButtonElement>('[data-testid="device-pending-discard-btn"]')!.click();
    await waitForAsyncOp();
    const applyCalls = mock.requestLog.filter((r) => r.operationId === 'applyDevice');
    expect(applyCalls.map((c) => c.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'EXECUTE']);
    expect(applyCalls[1].body).toEqual({ revision: 2, action: 'DISCARD' });
    wrapper.unmount();
  });

  it('TemplateManagerDrawer edits custom template with If-Match and bumps revision (built-in has no edit btn)', async () => {
    const c = buildCreateTemplateRequest({ name: '可编辑模板', kind: 'DEVICE', devicePreset: 'IPC_PTZ' });
    expect(c.ok).toBe(true);
    if (!c.ok) return;
    await ds2Client.executeAndWait('createTemplate', { body: c.body });
    const list = await ds2Api.templates<{ items: DS2Template[] }>({ query: { type: 'DEVICE' } });
    const custom = list.items.find((t) => t.name === '可编辑模板')!;

    const wrapper = mount(TemplateManagerDrawer, {
      props: { open: false, kind: 'DEVICE' },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await wrapper.setProps({ open: true });
    await flushPromises();

    expect(bodyEl('[data-testid="template-edit-ptz"]')).toBeNull();
    bodyEl<HTMLButtonElement>(`[data-testid="template-edit-${custom.templateId}"]`)!.click();
    await flushPromises();
    const nameInput = bodyEl<HTMLInputElement>('[data-testid="template-edit-name"]')!;
    nameInput.value = '已更新模板';
    nameInput.dispatchEvent(new Event('input'));
    await flushPromises();
    const saveBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('.ant-modal-footer button'))
      .find((b) => b.textContent?.includes('保存修改'))!;
    saveBtn.click();
    await waitForAsyncOp();

    const editReq = mock.requestLog.find((r) => r.operationId === 'editTemplate');
    expect(editReq?.headers['If-Match']).toBe(`"${custom.revision}"`);
    expect(editReq?.body).toMatchObject({ name: '已更新模板', value: { type: 'DEVICE' } });
    const after = await ds2Api.templates<{ items: DS2Template[] }>({ query: { type: 'DEVICE' } });
    expect(after.items.find((t) => t.templateId === custom.templateId)?.revision).toBe(2);
    wrapper.unmount();
  });

  it('ApplyTemplateModal applies FAULT template with faultScope and LATER mode after preview', async () => {
    const dev = makeContractDevice();
    const faultTpl: DS2Template = {
      templateId: 'fault-heartbeat',
      name: '心跳暂停模板',
      revision: 1,
      builtIn: true,
      value: { type: 'FAULT', fault: { type: 'HEARTBEAT_PAUSE', durationSeconds: 30, schedule: { trigger: 'MANUAL' } } },
    };

    const wrapper = mount(ApplyTemplateModal, {
      props: { open: false, sceneId: 'scene-default', device: dev, template: faultTpl },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await wrapper.setProps({ open: true });
    await flushPromises();

    // Seed dev in mock scene-default under D1 or point to existing dev-ipc-001
    const existing = (await ds2Client.invoke<{ items: DS2Device[] }>('devices', { pathParams: { sceneId: 'scene-default' } })).items[0];
    await wrapper.setProps({ device: existing });
    await flushPromises();

    bodyEl<HTMLInputElement>('[data-testid="apply-template-mode"] input[value="LATER"]')!.click();
    await flushPromises();
    bodyEl<HTMLButtonElement>('[data-testid="apply-template-preview-btn"]')!.click();
    await waitForAsyncOp();
    expect(bodyEl('[data-testid="apply-template-plan"]')).toBeTruthy();

    bodyEl<HTMLButtonElement>('[data-testid="apply-template-confirm-btn"]')!.click();
    await waitForAsyncOp();

    const calls = mock.requestLog.filter((r) => r.operationId === 'applyTemplate');
    expect(calls.map((c) => c.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'EXECUTE']);
    expect(calls[1].body).toEqual({
      templateId: 'fault-heartbeat',
      templateRevision: 1,
      apply: 'LATER',
      faultScope: { scope: 'DEVICE' },
    });
    wrapper.unmount();
  });

  it('DS2ApiError normalizes OpenAPI error.changes while staying compatible with legacy error.diff', () => {
    const errChanges = new DS2ApiError(412, 'stale', {
      runId: 'run-1',
      requestId: 'req-1',
      at: '2026-12-25T00:00:00Z',
      effect: 'NONE',
      error: {
        code: 'STALE_REVISION',
        message: '配置已被其他入口修改',
        currentRevision: 5,
        changes: [{ path: '/name', before: '服务端名', after: '本地草稿名' }],
      },
    });
    expect(errChanges.isRevisionConflict).toBe(true);
    expect(errChanges.changes).toEqual([{ path: '/name', before: '服务端名', after: '本地草稿名' }]);
    expect(errChanges.diff).toEqual([{ field: '/name', before: '服务端名', after: '本地草稿名' }]);

    const errLegacy = new DS2ApiError(412, 'stale', {
      runId: 'run-1',
      requestId: 'req-2',
      at: '2026-12-25T00:00:00Z',
      effect: 'NONE',
      error: {
        code: 'STALE_REVISION',
        message: 'legacy',
        currentRevision: 3,
        diff: [{ field: '/media/mode', before: 'ON_DEMAND', after: 'CONTINUOUS' }],
      },
    });
    expect(errLegacy.diff).toEqual([{ field: '/media/mode', before: 'ON_DEMAND', after: 'CONTINUOUS' }]);
  });

  it('RevisionConflictModal renders both OpenAPI changes prop and legacy diff prop', async () => {
    const wLegacy = mount(RevisionConflictModal, {
      props: {
        open: true,
        currentRevision: 3,
        diff: [{ field: '/media/mode', before: 'ON_DEMAND', after: 'CONTINUOUS' }],
      },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await flushPromises();
    expect(bodyEl('[data-testid="revision-conflict-diff"]')?.textContent).toContain('/media/mode');
    wLegacy.unmount();

    const wChanges = mount(RevisionConflictModal, {
      props: {
        open: true,
        currentRevision: 5,
        changes: [{ path: '/name', before: '甲', after: '乙' }],
      },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await flushPromises();
    const txt = bodyEl('[data-testid="revision-conflict-diff"]')?.textContent || '';
    expect(txt).toContain('/name');
    expect(txt).toContain('甲');
    expect(txt).toContain('乙');
    wChanges.unmount();
  });

  it('DeviceConfigDrawer shows 412 changes diff, preserves draft on reload, and supports explicit discard', async () => {
    const existing = (await ds2Client.invoke<{ items: DS2Device[] }>('devices', { pathParams: { sceneId: 'scene-default' } })).items[0];
    const existingId = existing.status.deviceId as string;
    const staleSnapshot: DS2Device = JSON.parse(JSON.stringify(existing));

    const wrapper = mount(DeviceConfigDrawer, {
      props: { open: false, sceneId: 'scene-default', device: staleSnapshot, peers: [] },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await wrapper.setProps({ open: true });
    await flushPromises();

    // Advance server revision concurrently
    const plan = await ds2Client.preview('configureDevice', {
      pathParams: { sceneId: 'scene-default', deviceId: existingId },
      revision: existing.revision,
      body: { apply: 'NOW', patch: { name: '服务端并发名称' } },
    });
    await ds2Client.executeAndWait('configureDevice', {
      pathParams: { sceneId: 'scene-default', deviceId: existingId },
      revision: existing.revision,
      mode: 'EXECUTE',
      planId: plan.planId,
      body: { apply: 'NOW', patch: { name: '服务端并发名称' } },
    });
    const latest = await ds2Client.invoke<DS2Device>('device', {
      pathParams: { sceneId: 'scene-default', deviceId: existingId },
    });

    // User edits stale draft and saves -> hits 412 with error.changes
    const nameInput = bodyEl<HTMLInputElement>('[data-testid="device-config-name"]')!;
    nameInput.value = '我的本地草稿';
    nameInput.dispatchEvent(new Event('input'));
    await flushPromises();

    wrapper.emitted('saved');
    bodyEl<HTMLButtonElement>('[data-testid="device-config-save-btn"]')!.click();
    await waitForAsyncOp();

    const diffText = bodyEl('[data-testid="revision-conflict-diff"]')?.textContent || '';
    expect(diffText).toContain('/name');
    expect(diffText).toContain('服务端并发名称');
    expect(diffText).toContain('我的本地草稿');

    // Click modal reload -> emits saved, parent updates props.device to latest rev; draft MUST be retained
    const reloadBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('.ant-modal-wrap .ant-modal-footer button'))
      .find((b) => b.textContent?.includes('读取最新配置并保留当前草稿'))!;
    reloadBtn.click();
    await flushPromises();
    await wrapper.setProps({ device: latest });
    await flushPromises();

    expect(bodyEl('[data-testid="device-config-conflict-retained"]')?.textContent).toContain(`v${latest.revision}`);
    expect(bodyEl<HTMLInputElement>('[data-testid="device-config-name"]')?.value).toBe('我的本地草稿');

    // Explicit discard button loads latest server value
    bodyEl<HTMLButtonElement>('[data-testid="device-config-discard-draft-btn"]')!.click();
    await flushPromises();
    expect(bodyEl<HTMLInputElement>('[data-testid="device-config-name"]')?.value).toBe('服务端并发名称');
    wrapper.unmount();
  });

  it('ApplyTemplateModal opens RevisionConflictModal on 412 with changes diff, retains options, and forces re-preview', async () => {
    const existing = (await ds2Client.invoke<{ items: DS2Device[] }>('devices', { pathParams: { sceneId: 'scene-default' } })).items[0];
    const existingId = existing.status.deviceId as string;
    const staleSnapshot: DS2Device = JSON.parse(JSON.stringify(existing));
    const faultTpl: DS2Template = {
      templateId: 'fault-heartbeat',
      name: '心跳暂停模板',
      revision: 1,
      builtIn: true,
      value: { type: 'FAULT', fault: { type: 'HEARTBEAT_PAUSE', durationSeconds: 30, schedule: { trigger: 'MANUAL' } } },
    };

    const wrapper = mount(ApplyTemplateModal, {
      props: { open: false, sceneId: 'scene-default', device: staleSnapshot, template: faultTpl },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await wrapper.setProps({ open: true });
    await flushPromises();

    // User picks LATER before conflict occurs
    bodyEl<HTMLInputElement>('[data-testid="apply-template-mode"] input[value="LATER"]')!.click();
    await flushPromises();

    // Advance server revision concurrently
    const plan = await ds2Client.preview('configureDevice', {
      pathParams: { sceneId: 'scene-default', deviceId: existingId },
      revision: existing.revision,
      body: { apply: 'NOW', patch: { name: '并发改名触发模板412' } },
    });
    await ds2Client.executeAndWait('configureDevice', {
      pathParams: { sceneId: 'scene-default', deviceId: existingId },
      revision: existing.revision,
      mode: 'EXECUTE',
      planId: plan.planId,
      body: { apply: 'NOW', patch: { name: '并发改名触发模板412' } },
    });
    const latest = await ds2Client.invoke<DS2Device>('device', {
      pathParams: { sceneId: 'scene-default', deviceId: existingId },
    });

    // Click preview against stale revision -> hits 412 with /faultRules changes
    bodyEl<HTMLButtonElement>('[data-testid="apply-template-preview-btn"]')!.click();
    await waitForAsyncOp();

    const diffText = bodyEl('[data-testid="revision-conflict-diff"]')?.textContent || '';
    expect(diffText).toContain('/faultRules');

    // Click reload -> emits refresh; parent updates device prop to latest rev; LATER selection preserved and confirm disabled
    const reloadBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('.ant-modal-wrap .ant-modal-footer button'))
      .find((b) => b.textContent?.includes('读取最新配置并保留当前草稿'))!;
    reloadBtn.click();
    await flushPromises();
    expect(wrapper.emitted('refresh')).toHaveLength(1);

    await wrapper.setProps({ device: latest });
    await flushPromises();
    expect(bodyEl('[data-testid="apply-template-conflict-retained"]')?.textContent).toContain(`v${latest.revision}`);
    expect(bodyEl<HTMLInputElement>('[data-testid="apply-template-mode"] input[value="LATER"]')?.checked).toBe(true);
    expect(bodyEl<HTMLButtonElement>('[data-testid="apply-template-confirm-btn"]')?.disabled).toBe(true);

    // Re-preview against latest revision now succeeds
    bodyEl<HTMLButtonElement>('[data-testid="apply-template-preview-btn"]')!.click();
    await waitForAsyncOp();
    expect(bodyEl('[data-testid="apply-template-plan"]')).toBeTruthy();
    expect(bodyEl<HTMLButtonElement>('[data-testid="apply-template-confirm-btn"]')?.disabled).toBe(false);
    wrapper.unmount();
  });

  it('mock track endpoint enforces START/PAUSE/STOP cursor transitions matching PhysicalStateService', async () => {
    const dev = (await ds2Client.invoke<{ items: DS2Device[] }>('devices', { pathParams: { sceneId: 'scene-default' } })).items[0];
    const devId = dev.status.deviceId as string;

    // Apply built-in route-patrol TRACK template first
    const plan = await ds2Client.preview('applyTemplate', {
      pathParams: { sceneId: 'scene-default', deviceId: devId },
      revision: dev.revision,
      body: { templateId: 'route-patrol', templateRevision: 1, apply: 'NOW' },
    });
    await ds2Client.executeAndWait('applyTemplate', {
      pathParams: { sceneId: 'scene-default', deviceId: devId },
      revision: dev.revision,
      mode: 'EXECUTE',
      planId: plan.planId,
      body: { templateId: 'route-patrol', templateRevision: 1, apply: 'NOW' },
    });

    await ds2Client.executeAndWait('track', { pathParams: { sceneId: 'scene-default', deviceId: devId }, body: { action: 'START' } });
    let after = await ds2Client.invoke<DS2Device>('device', { pathParams: { sceneId: 'scene-default', deviceId: devId } });
    expect((after.status.trajectory as { state?: string; pointIndex?: number }).state).toBe('MOVING');
    expect((after.status.trajectory as { pointIndex?: number }).pointIndex).toBe(1);
    expect(after.status.position?.longitude).toBe(120.1651);

    await ds2Client.executeAndWait('track', { pathParams: { sceneId: 'scene-default', deviceId: devId }, body: { action: 'PAUSE' } });
    after = await ds2Client.invoke<DS2Device>('device', { pathParams: { sceneId: 'scene-default', deviceId: devId } });
    expect((after.status.trajectory as { state?: string; pointIndex?: number }).state).toBe('PAUSED');
    expect((after.status.trajectory as { pointIndex?: number }).pointIndex).toBe(1);

    await ds2Client.executeAndWait('track', { pathParams: { sceneId: 'scene-default', deviceId: devId }, body: { action: 'STOP' } });
    after = await ds2Client.invoke<DS2Device>('device', { pathParams: { sceneId: 'scene-default', deviceId: devId } });
    expect((after.status.trajectory as { state?: string; pointIndex?: number }).state).toBe('STOPPED');
    expect((after.status.trajectory as { pointIndex?: number }).pointIndex).toBe(0);
    expect(after.status.position?.longitude).toBe(120.1551);
  });

  it('DevicesView mobile-position-card triggers START/PAUSE/STOP and reads back updated coordinates', async () => {
    const dev = await ds2Client.executeAndWait('createDevice', {
      pathParams: { sceneId: 'scene-empty' },
      mode: 'EXECUTE',
      body: { templateId: 'mobile', templateRevision: 1, overrides: { name: '移动测试车' }, startNow: true },
    });
    expect(dev.state).toBe('SUCCEEDED');
    const createdId = dev.deviceId as string;
    const created = await ds2Client.invoke<DS2Device>('device', {
      pathParams: { sceneId: 'scene-empty', deviceId: createdId },
    });
    const plan = await ds2Client.preview('applyTemplate', {
      pathParams: { sceneId: 'scene-empty', deviceId: createdId },
      revision: created.revision,
      body: { templateId: 'route-patrol', templateRevision: 1, apply: 'NOW' },
    });
    await ds2Client.executeAndWait('applyTemplate', {
      pathParams: { sceneId: 'scene-empty', deviceId: createdId },
      revision: created.revision,
      mode: 'EXECUTE',
      planId: plan.planId,
      body: { templateId: 'route-patrol', templateRevision: 1, apply: 'NOW' },
    });

    const sceneStore = useSceneStore();
    sceneStore.scenes = [{ sceneId: 'scene-empty', name: '空场景', revision: 1, autoStart: false, demo: false, state: 'STOPPED', deviceCount: 1, peerCount: 0 }];
    sceneStore.currentSceneId = 'scene-empty';

    const Empty = defineComponent({ render: () => h('div') });
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/', component: Empty },
        { path: '/devices', component: Empty },
        { path: '/scenes', component: Empty },
        { path: '/lab', component: Empty },
      ],
    });
    await router.push('/devices');

    const wrapper = mount(DevicesView, {
      global: { plugins: [Antd, router], stubs: { PreviewPlayer: true } },
      attachTo: document.body,
    });
    await waitForAsyncOp();

    const waitForText = async (selector: string, expected: string) => {
      for (let i = 0; i < 20; i++) {
        await flushPromises();
        if (wrapper.find(selector).text().includes(expected)) return;
        await new Promise((r) => setTimeout(r, 40));
      }
    };

    expect(wrapper.find('[data-testid="mobile-position-card"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="mobile-position-card"]').text()).toContain('120.1551');

    await wrapper.find('[data-testid="track-start-btn"]').trigger('click');
    await waitForText('[data-testid="mobile-trajectory-state"]', 'ROUTE · MOVING');
    expect(mock.requestLog.some((r) => r.operationId === 'track' && (r.body as { action?: string })?.action === 'START')).toBe(true);
    expect(wrapper.find('[data-testid="mobile-trajectory-state"]').text()).toBe('ROUTE · MOVING');
    expect(wrapper.find('[data-testid="mobile-position-card"]').text()).toContain('120.1651');
    expect(wrapper.find('[data-testid="mobile-position-card"]').text()).toContain('#1');

    await wrapper.find('[data-testid="track-pause-btn"]').trigger('click');
    await waitForText('[data-testid="mobile-trajectory-state"]', 'ROUTE · PAUSED');
    expect(wrapper.find('[data-testid="mobile-trajectory-state"]').text()).toBe('ROUTE · PAUSED');
    expect(wrapper.find('[data-testid="mobile-position-card"]').text()).toContain('#1');

    await wrapper.find('[data-testid="track-stop-btn"]').trigger('click');
    await waitForText('[data-testid="mobile-trajectory-state"]', 'ROUTE · STOPPED');
    expect(wrapper.find('[data-testid="mobile-trajectory-state"]').text()).toBe('ROUTE · STOPPED');
    expect(wrapper.find('[data-testid="mobile-position-card"]').text()).toContain('120.1551');
    expect(wrapper.find('[data-testid="mobile-position-card"]').text()).toContain('#0');
    wrapper.unmount();
  });
});
