import { execFileSync } from 'node:child_process';
import { resolve } from 'node:path';
import Antd from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createMemoryHistory, createRouter } from 'vue-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { ds2Client } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';
import TestCenterView from '@/views/test-center/TestCenterView.vue';
import {
  buildPressureInput,
  createDefaultPressureForm,
  normalizeDeviceOption,
  normalizeDeviceTemplateOption,
  normalizePeerOption,
  resolvePressureFormIssue,
  syncLoadForRole,
} from '@/views/test-center/pressureRequest';

const OAS_PATH = resolve(__dirname, '../../../docs/contracts/product-v1/openapi.json');

/** Validates payloads against the canonical OpenAPI schema using python3 jsonschema (no JS validator dep needed). */
function validateAgainstSchema(schemaName: string, instances: unknown[]): string[][] {
  const py = `
import json, sys, jsonschema
payload = json.load(sys.stdin)
oas = json.load(open(payload['oasPath']))
schema = {'$ref': f"#/components/schemas/{payload['schemaName']}", 'components': oas['components']}
v = jsonschema.Draft4Validator(schema, format_checker=jsonschema.FormatChecker())
out = [[f"{list(e.absolute_path)}: {e.message}" for e in v.iter_errors(item)] for item in payload['instances']]
print(json.dumps(out, ensure_ascii=False))
`;
  const raw = execFileSync('python3', ['-c', py], {
    input: JSON.stringify({ oasPath: OAS_PATH, schemaName, instances }),
    encoding: 'utf-8',
  });
  return JSON.parse(raw) as string[][];
}

async function mountTestCenter() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/test-center', component: TestCenterView }],
  });
  await router.push('/test-center?tab=pressure');
  await router.isReady();
  const wrapper = mount(TestCenterView, {
    global: { plugins: [Antd, router], stubs: { LegacyBaselinePanel: true } },
    attachTo: document.body,
  });
  await flushPromises();
  return wrapper;
}

