<script setup lang="ts">
import {
  CheckCircle2,
  Download,
  Flame,
  GitCompare,
  Play,
  RefreshCw,
  RotateCcw,
  ShieldCheck,
  Star,
  StopCircle,
} from 'lucide-vue-next';
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ListResponse, DS2Operation, DS2Plan, DS2Receipt, DS2Report, DS2Task } from '@/api/types';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import PressureEvidence from './PressureEvidence.vue';
import LegacyBaselinePanel from '@/views/test-center/LegacyBaselinePanel.vue';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';
import {
  PRESSURE_PREVIEW_TIMEOUT_MS,
  describeTestCenterError,
  resolvePressureBlocker,
} from '@/views/test-center/pressureReadiness';
import {
  ACTION_LABELS,
  ROLE_LABELS,
  allowedLoadActions,
  allowedLoadModes,
  buildPressureInput,
  isListenerAddress,
  compatibleLowerPeers,
  compatibleTargetPeers,
  createDefaultPressureForm,
  normalizeDeviceOption,
  normalizeDeviceTemplateOption,
  normalizeGroupOption,
  normalizePeerOption,
  protocolForRole,
  resolvePressureFormIssue,
  syncLoadForRole,
  targetPeerRoleFor,
  type DeviceOption,
  type GroupOption,
  type PeerOption,
  type PressureRole,
  type TemplateOption,
} from '@/views/test-center/pressureRequest';

const route = useRoute();
const router = useRouter();
const instanceStore = useInstanceStore();
const sceneStore = useSceneStore();
const sceneId = computed(() => sceneStore.currentSceneId);

const activeTab = ref(String(route.query.tab || (instanceStore.entryMode === 'console' ? 'baseline' : 'pressure')));
const tasks = ref<DS2Task[]>([]);
const reports = ref<DS2Report[]>([]);
const loading = ref(false);
const tasksError = ref<string | null>(null);
const v2Unavailable = computed(() => instanceStore.entryMode === 'console' && !instanceStore.offlineMock);

// Metadata required by DS2StartPressureInput (peers / devices / groups / device templates)
const peers = ref<PeerOption[]>([]);
const sceneDevices = ref<DeviceOption[]>([]);
const sceneGroups = ref<GroupOption[]>([]);
const deviceTemplates = ref<TemplateOption[]>([]);
const metaLoading = ref(false);
const metaError = ref<string | null>(null);

// Page Decision 09 & 10: Default TEMPORARY + FIXED identity (strict OpenAPI DS2Pressure enum)
const pressureForm = reactive(createDefaultPressureForm());

const pressureProtocol = computed(() => protocolForRole(pressureForm.role));
const roleOptions: PressureRole[] = ['GB_DEVICE', 'GB_LOWER', 'GB_UPPER', 'ONVIF_CLIENT', 'ONVIF_DEVICE'];
const targetPeerOptions = computed(() => compatibleTargetPeers(pressureForm.role, peers.value));
const lowerPeerOptions = computed(() => compatibleLowerPeers(peers.value));
const loadModeOptions = computed(() => allowedLoadModes(pressureForm.role));
const loadActionOptions = computed(() => allowedLoadActions(pressureForm.role));
const neededPeerRole = computed(() => targetPeerRoleFor(pressureForm.role));

const compatForm = reactive({
  protocol: 'GB28181' as 'GB28181' | 'ONVIF',
  version: '2016',
});

const previewPlanOpen = ref(false);
const previewPlan = ref<DS2Plan | null>(null);
interface SavedPressure {
  recipeId: string;
  revision: number;
  name: string;
  recipe: { type: string; pressure: Record<string, unknown> };
}
const recipes = ref<SavedPressure[]>([]);
const recipeName = ref('');
const recipeError = ref('');
const savingRecipe = ref(false);
const pendingPressureBody = ref<{ pressure: Record<string, unknown> } | { recipeId: string; recipeRevision: number } | null>(null);
const previewPressure = ref<Record<string, unknown>>();
function describeTarget(spec?: Record<string, unknown>) {
  if (!spec) return '';
  const peer = peers.value.find((p) => p.peerId === spec.peerId);
  const load = spec.load as { mode: string; action?: string; durationSeconds: number; ratePerSecond?: number; concurrency?: number };
  const details = load.mode === 'PASSIVE' ? '被动观测' : [ACTION_LABELS[load.action || ''] || load.action,
    `${load.ratePerSecond} 台/秒`, `并发 ${load.concurrency}`].join(' · ');
  return [peer?.name, spec.peerId, peer?.source === 'EXTERNAL' ? '外部平台' : peer ? '本地测试端' : '目标待核对',
    spec.role, details, `${load.durationSeconds} 秒`].filter(Boolean).join(' · ');
}
const previewLoading = ref(false);
const previewing = ref(false);
const previewError = ref<string | null>(null);

function readinessInput(source?: 'TEMPORARY' | 'EXISTING') {
  const scene = sceneStore.currentScene;
  const knownDeviceCount =
    sceneId.value && !metaLoading.value && !metaError.value
      ? sceneDevices.value.length
      : scene && typeof scene.deviceCount === 'number'
        ? scene.deviceCount
        : null;
  return {
    entryMode: instanceStore.entryMode,
    offlineMock: instanceStore.offlineMock,
    instanceLoading: instanceStore.loading,
    instanceReady: !!instanceStore.instance,
    instanceError: instanceStore.error,
    sceneLoading: sceneStore.loading,
    sceneError: sceneStore.error,
    sceneId: sceneId.value,
    source,
    sceneDeviceCount: knownDeviceCount,
  };
}

/** Why the control plane / scene / device source cannot preview yet. */
const pressureBlocker = computed(() => resolvePressureBlocker(readinessInput(pressureForm.source)));
/** Form-level prerequisites required by DS2StartPressureInput (only checked once control plane & scene are ready). */
const pressureFormIssue = computed(() =>
  pressureBlocker.value
    ? null
    : resolvePressureFormIssue(pressureForm, {
        loading: metaLoading.value,
        error: metaError.value,
        peers: peers.value,
        devices: sceneDevices.value,
        groups: sceneGroups.value,
        templates: deviceTemplates.value,
      }),
);
const activePressureBlocker = computed(() => pressureBlocker.value || pressureFormIssue.value);
/** Service/scene readiness shared by other scene-scoped writes such as compatibility checks. */
const serviceBlocker = computed(() => resolvePressureBlocker(readinessInput()));

