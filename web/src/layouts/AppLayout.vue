<script setup lang="ts">
import {
  Activity,
  FlaskConical,
  Gauge,
  Layers,
  LayoutDashboard,
  Menu,
  Moon,
  Network,
  PanelLeftClose,
  PanelLeftOpen,
  Play,
  RefreshCw,
  Settings,
  Sun,
  Video,
} from 'lucide-vue-next';
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { message } from 'ant-design-vue';
import { DS2_CONTRACT_VERSION } from '@/api/catalog';
import { NAV_ITEMS } from '@/router';
import { useInstanceStore } from '@/stores/instance';
import { useSceneStore } from '@/stores/scene';
import { useUiStore } from '@/stores/ui';

const route = useRoute();
const router = useRouter();
const instanceStore = useInstanceStore();
const sceneStore = useSceneStore();
const uiStore = useUiStore();

const demoModalOpen = ref(false);
const demoProtocol = ref<'GB28181' | 'ONVIF'>('GB28181');
const demoStarting = ref(false);

const iconMap: Record<string, unknown> = {
  LayoutDashboard,
  Video,
  Network,
  FlaskConical,
  Gauge,
  Layers,
  Activity,
  Settings,
};

const activeKey = computed(() => String(route.name || 'workbench'));
/** Unified console without the DS2 control plane: v2-backed actions (立即体验) would 404. */
const v2Unavailable = computed(() => instanceStore.entryMode === 'console' && !instanceStore.offlineMock);

function requestedSceneId(): string | undefined {
  const raw = route.query.sceneId;
  return typeof raw === 'string' && raw.trim() ? raw.trim() : undefined;
}

onMounted(async () => {
  await instanceStore.bootstrap();
  if (instanceStore.entryMode === 'console' && !instanceStore.offlineMock) {
    if (route.path === '/workbench' || route.path === '/') {
      router.replace({ path: '/test-center', query: { tab: 'baseline' } });
    }
    return;
  }
  if (!instanceStore.error) {
    await sceneStore.loadScenes(requestedSceneId(), {
      fallbackSceneId: instanceStore.instance?.defaultSceneId,
    });
  }
});

watch(
  () => instanceStore.instance?.runId,
  async (runId, prevRunId) => {
    if (!runId || sceneStore.loading) return;
    const restarted = Boolean(prevRunId && runId !== prevRunId);
    if (sceneStore.scenes.length === 0 || restarted) {
      await sceneStore.loadScenes(restarted ? undefined : requestedSceneId(), {
        fallbackSceneId: instanceStore.instance?.defaultSceneId,
      });
    }
  },
);

function navigate(path: string) {
  uiStore.mobileDrawerOpen = false;
  router.push(path);
}

async function handleStartDemo() {
  if (v2Unavailable.value) return;
  demoStarting.value = true;
  try {
    const res = await sceneStore.startDemo(demoProtocol.value, instanceStore.viewId);
    demoModalOpen.value = false;
    message.success(`已准备 ${demoProtocol.value} 体验环境`);
    router.push({
      path: '/lab',
      query: res.labId ? { labId: res.labId } : undefined,
    });
  } catch (e) {
    message.error(e instanceof Error ? e.message : '启动体验环境失败');
  } finally {
    demoStarting.value = false;
  }
}

async function handleSwitchOfflineMock() {
  instanceStore.enableOfflineMock();
  await instanceStore.bootstrap();
  await sceneStore.loadScenes(undefined, {
    fallbackSceneId: instanceStore.instance?.defaultSceneId,
  });
  message.info('已切换至离线冻结契约回放模式');
}
</script>

