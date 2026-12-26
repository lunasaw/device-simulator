<script setup lang="ts">
import { Archive, Check, RotateCcw, Save, Trash2 } from 'lucide-vue-next';
import { computed, onMounted, reactive, ref } from 'vue';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import { DS2ApiError } from '@/api/client';
import type { DS2Backup, DS2Change, DS2ListResponse, DS2Plan, DS2SettingsState } from '@/api/types';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import RevisionConflictModal from '@/components/RevisionConflictModal.vue';
import { useInstanceStore } from '@/stores/instance';
import {
  BACKUP_NAME_MAX,
  applyPendingSettings,
  createBackup,
  deleteBody,
  describeError,
  executeDelete,
  executeRestore,
  formFromConfig,
  restoreBody,
  saveSettings,
  validateBackupName,
  type SettingsForm,
} from './settingsContract';

const instanceStore = useInstanceStore();

const loading = ref(false);
const saving = ref(false);
const creatingBackup = ref(false);
const state = ref<DS2SettingsState | null>(null);
const settingsError = ref<string | null>(null);
const backups = ref<DS2Backup[]>([]);
const backupsError = ref<string | null>(null);
const backupName = ref('');
const backupNameError = ref<string | null>(null);
const applyMode = ref<'NOW' | 'LATER'>('NOW');

// Empty until the server's saved config is loaded; never show placeholder values as if they were the real config.
const form = reactive<SettingsForm>({
  networkMode: '',
  bindIp: '',
  portFirst: 0,
  portLast: 0,
  gbVersion: '',
  mediaMode: '',
  maxDevices: 0,
  maxSessions: 0,
  maxConcurrent: 0,
  reportDays: 0,
  logLevel: '',
  logDays: 0,
  scenesDir: '',
  nativeFixturePasswordFile: '',
});
const formLoaded = ref(false);

/** Console entry without /sim/v2 mounted: settings and backups cannot be read or written at all. */
const controlPlaneMissing = computed(() => instanceStore.entryMode === 'console' && !instanceStore.offlineMock);
const writable = computed(() => !controlPlaneMissing.value && !loading.value);

const conflictOpen = ref(false);
const conflictRev = ref<number | undefined>();
const conflictChanges = ref<DS2Change[]>([]);
const conflictDiff = ref<Array<{ field: string; before?: unknown; after?: unknown }>>([]);
const conflictNotice = ref('');
const preserveDraftOnce = ref(false);

const planOpen = ref(false);
const planTitle = ref('');
const planObj = ref<DS2Plan | null>(null);
const planConfirmWord = ref<'DELETE' | 'RESTORE' | ''>('');
const planExec = ref<(() => Promise<void>) | null>(null);
const planLoading = ref(false);

function showConflict(e: DS2ApiError) {
  conflictRev.value = e.currentRevision;
  conflictChanges.value = e.changes || [];
  conflictDiff.value = e.diff || [];
  conflictOpen.value = true;
}

async function loadSettings() {
  const preserveDraft = preserveDraftOnce.value;
  preserveDraftOnce.value = false;
  try {
    const st = await ds2Api.settings<DS2SettingsState>();
    const next = formFromConfig(st.saved as Record<string, any>);
    if (!next) throw new Error('服务返回的系统设置缺少 saved 配置');
    state.value = st;
    if (preserveDraft) {
      conflictNotice.value = `已同步最新版本 v${st.revision}，你的本地草稿已保留；核对后可重新提交，或放弃草稿重新载入。`;
    } else {
      Object.assign(form, next);
      conflictNotice.value = '';
    }
    formLoaded.value = true;
    settingsError.value = null;
  } catch (e) {
    if (preserveDraft) {
      // Keep the user's draft and prior baseline visible when syncing the latest revision fails.
      settingsError.value = describeError(e, '同步最新系统设置失败');
      return;
    }
    state.value = null;
    formLoaded.value = false;
    settingsError.value = describeError(e, '读取系统设置失败');
  }
}

async function handleConflictReload() {
  conflictOpen.value = false;
  preserveDraftOnce.value = true;
  await loadSettings();
}

async function handleDiscardDraft() {
  preserveDraftOnce.value = false;
  await loadSettings();
}

async function loadBackups() {
  try {
    const bk = await ds2Api.backups<DS2ListResponse<DS2Backup>>();
    backups.value = bk.items || [];
    backupsError.value = null;
  } catch (e) {
    backups.value = [];
    backupsError.value = describeError(e, '读取备份列表失败');
  }
}

async function loadAll() {
  if (controlPlaneMissing.value) {
    state.value = null;
    formLoaded.value = false;
    backups.value = [];
    settingsError.value = null;
    backupsError.value = null;
    return;
  }
  loading.value = true;
  try {
    await Promise.all([loadSettings(), loadBackups()]);
  } finally {
    loading.value = false;
  }
}

onMounted(loadAll);