const previewAffectedList = computed<Array<Record<string, unknown>>>(() =>
  Array.isArray(previewPlan.value?.affected) ? (previewPlan.value!.affected as Array<Record<string, unknown>>) : [],
);
const previewAllocations = computed<Array<Record<string, unknown>>>(() =>
  Array.isArray(previewPlan.value?.allocations) ? previewPlan.value!.allocations! : [],
);

function syncSelections() {
  const validTargets = targetPeerOptions.value;
  if (!validTargets.some((p) => p.peerId === pressureForm.peerId)) {
    const requested = validTargets.find((p) => p.peerId === route.query.peerId);
    pressureForm.peerId = requested?.peerId || validTargets[0]?.peerId || '';
  }
  if (pressureForm.role === 'GB_LOWER') {
    const validLowers = lowerPeerOptions.value;
    if (!validLowers.some((p) => p.peerId === pressureForm.lowerId)) {
      pressureForm.lowerId = validLowers[0]?.peerId || '';
    }
  } else {
    pressureForm.lowerId = '';
  }
  if (!deviceTemplates.value.some((t) => t.templateId === pressureForm.templateId)) {
    const preferred =
      deviceTemplates.value.find((t) => t.templateId === 'ptz' || t.templateId === 'tpl-ptz') || deviceTemplates.value[0];
    pressureForm.templateId = preferred?.templateId || '';
  }
  pressureForm.selectedDeviceIds = pressureForm.selectedDeviceIds.filter((id) =>
    sceneDevices.value.some((d) => d.deviceId === id),
  );
  pressureForm.selectedGroupIds = pressureForm.selectedGroupIds.filter((id) =>
    sceneGroups.value.some((g) => g.groupId === id),
  );
}

watch(
  () => pressureForm.role,
  (role) => {
    if (role === 'GB_LOWER') pressureForm.source = 'EXISTING';
    if (role === 'ONVIF_DEVICE' && !pressureForm.passiveIp) {
      const host = window.location.hostname;
      pressureForm.passiveIp = isListenerAddress(host) ? host : '127.0.0.1';
    }
    const next = syncLoadForRole(role, pressureForm.loadMode, pressureForm.action);
    pressureForm.loadMode = next.loadMode;
    pressureForm.action = next.action;
    syncSelections();
  },
);

watch(
  () => pressureForm.loadMode,
  (mode) => {
    const next = syncLoadForRole(pressureForm.role, mode, pressureForm.action);
    if (next.action !== pressureForm.action) pressureForm.action = next.action;
  },
);

watch(
  () => ({
    ...pressureForm,
    selectedDeviceIds: [...pressureForm.selectedDeviceIds],
    selectedGroupIds: [...pressureForm.selectedGroupIds],
    profiles: [...pressureForm.profiles],
  }),
  () => {
    previewError.value = null;
    pendingPressureBody.value = null;
    previewPlan.value = null;
  },
);

const compareOpen = ref(false);
const compareResult = ref<Record<string, unknown> | null>(null);

let metaLoadSeq = 0;

async function loadMeta() {
  if (v2Unavailable.value) return;
  const sid = sceneId.value;
  const seq = ++metaLoadSeq;
  if (!sid) {
    peers.value = [];
    sceneDevices.value = [];
    sceneGroups.value = [];
    deviceTemplates.value = [];
    recipes.value = [];
    metaError.value = null;
    return;
  }
  metaLoading.value = true;
  metaError.value = null;
  try {
    const [pRes, dRes, gRes, tplRes, rules] = await Promise.allSettled([
      ds2Api.peers<DS2ListResponse<unknown>>({ pathParams: { sceneId: sid } }),
      ds2Api.devices<DS2ListResponse<unknown>>({ pathParams: { sceneId: sid } }),
      ds2Api.groups<DS2ListResponse<unknown>>({ pathParams: { sceneId: sid } }),
      ds2Api.templates<DS2ListResponse<unknown>>({ query: { type: 'DEVICE' } }),
      ds2Api.recipes<DS2ListResponse<SavedPressure>>({ pathParams: { sceneId: sid }, query: { limit: 100 } }),
    ]);
    if (seq !== metaLoadSeq || sid !== sceneId.value) return;
    recipes.value = rules.status === 'fulfilled'
      ? (rules.value?.items || []).filter((v) => v.recipe?.type === 'PRESSURE' && v.recipe.pressure) : [];
    recipeError.value = rules.status === 'rejected' ? describeTestCenterError(rules.reason, '读取压测配方失败') : '';
    peers.value =
      pRes.status === 'fulfilled'
        ? (pRes.value?.items || []).map(normalizePeerOption).filter((x): x is PeerOption => x !== null)
        : [];
    sceneDevices.value =
      dRes.status === 'fulfilled'
        ? (dRes.value?.items || []).map(normalizeDeviceOption).filter((x): x is DeviceOption => x !== null)
        : [];
    sceneGroups.value =
      gRes.status === 'fulfilled'
        ? (gRes.value?.items || []).map(normalizeGroupOption).filter((x): x is GroupOption => x !== null)
        : [];
    deviceTemplates.value =
      tplRes.status === 'fulfilled'
        ? (tplRes.value?.items || []).map(normalizeDeviceTemplateOption).filter((x): x is TemplateOption => x !== null)
        : [];
    const errors = [
      pRes.status === 'rejected' ? `测试端：${describeTestCenterError(pRes.reason, '读取失败')}` : '',
      dRes.status === 'rejected' ? `设备：${describeTestCenterError(dRes.reason, '读取失败')}` : '',
      gRes.status === 'rejected' ? `分组：${describeTestCenterError(gRes.reason, '读取失败')}` : '',
      tplRes.status === 'rejected' ? `模板：${describeTestCenterError(tplRes.reason, '读取失败')}` : '',
    ].filter(Boolean);
    metaError.value = errors.length ? errors.join('；') : null;
    syncSelections();
  } finally {
    if (seq === metaLoadSeq) metaLoading.value = false;
  }
}

const activeStates = new Set(['QUEUED', 'RUNNING', 'STOPPING', 'CLEANING']);
const pendingOperation = ref('');
const pressureBusy = computed(() => Boolean(pendingOperation.value) ||
  tasks.value.some((t) => t.type === 'PRESSURE' && activeStates.has(t.state)));