<template>
  <div class="flex h-full min-h-screen bg-[var(--ds-canvas)] text-[var(--ds-text)]">
    <!-- Desktop Sidebar (Vben 5 style, 8 fixed nav items, no account/role menu) -->
    <aside
      class="hidden md:flex flex-col shrink-0 border-r border-[var(--ds-border)] bg-[var(--ds-sidebar)] transition-[width] duration-200"
      :style="{ width: uiStore.sidebarCollapsed ? 'var(--ds-sidebar-collapsed-width)' : 'var(--ds-sidebar-width)' }"
      aria-label="主导航"
    >
      <div class="h-14 px-4 flex items-center justify-between border-b border-[var(--ds-border)]">
        <div class="flex items-center gap-2.5 overflow-hidden">
          <div class="w-8 h-8 rounded-lg bg-[var(--ds-primary)] text-white flex items-center justify-center font-bold text-sm shrink-0">
            DS
          </div>
          <div v-if="!uiStore.sidebarCollapsed" class="min-w-0">
            <div class="font-semibold text-sm leading-tight truncate">Device Simulator</div>
            <div class="ds-caption truncate">v2.0 协议仿真与调试</div>
          </div>
        </div>
      </div>

      <nav class="flex-1 p-2 space-y-1 overflow-y-auto ds-scroll-thin">
        <button
          v-for="item in NAV_ITEMS"
          :key="item.key"
          type="button"
          class="ds-pressable w-full flex items-center gap-3 px-3 py-2.5 rounded-lg text-left text-sm font-medium border-0 cursor-pointer"
          :class="
            activeKey === item.key
              ? 'bg-[var(--ds-primary-soft)] text-[var(--ds-primary)]'
              : 'bg-transparent text-[var(--ds-text-secondary)] hover:bg-black/5 dark:hover:bg-white/5'
          "
          :aria-current="activeKey === item.key ? 'page' : undefined"
          @click="navigate(item.path)"
        >
          <component :is="iconMap[item.icon]" class="w-4 h-4 shrink-0" />
          <span v-if="!uiStore.sidebarCollapsed" class="truncate">{{ item.title }}</span>
        </button>
      </nav>

      <div class="p-2 border-t border-[var(--ds-border)] flex items-center justify-between">
        <span v-if="!uiStore.sidebarCollapsed" class="ds-caption px-2 truncate ds-mono">
          {{ instanceStore.instance?.contractVersion || 'DS2 ' + DS2_CONTRACT_VERSION }}
        </span>
        <a-button
          type="text"
          size="small"
          :aria-label="uiStore.sidebarCollapsed ? '展开侧栏' : '收起侧栏'"
          @click="uiStore.sidebarCollapsed = !uiStore.sidebarCollapsed"
        >
          <PanelLeftOpen v-if="uiStore.sidebarCollapsed" class="w-4 h-4" />
          <PanelLeftClose v-else class="w-4 h-4" />
        </a-button>
      </div>
    </aside>

    <!-- Mobile Navigation Drawer -->
    <a-drawer
      v-model:open="uiStore.mobileDrawerOpen"
      placement="left"
      :width="248"
      title="Device Simulator"
      :body-style="{ padding: '12px' }"
    >
      <nav class="space-y-1" aria-label="移动端导航">
        <button
          v-for="item in NAV_ITEMS"
          :key="item.key"
          type="button"
          class="ds-pressable w-full flex items-center gap-3 px-3 py-2.5 rounded-lg text-left text-sm font-medium border-0 cursor-pointer"
          :class="
            activeKey === item.key
              ? 'bg-[var(--ds-primary-soft)] text-[var(--ds-primary)]'
              : 'bg-transparent text-[var(--ds-text-secondary)]'
          "
          @click="navigate(item.path)"
        >
          <component :is="iconMap[item.icon]" class="w-4 h-4 shrink-0" />
          <span>{{ item.title }}</span>
        </button>
      </nav>
    </a-drawer>

    <!-- Main Column -->
    <div class="flex-1 flex flex-col min-w-0">
      <!-- Translucent Apple-Design Header -->
      <header class="ds-glass-header sticky top-0 z-30 h-14 px-3 md:px-5 flex items-center justify-between gap-2">
        <div class="flex items-center gap-2 min-w-0">
          <a-button
            class="md:hidden"
            type="text"
            aria-label="打开导航菜单"
            @click="uiStore.mobileDrawerOpen = true"
          >
            <Menu class="w-4 h-4" />
          </a-button>

          <!-- Persistent Scene Selector (PRD: top-bar current scene selector) -->
          <div class="flex items-center gap-2 min-w-0">
            <span class="hidden sm:inline ds-caption shrink-0">当前场景</span>
            <a-select
              v-model:value="sceneStore.currentSceneId"
              size="middle"
              class="w-40 sm:w-56"
              placeholder="选择场景"
              :loading="sceneStore.loading"
              data-testid="scene-selector"
              @change="(val: string) => sceneStore.selectScene(val)"
            >
              <a-select-option v-for="s in sceneStore.scenes" :key="s.sceneId" :value="s.sceneId">
                <div class="flex items-center justify-between gap-2">
                  <span class="truncate">{{ s.name }}</span>
                  <a-tag :color="s.demo ? 'purple' : s.state === 'RUNNING' ? 'green' : 'default'" class="m-0 text-xs">
                    {{ s.demo ? '体验' : s.state === 'RUNNING' ? '运行' : '停止' }}
                  </a-tag>
                </div>
              </a-select-option>
            </a-select>
          </div>
        </div>

        <div class="flex items-center gap-2 shrink-0">
          <a-button
            size="small"
            type="primary"
            ghost
            data-testid="quick-demo-btn"
            @click="demoModalOpen = true"
          >
            <template #icon><Play class="w-3.5 h-3.5 inline mr-1" /></template>
            <span class="hidden sm:inline">立即体验</span>
          </a-button>

          <a-tag
            v-if="instanceStore.offlineMock"
            color="orange"
            class="m-0 hidden sm:inline-flex items-center"
          >
            离线契约回放
          </a-tag>
          <a-tag
            v-else-if="instanceStore.instance"
            color="blue"
            class="m-0 hidden lg:inline-flex items-center ds-mono"
            :title="`实例 ${instanceStore.instance.instanceId} · 运行代 ${instanceStore.instance.runId}`"
          >
            {{ instanceStore.instance.runId.slice(0, 14) }}
          </a-tag>

          <a-button
            type="text"
            size="small"
            :aria-label="uiStore.theme === 'dark' ? '切换浅色主题' : '切换深色主题'"
            @click="uiStore.toggleTheme()"
          >
            <Sun v-if="uiStore.theme === 'dark'" class="w-4 h-4" />
            <Moon v-else class="w-4 h-4" />
          </a-button>
        </div>
      </header>

      <!-- Instance Restart / Mismatch Banner (Preserves form drafts, never auto-replays writes) -->
      <a-alert
        v-if="instanceStore.mismatchRunId"
        type="warning"
        show-icon
        banner
        data-testid="instance-mismatch-banner"
        :message="`实例已重启（新运行代：${instanceStore.mismatchRunId}），当前页面表单草稿已保留，未自动重发写请求。`"
      >
        <template #action>
          <a-button size="small" type="primary" @click="instanceStore.reconnect()">
            <RefreshCw class="w-3.5 h-3.5 inline mr-1" />
            重新连接
          </a-button>
        </template>
      </a-alert>

      <!-- Connection Error Banner with One-Click Offline Mock Fallback -->
      <a-alert
        v-if="instanceStore.error && instanceStore.entryMode !== 'console'"
        type="error"
        show-icon
        banner
        :message="`控制面连接异常：${instanceStore.error}`"
      >
        <template #action>
          <div class="flex items-center gap-2">
            <a-button size="small" @click="instanceStore.reconnect()">重试连接</a-button>
            <a-button size="small" type="primary" @click="handleSwitchOfflineMock()">启用离线契约回放</a-button>
          </div>
        </template>
      </a-alert>

      <!-- Cross-Page Return Context Banner (AC-70: return to Workbench without losing scene/filters) -->
      <div
        v-if="uiStore.returnBanner"
        class="px-4 py-2 bg-[var(--ds-primary-soft)] border-b border-[var(--ds-border)] flex items-center justify-between text-xs"
      >
        <span>{{ uiStore.returnBanner.label }}</span>
        <div class="flex items-center gap-2">
          <a-button
            size="small"
            type="link"
            @click="
              () => {
                const target = uiStore.returnBanner?.to || '/workbench';
                uiStore.setReturnBanner(null);
                router.push(target);
              }
            "
          >
            返回原工作台视图
          </a-button>
          <a-button size="small" type="text" @click="uiStore.setReturnBanner(null)">忽略</a-button>
        </div>
      </div>

      <!-- View Canvas -->
      <main class="flex-1 p-3 md:p-5 overflow-x-hidden">
        <div
          v-if="!instanceStore.bootstrapped"
          class="py-12 flex flex-col items-center justify-center gap-2 ds-caption"
          data-testid="app-bootstrapping"
        >
          <a-spin size="small" />
          <span>正在连接本机实例…</span>
        </div>
        <router-view v-else />
      </main>
    </div>

    <!-- Quick Demo Modal (AC-01: GB28181 or ONVIF isolated demo without login) -->
    <a-modal
      v-model:open="demoModalOpen"
      title="快速体验（独立体验环境）"
      ok-text="启动并进入实验室"
      cancel-text="取消"
      :confirm-loading="demoStarting"
      :ok-button-props="{ disabled: v2Unavailable }"
      @ok="handleStartDemo"
    >
      <a-alert
        v-if="v2Unavailable"
        type="warning"
        show-icon
        class="mb-3"
        message="当前控制台未挂载设备实例接口（/sim/v2），无法启动快速体验"
        description="请在设备实例控制台（--web 启动）使用，或以 DS_V2_ENABLED=1 启动统一控制台。"
      />
      <p class="text-sm text-[var(--ds-text-secondary)] mb-3">
        在独立体验环境中自动准备一台示例 IPC、对应本地测试端与内置动态素材，不占用长期场景设备身份，也不访问外部平台。
      </p>
      <a-radio-group v-model:value="demoProtocol" class="w-full flex flex-col gap-2">
        <a-radio value="GB28181">
          <span class="font-medium">GB28181 体验</span>
          <span class="ds-caption ml-2">模拟 IPC + 本地测试上级，覆盖注册、目录、点播与停播</span>
        </a-radio>
        <a-radio value="ONVIF">
          <span class="font-medium">ONVIF 体验</span>
          <span class="ds-caption ml-2">模拟 IPC + 本地 ONVIF 客户端，覆盖能力查询、取流与云台</span>
        </a-radio>
      </a-radio-group>
    </a-modal>
  </div>
</template>
