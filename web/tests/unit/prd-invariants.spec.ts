import Antd from 'ant-design-vue';
import { mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it } from 'vitest';
import PreviewPlayer from '@/components/PreviewPlayer.vue';
import { createOfflineMockTransport } from '@/api/mock-transport';
import { ds2Client } from '@/api/ds2';
import { useSceneStore } from '@/stores/scene';
import { useWorkspaceStore } from '@/stores/workspace';
import { useLabStore } from '@/stores/lab';

describe('PRD behavioral invariants & Review Focus', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(mock.transport);
  });

  it('PreviewPlayer strictly separates RECEIVER UNCONFIRMED/TIMEOUT from LOCAL source video', () => {
    const unconfirmed = mount(PreviewPlayer, {
      props: {
        sceneId: 'scene-default',
        deviceId: 'dev-ipc-001',
        channelId: 'ch-1',
        mode: 'RECEIVER',
        receiverState: 'UNCONFIRMED',
      },
      global: { plugins: [Antd] },
    });
    expect(unconfirmed.text()).toContain('接收端结果未确认');
    expect(unconfirmed.text()).not.toContain('内置动态测试素材');

    const timeout = mount(PreviewPlayer, {
      props: {
        sceneId: 'scene-default',
        deviceId: 'dev-ipc-001',
        channelId: 'ch-1',
        mode: 'RECEIVER',
        receiverState: 'TIMEOUT',
      },
      global: { plugins: [Antd] },
    });
    expect(timeout.text()).toContain('首包超时');
    expect(timeout.text()).not.toContain('内置动态测试素材');
  });

  it('WorkspaceStore preserves per-scene filter state across cross-scene Runtime lookups (AC-70)', () => {
    const ws = useWorkspaceStore();
    const fA = ws.getFilters('scene-default');
    fA.keyword = 'IPC-001';
    fA.statusFilter = 'ALERT';

    const fB = ws.getFilters('scene-cascade');
    expect(fB.keyword).toBe('');
    expect(ws.getFilters('scene-default').keyword).toBe('IPC-001');
    expect(ws.getFilters('scene-default').statusFilter).toBe('ALERT');
  });

  it('LabStore reuses an existing tab for identical scene/protocol/pair/channel and isolates different channels (AC-41)', async () => {
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes();
    const labStore = useLabStore();
    const first = await labStore.openOrReuseLab('scene-default', 'view-1', {
      protocol: 'GB28181',
      initiator: { kind: 'DEVICE', id: 'dev-ipc-001', sceneId: 'scene-default' },
      responder: { kind: 'PEER', id: 'peer-gb-upper-local', sceneId: 'scene-default' },
      channelId: 'ch-01',
    });
    const second = await labStore.openOrReuseLab('scene-default', 'view-1', {
      protocol: 'GB28181',
      initiator: { kind: 'DEVICE', id: 'dev-ipc-001', sceneId: 'scene-default' },
      responder: { kind: 'PEER', id: 'peer-gb-upper-local', sceneId: 'scene-default' },
      channelId: 'ch-01',
    });
    expect(first?.lab.labId).toBe(second?.lab.labId);
    expect(labStore.tabs).toHaveLength(1);

    await labStore.openOrReuseLab('scene-default', 'view-1', {
      protocol: 'GB28181',
      initiator: { kind: 'DEVICE', id: 'dev-ipc-001', sceneId: 'scene-default' },
      responder: { kind: 'PEER', id: 'peer-gb-upper-local', sceneId: 'scene-default' },
      channelId: 'ch-02',
    });
    expect(labStore.tabs).toHaveLength(2);
  });
});
