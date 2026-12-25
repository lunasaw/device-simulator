<script setup lang="ts">
import { Archive, Check, RotateCcw, Save, Trash2 } from 'lucide-vue-next';
import { onMounted, reactive, ref } from 'vue';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2Backup, DS2ListResponse, DS2Plan, DS2SettingsState } from '@/api/types';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import RevisionConflictModal from '@/components/RevisionConflictModal.vue';

const loading = ref(false);
const saving = ref(false);
const state = ref<DS2SettingsState | null>(null);
const backups = ref<DS2Backup[]>([]);
const backupName = ref('');
const applyMode = ref<'NOW' | 'LATER'>('NOW');

const form = reactive({
  bindIp: '127.0.0.1',
  sipPortRange: '5060-5200',
  onvifPortRange: '8000-8200',
  mediaPortRange: '30000-31000',
  gbDefaultVersion: '2016',
  mediaMode: 'ON_DEMAND',
  maxScenes: 16,
  maxDevices: 128,
  maxEphemeralDevices: 512,
  reportRetentionDays: 30,
  logLevel: 'INFO',
});

const conflictOpen = ref(false);
const conflictRev = ref<number | undefined>();
const conflictDiff = ref<Array<{ field: string; before?: unknown; after?: unknown }>>([]);

const planOpen = ref(false);
const planTitle = ref('');
const planObj = ref<DS2Plan | null>(null);
const planConfirmWord = ref<'DELETE' | 'RESTORE' | ''>('');
const planExec = ref<(() => Promise<void>) | null>(null);
const planLoading = ref(false);

async function loadAll() {
  loading.value = true;
  try {
    const [st, bk] = await Promise.all([
      ds2Api.settings<DS2SettingsState>(),
      ds2Api.backups<DS2ListResponse<DS2Backup>>().catch(() => ({ items: [] })),
    ]);
    state.value = st;
    backups.value = bk.items || [];
    const src = (st.saved || st.active || {}) as Record<string, any>;
    form.bindIp = src.bindIp || '127.0.0.1';
    form.sipPortRange = src.portRanges?.sip || '5060-5200';
    form.onvifPortRange = src.portRanges?.onvif || '8000-8200';
    form.mediaPortRange = src.portRanges?.media || '30000-31000';
    form.gbDefaultVersion = src.gbDefaultVersion || '2016';
    form.mediaMode = src.mediaMode || 'ON_DEMAND';
    form.maxScenes = Number(src.maxScenes || 16);
    form.maxDevices = Number(src.maxDevices || 128);
    form.maxEphemeralDevices = Number(src.maxEphemeralDevices || 512);
    form.reportRetentionDays = Number(src.reportRetentionDays || 30);
    form.logLevel = src.logLevel || 'INFO';
  } finally {
    loading.value = false;
  }
}

onMounted(loadAll);

async function handleSaveSettings() {
  if (!state.value) return;
  saving.value = true;
  try {
    await ds2Client.executeAndWait('configureSettings', {
      revision: state.value.revision,
      body: {
        apply: applyMode.value,
        settings: {
          bindIp: form.bindIp,
          portRanges: {
            sip: form.sipPortRange,
            onvif: form.onvifPortRange,
            media: form.mediaPortRange,
          },
          gbDefaultVersion: form.gbDefaultVersion,
          mediaMode: form.mediaMode,
          maxScenes: form.maxScenes,
          maxDevices: form.maxDevices,
          maxEphemeralDevices: form.maxEphemeralDevices,
          reportRetentionDays: form.reportRetentionDays,
          logLevel: form.logLevel,
        },
      },
    });
    message.success(applyMode.value === 'LATER' ? '设置已保存为待生效（运行中配置未变）' : '系统设置已保存并生效');
    await loadAll();
  } catch (e) {
    if (e instanceof DS2ApiError && e.isRevisionConflict) {
      conflictRev.value = e.currentRevision;
      conflictDiff.value = e.diff || [];
      conflictOpen.value = true;
    } else {
      message.error(e instanceof Error ? e.message : '保存设置失败');
    }
  } finally {
    saving.value = false;
  }
}

