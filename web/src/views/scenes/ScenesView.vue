<script setup lang="ts">
import { Copy, Play, Plus, RotateCcw, Square, Trash2 } from 'lucide-vue-next';
import { computed, onMounted, reactive, ref } from 'vue';
import { useRouter } from 'vue-router';
import { message } from 'ant-design-vue';
import { ds2Client } from '@/api/ds2';
import type { DS2Plan, DS2Scene } from '@/api/types';
import PlanConfirmModal from '@/components/PlanConfirmModal.vue';
import { useInstanceStore } from '@/stores/instance';
import { BUILTIN_SCENE_TEMPLATES, type DS2SceneTemplate, requireSucceeded, useSceneStore } from '@/stores/scene';

const router = useRouter();
const sceneStore = useSceneStore();
const instanceStore = useInstanceStore();

/** The unified console (18090) without DS_V2_ENABLED=1 does not mount /sim/v2, so scene CRUD cannot work there. */
const v2Unavailable = computed(() => instanceStore.entryMode === 'console' && !instanceStore.offlineMock);

const createOpen = ref(false);
const createForm = reactive({ name: '', template: 'EMPTY' as DS2SceneTemplate, autoStart: false });
const creating = ref(false);

const copyOpen = ref(false);
const copyTarget = ref<DS2Scene | null>(null);
const copyForm = reactive({
  name: '',
  identity: 'REALLOCATE' as 'REALLOCATE' | 'PRESERVE',
});
const copying = ref(false);

const planOpen = ref(false);
const planTitle = ref('');
const planObj = ref<DS2Plan | null>(null);
const planConfirmWord = ref<'DELETE' | 'RESET' | ''>('');
const planAction = ref<(() => Promise<void>) | null>(null);
const planExecuting = ref(false);

onMounted(() => {
  if (v2Unavailable.value) return;
  sceneStore.loadScenes();
});

async function handleCreateScene() {
  if (v2Unavailable.value) {
    message.warning('当前服务未挂载 /sim/v2 控制接口，无法新建场景');
    return;
  }
  if (!createForm.name.trim()) {
    message.warning('请输入场景名称');
    return;
  }
  creating.value = true;
  try {
    await sceneStore.createScene({
      name: createForm.name.trim(),
      template: createForm.template,
      autoStart: createForm.autoStart,
    });
    createOpen.value = false;
    createForm.name = '';
    createForm.autoStart = false;
    message.success('场景已创建');
  } catch (e) {
    message.error(e instanceof Error ? e.message : '创建场景失败');
  } finally {
    creating.value = false;
  }
}

function openCopyModal(sc: DS2Scene) {
  copyTarget.value = sc;
  copyForm.name = `${sc.name} 副本`;
  copyForm.identity = 'REALLOCATE';
  copyOpen.value = true;
}

async function handleCopyScene() {
  if (!copyTarget.value || !copyForm.name.trim()) return;
  copying.value = true;
  try {
    await sceneStore.copyScene(
      copyTarget.value.sceneId,
      {
        name: copyForm.name.trim(),
        identity: copyForm.identity,
      },
      copyTarget.value.revision,
    );
    copyOpen.value = false;
    message.success(
      copyForm.identity === 'REALLOCATE'
        ? '副本已创建（已重新分配身份与端口，默认停止）'
        : '副本已创建（保留原协议身份与端口，默认停止，启动前将检查占用冲突）',
    );
  } catch (e) {
    message.error(e instanceof Error ? e.message : '复制场景失败');
  } finally {
    copying.value = false;
  }
}

async function toggleScenePower(sc: DS2Scene) {
  try {
    const action = sc.state === 'RUNNING' ? 'STOP' : 'START';
    const plan = await ds2Client.preview('runScene', {
      pathParams: { sceneId: sc.sceneId },
      revision: sc.revision,
      body: { action },
    });
    if (!plan.executable) {
      const reason = plan.issues?.map((i) => i.message || i.code).filter(Boolean).join('；') || '存在冲突或前置条件未满足';
      message.error(`无法${action === 'STOP' ? '停止' : '启动'}场景：${reason}`);
      return;
    }
    requireSucceeded(
      await ds2Client.executeAndWait('runScene', {
        pathParams: { sceneId: sc.sceneId },
        revision: sc.revision,
        planId: plan.planId,
        body: { action },
      }),
      action === 'STOP' ? '停止场景' : '启动场景',
    );
    await sceneStore.loadScenes(sceneStore.currentSceneId);
    message.success(action === 'STOP' ? '场景已停止' : '场景已启动');
  } catch (e) {
    message.error(e instanceof Error ? e.message : '场景启停失败');
  }
}

