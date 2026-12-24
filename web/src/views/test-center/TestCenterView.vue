<script setup lang="ts">
import {
  CheckCircle2,
  Download,
  Flame,
  GitCompare,
  Play,
  RotateCcw,
  ShieldCheck,
  Star,
  StopCircle,
} from 'lucide-vue-next';
import { computed, onMounted, reactive, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Api, ds2Client } from '@/api/ds2';
import type { DS2ListResponse, DS2Plan, DS2Report, DS2Task } from '@/api/types';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import LegacyBaselinePanel from '@/views/test-center/LegacyBaselinePanel.vue';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';

const route = useRoute();
const instanceStore = useInstanceStore();
const sceneStore = useSceneStore();
const sceneId = computed(() => sceneStore.currentSceneId);

const activeTab = ref(String(route.query.tab || (instanceStore.entryMode === 'console' ? 'baseline' : 'pressure')));
const tasks = ref<DS2Task[]>([]);
const reports = ref<DS2Report[]>([]);
const loading = ref(false);

// Page Decision 09 & 10: Default Ephemeral + Fixed Identity
const pressureForm = reactive({
  source: 'EPHEMERAL' as 'EPHEMERAL' | 'EXISTING',
  identityPolicy: 'FIXED' as 'FIXED' | 'FRESH',
  role: 'GB_DEVICE' as 'GB_DEVICE' | 'GB_LOWER' | 'GB_UPPER' | 'ONVIF_CLIENT' | 'ONVIF_DEVICE',
  count: 16,
  startGbId: '34020000001320010001',
  ratePerSecond: 10,
  concurrency: 16,
  durationSeconds: 30,
});

const compatForm = reactive({
  protocol: 'GB28181' as 'GB28181' | 'ONVIF',
  version: '2016',
});

const previewPlanOpen = ref(false);
const previewPlan = ref<DS2Plan | null>(null);
const previewLoading = ref(false);

const compareOpen = ref(false);
const compareResult = ref<Record<string, unknown> | null>(null);

async function loadData() {
  if (instanceStore.entryMode === 'console' && !instanceStore.offlineMock) return;
  loading.value = true;
  try {
    const [tRes, rRes] = await Promise.all([
      ds2Api.tasks<DS2ListResponse<DS2Task>>().catch(() => ({ items: [] })),
      ds2Api.reports<DS2ListResponse<DS2Report>>().catch(() => ({ items: [] })),
    ]);
    tasks.value = tRes.items || [];
    reports.value = rRes.items || [];
  } finally {
    loading.value = false;
  }
}

onMounted(loadData);
watch(sceneId, loadData);

async function handlePreviewPressure() {
  if (!sceneId.value) return;
  try {
    previewPlan.value = await ds2Client.preview('startPressure', {
      pathParams: { sceneId: sceneId.value },
      body: {
        source: pressureForm.source,
        identityPolicy: pressureForm.source === 'EPHEMERAL' ? pressureForm.identityPolicy : undefined,
        role: pressureForm.role,
        count: pressureForm.count,
        startGbId: pressureForm.source === 'EPHEMERAL' ? pressureForm.startGbId : undefined,
        ratePerSecond: pressureForm.ratePerSecond,
        concurrency: pressureForm.concurrency,
        durationSeconds: pressureForm.durationSeconds,
      },
    });
    previewPlanOpen.value = true;
  } catch (e) {
    message.error(e instanceof Error ? e.message : '预览压测影响与身份冲突失败');
  }
}

async function handleConfirmPressure({ planId }: { planId: string }) {
  previewLoading.value = true;
  try {
    await ds2Client.executeAndWait('startPressure', {
      pathParams: { sceneId: sceneId.value },
      planId,
      body: {
        source: pressureForm.source,
        identityPolicy: pressureForm.source === 'EPHEMERAL' ? pressureForm.identityPolicy : undefined,
        role: pressureForm.role,
        count: pressureForm.count,
        ratePerSecond: pressureForm.ratePerSecond,
        concurrency: pressureForm.concurrency,
        durationSeconds: pressureForm.durationSeconds,
      },
    });
    previewPlanOpen.value = false;
    message.success('压测任务已启动（关闭页面不会取消后台任务）');
    await loadData();
  } catch (e) {
    message.error(e instanceof Error ? e.message : '启动压测失败');
  } finally {
    previewLoading.value = false;
  }
}

