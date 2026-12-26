import Antd, { message } from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { DS2ApiError, DS2Client, type DS2TransportRequest } from '@/api/client';
import { ds2Client } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import type { DS2Backup, DS2SettingsState } from '@/api/types';
import { useInstanceStore } from '@/stores/instance';
import SettingsView from '@/views/settings/SettingsView.vue';
import {
  applyPendingSettings,
  buildConfig,
  createBackup,
  describeError,
  executeDelete,
  executeRestore,
  formFromConfig,
  saveSettings,
  SettingsOperationError,
  validateBackupName,
} from '@/views/settings/settingsContract';

function recordingMock() {
  const mock = createOfflineMockTransport();
  const sent: DS2TransportRequest[] = [];
  ds2Client.setTransport(async (req) => {
    sent.push(req);
    return mock.transport(req);
  });
  return { mock, sent };
}

describe('System settings & backup contract (DS2 2.0.0-rc.3)', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('validates backup name before sending POST /sim/v2/backups and creates backup with exact {name}', async () => {
    const { sent } = recordingMock();
    expect(validateBackupName('')).toBe('请输入备份名称');
    expect(validateBackupName('   ')).toBe('请输入备份名称');
    expect(validateBackupName('a'.repeat(97))).toContain('96');
    expect(validateBackupName('Skydive测试备份')).toBeNull();

    await expect(createBackup(ds2Client, '   ')).rejects.toThrow(SettingsOperationError);
    expect(sent).toHaveLength(0);

    const op = await createBackup(ds2Client, '  Skydive测试备份  ');
    expect(op.state).toBe('SUCCEEDED');
    const post = sent.find((r) => r.operation.operationId === 'backup');
    expect(post).toBeDefined();
    expect(JSON.parse(post!.bodyText || '{}')).toEqual({ name: 'Skydive测试备份' });

    const list = await ds2Client.invoke<{ items: DS2Backup[]; total: number }>('backups');
    expect(list.items.some((b) => b.name === 'Skydive测试备份')).toBe(true);
    expect(list.total).toBe(list.items.length);
  });

  it('strict mock rejects empty backup body (no silent default name)', async () => {
    const { mock } = recordingMock();
    const client = new DS2Client();
    client.setTransport(mock.transport);
    const before = (await client.invoke<{ items: DS2Backup[] }>('backups')).items.length;
    const err = await client.executeAndWait('backup', { body: {} }).catch((e) => e);
    expect(err).toBeInstanceOf(DS2ApiError);
    expect((err as DS2ApiError).status).toBe(400);
    expect((err as DS2ApiError).code).toBe('INVALID_INPUT');
    expect((await client.invoke<{ items: DS2Backup[] }>('backups')).items.length).toBe(before);
  });

  it('surfaces bare 404 (unmounted /sim/v2), enveloped errors, and non-SUCCEEDED terminal operations', async () => {
    const client = new DS2Client();
    client.setTransport(async () => ({ status: 404, headers: {}, json: { error: 'NOT_FOUND' } }));
    const bareErr = await createBackup(client, 'Skydive测试备份').catch((e) => e);
    expect(describeError(bareErr, '创建备份失败')).toContain('未挂载 DS2 控制接口');

    client.setTransport(async () => ({
      status: 400,
      headers: {},
      json: { runId: 'r1', effect: 'NONE', error: { code: 'INVALID_INPUT', message: '格式不符合正则约束', field: '/name' } },
    }));
    const badInput = await createBackup(client, 'x').catch((e) => e);
    expect(describeError(badInput, '创建备份失败')).toBe('格式不符合正则约束（/name）');

    const { mock } = recordingMock();
    client.setTransport(async (req) => {
      if (req.operation.operationId === 'operation') {
        return {
          status: 200,
          headers: {},
          json: {
            runId: 'r1',
            operationId: 'op-fail',
            requestId: 'req-1',
            action: 'backup',
            state: 'FAILED',
            effect: 'NONE',
            acceptedAt: '2026-12-25T16:40:00Z',
            targets: [],
            stages: [],
            results: [{ state: 'FAILED', issue: { message: '磁盘空间不足' } }],
          },
        };
      }
      return mock.transport(req);
    });
    await expect(createBackup(client, '失败测试')).rejects.toThrow('创建备份失败：磁盘空间不足');
  });

  it('saves settings via PREVIEW -> EXECUTE with full {config, apply} and handles LATER/APPLY/DISCARD', async () => {
    const { sent } = recordingMock();
    const st = await ds2Client.invoke<DS2SettingsState>('settings');
    const form = formFromConfig(st.saved as Record<string, any>)!;
    expect(form.bindIp).toBe('127.0.0.1');
    expect(form.portFirst).toBe(5000);
    expect(form.portLast).toBe(19000);
    expect(form.gbVersion).toBe('2016');
    expect(form.logDays).toBe(7);

    // Untouched fields (profiles, media.main/sub/audio, storageBytes, historySeconds, autoStartSceneIds, observationMs) stay intact.
    const cfg = buildConfig(st.saved as Record<string, any>, { ...form, logDays: 14 });
    expect(cfg.profiles).toEqual(['S']);
    expect(cfg.storageBytes).toBe(100_000_000);
    expect(cfg.media.main.width).toBe(1280);
    expect(cfg.logDays).toBe(14);

    // Invalid port range stops at non-executable PREVIEW and sends no EXECUTE.
    await expect(saveSettings(ds2Client, st, { ...form, portFirst: 20000, portLast: 19000 }, 'NOW')).rejects.toThrow(
      'portFirst 必须小于 portLast',
    );
    expect(sent.filter((r) => r.operation.operationId === 'configureSettings' && r.headers['X-DS-Mode'] === 'EXECUTE')).toHaveLength(0);

    // Save LATER -> PENDING, then APPLY -> ACTIVE.
    await saveSettings(ds2Client, st, { ...form, logDays: 14 }, 'LATER');
    const pending = await ds2Client.invoke<DS2SettingsState>('settings');
    expect(pending.applyState).toBe('PENDING');
    expect(pending.revision).toBe(2);
    expect((pending.saved as any).logDays).toBe(14);
    expect((pending.active as any).logDays).toBe(7);

    const execSave = sent.find((r) => r.operation.operationId === 'configureSettings' && r.headers['X-DS-Mode'] === 'EXECUTE')!;
    expect(execSave.headers['If-Match']).toBe('"1"');
    expect(execSave.headers['X-DS-Plan']).toBeTruthy();
    expect(Object.keys(JSON.parse(execSave.bodyText || '{}')).sort()).toEqual(['apply', 'config']);

    await applyPendingSettings(ds2Client, pending, 'APPLY');
    const applied = await ds2Client.invoke<DS2SettingsState>('settings');
    expect(applied.applyState).toBe('ACTIVE');
    expect((applied.active as any).logDays).toBe(14);
  });

  it('restore and deleteBackup send contract bodies, X-DS-Plan, X-DS-Confirm, and If-Match', async () => {
    const { sent } = recordingMock();
    const list = await ds2Client.invoke<{ items: DS2Backup[] }>('backups');
    const bk = list.items[0];

    const rPlan = await ds2Client.preview('restore', {
      pathParams: { backupId: bk.backupId },
      body: { sha256: bk.sha256, confirm: 'RESTORE' },
    });
    expect(rPlan.requiresConfirmation).toBe(true);
    const rOp = await executeRestore(ds2Client, bk, rPlan.planId);
    expect(rOp.state).toBe('SUCCEEDED');
    const rExec = sent.find((r) => r.operation.operationId === 'restore' && r.headers['X-DS-Mode'] === 'EXECUTE')!;
    expect(rExec.headers['X-DS-Plan']).toBe(rPlan.planId);
    expect(rExec.headers['X-DS-Confirm']).toBe('YES');
    expect(JSON.parse(rExec.bodyText || '{}')).toEqual({ sha256: bk.sha256, confirm: 'RESTORE' });

    const dPlan = await ds2Client.preview('deleteBackup', {
      pathParams: { backupId: bk.backupId },
      revision: bk.revision,
      body: { confirm: 'DELETE' },
    });
    const dOp = await executeDelete(ds2Client, bk, dPlan.planId);
    expect(dOp.state).toBe('SUCCEEDED');
    const dExec = sent.find((r) => r.operation.operationId === 'deleteBackup' && r.headers['X-DS-Mode'] === 'EXECUTE')!;
    expect(dExec.headers['If-Match']).toBe(`"${bk.revision}"`);
    expect(dExec.headers['X-DS-Plan']).toBe(dPlan.planId);
    expect(dExec.headers['X-DS-Confirm']).toBe('YES');
    expect(JSON.parse(dExec.bodyText || '{}')).toEqual({ confirm: 'DELETE' });
    expect((await ds2Client.invoke<{ items: DS2Backup[] }>('backups')).items.some((x) => x.backupId === bk.backupId)).toBe(false);
  });

  it('SettingsView warns and disables controls without calling /sim/v2 in console entry mode', async () => {
    const { sent } = recordingMock();
    const instanceStore = useInstanceStore();
    instanceStore.entryMode = 'console';
    instanceStore.offlineMock = false;
    const wrapper = mount(SettingsView, { global: { plugins: [Antd] } });
    await flushPromises();

    expect(wrapper.find('[data-testid="settings-control-plane-missing"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="backup-create"]').attributes('disabled')).toBeDefined();
    expect(wrapper.find('[data-testid="backup-name"]').attributes('disabled')).toBeDefined();
    expect(sent).toHaveLength(0);
  });

  it('SettingsView loads config, creates backup on success, warns on blank, and shows error without fake defaults on failure', async () => {
    recordingMock();
    const okSpy = vi.spyOn(message, 'success').mockImplementation(() => (() => {}) as any);
    const errSpy = vi.spyOn(message, 'error').mockImplementation(() => (() => {}) as any);
    const warnSpy = vi.spyOn(message, 'warning').mockImplementation(() => (() => {}) as any);
    const instanceStore = useInstanceStore();
    instanceStore.entryMode = 'v2';

    const wrapper = mount(SettingsView, { global: { plugins: [Antd] } });
    await flushPromises();
    expect(wrapper.find('[data-testid="settings-control-plane-missing"]').exists()).toBe(false);
    expect(wrapper.text()).toContain('saved v1 / active v1');

    // Blank name warns and does not send backup.
    await wrapper.find('[data-testid="backup-create"]').trigger('click');
    await flushPromises();
    expect(warnSpy).toHaveBeenCalledWith('请输入备份名称');

    // Valid name succeeds and refreshes list.
    await wrapper.find('[data-testid="backup-name"]').setValue('Skydive测试备份');
    await wrapper.find('[data-testid="backup-create"]').trigger('click');
    await flushPromises();
    expect(okSpy).toHaveBeenCalledWith(expect.stringContaining('Skydive测试备份'));
    expect(wrapper.text()).toContain('Skydive测试备份');

    // Failure feedback: bare 404 shows load error alerts and no fake defaults.
    ds2Client.setTransport(async () => ({ status: 404, headers: {}, json: { error: 'NOT_FOUND' } }));
    const failing = mount(SettingsView, { global: { plugins: [Antd] } });
    await flushPromises();
    expect(failing.find('[data-testid="settings-load-error"]').exists()).toBe(true);
    expect(failing.find('[data-testid="backups-load-error"]').exists()).toBe(true);
    expect(failing.text()).not.toContain('saved v1 / active v1');

    // Create failure surfaces error message without claiming success.
    await failing.find('[data-testid="backup-name"]').setValue('失败备份');
    await failing.find('[data-testid="backup-create"]').trigger('click');
    await flushPromises();
    expect(errSpy).toHaveBeenCalledWith(expect.stringContaining('未挂载 DS2 控制接口'));
  });

  it('SettingsView shows 412 changes after immediate save, preserves draft on reload, and supports explicit discard', async () => {
    recordingMock();
    vi.spyOn(message, 'success').mockImplementation(() => (() => {}) as any);
    vi.spyOn(message, 'error').mockImplementation(() => (() => {}) as any);
    const instanceStore = useInstanceStore();
    instanceStore.entryMode = 'v2';

    const wrapper = mount(SettingsView, { global: { plugins: [Antd] }, attachTo: document.body });
    await flushPromises();
    expect(wrapper.text()).toContain('saved v1 / active v1');

    // Concurrent writer saves v2 with apply=NOW so active == saved on the server.
    const initial = await ds2Client.invoke<DS2SettingsState>('settings');
    await saveSettings(
      ds2Client,
      initial,
      { ...formFromConfig(initial.saved as Record<string, any>)!, logDays: 14 },
      'NOW',
    );
    const latest = await ds2Client.invoke<DS2SettingsState>('settings');
    expect(latest.revision).toBe(2);
    expect(latest.activeRevision).toBe(2);

    // User edits stale v1 draft (logDays=21) and submits -> 412 with saved-vs-candidate diff.
    const logInput = wrapper.find<HTMLInputElement>('[data-testid="settings-log-days"]');
    await logInput.setValue('21');
    await logInput.trigger('input');
    await logInput.trigger('change');
    await logInput.trigger('blur');
    await wrapper.find('[data-testid="settings-save-btn"]').trigger('click');
    await flushPromises();
    await new Promise((r) => setTimeout(r, 150));
    await flushPromises();

    const diffText = document.body.querySelector('[data-testid="revision-conflict-diff"]')?.textContent || '';
    expect(diffText).toContain('/logDays');
    expect(diffText).toContain('14');
    expect(diffText).toContain('21');

    // Clicking reload syncs revision v2 while keeping the user's draft (21).
    const reloadBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('.ant-modal-wrap .ant-modal-footer button')).find(
      (b) => b.textContent?.includes('读取最新配置并保留当前草稿'),
    );
    expect(reloadBtn).toBeDefined();
    reloadBtn!.click();
    await flushPromises();

    expect(wrapper.text()).toContain('saved v2 / active v2');
    expect(wrapper.find('[data-testid="settings-conflict-notice"]').text()).toContain('v2');
    expect((logInput.element as HTMLInputElement).value).toBe('21');

    // Explicit discard reloads server saved value (14) and clears the notice.
    await wrapper.find('[data-testid="settings-discard-draft"]').trigger('click');
    await flushPromises();
    expect((logInput.element as HTMLInputElement).value).toBe('14');
    expect(wrapper.find('[data-testid="settings-conflict-notice"]').exists()).toBe(false);

    // Advance server to v3 (logDays=30), hit 412 again, reload preserving draft (25), then resubmit cleanly -> v4=25.
    await saveSettings(
      ds2Client,
      latest,
      { ...formFromConfig(latest.saved as Record<string, any>)!, logDays: 30 },
      'NOW',
    );
    await logInput.setValue('25');
    await logInput.trigger('input');
    await logInput.trigger('blur');
    await wrapper.find('[data-testid="settings-save-btn"]').trigger('click');
    await flushPromises();
    const reloadBtn2 = Array.from(document.body.querySelectorAll<HTMLButtonElement>('.ant-modal-wrap .ant-modal-footer button')).find(
      (b) => b.textContent?.includes('读取最新配置并保留当前草稿'),
    );
    reloadBtn2!.click();
    await flushPromises();
    expect((logInput.element as HTMLInputElement).value).toBe('25');
    await wrapper.find('[data-testid="settings-save-btn"]').trigger('click');
    await flushPromises();
    // Wait for async operation polling timer if needed.
    await new Promise((r) => setTimeout(r, 150));
    await flushPromises();

    const finalState = await ds2Client.invoke<DS2SettingsState>('settings');
    expect(finalState.revision).toBe(4);
    expect((finalState.saved as any).logDays).toBe(25);
    expect(wrapper.find('[data-testid="settings-conflict-notice"]').exists()).toBe(false);
    wrapper.unmount();
  });

  it('SettingsView opens RevisionConflictModal on 412 from applySettings', async () => {
    recordingMock();
    const instanceStore = useInstanceStore();
    instanceStore.entryMode = 'v2';
    const initial = await ds2Client.invoke<DS2SettingsState>('settings');
    await saveSettings(
      ds2Client,
      initial,
      { ...formFromConfig(initial.saved as Record<string, any>)!, logDays: 14 },
      'LATER',
    );
    const wrapper = mount(SettingsView, { global: { plugins: [Antd] }, attachTo: document.body });
    await flushPromises();
    expect(wrapper.text()).toContain('saved v2 / active v1');

    // Concurrent writer applies v2 -> server advances to v3 ACTIVE.
    const pending = await ds2Client.invoke<DS2SettingsState>('settings');
    await applyPendingSettings(ds2Client, pending, 'APPLY');

    const applyBtn = wrapper.findAll('button').find((b) => b.text().includes('立即应用'));
    expect(applyBtn).toBeDefined();
    await applyBtn!.trigger('click');
    await flushPromises();

    expect(document.body.querySelector('.ant-modal-wrap')?.textContent).toContain('v3');
    wrapper.unmount();
  });
});

