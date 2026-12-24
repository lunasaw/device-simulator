import { defineStore } from 'pinia';
import { ref } from 'vue';
import { ds2Api } from '@/api/ds2';
import type { DS2Device, DS2Group, DS2ListResponse, DS2Workspace } from '@/api/types';

export interface WorkbenchFilterState {
  keyword: string;
  groupId: string;
  protocol: string;
  statusFilter: 'ALL' | 'RUNNING' | 'STOPPED' | 'ALERT';
}

export const useWorkspaceStore = defineStore('workspace', () => {
  const workspace = ref<DS2Workspace | null>(null);
  const devices = ref<DS2Device[]>([]);
  const groups = ref<DS2Group[]>([]);
  const loading = ref(false);
  const error = ref<string | null>(null);

  // Preserved across navigating to Runtime Center for conflict lookup and returning (AC-70)
  const filtersByScene = ref<Record<string, WorkbenchFilterState>>({});

  function getFilters(sceneId: string): WorkbenchFilterState {
    if (!filtersByScene.value[sceneId]) {
      filtersByScene.value[sceneId] = {
        keyword: '',
        groupId: '',
        protocol: '',
        statusFilter: 'ALL',
      };
    }
    return filtersByScene.value[sceneId];
  }

  function resetFilters(sceneId: string): void {
    filtersByScene.value[sceneId] = {
      keyword: '',
      groupId: '',
      protocol: '',
      statusFilter: 'ALL',
    };
  }

  async function refresh(sceneId: string): Promise<void> {
    if (!sceneId) return;
    loading.value = true;
    error.value = null;
    try {
      const [ws, devRes, grpRes] = await Promise.all([
        ds2Api.workspace<DS2Workspace>({ pathParams: { sceneId } }),
        ds2Api.devices<DS2ListResponse<DS2Device>>({ pathParams: { sceneId } }),
        ds2Api.groups<DS2ListResponse<DS2Group>>({ pathParams: { sceneId } }).catch(() => ({ items: [] })),
      ]);
      workspace.value = ws;
      devices.value = devRes?.items || [];
      groups.value = grpRes?.items || [];
    } catch (e) {
      error.value = e instanceof Error ? e.message : '加载工作台状态失败';
    } finally {
      loading.value = false;
    }
  }

  return {
    workspace,
    devices,
    groups,
    loading,
    error,
    filtersByScene,
    getFilters,
    resetFilters,
    refresh,
  };
});