async function stopTask(task: DS2Task, mode: 'CANCEL' | 'EMERGENCY') {
  await ds2Client.executeAndWait('stopTask', {
    pathParams: { sceneId: task.sceneId, taskId: task.taskId },
    body: { mode },
  });
  message.warning(mode === 'EMERGENCY' ? '已发起紧急停止，正在核对三列清理结果' : '已取消新增负载');
  await loadData();
}

async function retryTaskItems(task: DS2Task, scope: 'FAILED_ITEMS' | 'CLEANUP') {
  await ds2Client.executeAndWait('retryItems', {
    pathParams: { sceneId: task.sceneId, taskId: task.taskId },
    body: { scope },
  });
  message.success(scope === 'CLEANUP' ? '已仅重试未完成清理项' : '已仅重试失败行');
  await loadData();
}

async function runCompatibilityCheck() {
  if (!sceneId.value) return;
  await ds2Client.executeAndWait('checkCompatibility', {
    pathParams: { sceneId: sceneId.value },
    body: { protocol: compatForm.protocol, version: compatForm.version },
  });
  message.success('兼容性验证任务已启动（不支持或缺少前置条件的项将诚实标为 SKIPPED）');
  await loadData();
}

async function toggleReportFlag(rep: DS2Report, patch: { favorite?: boolean; baseline?: boolean }) {
  await ds2Api.markReport({
    pathParams: { reportId: rep.reportId },
    revision: rep.revision,
    body: patch,
  });
  await loadData();
}

async function compareWithBaseline(rep: DS2Report) {
  compareResult.value = await ds2Api.compareReports({ pathParams: { reportId: rep.reportId } });
  compareOpen.value = true;
}