async function handlePendingSettings(action: 'APPLY' | 'DISCARD') {
  if (!state.value) return;
  try {
    await ds2Client.executeAndWait('applySettings', {
      revision: state.value.revision,
      body: { revision: state.value.revision, action },
    });
    message.success(action === 'APPLY' ? '待生效设置已应用' : '已放弃待生效修改，恢复运行中配置');
    await loadAll();
  } catch (e) {
    message.error(e instanceof Error ? e.message : '处理待生效设置失败');
  }
}

async function handleCreateBackup() {
  try {
    await ds2Client.executeAndWait('backup', {
      body: { name: backupName.value.trim() || undefined },
    });
    backupName.value = '';
    message.success('实例级本地备份已创建（不含口令与会话）');
    await loadAll();
  } catch (e) {
    message.error(e instanceof Error ? e.message : '创建备份失败');
  }
}

async function requestRestoreBackup(bk: DS2Backup) {
  try {
    const plan = await ds2Client.preview('restore', {
      pathParams: { backupId: bk.backupId },
    });
    planTitle.value = `覆盖恢复实例备份「${bk.name}」`;
    planObj.value = plan;
    planConfirmWord.value = 'RESTORE';
    planExec.value = async () => {
      await ds2Client.executeAndWait('restore', {
        pathParams: { backupId: bk.backupId },
        planId: plan.planId,
        confirm: 'RESTORE',
      });
      message.success('实例备份已原子恢复（仅恢复配置，未复活旧会话）');
      await loadAll();
    };
    planOpen.value = true;
  } catch (e) {
    message.error(e instanceof Error ? e.message : '预览恢复影响失败');
  }
}

async function requestDeleteBackup(bk: DS2Backup) {
  try {
    const plan = await ds2Client.preview('deleteBackup', {
      pathParams: { backupId: bk.backupId },
    });
    planTitle.value = `删除备份「${bk.name}」`;
    planObj.value = plan;
    planConfirmWord.value = 'DELETE';
    planExec.value = async () => {
      await ds2Client.executeAndWait('deleteBackup', {
        pathParams: { backupId: bk.backupId },
        planId: plan.planId,
        confirm: 'DELETE',
      });
      message.success('备份已删除');
      await loadAll();
    };
    planOpen.value = true;
  } catch (e) {
    message.error(e instanceof Error ? e.message : '删除备份失败');
  }
}

async function executePlan() {
  if (!planExec.value) return;
  planLoading.value = true;
  try {
    await planExec.value();
    planOpen.value = false;
  } finally {
    planLoading.value = false;
  }
}
</script>

