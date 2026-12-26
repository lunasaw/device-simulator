import Antd from 'ant-design-vue';
import { DOMWrapper, flushPromises, mount } from '@vue/test-utils';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import type { DS2Plan } from '@/api/types';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';

function basePlan(overrides: Partial<DS2Plan> = {}): DS2Plan {
  return {
    runId: 'run-1',
    planId: 'plan-1',
    expiresAt: '2026-12-26T10:00:00Z',
    executable: true,
    action: 'configureSettings',
    targets: [],
    sessions: [],
    changes: [],
    issues: [],
    warnings: [],
    requiresRestart: false,
    requiresConfirmation: false,
    ...overrides,
  };
}

describe('PlanConfirmModal caller compatibility & conflict rendering', () => {
  beforeEach(() => {
    document.body.innerHTML = '';
  });

  afterEach(() => {
    document.body.innerHTML = '';
  });

  it('supports Settings/Scenes/Devices callers without #details slot (warnings, changes, restart notice, confirmWord)', async () => {
    const emitted: Array<{ planId: string; confirm?: string }> = [];
    const wrapper = mount(PlanConfirmModal, {
      props: {
        open: true,
        title: '确认覆盖恢复',
        plan: basePlan({
          action: 'restore',
          requiresRestart: true,
          requiresConfirmation: true,
          warnings: ['覆盖恢复将停止全部活动场景与任务'],
          changes: [{ field: 'applyState', summary: '恢复到备份 bkp-001' }],
        }),
        confirmWord: 'RESTORE',
        onConfirm: (p: { planId: string; confirm?: string }) => emitted.push(p),
      },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await flushPromises();

    expect(document.body.textContent).toContain('此操作将中断受影响设备或协议会话并触发重启');
    expect(document.body.textContent).toContain('覆盖恢复将停止全部活动场景与任务');
    expect(document.body.textContent).toContain('恢复到备份 bkp-001');

    const okBtn = () =>
      Array.from(document.body.querySelectorAll('.ant-modal-footer button')).find((b) =>
        b.textContent?.includes('确认执行'),
      ) as HTMLButtonElement;
    expect(okBtn().disabled).toBe(true);

    const input = new DOMWrapper(document.body.querySelector('[data-testid="plan-confirm-input"]') as HTMLInputElement);
    await input.setValue('RESTORE');
    await flushPromises();
    expect(okBtn().disabled).toBe(false);

    okBtn().click();
    await flushPromises();
    expect(emitted).toEqual([{ planId: 'plan-1', confirm: 'RESTORE' }]);
    wrapper.unmount();
  });

  it('renders simple issues without code/changes cleanly (no stray colon or undefined)', async () => {
    const wrapper = mount(PlanConfirmModal, {
      props: {
        open: true,
        title: '删除设备',
        plan: basePlan({
          executable: false,
          issues: [{ field: '/deviceId', message: '设备仍有关联会话' }] as never,
        }),
      },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await flushPromises();

    const text = document.body.querySelector('[data-testid="plan-issues-list"]')?.textContent || '';
    expect(text).toContain('[/deviceId]：设备仍有关联会话');
    expect(text).not.toContain('undefined');
    wrapper.unmount();
  });

  it('disables OK even when confirmWord matches if executable is false, and renders conflict owner & value', async () => {
    const wrapper = mount(PlanConfirmModal, {
      props: {
        open: true,
        title: '确认启动压测任务',
        confirmWord: 'DELETE',
        plan: basePlan({
          action: 'startPressure',
          executable: false,
          issues: [
            {
              code: 'PRECONDITION',
              field: '/pressure/peerId',
              message: '本地测试端 P9 (P9) 当前状态为 STOPPED，尚未启动就绪',
            },
            {
              code: 'RESOURCE_CONFLICT',
              field: '/pressure/devices/generation/rule/startGbId',
              message: '固定身份冲突（gbId=34020000001320000109）：已由场景 S10 设备 D8 占用',
              changes: [
                {
                  path: '/allocations/0/identity/gbId',
                  after: '34020000001320000109',
                  owner: { kind: 'DEVICE', sceneId: 'S10', id: 'D8' },
                },
              ],
            },
          ] as never,
        }),
      },
      slots: {
        details: '<div data-testid="custom-details">slot-content</div>',
      },
      global: { plugins: [Antd] },
      attachTo: document.body,
    });
    await flushPromises();

    const input = new DOMWrapper(document.body.querySelector('[data-testid="plan-confirm-input"]') as HTMLInputElement);
    await input.setValue('DELETE');
    await flushPromises();

    const okBtn = Array.from(document.body.querySelectorAll('.ant-modal-footer button')).find((b) =>
      b.textContent?.includes('确认执行'),
    ) as HTMLButtonElement;
    expect(okBtn.disabled).toBe(true);

    const text = document.body.querySelector('[data-testid="plan-issues-list"]')?.textContent || '';
    expect(text).toContain('PRECONDITION');
    expect(text).toContain('[/pressure/peerId]');
    expect(text).toContain('RESOURCE_CONFLICT');
    expect(text).toContain('值: 34020000001320000109');
    expect(text).toContain('占用: DEVICE S10/D8');
    expect(document.body.querySelector('[data-testid="custom-details"]')?.textContent).toBe('slot-content');
    wrapper.unmount();
  });
});