describe('DS2 startPressure request builder & OpenAPI schema contract', () => {
  it('builds schema-valid DS2StartPressureInput payloads for every role and device source variant', () => {
    const tempFixed = {
      ...createDefaultPressureForm(),
      peerId: 'P1',
      templateId: 'ptz',
      count: 4,
    };
    const tempFresh = {
      ...tempFixed,
      identityPolicy: 'FRESH' as const,
      action: 'HEARTBEAT',
    };
    const existingDevices = {
      ...createDefaultPressureForm(),
      source: 'EXISTING' as const,
      peerId: 'P1',
      selectedDeviceIds: ['D7', 'D8'],
    };
    const existingGroupsPassive = {
      ...createDefaultPressureForm(),
      source: 'EXISTING' as const,
      peerId: 'P2',
      selectionMode: 'GROUP' as const,
      selectedGroupIds: ['G1'],
      loadMode: 'PASSIVE' as const,
      action: '',
    };
    const gbLower = {
      ...createDefaultPressureForm(),
      role: 'GB_LOWER' as const,
      peerId: 'P1',
      lowerId: 'P4',
      templateId: 'ptz',
      action: 'REGISTER',
    };
    const gbUpper = {
      ...createDefaultPressureForm(),
      role: 'GB_UPPER' as const,
      peerId: 'P1',
      ...syncLoadForRole('GB_UPPER', 'PASSIVE', 'REGISTER'),
      templateId: 'ptz',
    };
    const onvifClient = {
      ...createDefaultPressureForm(),
      role: 'ONVIF_CLIENT' as const,
      peerId: 'P3',
      ...syncLoadForRole('ONVIF_CLIENT', 'ACTIVE', 'REGISTER'),
      templateId: 'ptz',
      profiles: ['S' as const],
    };
    const onvifDevice = {
      ...createDefaultPressureForm(),
      role: 'ONVIF_DEVICE' as const,
      peerId: 'P3',
      ...syncLoadForRole('ONVIF_DEVICE', 'ACTIVE', 'REGISTER'),
      source: 'EXISTING' as const,
      selectedDeviceIds: ['D7'],
      profiles: ['S' as const],
    };

    const inputs = [
      buildPressureInput(tempFixed),
      buildPressureInput(tempFresh),
      buildPressureInput(existingDevices),
      buildPressureInput(existingGroupsPassive),
      buildPressureInput(gbLower),
      buildPressureInput(gbUpper),
      buildPressureInput(onvifClient),
      buildPressureInput(onvifDevice),
      buildPressureInput({ ...onvifDevice, templateId: 'fixed', source: 'TEMPORARY', passiveIp: '192.168.1.102' }),
    ];

    expect(inputs[8].pressure.devices).toMatchObject({
      generation: { populations: [{ overrides: { network: { bindIp: '192.168.1.102', advertisedIp: '192.168.1.102' } } }] },
    });
    expect(inputs[3].pressure.load).toEqual({ mode: 'PASSIVE', durationSeconds: 30 });
    expect(inputs[4].pressure.lowerId).toBe('P4');
    expect(inputs[5].pressure.load).toMatchObject({ mode: 'ACTIVE', action: 'QUERY' });
    expect(inputs[6].pressure.load).toMatchObject({ mode: 'ACTIVE', action: 'ACCESS' });
    expect(inputs[7].pressure.load).toEqual({ mode: 'PASSIVE', durationSeconds: 30 });

    const errors = validateAgainstSchema('DS2StartPressureInput', inputs);
    expect(errors).toEqual(inputs.map(() => []));
  });

  it('normalizes both OpenAPI flat items and Java wrapped { saved, active, status } items', () => {
    expect(
      normalizePeerOption({
        peerId: 'P1',
        name: 'Flat',
        role: 'GB_UPPER',
        source: 'LOCAL',
        state: 'READY',
      }),
    ).toEqual({ peerId: 'P1', name: 'Flat', role: 'GB_UPPER', source: 'LOCAL', state: 'READY' });

    expect(
      normalizePeerOption({
        saved: { name: 'Saved', role: 'GB_UPPER', source: 'EXTERNAL' },
        active: { name: 'Active', role: 'GB_UPPER', source: 'EXTERNAL' },
        status: { peerId: 'P2', name: 'Status', role: 'GB_UPPER', source: 'EXTERNAL', state: 'EXTERNAL' },
      }),
    ).toEqual({ peerId: 'P2', name: 'Status', role: 'GB_UPPER', source: 'EXTERNAL', state: 'EXTERNAL' });

    expect(
      normalizeDeviceOption({
        saved: { name: 'SavedDev', kind: 'NVR' },
        status: { deviceId: 'D9', name: 'StatusDev', kind: 'NVR', power: 'ON' },
      }),
    ).toEqual({ deviceId: 'D9', name: 'StatusDev', kind: 'NVR', power: 'ON' });

    expect(normalizeDeviceTemplateOption({ templateId: 'route-patrol', name: '路线', value: { type: 'TRACK' } })).toBeNull();
    expect(normalizeDeviceTemplateOption({ templateId: 'tpl-fault-hb', name: '故障', kind: 'FAULT', value: {} })).toBeNull();
    expect(
      normalizeDeviceTemplateOption({ templateId: 'ptz', name: '云台球机', value: { type: 'DEVICE', kind: 'IPC', channelCount: 1 } }),
    ).toEqual({ templateId: 'ptz', name: '云台球机', kind: 'IPC', channelCount: 1 });
  });

  it('reports form prerequisites clearly when peers, lowerId, templates or selection are missing', () => {
    const meta = {
      loading: false,
      error: null,
      peers: [{ peerId: 'P1', name: '上级', role: 'GB_UPPER', source: 'LOCAL', state: 'READY' }],
      devices: [{ deviceId: 'D1', name: 'IPC', kind: 'IPC', power: 'ON' }],
      groups: [],
      templates: [{ templateId: 'ptz', name: '球机', kind: 'IPC' }],
    };
    const base = { ...createDefaultPressureForm(), peerId: 'P1', templateId: 'ptz' };
    expect(resolvePressureFormIssue(base, meta)).toBeNull();
    expect(resolvePressureFormIssue(base, { ...meta, peers: [] })?.code).toBe('NO_COMPATIBLE_PEER');
    expect(resolvePressureFormIssue({ ...base, role: 'GB_LOWER' }, meta)?.code).toBe('NO_LOWER_PEER');
    expect(resolvePressureFormIssue({ ...base, templateId: '' }, { ...meta, templates: [] })?.code).toBe('NO_TEMPLATE');
    expect(resolvePressureFormIssue({ ...base, source: 'EXISTING', selectedDeviceIds: [] }, meta)?.code).toBe(
      'NO_SELECTION',
    );
    expect(resolvePressureFormIssue({ ...base, startGbId: '12345' }, meta)?.code).toBe('INVALID_START_GB_ID');
    expect(resolvePressureFormIssue({ ...base, seed: '-bad' }, meta)?.code).toBe('INVALID_SEED');
  });
});