async function handleSaveSettings() {
  if (!state.value || !formLoaded.value) return;
  saving.value = true;
  try {
    await saveSettings(ds2Client, state.value, { ...form }, applyMode.value);
    message.success(applyMode.value === 'LATER' ? '设置已保存为待生效（运行中配置未变）' : '系统设置已保存并生效');
    await loadAll();
  } catch (e) {
    if (e instanceof DS2ApiError && e.isRevisionConflict) {
      showConflict(e);
    } else {
      message.error(describeError(e, '保存设置失败'));
    }
  } finally {
    saving.value = false;
  }
}

async function handlePendingSettings(action: 'APPLY' | 'DISCARD') {
  if (!state.value) return;
  try {
    await applyPendingSettings(ds2Client, state.value, action);
    message.success(action === 'APPLY' ? '待生效设置已应用' : '已放弃待生效修改，恢复运行中配置');
    await loadAll();
  } catch (e) {
    if (e instanceof DS2ApiError && e.isRevisionConflict) {
      showConflict(e);
    } else {
      message.error(describeError(e, '处理待生效设置失败'));
    }
  }
}

async function handleCreateBackup() {
  backupNameError.value = validateBackupName(backupName.value);
  if (backupNameError.value) {
    message.warning(backupNameError.value);
    return;
  }
  if (creatingBackup.value) return;
  creatingBackup.value = true;
  try {
    const name = backupName.value.trim();
    await createBackup(ds2Client, name);
    backupName.value = '';
    message.success(`实例级本地备份「${name}」已创建（不含口令与会话）`);
    await loadBackups();
  } catch (e) {
    message.error(describeError(e, '创建备份失败'));
  } finally {
    creatingBackup.value = false;
  }
}

async function requestRestoreBackup(bk: DS2Backup) {
  try {
    const plan = await ds2Client.preview('restore', {
      pathParams: { backupId: bk.backupId },
      body: restoreBody(bk),
    });
    planTitle.value = `覆盖恢复实例备份「${bk.name}」`;
    planObj.value = plan;
    planConfirmWord.value = 'RESTORE';
    planExec.value = async () => {
      await executeRestore(ds2Client, bk, plan.planId);
      message.success('实例备份已原子恢复（仅恢复配置，未复活旧会话）');
      await loadAll();
    };
    planOpen.value = true;
  } catch (e) {
    message.error(describeError(e, '预览恢复影响失败'));
  }
}

async function requestDeleteBackup(bk: DS2Backup) {
  try {
    const plan = await ds2Client.preview('deleteBackup', {
      pathParams: { backupId: bk.backupId },
      revision: bk.revision,
      body: deleteBody(),
    });
    planTitle.value = `删除备份「${bk.name}」`;
    planObj.value = plan;
    planConfirmWord.value = 'DELETE';
    planExec.value = async () => {
      await executeDelete(ds2Client, bk, plan.planId);
      message.success('备份已删除');
      await loadBackups();
    };
    planOpen.value = true;
  } catch (e) {
    message.error(describeError(e, '预览删除影响失败'));
  }
}