describe('settings network advertisement', () => {
  beforeEach(() => setActivePinia(createPinia()));
  afterEach(() => {
    ds2Client.setTransport(null);
    vi.restoreAllMocks();
  });

  it('loads, edits and clears the nested advertisedIp without changing the bind address or unrelated fields', async () => {
    const { sent } = recordingMock();
    const initial = await ds2Client.invoke<DS2SettingsState>('settings');
    const saved = { ...initial.saved, network: { mode: 'SHARED_IP', bindIp: '127.0.0.1', advertisedIp: '127.0.0.2', sipPort: 3333 } };
    const form = formFromConfig(saved)!;
    expect(form.advertisedIp).toBe('127.0.0.2');
    await saveSettings(ds2Client, { ...initial, saved }, { ...form, advertisedIp: ' 127.0.0.3 ' }, 'LATER');
    const pending = await ds2Client.invoke<DS2SettingsState>('settings');
    expect(pending.saved).toEqual({ ...saved, network: { ...saved.network, advertisedIp: '127.0.0.3' } });
    expect(pending.active).toEqual(initial.active);
    const writes = sent.filter(r => r.operation.operationId === 'configureSettings');
    expect(writes.map(r => r.headers['X-DS-Mode'])).toEqual(['PREVIEW', 'EXECUTE']);
    expect(writes[0].bodyText).toBe(writes[1].bodyText);
    await saveSettings(ds2Client, pending, { ...form, advertisedIp: '' }, 'NOW');
    const current = await ds2Client.invoke<DS2SettingsState>('settings');
    expect(current.active.network).toEqual({ mode: 'SHARED_IP', bindIp: '127.0.0.1', sipPort: 3333 });
    expect(saved.network.advertisedIp).toBe('127.0.0.2');
  });

  it.each(['0.0.0.0', '256.0.0.1', 'bad'])('rejects %s before preview', async advertisedIp => {
    const { sent } = recordingMock();
    const state = await ds2Client.invoke<DS2SettingsState>('settings');
    await expect(saveSettings(ds2Client, state, { ...formFromConfig(state.saved)!, advertisedIp }, 'NOW'))
      .rejects.toThrow(/通告/);
    expect(sent.some(r => r.operation.isWrite)).toBe(false);
  });

  it('makes the advertised address editable in Settings and displays the saved value after refresh', async () => {
    const { sent } = recordingMock();
    vi.spyOn(message, 'success').mockImplementation(() => (() => {}) as never);
    const view = mount(SettingsView, { global: { plugins: [Antd] } });
    try {
      await flushPromises();
      const input = '[data-testid="settings-advertised-ip"] input';
      expect(view.find(input).exists()).toBe(true);
      await view.get(input).setValue('127.0.0.6');
      await view.get('[data-testid="settings-save-btn"]').trigger('click');
      await flushPromises();
      const writes = sent.filter(r => r.operation.operationId === 'configureSettings');
      expect(writes.map(r => JSON.parse(r.bodyText!).config.network.advertisedIp)).toEqual(['127.0.0.6', '127.0.0.6']);
      expect((view.get(input).element as HTMLInputElement).value).toBe('127.0.0.6');
    } finally { view.unmount(); }
  });
});