<template>
  <div class="space-y-4">
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="ds-page-title">系统设置</h1>
        <p class="ds-caption m-0 mt-0.5">
          实例默认值、端口范围、留存策略与本地原子备份恢复（区分已保存版本与运行生效版本）
        </p>
      </div>
      <div v-if="state" class="flex items-center gap-2 text-xs ds-mono">
        <a-tag :color="state.applyState === 'PENDING' ? 'orange' : 'green'" class="m-0">
          {{ state.applyState === 'PENDING' ? '存在待应用变更' : '运行配置已同步' }}
        </a-tag>
        <span>saved v{{ state.revision }} / active v{{ state.activeRevision }}</span>
      </div>
    </div>

    <a-alert
      v-if="state?.applyState === 'PENDING'"
      type="warning"
      show-icon
      message="存在已保存但尚未生效的系统设置（规则 08）"
      description="当前运行中的会话和端口仍沿用 active 配置，可选择立即应用或放弃待生效变更。"
    >
      <template #action>
        <div class="flex gap-2">
          <a-button size="small" type="primary" @click="handlePendingSettings('APPLY')">
            <Check class="w-3.5 h-3.5 inline mr-1" />
            立即应用
          </a-button>
          <a-button size="small" @click="handlePendingSettings('DISCARD')">
            <RotateCcw class="w-3.5 h-3.5 inline mr-1" />
            放弃待应用
          </a-button>
        </div>
      </template>
    </a-alert>

    <div class="grid grid-cols-1 lg:grid-cols-12 gap-4">
      <div class="lg:col-span-7 ds-card p-4 space-y-3">
        <div class="ds-section-title">网络、协议与容量默认值</div>
        <a-form layout="vertical" :disabled="loading">
          <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <a-form-item label="默认绑定地址">
              <a-input v-model:value="form.bindIp" />
            </a-form-item>
            <a-form-item label="GB/T 28181 默认版本">
              <a-select v-model:value="form.gbDefaultVersion">
                <a-select-option value="2016">2016</a-select-option>
                <a-select-option value="2022">2022</a-select-option>
                <a-select-option value="2011">2011</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="SIP 端口范围">
              <a-input v-model:value="form.sipPortRange" class="ds-mono" />
            </a-form-item>
            <a-form-item label="ONVIF 端口范围">
              <a-input v-model:value="form.onvifPortRange" class="ds-mono" />
            </a-form-item>
            <a-form-item label="媒体 RTP 端口范围">
              <a-input v-model:value="form.mediaPortRange" class="ds-mono" />
            </a-form-item>
            <a-form-item label="默认媒体模式">
              <a-select v-model:value="form.mediaMode">
                <a-select-option value="ON_DEMAND">按需出流</a-select-option>
                <a-select-option value="CONTINUOUS">连续时间轴</a-select-option>
                <a-select-option value="SIGNAL_ONLY">仅信令（不分配媒体）</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="单实例场景上限">
              <a-input-number v-model:value="form.maxScenes" :min="1" :max="64" class="w-full" />
            </a-form-item>
            <a-form-item label="日常设备上限">
              <a-input-number v-model:value="form.maxDevices" :min="1" :max="2048" class="w-full" />
            </a-form-item>
            <a-form-item label="压测临时设备上限">
              <a-input-number v-model:value="form.maxEphemeralDevices" :min="1" :max="50000" class="w-full" />
            </a-form-item>
            <a-form-item label="本地报告留存天数（收藏免清理）">
              <a-input-number v-model:value="form.reportRetentionDays" :min="1" :max="365" class="w-full" />
            </a-form-item>
          </div>

          <div class="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[var(--ds-border)]">
            <a-radio-group v-model:value="applyMode">
              <a-radio value="NOW">保存并立即生效</a-radio>
              <a-radio value="LATER">仅保存，稍后应用</a-radio>
            </a-radio-group>
            <a-button type="primary" :loading="saving" @click="handleSaveSettings">
              <Save class="w-4 h-4 inline mr-1" />
              保存设置
            </a-button>
          </div>
        </a-form>
      </div>

      <div class="lg:col-span-5 ds-card p-4 space-y-3">
        <div class="ds-section-title">实例级本地备份与原子覆盖恢复</div>
        <p class="ds-caption m-0">
          备份仅打包 manifest / settings / templates / scenes / reports，不包含明文凭据或运行中会话，不提供按场景打包分享。
        </p>

        <div class="flex gap-2">
          <a-input v-model:value="backupName" placeholder="备份备注名（可选）" />
          <a-button type="primary" @click="handleCreateBackup">
            <Archive class="w-4 h-4 inline mr-1" />
            创建备份
          </a-button>
        </div>

        <a-list :data-source="backups" size="small">
          <template #renderItem="{ item }">
            <a-list-item>
              <template #actions>
                <a-button size="small" type="link" @click="requestRestoreBackup(item)">覆盖恢复</a-button>
                <a-button size="small" type="text" danger @click="requestDeleteBackup(item)">
                  <Trash2 class="w-3.5 h-3.5" />
                </a-button>
              </template>
              <a-list-item-meta :title="item.name">
                <template #description>
                  <div class="text-xs ds-mono">
                    {{ item.backupId }} · {{ Math.round((item.sizeBytes || 0) / 1024) }} KB · SHA {{ (item.sha256 || '').slice(0, 10) }}
                  </div>
                </template>
              </a-list-item-meta>
            </a-list-item>
          </template>
        </a-list>
      </div>
    </div>

    <PlanConfirmModal
      v-model:open="planOpen"
      :title="planTitle"
      :plan="planObj"
      :confirm-word="planConfirmWord"
      :loading="planLoading"
      @confirm="executePlan"
    />

    <RevisionConflictModal
      v-model:open="conflictOpen"
      :current-revision="conflictRev"
      :diff="conflictDiff"
      @reload="
        () => {
          conflictOpen = false;
          loadAll();
        }
      "
    />
  </div>
</template>