async function requestDeleteScene(sc: DS2Scene) {
  try {
    const plan = await ds2Client.preview('deleteScene', {
      pathParams: { sceneId: sc.sceneId },
      revision: sc.revision,
      body: { confirm: 'DELETE' },
    });
    planTitle.value = `删除场景「${sc.name}」`;
    planObj.value = plan;
    planConfirmWord.value = 'DELETE';
    planAction.value = async () => {
      requireSucceeded(
        await ds2Client.executeAndWait('deleteScene', {
          pathParams: { sceneId: sc.sceneId },
          revision: sc.revision,
          planId: plan.planId,
          confirm: 'YES',
          body: { confirm: 'DELETE' },
        }),
        '删除场景',
      );
      await sceneStore.loadScenes();
      message.success('场景已删除（该场景已生成的历史报告在实例级报告库中继续保留）');
    };
    planOpen.value = true;
  } catch (e) {
    message.error(e instanceof Error ? e.message : '预检删除影响失败');
  }
}

async function requestResetDemo(sc: DS2Scene) {
  try {
    const plan = await ds2Client.preview('resetDemo', {
      pathParams: { sceneId: sc.sceneId },
      revision: sc.revision,
      body: { confirm: 'RESET' },
    });
    planTitle.value = '重置体验环境';
    planObj.value = plan;
    planConfirmWord.value = 'RESET';
    planAction.value = async () => {
      requireSucceeded(
        await ds2Client.executeAndWait('resetDemo', {
          pathParams: { sceneId: sc.sceneId },
          revision: sc.revision,
          planId: plan.planId,
          confirm: 'YES',
          body: { confirm: 'RESET' },
        }),
        '重置体验环境',
      );
      await sceneStore.loadScenes();
      message.success('体验环境已重置，其他长期场景未受影响');
    };
    planOpen.value = true;
  } catch (e) {
    message.error(e instanceof Error ? e.message : '预检重置失败');
  }
}

async function executeConfirmedPlan() {
  if (!planAction.value) return;
  planExecuting.value = true;
  try {
    await planAction.value();
    planOpen.value = false;
  } catch (e) {
    message.error(e instanceof Error ? e.message : '执行失败');
  } finally {
    planExecuting.value = false;
  }
}
</script>