async function executePlan() {
  if (!planExec.value) return;
  planLoading.value = true;
  try {
    await planExec.value();
    planOpen.value = false;
  } catch (e) {
    message.error(describeError(e, '执行失败'));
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
      v-if="controlPlaneMissing"
      data-testid="settings-control-plane-missing"
      type="error"
      show-icon
      message="当前服务未启用 DS2 控制面，无法读取或修改系统设置与备份"
      description="本页面由统一控制台入口提供，/sim/v2 接口未挂载（启动时未设置 DS_V2_ENABLED=1）。请服务负责人以 DS_V2_ENABLED=1 重启后刷新页面。"
    />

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
        <a-alert
          v-if="settingsError"
          data-testid="settings-load-error"
          type="error"
          show-icon
          message="未能读取系统设置，以下表单不可用"
          :description="settingsError"
        >
          <template #action>
            <a-button size="small" @click="loadAll">重试</a-button>
          </template>
        </a-alert>
        <a-alert
          v-if="conflictNotice"
          data-testid="settings-conflict-notice"
          type="info"
          show-icon
          :message="conflictNotice"
        >
          <template #action>
            <a-button size="small" data-testid="settings-discard-draft" @click="handleDiscardDraft">
              放弃草稿并重新载入
            </a-button>
          </template>
        </a-alert>
        <a-form v-if="formLoaded" layout="vertical" :disabled="!writable">
          <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <a-form-item :label="`绑定地址（网络模式 ${form.networkMode}）`">
              <a-input v-model:value="form.bindIp" class="ds-mono" />
              <div class="ds-caption mt-1">
                默认 127.0.0.1；作为未显式指定 bindIp 的本地测试端和新建设备的默认监听地址。使用本机局域网 IP（或可选 0.0.0.0 仅作监听）需启动配置开启 v2.allowPrivate=true；立即生效会重绑继承该默认值的运行中 SIP 测试端。
              </div>
            </a-form-item>
            <a-form-item label="GB/T 28181 默认版本">
              <a-select v-model:value="form.gbVersion">
                <a-select-option value="2016">2016</a-select-option>
                <a-select-option value="2022">2022</a-select-option>
                <a-select-option value="2011">2011</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="端口范围起始">
              <a-input-number v-model:value="form.portFirst" :min="1" :max="65535" class="w-full ds-mono" />
            </a-form-item>
            <a-form-item label="端口范围结束">
              <a-input-number v-model:value="form.portLast" :min="1" :max="65535" class="w-full ds-mono" />
            </a-form-item>
            <a-form-item label="默认媒体模式">
              <a-select v-model:value="form.mediaMode">
                <a-select-option value="ON_DEMAND">按需出流</a-select-option>
                <a-select-option value="CONTINUOUS">连续时间轴</a-select-option>
                <a-select-option value="SIGNAL_ONLY">仅信令（不分配媒体）</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="日志级别">
              <a-select v-model:value="form.logLevel">
                <a-select-option value="ERROR">ERROR</a-select-option>
                <a-select-option value="WARN">WARN</a-select-option>
                <a-select-option value="INFO">INFO</a-select-option>
                <a-select-option value="DEBUG">DEBUG</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="设备上限">
              <a-input-number v-model:value="form.maxDevices" :min="1" class="w-full" />
            </a-form-item>
            <a-form-item label="媒体会话上限">
              <a-input-number v-model:value="form.maxSessions" :min="1" class="w-full" />
            </a-form-item>
            <a-form-item label="并发操作上限">
              <a-input-number v-model:value="form.maxConcurrent" :min="1" class="w-full" />
            </a-form-item>
            <a-form-item label="本地报告留存天数（收藏免清理）">
              <a-input-number v-model:value="form.reportDays" :min="1" class="w-full" />
            </a-form-item>
            <a-form-item label="日志留存天数">
              <a-input-number v-model:value="form.logDays" data-testid="settings-log-days" :min="1" class="w-full" />
            </a-form-item>
            <a-form-item label="场景存储目录（scenesDir）" class="sm:col-span-2">
              <a-input
                v-model:value="form.scenesDir"
                data-testid="settings-scenes-dir"
                class="ds-mono"
                placeholder="例如 ~/tmp/device-simulator/scenes（留空使用默认目录）"
              />
              <div class="ds-caption mt-1">
                默认场景已随应用打包在 src/main/resources/v2/default-scene.json 中；切换目录前请先停止运行中的场景，目标目录为空时会自动迁入现有场景。支持 ~/ 展开与绝对路径。
              </div>
            </a-form-item>
            <a-form-item label="原生压测口令文件路径（nativeFixturePasswordFile）" class="sm:col-span-2">
              <a-input
                v-model:value="form.nativeFixturePasswordFile"
                data-testid="settings-fixture-password-file"
                class="ds-mono"
                placeholder="例如 ~/tmp/device-simulator/fixture.pass（替代 DS_NATIVE_FIXTURE_PASSWORD_FILE）"
              />
              <div class="ds-caption mt-1">
                仅保存本地口令文件路径，不保存明文口令。留空时回退至启动环境变量 DS_NATIVE_FIXTURE_PASSWORD_FILE。支持 ~/ 展开与绝对路径。
              </div>
            </a-form-item>
          </div>

          <div class="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[var(--ds-border)]">
            <a-radio-group v-model:value="applyMode">
              <a-radio value="NOW">保存并立即生效</a-radio>
              <a-radio value="LATER">仅保存，稍后应用</a-radio>
            </a-radio-group>
            <a-button type="primary" data-testid="settings-save-btn" :loading="saving" :disabled="!writable" @click="handleSaveSettings">
              <Save class="w-4 h-4 inline mr-1" />
              保存设置
            </a-button>
          </div>
        </a-form>
        <a-skeleton v-else-if="loading" active />
      </div>

      <div class="lg:col-span-5 ds-card p-4 space-y-3">
        <div class="ds-section-title">实例级本地备份与原子覆盖恢复</div>
        <p class="ds-caption m-0">
          备份仅打包 manifest / settings / templates / scenes / reports，不包含明文凭据或运行中会话，不提供按场景打包分享。
        </p>

        <div class="flex gap-2 items-start">
          <a-form-item
            class="flex-1 m-0"
            :validate-status="backupNameError ? 'error' : undefined"
            :help="backupNameError || undefined"
          >
            <a-input
              v-model:value="backupName"
              data-testid="backup-name"
              placeholder="备份名称（必填）"
              :maxlength="BACKUP_NAME_MAX"
              :disabled="!writable"
              @change="backupNameError = null"
            />
          </a-form-item>
          <a-button
            type="primary"
            data-testid="backup-create"
            :loading="creatingBackup"
            :disabled="!writable"
            @click="handleCreateBackup"
          >
            <Archive class="w-4 h-4 inline mr-1" />
            创建备份
          </a-button>
        </div>

        <a-alert
          v-if="backupsError"
          data-testid="backups-load-error"
          type="error"
          show-icon
          message="未能读取备份列表"
          :description="backupsError"
        />

        <a-list v-else-if="!controlPlaneMissing" :data-source="backups" size="small" :loading="loading">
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
      :changes="conflictChanges"
      :diff="conflictDiff"
      @reload="handleConflictReload"
    />
  </div>
</template>