let refreshTimer: ReturnType<typeof setTimeout> | undefined;
let dataSeq = 0;
let disposed = false;

async function loadData(poll = false) {
  if (v2Unavailable.value || disposed) return;
  clearTimeout(refreshTimer);
  const seq = ++dataSeq;
  const sid = sceneId.value;
  const current = () => !disposed && seq === dataSeq && sid === sceneId.value;
  if (!poll) loading.value = true;
  try {
    const operationId = pendingOperation.value;
    if (operationId) {
      const op = await ds2Api.operation<DS2Operation>({ pathParams: { operationId } });
      if (!current()) return;
      if (!['ACCEPTED', 'RUNNING'].includes(op.state) || op.taskId) {
        pendingOperation.value = '';
        if (op.issue) previewError.value = op.issue.message || '压测执行异常';
      }
    }
    const page = await ds2Api.tasks<DS2ListResponse<DS2Task>>({ query: { sceneId: sid, limit: 100 } });
    if (!current()) return;
    tasks.value = page.items || [];
    tasksError.value = null;
    if (!poll || !pressureBusy.value) {
      const reportPage = await ds2Api.reports<DS2ListResponse<DS2Report>>({ query: { limit: 100 } });
      if (current()) reports.value = reportPage.items || [];
    }
  } catch (e) {
    if (current()) tasksError.value = describeTestCenterError(e, '读取任务或报告失败');
  } finally {
    if (current()) {
      loading.value = false;
      if (pressureBusy.value || tasksError.value) {
        refreshTimer = setTimeout(() => void loadData(true), tasksError.value ? 3500 : 1000);
      }
    }
  }
}

onUnmounted(() => {
  disposed = true;
  clearTimeout(refreshTimer);
});

function refreshAll() {
  loadData();
  loadMeta();
}

onMounted(refreshAll);
watch(sceneId, () => {
  pendingOperation.value = '';
  tasks.value = [];
  previewPlanOpen.value = false;
  previewPlan.value = null;
  pendingPressureBody.value = null;
  refreshAll();
});
watch(
  () => instanceStore.instance?.runId,
  (runId) => {
    if (runId && sceneId.value) refreshAll();
  },
);

function selectAllSceneDevices() {
  pressureForm.selectedDeviceIds = sceneDevices.value.map((d) => d.deviceId);
}

async function savePressureRecipe() {
  const sid = sceneId.value;
  if (!sid || !recipeName.value.trim() || activePressureBlocker.value || savingRecipe.value) return;
  savingRecipe.value = true;
  try {
    requireSuccess(await ds2Client.executeAndWait('saveRecipe', {
      pathParams: { sceneId: sid },
      body: { name: recipeName.value.trim(), recipe: { type: 'PRESSURE', ...buildPressureInput(pressureForm) } },
    }));
    if (sid === sceneId.value) {
      recipeName.value = '';
      await loadMeta();
      message.success('压测配方已保存');
    }
  } catch (e) {
    message.error(describeTestCenterError(e, '保存压测配方失败'));
  } finally {
    savingRecipe.value = false;
  }
}

async function handlePreviewPressure(saved?: SavedPressure) {
  previewError.value = null;
  const blocker = saved ? serviceBlocker.value : activePressureBlocker.value;
  if (blocker) {
    message.warning(blocker.title);
    return;
  }
  if (previewing.value) return;
  const sid = sceneId.value;
  const requestBody = saved
    ? { recipeId: saved.recipeId, recipeRevision: saved.revision }
    : buildPressureInput(pressureForm);
  previewing.value = true;
  const controller = new AbortController();
  let timedOut = false;
  const timer = setTimeout(() => {
    timedOut = true;
    controller.abort();
  }, PRESSURE_PREVIEW_TIMEOUT_MS);
  try {
    const plan = await ds2Client.preview('startPressure', {
      signal: controller.signal,
      pathParams: { sceneId: sceneId.value },
      body: requestBody,
    });
    if (sid !== sceneId.value) return;
    previewPressure.value = saved?.recipe.pressure ?? ('pressure' in requestBody ? requestBody.pressure : undefined);
    pendingPressureBody.value = requestBody;
    previewPlan.value = plan;
    previewPlanOpen.value = true;
  } catch (e) {
    pendingPressureBody.value = null;
    previewError.value = describeTestCenterError(e, '预览压测影响与身份冲突失败', timedOut);
    message.error('预览压测影响与身份冲突失败');
  } finally {
    clearTimeout(timer);
    previewing.value = false;
  }
}

async function handleConfirmPressure({ planId }: { planId: string }) {
  const requestBody = pendingPressureBody.value;
  if (!requestBody) {
    previewPlanOpen.value = false;
    previewError.value = '预览参数已变化或过期，请重新点击预览后再启动任务。';
    return;
  }
  previewLoading.value = true;
  previewError.value = null;
  try {
    const sid = sceneId.value;
    const receipt = await ds2Client.invoke<DS2Receipt>('startPressure', {
      pathParams: { sceneId: sid },
      mode: 'EXECUTE',
      waitForTerminal: false,
      planId,
      body: requestBody,
    });
    if (sid !== sceneId.value || disposed) return;
    pendingOperation.value = receipt.operationId;
    previewPlanOpen.value = false;
    pendingPressureBody.value = null;
    previewPlan.value = null;
    message.success('已受理压测请求，关闭页面后任务仍会运行');
    await loadData();
  } catch (e) {
    previewPlanOpen.value = false;
    previewError.value = describeTestCenterError(e, '启动压测失败');
    message.error('启动压测失败');
  } finally {
    previewLoading.value = false;
  }
}

function summarizePressure(p: Record<string, unknown> | undefined): string {
  if (!p) return '';
  const role = typeof p.role === 'string' ? p.role : '';
  const dev = p.devices && typeof p.devices === 'object' ? (p.devices as Record<string, unknown>) : null;
  const source = dev && typeof dev.source === 'string' ? dev.source : '';
  const load = p.load && typeof p.load === 'object' ? (p.load as Record<string, unknown>) : null;
  const loadDesc = load ? [load.mode, load.action].filter(Boolean).join(' · ') : '';
  return [role, source === 'TEMPORARY' ? '临时生成' : source === 'EXISTING' ? '复用已有' : '', loadDesc]
    .filter(Boolean)
    .join(' / ');
}