<template>
  <div class="space-y-4">
    <!-- Note: Page Decision 11 strictly omits any scene export/share download button -->
    <div class="flex flex-wrap items-center justify-between gap-3">
      <div>
        <h1 class="ds-page-title">场景管理</h1>
        <p class="ds-caption m-0 mt-0.5">
          多场景并行运行、本地自动保存、另存与复制（遵循页面决策 11：不提供场景打包导出或文件分享入口）
        </p>
      </div>
      <div class="flex items-center gap-2">
        <a-button type="primary" data-testid="create-scene-btn" :disabled="v2Unavailable" @click="createOpen = true">
          <Plus class="w-4 h-4 inline mr-1" />
          新建场景
        </a-button>
      </div>
    </div>

    <a-alert
      v-if="v2Unavailable"
      type="warning"
      show-icon
      message="统一控制台未挂载设备实例接口，场景管理不可用"
      description="场景管理依赖 /sim/v2 控制接口。请在以 --web 启动的设备实例控制台中使用（README 示例为 http://127.0.0.1:19760/），或以 DS_V2_ENABLED=1 重启统一控制台。"
      data-testid="scenes-v2-unavailable"
    />
    <a-alert
      v-else-if="sceneStore.error"
      type="error"
      show-icon
      :message="`场景列表加载失败：${sceneStore.error}`"
      data-testid="scenes-load-error"
    />

    <div class="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-4">
      <div
        v-for="sc in sceneStore.scenes"
        :key="sc.sceneId"
        class="ds-card ds-card-interactive p-4 flex flex-col justify-between gap-3"
        :class="sc.sceneId === sceneStore.currentSceneId ? 'border-[var(--ds-primary)]' : ''"
      >
        <div class="space-y-2">
          <div class="flex items-start justify-between gap-2">
            <div class="min-w-0">
              <div class="flex items-center gap-2">
                <span class="font-semibold truncate">{{ sc.name }}</span>
                <a-tag v-if="sc.sceneId === sceneStore.currentSceneId" color="blue" class="m-0">当前</a-tag>
                <a-tag v-if="sc.demo" color="purple" class="m-0">体验环境</a-tag>
              </div>
              <div class="ds-caption ds-mono mt-0.5">{{ sc.sceneId }} · v{{ sc.revision }}</div>
            </div>
            <a-tag :color="sc.state === 'RUNNING' ? 'green' : 'default'" class="m-0 shrink-0">
              {{ sc.state === 'RUNNING' ? '运行中' : '已停止' }}
            </a-tag>
          </div>

          <div class="grid grid-cols-3 gap-2 text-center bg-[var(--ds-canvas)] rounded-lg p-2">
            <div>
              <div class="text-base font-semibold ds-mono">{{ sc.deviceCount }}</div>
              <div class="ds-caption">设备数</div>
            </div>
            <div>
              <div class="text-base font-semibold ds-mono">{{ sc.peerCount }}</div>
              <div class="ds-caption">测试端</div>
            </div>
            <div>
              <div class="text-xs font-medium mt-1">{{ sc.autoStart ? '自启动' : '手动启' }}</div>
              <div class="ds-caption">重启策略</div>
            </div>
          </div>
        </div>

        <div class="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-[var(--ds-border)]">
          <div class="flex items-center gap-1.5">
            <a-button
              size="small"
              type="primary"
              ghost
              @click="
                () => {
                  sceneStore.selectScene(sc.sceneId);
                  router.push('/workbench');
                }
              "
            >
              切换查看
            </a-button>
            <a-button size="small" @click="toggleScenePower(sc)">
              <Square v-if="sc.state === 'RUNNING'" class="w-3 h-3 inline mr-1" />
              <Play v-else class="w-3 h-3 inline mr-1" />
              {{ sc.state === 'RUNNING' ? '停止' : '启动' }}
            </a-button>
          </div>

          <div class="flex items-center gap-1">
            <a-button size="small" type="text" title="复制场景" @click="openCopyModal(sc)">
              <Copy class="w-3.5 h-3.5" />
            </a-button>
            <a-button v-if="sc.demo" size="small" type="text" title="重置体验" @click="requestResetDemo(sc)">
              <RotateCcw class="w-3.5 h-3.5" />
            </a-button>
            <a-button
              v-else-if="sceneStore.scenes.length > 1"
              size="small"
              type="text"
              danger
              title="删除场景"
              @click="requestDeleteScene(sc)"
            >
              <Trash2 class="w-3.5 h-3.5" />
            </a-button>
          </div>
        </div>
      </div>
    </div>

    <!-- Create Scene Modal -->
    <a-modal
      v-model:open="createOpen"
      title="新建场景"
      ok-text="创建"
      cancel-text="取消"
      :confirm-loading="creating"
      @ok="handleCreateScene"
    >
      <a-form layout="vertical">
        <a-form-item label="场景名称" required>
          <a-input v-model:value="createForm.name" placeholder="例如：国标2022回归环境" />
        </a-form-item>
        <a-form-item label="内置场景模板">
          <a-select v-model:value="createForm.template">
            <a-select-option v-for="t in BUILTIN_SCENE_TEMPLATES" :key="t.id" :value="t.id">
              {{ t.name }} — {{ t.desc }}
            </a-select-option>
          </a-select>
        </a-form-item>
        <a-checkbox v-model:checked="createForm.autoStart">服务重启后自动启动此场景</a-checkbox>
      </a-form>
    </a-modal>

    <!-- Copy Scene Modal (Page Decision 12: REALLOCATE vs PRESERVE) -->
    <a-modal
      v-model:open="copyOpen"
      title="复制场景（页面决策 12）"
      ok-text="创建停止副本"
      cancel-text="取消"
      :confirm-loading="copying"
      @ok="handleCopyScene"
    >
      <a-form layout="vertical">
        <a-form-item label="副本名称" required>
          <a-input v-model:value="copyForm.name" />
        </a-form-item>
        <a-form-item label="副本身份与端口策略">
          <a-radio-group v-model:value="copyForm.identity" class="flex flex-col gap-2">
            <a-radio value="REALLOCATE">
              <span class="font-medium">重新分配（默认）</span>
              <div class="ds-caption">生成新设备/通道标识与可用端口，重映射 NVR 内部关联，可与原场景并行运行</div>
            </a-radio>
            <a-radio value="PRESERVE">
              <span class="font-medium">保留原值</span>
              <div class="ds-caption">沿用原协议身份与端口以复现特定问题；若存在占用冲突，允许保存停止副本但启动前阻止</div>
            </a-radio>
          </a-radio-group>
        </a-form-item>
      </a-form>
    </a-modal>

    <PlanConfirmModal
      v-model:open="planOpen"
      :title="planTitle"
      :plan="planObj"
      :confirm-word="planConfirmWord"
      :loading="planExecuting"
      @confirm="executeConfirmedPlan"
    />
  </div>
</template>