async function exportReport(rep: DS2Report, format: 'HTML' | 'PDF' | 'JSON' | 'XLSX') {
  await ds2Client.executeAndWait('exportReport', {
    pathParams: { reportId: rep.reportId },
    body: { format },
  });
  message.success(`已生成脱敏离线报告导出（${format}）`);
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
            <div class="flex items-center gap-2 ds-section-title">
              <Flame class="w-4 h-4 text-orange-500" />
              <span>新建单实例压测任务</span>
            </div>

            <a-form layout="vertical">
              <a-form-item label="设备来源（页面决策 09）">
                <a-radio-group v-model:value="pressureForm.source" data-testid="pressure-source-radio">
                  <a-radio value="EPHEMERAL">临时生成（默认 · 结束自动释放）</a-radio>
                  <a-radio value="EXISTING">复用已有设备</a-radio>
                </a-radio-group>
              </a-form-item>

              <a-form-item v-if="pressureForm.source === 'EPHEMERAL'" label="临时设备身份策略（页面决策 10）">
                <a-radio-group v-model:value="pressureForm.identityPolicy" data-testid="pressure-identity-radio">
                  <a-radio value="FIXED">固定身份（默认 · 适合稳定性与跨版本对比）</a-radio>
                  <a-radio value="FRESH">每次生成新身份（适合验证首次接入）</a-radio>
                </a-radio-group>
              </a-form-item>

              <a-alert
                v-if="pressureForm.source === 'EPHEMERAL' && pressureForm.identityPolicy === 'FRESH'"
                type="info"
                show-icon
                class="mb-3"
                message="提示：每次生成新身份将在外部平台产生新设备档案，模拟器不会删除外部平台档案。"
              />

              <a-form-item label="协议角色">
                <a-select v-model:value="pressureForm.role">
                  <a-select-option value="GB_DEVICE">模拟国标设备（GB_DEVICE）</a-select-option>
                  <a-select-option value="GB_LOWER">模拟国标下级（GB_LOWER）</a-select-option>
                  <a-select-option value="GB_UPPER">本地国标上级并发点播（GB_UPPER）</a-select-option>
                  <a-select-option value="ONVIF_CLIENT">本地 ONVIF 客户端（ONVIF_CLIENT）</a-select-option>
                  <a-select-option value="ONVIF_DEVICE">ONVIF 被动接入模式（ONVIF_DEVICE）</a-select-option>
                </a-select>
              </a-form-item>

              <div class="grid grid-cols-2 gap-2">
                <a-form-item label="设备数量">
                  <a-input-number v-model:value="pressureForm.count" :min="1" :max="20000" class="w-full" />
                </a-form-item>
                <a-form-item label="上线速率 (/s)">
                  <a-input-number v-model:value="pressureForm.ratePerSecond" :min="1" :max="2000" class="w-full" />
                </a-form-item>
                <a-form-item label="并发量">
                  <a-input-number v-model:value="pressureForm.concurrency" :min="1" :max="2000" class="w-full" />
                </a-form-item>
                <a-form-item label="持续时长 (s)">
                  <a-input-number v-model:value="pressureForm.durationSeconds" :min="5" :max="86400" class="w-full" />
                </a-form-item>
              </div>

              <a-form-item v-if="pressureForm.source === 'EPHEMERAL'" label="起始 20 位国标编码">
                <a-input v-model:value="pressureForm.startGbId" class="ds-mono" />
              </a-form-item>

              <a-button
                type="primary"
                block
                data-testid="pressure-preview-btn"
                @click="handlePreviewPressure"
              >
                <Play class="w-4 h-4 inline mr-1" />
                预览设备身份、冲突与影响范围
              </a-button>
            </a-form>
          </div>

          <!-- Task List & 3-Column Cleanup Ledger -->
          <div class="lg:col-span-7 ds-card p-4 space-y-3">
            <div class="ds-section-title">专项任务与三列清理账本（本地释放 / 对端注销 / 已有恢复）</div>
            <div v-if="tasks.length === 0" class="py-8 text-center ds-caption">暂无任务记录</div>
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
                  <a-button v-if="t.state === 'RUNNING'" size="small" danger @click="stopTask(t, 'EMERGENCY')">
                    <StopCircle class="w-3.5 h-3.5 inline mr-0.5" />
                    紧急停止
                  </a-button>
                  <a-button
                    v-if="(t.cleanup?.remaining?.length || 0) > 0"
                    size="small"
                    type="link"
                    @click="retryTaskItems(t, 'CLEANUP')"
                  >
                    <RotateCcw class="w-3 h-3 inline mr-0.5" />
                    重试未清理项
                  </a-button>
                </div>
              </div>

              <div class="grid grid-cols-3 sm:grid-cols-6 gap-2 text-xs ds-mono bg-[var(--ds-canvas)] p-2 rounded-lg">
                <div>计划: {{ t.counts.planned ?? 0 }}</div>
                <div>实跑: {{ t.counts.executed ?? 0 }}</div>
                <div class="text-emerald-600">通过: {{ t.counts.passed ?? 0 }}</div>
                <div class="text-red-600">失败: {{ t.counts.failed ?? 0 }}</div>
                <div>跳过: {{ t.counts.skipped ?? 0 }}</div>
                <div class="text-amber-600">未确认: {{ t.counts.unconfirmed ?? 0 }}</div>
              </div>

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
              <a-button type="primary" @click="runCompatibilityCheck">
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

          <div v-for="rep in reports" :key="rep.reportId" class="p-3.5 rounded-xl border border-[var(--ds-border)] space-y-2">
            <div class="flex flex-wrap items-center justify-between gap-2">
              <div class="flex items-center gap-2 flex-wrap">
                <span class="font-semibold text-sm">{{ rep.name }}</span>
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
                <a-button size="small" @click="compareWithBaseline(rep)">
                  <GitCompare class="w-3.5 h-3.5 inline mr-0.5" />
                  对比基准
                </a-button>
                <a-button size="small" @click="exportReport(rep, 'HTML')">
                  <Download class="w-3.5 h-3.5 inline mr-0.5" />
                  导出 HTML
                </a-button>
              </div>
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
    />

    <a-modal v-model:open="compareOpen" title="报告基准对比（先核对条件差异）" :footer="null" :width="620">
      <pre v-if="compareResult" class="p-3 rounded-lg bg-[var(--ds-canvas)] ds-mono text-xs overflow-x-auto">{{
        JSON.stringify(compareResult, null, 2)
      }}</pre>
    </a-modal>
  </div>
</template>