function requireSuccess(op: DS2Operation) {
  if (op.state !== 'SUCCEEDED') throw new Error(op.issue?.message || `操作未完成（${op.state}）`);
}

async function stopTask(task: DS2Task, mode: 'CANCEL' | 'EMERGENCY') {
  try {
    requireSuccess(await ds2Client.executeAndWait('stopTask', {
      pathParams: { sceneId: task.sceneId, taskId: task.taskId },
      body: { mode },
    }));
    message.warning(mode === 'EMERGENCY' ? '已发起紧急停止，正在核对清理结果' : '已取消新增负载');
  } catch (e) {
    message.error(describeTestCenterError(e, '停止压测失败'));
  }
  await loadData();
}

async function retryCleanup(task: DS2Task) {
  const itemIds = [...new Set((task.cleanup?.remaining ?? []).map((r) => r.itemId).filter(Boolean))];
  if (!itemIds.length) return;
  const request = {
    pathParams: { sceneId: task.sceneId, taskId: task.taskId },
    body: { mode: 'CLEANUP', itemIds },
  };
  try {
    const plan = await ds2Client.preview('retryItems', request);
    if (!plan.executable) throw new Error(plan.issues[0]?.message || '清理预览未通过');
    requireSuccess(await ds2Client.executeAndWait('retryItems', { ...request, planId: plan.planId }));
    message.success('已重试未完成的清理项');
  } catch (e) {
    message.error(describeTestCenterError(e, '清理失败'));
  }
  await loadData();
}

async function runCompatibilityCheck() {
  if (serviceBlocker.value) {
    message.warning(serviceBlocker.value.title);
    return;
  }
  await ds2Client.executeAndWait('checkCompatibility', {
    pathParams: { sceneId: sceneId.value },
    body: { protocol: compatForm.protocol, version: compatForm.version },
  });
  message.success('兼容性验证任务已启动（不支持或缺少前置条件的项将诚实标为 SKIPPED）');
  await loadData();
}

async function toggleReportFlag(rep: DS2Report, patch: { favorite?: boolean; baseline?: boolean }) {
  try {
    requireSuccess(await ds2Client.executeAndWait('markReport', {
      pathParams: { reportId: rep.reportId },
      revision: rep.revision,
      body: { favorite: rep.favorite, baseline: rep.baseline, ...patch },
    }));
    await loadData();
  } catch (e) {
    message.error(describeTestCenterError(e, '更新报告失败'));
  }
}

const baselineId = ref('');
const baselines = computed(() => reports.value.filter((r) => r.baseline));
watch(baselines, (choices) => {
  if (!choices.some((r) => r.reportId === baselineId.value)) baselineId.value = choices[0]?.reportId || '';
});
async function compareWithBaseline(rep: DS2Report) {
  if (!baselineId.value || baselineId.value === rep.reportId) return;
  try {
    compareResult.value = await ds2Api.compareReports({
      pathParams: { reportId: rep.reportId }, query: { baselineId: baselineId.value },
    });
    compareOpen.value = true;
  } catch (e) {
    message.error(describeTestCenterError(e, '对比报告失败'));
  }
}

const exportFormats = ['HTML', 'JSON', 'XLSX', 'PDF'] as const;
async function exportReport(rep: DS2Report, format: (typeof exportFormats)[number]) {
  try {
    const op = await ds2Client.executeAndWait('exportReport', {
      pathParams: { reportId: rep.reportId }, body: { format },
    });
    requireSuccess(op);
    if (!op.fileId) throw new Error('未获得导出文件');
    const file = await ds2Api.file<Blob | { contentBase64: string }>({ pathParams: { fileId: op.fileId } });
    const blob = file instanceof Blob ? file : new Blob([Uint8Array.from(atob(file.contentBase64), (v) => v.charCodeAt(0))]);
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = `${rep.reportId}.${format.toLowerCase()}`;
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    message.success(`已导出脱敏报告（${format}）`);
  } catch (e) {
    message.error(describeTestCenterError(e, '报告导出失败'));
  }
}
</script>