describe('Offline mock transport & TestCenterView real workflow', () => {
  let mock: ReturnType<typeof createOfflineMockTransport>;

  beforeEach(() => {
    document.body.innerHTML = '';
    setActivePinia(createPinia());
    mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
    ds2Client.configure({ token: '', runId: 'run-mock-1' });
  });

  afterEach(() => {
    ds2Client.setTransport(null);
    document.body.innerHTML = '';
  });

  it('mock rejects legacy flat payloads, enforces X-DS-Plan, and emits schema-valid DS2Plan and DS2Task', async () => {
    // Legacy flat body must be rejected (no longer masked!)
    await expect(
      ds2Client.preview('startPressure', {
        pathParams: { sceneId: 'scene-default' },
        body: { source: 'EPHEMERAL', role: 'GB_DEVICE', count: 16, ratePerSecond: 10, concurrency: 16, durationSeconds: 30 },
      }),
    ).rejects.toMatchObject({ status: 400, code: 'SCHEMA_INVALID' });

    // Role / protocol mismatch must be rejected
    await expect(
      ds2Client.preview('startPressure', {
        pathParams: { sceneId: 'scene-default' },
        body: buildPressureInput({
          ...createDefaultPressureForm(),
          role: 'ONVIF_DEVICE',
          peerId: 'peer-gb-upper-local',
          loadMode: 'PASSIVE',
          action: '',
          source: 'EXISTING',
          selectedDeviceIds: ['dev-ipc-001'],
        }),
      }),
    ).rejects.toMatchObject({ status: 422, code: 'ROLE_MISMATCH' });

    // Execute without X-DS-Plan must be rejected with 428
    const tempBody = buildPressureInput({
      ...createDefaultPressureForm(),
      peerId: 'peer-gb-upper-local',
      templateId: 'ptz',
      count: 3,
    });
    await expect(
      ds2Client.invoke('startPressure', {
        pathParams: { sceneId: 'scene-default' },
        mode: 'EXECUTE',
        body: tempBody,
      }),
    ).rejects.toMatchObject({ status: 428, code: 'PRECONDITION_REQUIRED' });

    // Collision check: read actual gbIds from mock scenes (same-scene dev-ipc-001 AND cross-scene dev-mob-101)
    const defaultDevs = await ds2Client.invoke<{ items: Array<Record<string, any>> }>('devices', {
      pathParams: { sceneId: 'scene-default' },
    });
    const cascadeDevs = await ds2Client.invoke<{ items: Array<Record<string, any>> }>('devices', {
      pathParams: { sceneId: 'scene-cascade' },
    });
    const ipc001Gb = String(defaultDevs.items.find((d) => d.deviceId === 'dev-ipc-001')?.active?.identity?.gbId);
    const mob101Gb = String(cascadeDevs.items.find((d) => d.deviceId === 'dev-mob-101')?.active?.identity?.gbId);
    expect(ipc001Gb).toMatch(/^[0-9]{20}$/);
    expect(mob101Gb).toMatch(/^[0-9]{20}$/);
    expect(mob101Gb).not.toBe(ipc001Gb);

    const collisionBody = buildPressureInput({
      ...createDefaultPressureForm(),
      peerId: 'peer-gb-upper-local',
      templateId: 'fixed',
      startGbId: ipc001Gb,
      count: 1,
    });
    const collisionPlan = await ds2Client.preview('startPressure', {
      pathParams: { sceneId: 'scene-default' },
      body: collisionBody,
    });
    expect(collisionPlan.executable).toBe(false);
    expect(collisionPlan.issues[0]?.code).toBe('RESOURCE_CONFLICT');
    expect((collisionPlan.issues[0] as Record<string, any>)?.changes?.[0]?.owner).toEqual({
      kind: 'DEVICE',
      sceneId: 'scene-default',
      id: 'dev-ipc-001',
    });
    expect((collisionPlan.allocations?.[0] as Record<string, any>)?.issues?.[0]?.code).toBe('RESOURCE_CONFLICT');
    expect(validateAgainstSchema('DS2Plan', [collisionPlan])).toEqual([[]]);
    await expect(
      ds2Client.executeAndWait('startPressure', {
        pathParams: { sceneId: 'scene-default' },
        planId: collisionPlan.planId,
        body: collisionBody,
      }),
    ).rejects.toMatchObject({ status: 422, code: 'PLAN_NOT_EXECUTABLE' });

    // Cross-scene collision attributes exact owning scene & device (scene-cascade / dev-mob-101)
    const crossBody = buildPressureInput({
      ...createDefaultPressureForm(),
      peerId: 'peer-gb-upper-local',
      templateId: 'fixed',
      startGbId: mob101Gb,
      count: 1,
    });
    const crossPlan = await ds2Client.preview('startPressure', {
      pathParams: { sceneId: 'scene-default' },
      body: crossBody,
    });
    expect(crossPlan.executable).toBe(false);
    expect((crossPlan.issues[0] as Record<string, any>)?.changes?.[0]?.owner).toEqual({
      kind: 'DEVICE',
      sceneId: 'scene-cascade',
      id: 'dev-mob-101',
    });
    expect(validateAgainstSchema('DS2Plan', [crossPlan])).toEqual([[]]);

    // Stopped scene with stopped local GB_UPPER peer + stopped device collision -> BOTH PRECONDITION and RESOURCE_CONFLICT
    const scOp = await ds2Client.executeAndWait('createScene', {
      body: { name: '停机复现场景', template: 'GB28181' },
    });
    const stoppedSceneId = String(scOp.sceneId);
    const stoppedPeers = await ds2Client.invoke<{ items: Array<Record<string, any>> }>('peers', {
      pathParams: { sceneId: stoppedSceneId },
    });
    const stoppedPeerId = String(stoppedPeers.items[0]?.status?.peerId || stoppedPeers.items[0]?.peerId);
    const stoppedPeerBody = buildPressureInput({
      ...createDefaultPressureForm(),
      peerId: stoppedPeerId,
      templateId: 'fixed',
      startGbId: ipc001Gb,
      count: 1,
    });
    const stoppedPeerPlan = await ds2Client.preview('startPressure', {
      pathParams: { sceneId: stoppedSceneId },
      body: stoppedPeerBody,
    });
    expect(stoppedPeerPlan.executable).toBe(false);
    expect(stoppedPeerPlan.issues.map((i) => i.code)).toEqual(expect.arrayContaining(['PRECONDITION', 'RESOURCE_CONFLICT']));
    expect(stoppedPeerPlan.issues.find((i) => i.code === 'PRECONDITION')?.field).toBe('/pressure/peerId');
    expect(validateAgainstSchema('DS2Plan', [stoppedPeerPlan])).toEqual([[]]);

    // Valid TEMPORARY preview -> schema-valid DS2Plan -> execute -> schema-valid DS2Task
    const tempPlan = await ds2Client.preview('startPressure', {
      pathParams: { sceneId: 'scene-default' },
      body: tempBody,
    });
    expect(tempPlan.executable).toBe(true);
    expect(tempPlan.allocations).toHaveLength(3);
    expect(validateAgainstSchema('DS2Plan', [tempPlan])).toEqual([[]]);

    // Mismatched execute body must be rejected with 409
    await expect(
      ds2Client.executeAndWait('startPressure', {
        pathParams: { sceneId: 'scene-default' },
        planId: tempPlan.planId,
        body: { ...tempBody, pressure: { ...tempBody.pressure, version: '2022' } },
      }),
    ).rejects.toMatchObject({ status: 409, code: 'PLAN_MISMATCH' });

    // Matching execute succeeds and creates a task with planned=3
    await ds2Client.executeAndWait('startPressure', {
      pathParams: { sceneId: 'scene-default' },
      planId: tempPlan.planId,
      body: tempBody,
    });
    const list = await ds2Client.invoke<{ items: Array<Record<string, unknown>> }>('tasks');
    const created = list.items[0];
    expect(created.counts).toMatchObject({ planned: 3, executed: 0, notStarted: 3 });
    expect(validateAgainstSchema('DS2Task', [created, list.items[1]])).toEqual([[], []]);

    // EXISTING group selection preview + FRESH warning check
    const groupBody = buildPressureInput({
      ...createDefaultPressureForm(),
      source: 'EXISTING',
      selectionMode: 'GROUP',
      selectedGroupIds: ['grp-front'],
      peerId: 'peer-gb-upper-local',
    });
    const groupPlan = await ds2Client.preview('startPressure', {
      pathParams: { sceneId: 'scene-default' },
      body: groupBody,
    });
    expect(groupPlan.executable).toBe(true);
    expect(groupPlan.targets.map((t) => t.id)).toEqual(['dev-ipc-001', 'dev-ptz-002']);
    expect(groupPlan.sessions).toContain('sess-dev-ipc-001');
    expect(validateAgainstSchema('DS2Plan', [groupPlan])).toEqual([[]]);

    const freshBody = buildPressureInput({
      ...createDefaultPressureForm(),
      identityPolicy: 'FRESH',
      peerId: 'peer-gb-upper-local',
      templateId: 'ptz',
      count: 2,
    });
    const freshPlan = await ds2Client.preview('startPressure', {
      pathParams: { sceneId: 'scene-default' },
      body: freshBody,
    });
    expect(freshPlan.warnings).toContain('外部平台可能新增正式档案');
    expect(validateAgainstSchema('DS2Plan', [freshPlan])).toEqual([[]]);
  });

  it('TestCenterView EXISTING workflow: previews selected devices, confirms exact body, and appends task', async () => {
    const inst = useInstanceStore();
    inst.offlineMock = true;
    inst.instance = { runId: 'run-mock-1', defaultSceneId: 'scene-default' } as never;
    const scenes = useSceneStore();
    await scenes.loadScenes('scene-default');

    const wrapper = await mountTestCenter();

    // Default TEMPORARY + FIXED with auto-selected peer and template
    expect(wrapper.find('[data-testid="pressure-source-radio"] input[value="TEMPORARY"]').element).toHaveProperty(
      'checked',
      true,
    );
    expect(wrapper.find('[data-testid="pressure-preview-btn"]').attributes('disabled')).toBeUndefined();

    // Switch to EXISTING -> blocked until at least one device is selected
    await wrapper.find('[data-testid="pressure-source-radio"] input[value="EXISTING"]').setValue(true);
    await flushPromises();
    expect(wrapper.find('[data-testid="pressure-blocker-NO_SELECTION"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="pressure-preview-btn"]').attributes('disabled')).toBeDefined();

    // Select all 3 scene devices and preview
    await wrapper.find('[data-testid="pressure-select-all-devices-btn"]').trigger('click');
    await flushPromises();
    expect(wrapper.find('[data-testid="pressure-preview-btn"]').attributes('disabled')).toBeUndefined();

    await wrapper.find('[data-testid="pressure-preview-btn"]').trigger('click');
    await flushPromises();

    const previewReq = mock.requestLog.find((r) => r.operationId === 'startPressure' && r.headers['X-DS-Mode'] === 'PREVIEW');
    expect(previewReq).toBeDefined();
    expect(validateAgainstSchema('DS2StartPressureInput', [previewReq!.body])).toEqual([[]]);
    expect(document.body.textContent).toContain('dev-ipc-001');
    expect(document.body.textContent).toContain('dev-nvr-003');

    // Confirm execution via modal OK button -> exact same body + X-DS-Plan sent
    const okBtn = Array.from(document.body.querySelectorAll('.ant-modal-footer button')).find((b) =>
      b.textContent?.includes('确认执行'),
    ) as HTMLButtonElement;
    expect(okBtn).toBeTruthy();
    okBtn.click();
    await flushPromises();
    await new Promise((r) => setTimeout(r, 150));
    await flushPromises();

    const execReq = mock.requestLog.find((r) => r.operationId === 'startPressure' && r.headers['X-DS-Mode'] === 'EXECUTE');
    expect(execReq).toBeDefined();
    expect(execReq!.body).toEqual(previewReq!.body);
    expect(execReq!.headers['X-DS-Plan']).toBeTruthy();

    wrapper.unmount();
  });

  it('TestCenterView TEMPORARY workflow: previews generated allocations and renders GB identities', async () => {
    const inst = useInstanceStore();
    inst.offlineMock = true;
    inst.instance = { runId: 'run-mock-1', defaultSceneId: 'scene-default' } as never;
    const scenes = useSceneStore();
    await scenes.loadScenes('scene-default');

    const wrapper = await mountTestCenter();
    await wrapper.find('[data-testid="pressure-preview-btn"]').trigger('click');
    await flushPromises();

    const previewReq = mock.requestLog.find((r) => r.operationId === 'startPressure' && r.headers['X-DS-Mode'] === 'PREVIEW');
    expect(previewReq).toBeDefined();
    expect(validateAgainstSchema('DS2StartPressureInput', [previewReq!.body])).toEqual([[]]);
    expect(document.body.textContent).toContain('34020000001320010001');
    expect(document.body.textContent).toContain('分配设备身份');

    wrapper.unmount();
  });
});