<template>
  <div class="space-y-4">
    <div>
      <h1 class="ds-page-title">测试中心</h1>
      <p class="ds-caption m-0 mt-0.5">
        专用压力测试（默认临时生成 + 固定身份）、标准兼容性验证与实例级本地报告（自动化回归编排归 Apifox）
      </p>
    </div>

    <a-tabs v-model:active-key="activeTab">
      <!-- Tab 1: Dedicated Pressure Testing (Page Decision 09 & 10) -->
      <a-tab-pane key="pressure" tab="专用压力测试">
        <div class="grid grid-cols-1 lg:grid-cols-12 gap-4">
          <div class="lg:col-span-5 ds-card p-4 space-y-3">
            <div class="flex items-center justify-between gap-2">
              <div class="flex items-center gap-2 ds-section-title">
                <Flame class="w-4 h-4 text-orange-500" />
                <span>新建单实例压测任务</span>
              </div>
              <a-button
                size="small"
                :disabled="v2Unavailable || !sceneId"
                :loading="metaLoading"
                data-testid="pressure-refresh-meta-btn"
                @click="loadMeta"
              >
                <RefreshCw class="w-3.5 h-3.5 inline mr-1" />
                刷新选项
              </a-button>
            </div>

            <details class="text-xs" data-testid="pressure-recipes">
              <summary class="cursor-pointer py-2">压测配方（{{ recipes.length }}）</summary>
              <div class="flex items-center gap-2 my-2">
                <a-input v-model:value="recipeName" placeholder="为下方参数命名" :maxlength="96" data-testid="pressure-recipe-name" />
                <a-button :loading="savingRecipe" :disabled="!recipeName.trim() || !!activePressureBlocker" @click="savePressureRecipe">保存当前参数</a-button>
              </div>
              <p v-if="recipeError" class="text-amber-600">{{ recipeError }}</p>
              <div v-for="r in recipes" :key="r.recipeId" class="flex gap-2 items-center justify-between py-1">
                <div>
                  <strong>{{ r.name }}</strong>
                  <div class="ds-caption">{{ describeTarget(r.recipe.pressure) }}</div>
                </div>
                <a-button size="small" :disabled="pressureBusy || previewing || !!serviceBlocker" @click="handlePreviewPressure(r)">预览配方</a-button>
              </div>
            </details>
            <a-form layout="vertical">
              <a-form-item label="设备来源">
                <a-radio-group v-model:value="pressureForm.source" data-testid="pressure-source-radio">
                  <a-radio value="TEMPORARY" :disabled="pressureForm.role === 'GB_LOWER'">临时生成（默认 · 结束自动释放）</a-radio>
                  <a-radio value="EXISTING">复用已有设备</a-radio>
                </a-radio-group>
              </a-form-item>

              <a-form-item v-if="pressureForm.source === 'TEMPORARY'" label="临时设备身份策略">
                <a-radio-group v-model:value="pressureForm.identityPolicy" data-testid="pressure-identity-radio">
                  <a-radio value="FIXED">固定身份（默认 · 适合稳定性与跨版本对比）</a-radio>
                  <a-radio value="FRESH">每次生成新身份（适合验证首次接入）</a-radio>
                </a-radio-group>
              </a-form-item>

              <a-alert
                v-if="pressureForm.source === 'TEMPORARY' && pressureForm.identityPolicy === 'FRESH'"
                type="info"
                show-icon
                class="mb-3"
                message="提示：每次生成新身份将在外部平台产生新设备档案，模拟器不会删除外部平台档案。"
              />

              <a-form-item label="协议角色">
                <a-select v-model:value="pressureForm.role" data-testid="pressure-role-select">
                  <a-select-option v-for="r in roleOptions" :key="r" :value="r">{{ ROLE_LABELS[r] }}</a-select-option>
                </a-select>
              </a-form-item>

              <a-form-item :label="`目标测试端（${neededPeerRole}）`">
                <a-select
                  v-model:value="pressureForm.peerId"
                  :loading="metaLoading"
                  :placeholder="targetPeerOptions.length ? '请选择目标测试端' : `当前场景无可用 ${neededPeerRole}`"
                  data-testid="pressure-peer-select"
                >
                  <a-select-option v-for="p in targetPeerOptions" :key="p.peerId" :value="p.peerId">
                    {{ p.name }}（{{ p.role }} · {{ p.source === 'EXTERNAL' ? '外部' : '本地' }}<template v-if="p.state"> · {{ p.state }}</template>）
                  </a-select-option>
                </a-select>
                <div v-if="!metaLoading && sceneId && targetPeerOptions.length === 0" class="mt-1 text-xs ds-caption">
                  未找到 {{ neededPeerRole }} 测试端，请前往
                  <a-button type="link" size="small" class="px-1 h-auto" @click="router.push('/peers')">测试端</a-button>
                  创建。
                </div>
              </a-form-item>

              <p v-if="pressureForm.role === 'GB_LOWER'" class="ds-caption">
                选择已授权给目标上级的共享设备。同一下级仅注册一次，设备数与上级注册数分别统计。
              </p>
              <a-form-item v-if="pressureForm.role === 'GB_LOWER'" label="模拟国标下级（lowerId）">
                <a-select
                  v-model:value="pressureForm.lowerId"
                  :loading="metaLoading"
                  :placeholder="lowerPeerOptions.length ? '请选择 GB_LOWER 下级' : '当前场景无可用 GB_LOWER'"
                  data-testid="pressure-lower-select"
                >
                  <a-select-option v-for="p in lowerPeerOptions" :key="p.peerId" :value="p.peerId">
                    {{ p.name }}（{{ p.peerId }}<template v-if="p.state"> · {{ p.state }}</template>）
                  </a-select-option>
                </a-select>
              </a-form-item>

              <div class="grid grid-cols-2 gap-2">
                <a-form-item v-if="pressureProtocol === 'GB28181'" label="国标版本">
                  <a-select v-model:value="pressureForm.version" data-testid="pressure-version-select">
                    <a-select-option value="2016">GB/T 28181-2016</a-select-option>
                    <a-select-option value="2022">GB/T 28181-2022</a-select-option>
                    <a-select-option value="2011">GB/T 28181-2011</a-select-option>
                  </a-select>
                </a-form-item>
                <a-form-item v-else label="ONVIF Profile">
                  <a-select v-model:value="pressureForm.profiles" mode="multiple" data-testid="pressure-profiles-select">
                    <a-select-option value="S">Profile S</a-select-option>
                    <a-select-option value="G">Profile G</a-select-option>
                    <a-select-option value="T">Profile T</a-select-option>
                    <a-select-option value="M">Profile M</a-select-option>
                  </a-select>
                </a-form-item>

                <a-form-item label="负载模式">
                  <a-radio-group v-model:value="pressureForm.loadMode" data-testid="pressure-load-mode-radio">
                    <a-radio v-for="m in loadModeOptions" :key="m" :value="m">
                      {{ m === 'ACTIVE' ? '主动' : '被动' }}
                    </a-radio>
                  </a-radio-group>
                </a-form-item>
              </div>

              <a-form-item v-if="pressureForm.loadMode === 'ACTIVE'" label="负载动作（load.action）">
                <a-select v-model:value="pressureForm.action" data-testid="pressure-load-action-select">
                  <a-select-option v-for="act in loadActionOptions" :key="act" :value="act">
                    {{ ACTION_LABELS[act] || act }}
                  </a-select-option>
                </a-select>
                <div v-if="pressureForm.action === 'ALARM'" class="ds-caption mt-1">
                  新绑定在首次心跳应答后续注册一次，再按所选设备各发一条移动侦测报警。
                  要在 Voglander 事件中心核对结果，请选直连 TCP 上级。UDP 可在报警记录中核对。
                </div>
              </a-form-item>
              <a-alert
                v-else
                type="info"
                show-icon
                class="mb-3"
                message="被动模式仅统计外部请求观测结果，不能指定主动并发量或速率。"
              />

              <template v-if="pressureForm.source === 'TEMPORARY'">
                <div class="grid grid-cols-2 gap-2">
                  <a-form-item label="临时设备模板">
                    <a-select
                      v-model:value="pressureForm.templateId"
                      :loading="metaLoading"
                      placeholder="选择 DEVICE 模板"
                      data-testid="pressure-template-select"
                    >
                      <a-select-option v-for="tpl in deviceTemplates" :key="tpl.templateId" :value="tpl.templateId">
                        {{ tpl.name }}（{{ tpl.templateId }}）
                      </a-select-option>
                    </a-select>
                  </a-form-item>
                  <a-form-item label="设备数量">
                    <a-input-number v-model:value="pressureForm.count" :min="1" :max="20000" class="w-full" />
                  </a-form-item>
                </div>

                <a-form-item v-if="pressureProtocol === 'GB28181'" label="起始 20 位国标编码">
                  <a-input v-model:value="pressureForm.startGbId" class="ds-mono" placeholder="请输入 20 位国标编码" />
                </a-form-item>
                <a-form-item v-else-if="pressureForm.role === 'ONVIF_DEVICE'" label="模拟设备监听与通告 IPv4">
                  <a-input v-model:value="pressureForm.passiveIp" class="ds-mono" data-testid="pressure-onvif-ip" />
                  <div class="ds-caption mt-1">启动后展开设备明细，按服务地址在平台接入。请使用平台允许访问的本机内网地址。</div>
                </a-form-item>

                <div class="grid grid-cols-3 gap-2">
                  <a-form-item label="名称前缀">
                    <a-input v-model:value="pressureForm.prefix" data-testid="pressure-prefix-input" />
                  </a-form-item>
                  <a-form-item label="身份种子">
                    <a-input v-model:value="pressureForm.seed" class="ds-mono" data-testid="pressure-seed-input" />
                  </a-form-item>
                  <a-form-item label="递增步长">
                    <a-input-number v-model:value="pressureForm.increment" :min="1" :max="10000" class="w-full" />
                  </a-form-item>
                </div>
              </template>

              <template v-else>
                <a-form-item label="复用范围">
                  <div class="flex items-center justify-between gap-2 mb-2">
                    <a-radio-group v-model:value="pressureForm.selectionMode" data-testid="pressure-selection-mode-radio">
                      <a-radio value="DEVICE">按设备选择</a-radio>
                      <a-radio value="GROUP">按分组选择</a-radio>
                    </a-radio-group>
                    <a-button
                      v-if="pressureForm.selectionMode === 'DEVICE' && sceneDevices.length > 0"
                      size="small"
                      type="link"
                      class="px-0"
                      data-testid="pressure-select-all-devices-btn"
                      @click="selectAllSceneDevices"
                    >
                      全选（{{ sceneDevices.length }} 台）
                    </a-button>
                  </div>

                  <a-select
                    v-if="pressureForm.selectionMode === 'DEVICE'"
                    v-model:value="pressureForm.selectedDeviceIds"
                    mode="multiple"
                    :loading="metaLoading"
                    placeholder="请选择当前场景中要复用的设备"
                    data-testid="pressure-device-select"
                  >
                    <a-select-option v-for="d in sceneDevices" :key="d.deviceId" :value="d.deviceId">
                      {{ d.name }}（{{ d.deviceId }} · {{ d.kind }}）
                    </a-select-option>
                  </a-select>
                  <a-select
                    v-else
                    v-model:value="pressureForm.selectedGroupIds"
                    mode="multiple"
                    :loading="metaLoading"
                    :placeholder="sceneGroups.length ? '请选择设备分组' : '当前场景暂无分组'"
                    data-testid="pressure-group-select"
                  >
                    <a-select-option v-for="g in sceneGroups" :key="g.groupId" :value="g.groupId">
                      {{ g.name }}（{{ g.deviceIds.length }} 台）
                    </a-select-option>
                  </a-select>
                </a-form-item>
              </template>

              <div class="grid grid-cols-2 gap-2">
                <a-form-item v-if="pressureForm.loadMode === 'ACTIVE'" label="上线速率 (/s)">
                  <a-input-number v-model:value="pressureForm.ratePerSecond" :min="1" :max="2000" class="w-full" />
                </a-form-item>
                <a-form-item v-if="pressureForm.loadMode === 'ACTIVE'" label="并发量">
                  <a-input-number v-model:value="pressureForm.concurrency" :min="1" :max="2000" class="w-full" />
                </a-form-item>
                <a-form-item :label="pressureForm.loadMode === 'ACTIVE' ? '持续时长 (s)' : '观察时长 (s)'">
                  <a-input-number v-model:value="pressureForm.durationSeconds" :min="1" :max="86400" class="w-full" />
                </a-form-item>
              </div>

              <a-alert
                v-if="activePressureBlocker"
                :type="activePressureBlocker.type"
                show-icon
                class="mb-3"
                :message="activePressureBlocker.title"
                :description="activePressureBlocker.description"
                :data-testid="`pressure-blocker-${activePressureBlocker.code}`"
              />

              <a-alert
                v-if="previewError"
                type="error"
                show-icon
                closable
                class="mb-3"
                message="预览或启动失败，未创建新任务"
                :description="previewError"
                data-testid="pressure-preview-error"
                @close="previewError = null"
              />

              <a-button
                type="primary"
                block
                data-testid="pressure-preview-btn"
                :loading="previewing"
                :disabled="!!activePressureBlocker || pressureBusy"
                @click="handlePreviewPressure()"
              >
                <Play class="w-4 h-4 inline mr-1" />
                预览设备身份、冲突与影响范围
              </a-button>
            </a-form>
          </div>

          <!-- Task List & 3-Column Cleanup Ledger -->
          <div class="lg:col-span-7 ds-card p-4 space-y-3">
            <div class="ds-section-title">专项任务与三列清理账本（本地释放 / 对端注销 / 已有恢复）</div>
            <div v-if="pendingOperation" class="ds-caption" role="status">正在启动压测任务…</div>
            <div v-else-if="pressureBusy" class="ds-caption" role="status">压测进行中，指标每秒更新</div>
            <div v-if="tasksError && tasks.length" class="text-amber-600">{{ tasksError }}</div>
            <div v-if="tasks.length === 0" class="py-8 text-center ds-caption" data-testid="pressure-task-empty">
              <template v-if="v2Unavailable">未挂载设备实例接口（/sim/v2），无法读取任务记录</template>
              <template v-else-if="tasksError">任务记录读取失败：{{ tasksError }}</template>
              <template v-else-if="loading">正在读取任务记录…</template>
              <template v-else>暂无任务记录</template>
            </div>
            <div v-for="t in tasks" :key="t.taskId" class="p-3 rounded-xl border border-[var(--ds-border)] space-y-2">
              <div class="flex flex-wrap items-center justify-between gap-2">
                <div class="flex items-center gap-2">
                  <span class="font-medium text-sm ds-mono">{{ t.taskId }}</span>
                  <a-tag color="blue" class="m-0">{{ t.type }}</a-tag>
                  <a-tag v-if="t.identityPolicy" class="m-0">身份: {{ t.identityPolicy }}</a-tag>
                  <a-tag :color="t.state === 'SUCCEEDED' ? 'green' : t.state === 'RUNNING' ? 'processing' : 'orange'" class="m-0">
                    {{ t.state }}
                  </a-tag>
                </div>
                <div class="flex gap-1.5">
                  <a-button v-if="t.state === 'RUNNING'" size="small" @click="stopTask(t, 'CANCEL')">取消</a-button>
                  <a-button v-if="['RUNNING', 'STOPPING', 'CLEANING'].includes(t.state)" size="small" danger @click="stopTask(t, 'EMERGENCY')">
                    <StopCircle class="w-3.5 h-3.5 inline mr-0.5" />
                    紧急停止
                  </a-button>
                  <a-button
                    v-if="(t.cleanup?.remaining?.length || 0) > 0"
                    size="small"
                    type="link"
                    @click="retryCleanup(t)"
                  >
                    <RotateCcw class="w-3 h-3 inline mr-0.5" />
                    重试未清理项
                  </a-button>
                </div>
              </div>

              <div v-if="summarizePressure(t.pressure)" class="text-xs ds-caption ds-mono">
                {{ summarizePressure(t.pressure) }}
              </div>

              <div class="grid grid-cols-3 sm:grid-cols-6 gap-2 text-xs ds-mono bg-[var(--ds-canvas)] p-2 rounded-lg">
                <div>计划: {{ t.counts.planned ?? 0 }}</div>
                <div>实跑: {{ t.counts.executed ?? 0 }}</div>
                <div class="text-emerald-600">通过: {{ t.counts.passed ?? 0 }}</div>
                <div class="text-red-600">失败: {{ t.counts.failed ?? 0 }}</div>
                <div>跳过: {{ t.counts.skipped ?? 0 }}</div>
                <div class="text-amber-600">未确认: {{ t.counts.unconfirmed ?? 0 }}</div>
              </div>

              <PressureEvidence v-if="t.type === 'PRESSURE'" :task="t" />
              <div v-if="t.cleanup" class="flex flex-wrap gap-3 text-xs text-[var(--ds-text-secondary)]">
                <span>本地释放: <strong>{{ t.cleanup.local }}</strong></span>
                <span>对端注销: <strong>{{ t.cleanup.remote }}</strong></span>
                <span>已有设备恢复: <strong>{{ t.cleanup.restored }}</strong></span>
              </div>
            </div>
          </div>
        </div>
      </a-tab-pane>

      <!-- Tab 2: Standards Compatibility Verification -->
      <a-tab-pane key="compatibility" tab="兼容性验证">
        <div class="ds-card p-4 space-y-4">
          <div class="flex flex-wrap items-center justify-between gap-3">
            <div class="flex items-center gap-2">
              <ShieldCheck class="w-4 h-4 text-[var(--ds-primary)]" />
              <span class="ds-section-title">按标准版本逐项验证（不静默降级、未支持标 SKIPPED）</span>
            </div>
            <div class="flex flex-wrap gap-2">
              <a-select v-model:value="compatForm.protocol" class="w-32">
                <a-select-option value="GB28181">GB28181</a-select-option>
                <a-select-option value="ONVIF">ONVIF</a-select-option>
              </a-select>
              <a-select v-model:value="compatForm.version" class="w-36">
                <a-select-option value="2016">GB/T 28181-2016</a-select-option>
                <a-select-option value="2022">GB/T 28181-2022</a-select-option>
                <a-select-option value="2011">GB/T 28181-2011</a-select-option>
                <a-select-option value="Profile S">ONVIF Profile S</a-select-option>
                <a-select-option value="Profile G">ONVIF Profile G</a-select-option>
                <a-select-option value="Profile T">ONVIF Profile T</a-select-option>
              </a-select>
              <a-button
                type="primary"
                :disabled="!!serviceBlocker"
                :title="serviceBlocker?.title"
                @click="runCompatibilityCheck"
              >
                <CheckCircle2 class="w-4 h-4 inline mr-1" />
                启动兼容性检查
              </a-button>
            </div>
          </div>

          <a-table
            :data-source="instanceStore.capabilities"
            :pagination="false"
            size="small"
            :columns="[
              { title: '协议', dataIndex: 'protocol', key: 'protocol', width: 110 },
              { title: '标准档位', dataIndex: 'version', key: 'version', width: 120 },
              { title: '当前支持等级', dataIndex: 'level', key: 'level', width: 140 },
              { title: '诚实分级说明', dataIndex: 'notes', key: 'notes' },
            ]"
          />
        </div>
      </a-tab-pane>

      <!-- Tab 3: Instance-Level Local Reports (Survive scene deletion) -->
      <a-tab-pane key="reports" tab="测试报告">
        <div class="ds-card p-4 space-y-3">
          <div class="ds-caption">
            实例级报告独立存储，原场景删除后仍可查阅、收藏（免自动清理）、对比基准及导出离线 HTML / PDF / JSON / Excel。
          </div>

          <div v-if="reports.length" class="flex flex-wrap items-center gap-2">
            <span class="ds-caption">对比基准</span>
            <a-select v-if="baselines.length" v-model:value="baselineId" class="min-w-56">
              <a-select-option v-for="r in baselines" :key="r.reportId" :value="r.reportId">{{ r.sceneId }} · {{ r.name }}</a-select-option>
            </a-select>
            <span v-else class="ds-caption">先将一份报告设为基准，再选择其他报告进行对比。</span>
          </div>
          <div v-for="rep in reports" :key="rep.reportId" class="p-3.5 rounded-xl border border-[var(--ds-border)] space-y-2">
            <div class="flex flex-wrap items-center justify-between gap-2">
              <div class="flex items-center gap-2 flex-wrap">
                <span class="font-semibold text-sm">{{ rep.sceneId }} · {{ rep.name }}</span>
                <a-tag color="blue" class="m-0">{{ rep.type }}</a-tag>
                <a-tag v-if="rep.baseline" color="purple" class="m-0">基准报告</a-tag>
                <a-tag v-if="rep.favorite" color="gold" class="m-0">已收藏 · 免淘汰</a-tag>
              </div>
              <div class="flex flex-wrap items-center gap-1.5">
                <a-button size="small" @click="toggleReportFlag(rep, { favorite: !rep.favorite })">
                  <Star class="w-3.5 h-3.5 inline mr-0.5" />
                  {{ rep.favorite ? '取消收藏' : '收藏' }}
                </a-button>
                <a-button size="small" @click="toggleReportFlag(rep, { baseline: !rep.baseline })">
                  {{ rep.baseline ? '取消基准' : '设为基准' }}
                </a-button>
                <a-button size="small" :disabled="!baselineId || baselineId === rep.reportId" @click="compareWithBaseline(rep)">
                  <GitCompare class="w-3.5 h-3.5 inline mr-0.5" />
                  对比基准
                </a-button>
                <a-button v-for="format in exportFormats" :key="format" size="small" @click="exportReport(rep, format)">
                  <Download class="w-3.5 h-3.5 inline mr-0.5" />导出 {{ format }}
                </a-button>
              </div>
            </div>

            <div v-if="rep.type === 'PRESSURE' && rep.metrics" class="ds-caption">
              {{ rep.conditions.role }} · 在线 {{ rep.metrics.online }} · 心跳应答 {{ rep.metrics.heartbeatAcks }}
              <template v-if="rep.conditions.actualDurationMs != null"> · 实际用时 {{ (Number(rep.conditions.actualDurationMs) / 1000).toFixed(1) }} 秒</template>
              <template v-if="rep.metrics.p95Ms != null"> · P95 {{ rep.metrics.p95Ms }} ms</template>
            </div>
            <div class="grid grid-cols-3 sm:grid-cols-6 gap-2 text-xs ds-mono bg-[var(--ds-canvas)] p-2 rounded-lg">
              <div>计划: {{ rep.counts.planned ?? 0 }}</div>
              <div>实跑: {{ rep.counts.executed ?? 0 }}</div>
              <div class="text-emerald-600">通过: {{ rep.counts.passed ?? 0 }}</div>
              <div class="text-red-600">失败: {{ rep.counts.failed ?? 0 }}</div>
              <div>跳过: {{ rep.counts.skipped ?? 0 }}</div>
              <div class="text-amber-600">未确认: {{ rep.counts.unconfirmed ?? 0 }}</div>
            </div>
          </div>
        </div>
      </a-tab-pane>

      <!-- Tab 4: Native Compose Baseline Console (Replaces legacy index.html) -->
      <a-tab-pane key="baseline" tab="模拟器基线">
        <LegacyBaselinePanel />
      </a-tab-pane>
    </a-tabs>

    <PlanConfirmModal
      v-model:open="previewPlanOpen"
      title="确认启动压测任务"
      :plan="previewPlan"
      :loading="previewLoading"
      @confirm="handleConfirmPressure"
    >
      <template #details="{ plan }">
        <div class="space-y-2 text-xs" data-testid="pressure-preview-details">
          <div class="font-medium text-sm break-words" data-testid="pressure-target-summary">{{ describeTarget(previewPressure) }}</div>
          <div v-if="plan.targets?.length" class="rounded-lg bg-[var(--ds-canvas)] p-2.5 space-y-1">
            <div class="font-medium">影响目标（{{ plan.targets.length }}）</div>
            <div class="flex flex-wrap gap-1.5">
              <a-tag v-for="(tgt, i) in plan.targets.slice(0, 16)" :key="i" class="m-0 ds-mono">
                {{ tgt.kind }}: {{ tgt.id }}
              </a-tag>
            </div>
          </div>

          <div v-if="previewAffectedList.length" class="rounded-lg bg-[var(--ds-canvas)] p-2.5 space-y-1">
            <div class="font-medium">受影响绑定/资源（{{ previewAffectedList.length }}）</div>
            <div class="flex flex-wrap gap-1.5">
              <a-tag v-for="(aff, i) in previewAffectedList.slice(0, 12)" :key="i" class="m-0 ds-mono">
                {{ aff.kind }}: {{ aff.id }}
              </a-tag>
            </div>
          </div>

          <div v-if="plan.sessions?.length" class="rounded-lg bg-[var(--ds-canvas)] p-2.5">
            <span class="font-medium">已有会话（{{ plan.sessions.length }}）：</span>
            <span class="ds-mono">{{ plan.sessions.join(', ') }}</span>
          </div>

          <div v-if="previewAllocations.length" class="rounded-lg bg-[var(--ds-canvas)] p-2.5 space-y-1 max-h-48 overflow-y-auto">
            <div class="font-medium">
              分配设备身份（展示 {{ previewAllocations.length }}
              <template v-if="plan.totalAllocations"> / 共 {{ plan.totalAllocations }}</template>
              项）
            </div>
            <div
              v-for="(alloc, i) in previewAllocations.slice(0, 20)"
              :key="i"
              class="ds-mono text-[11px] flex flex-wrap gap-x-3 gap-y-0.5 border-b border-[var(--ds-border)] pb-1 last:border-b-0"
            >
              <span>#{{ alloc.ordinal }}</span>
              <span v-if="(alloc.identity as Record<string, unknown> | undefined)?.gbId">
                GB: {{ (alloc.identity as Record<string, unknown>).gbId }}
              </span>
              <span v-if="(alloc.identity as Record<string, unknown> | undefined)?.serial">
                SN: {{ (alloc.identity as Record<string, unknown>).serial }}
              </span>
              <span
                v-if="Array.isArray(alloc.issues) && alloc.issues.length"
                class="text-red-600"
                data-testid="pressure-alloc-conflict"
              >
                冲突({{ alloc.issues.length }}): {{ (alloc.issues[0] as Record<string, unknown>)?.message || (alloc.issues[0] as Record<string, unknown>)?.code }}
              </span>
            </div>
          </div>
        </div>
      </template>
    </PlanConfirmModal>

    <a-modal v-model:open="compareOpen" title="报告基准对比（先核对条件差异）" :footer="null" :width="620">
      <pre v-if="compareResult" class="p-3 rounded-lg bg-[var(--ds-canvas)] ds-mono text-xs overflow-x-auto">{{
        JSON.stringify(compareResult, null, 2)
      }}</pre>
    </a-modal>
  </div>
</template>
