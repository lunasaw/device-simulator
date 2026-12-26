import Antd, { message } from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createMemoryHistory, createRouter } from 'vue-router';
import { ds2Client } from '@/api/ds2';
import type { DS2Transport } from '@/api/client';
import RuntimeView from '@/views/runtime/RuntimeView.vue';

type Reply = { status: number; json?: unknown };

function transportFor(replies: Record<string, Reply>): DS2Transport {
  return async (req) => {
    const r = replies[req.operation.operationId];
    if (!r) throw new TypeError('Failed to fetch');
    return { status: r.status, headers: {}, json: r.json };
  };
}

// Shapes taken from the DS2 OpenAPI contract and RuntimeCenterService.runtimeOverview().
const CONTRACT_RUNTIME = {
  runId: 'run1',
  sampleAt: '2026-12-26T00:40:00Z',
  resources: { cpuPercent: 7, memoryBytes: 52428800, bandwidthKbps: 0, activeStreams: 0, portsUsed: 0, warnings: [] },
  checks: [{ state: 'SUCCEEDED', effect: 'NONE', target: { kind: 'INSTANCE', id: 'inst-1' } }],
  services: [
    { name: 'control-plane-v2', state: 'READY', owner: { kind: 'INSTANCE', id: 'inst-1' } },
    { name: 'onvif-device-stack', state: 'FAILED', owner: { kind: 'INSTANCE', id: 'inst-1' }, issue: { code: 'APPLY_FAILED', message: '端口冲突' } },
  ],
};
const EMPTY_PAGE = { status: 200, json: { items: [], total: 0, asOf: '2026-12-26T00:40:00Z' } };
const BARE_404 = { status: 404, json: { error: 'NOT_FOUND' } };

async function mountAt(tab = 'overview') {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/runtime', component: RuntimeView }],
  });
  await router.push({ path: '/runtime', query: { tab } });
  await router.isReady();
  const wrapper = mount(RuntimeView, { global: { plugins: [Antd, router] } });
  await flushPromises();
  return wrapper;
}

describe('Runtime Center distinguishes true empty results from unavailable sampling', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('bare 404 on all runtime routes shows "not mounted" instead of empty states', async () => {
    ds2Client.setTransport(transportFor({ runtime: BARE_404, ports: BARE_404, streams: BARE_404, logs: BARE_404 }));
    const overview = await mountAt('overview');
    expect(overview.find('[data-testid="runtime-unmounted"]').exists()).toBe(true);
    expect(overview.find('[data-testid="runtime-checks-error"]').text()).toContain('当前入口未挂载运行中心接口');
    expect(overview.find('[data-testid="runtime-services-error"]').text()).toContain('HTTP 404');
    expect(overview.find('[data-testid="runtime-resources"]').exists()).toBe(false);

    const streams = await mountAt('streams');
    expect(streams.find('[data-testid="runtime-streams-error"]').exists()).toBe(true);
    expect(streams.text()).not.toContain('当前无活跃全局媒体会话');

    const ports = await mountAt('ports');
    expect(ports.find('[data-testid="runtime-ports-error"]').exists()).toBe(true);
    expect(ports.text()).not.toContain('暂无数据');

    const logs = await mountAt('logs');
    expect(logs.find('[data-testid="runtime-logs-error"]').exists()).toBe(true);
  });

  it('network failure is reported as unreachable, not empty', async () => {
    ds2Client.setTransport(transportFor({}));
    const w = await mountAt('overview');
    expect(w.find('[data-testid="runtime-partial-failure"]').text()).toContain('4 项采样失败');
    expect(w.find('[data-testid="runtime-checks-error"]').text()).toContain('无法连接模拟器服务');
  });

  it('renders contract-shaped checks/services and explicit true-empty states', async () => {
    ds2Client.setTransport(
      transportFor({ runtime: { status: 200, json: CONTRACT_RUNTIME }, ports: EMPTY_PAGE, streams: EMPTY_PAGE, logs: EMPTY_PAGE }),
    );
    const w = await mountAt('overview');
    expect(w.find('[data-testid="runtime-unmounted"]').exists()).toBe(false);
    expect(w.find('[data-testid="runtime-partial-failure"]').exists()).toBe(false);
    const checks = w.findAll('[data-testid="runtime-check-row"]');
    expect(checks).toHaveLength(1);
    expect(checks[0].text()).toContain('INSTANCE:inst-1');
    expect(checks[0].text()).toContain('SUCCEEDED');
    const services = w.findAll('[data-testid="runtime-service-row"]');
    expect(services).toHaveLength(2);
    expect(services[0].text()).toContain('READY');
    expect(services[1].text()).toContain('APPLY_FAILED 端口冲突');
    expect(w.find('[data-testid="runtime-resources"]').text()).toContain('50 MB');
    expect(w.find('[data-testid="runtime-last-sample"]').text()).toContain('2026-12-26T00:40:00Z');

    const streams = await mountAt('streams');
    expect(streams.find('[data-testid="runtime-streams-empty"]').text()).toContain('当前无活跃全局媒体会话（采样于');
    const ports = await mountAt('ports');
    expect(ports.text()).toContain('当前无端口占用（采样于');
    const logs = await mountAt('logs');
    expect(logs.find('[data-testid="runtime-logs-empty"]').text()).toContain('服务端暂无系统日志');
  });

  it('runtime 503 with DS2 envelope marks only the overview as failed and keeps other empty states', async () => {
    ds2Client.setTransport(
      transportFor({
        runtime: { status: 503, json: { requestId: 'req-9', error: { code: 'BUSY', message: '实例正在重启' } } },
        ports: EMPTY_PAGE,
        streams: EMPTY_PAGE,
        logs: EMPTY_PAGE,
      }),
    );
    const w = await mountAt('overview');
    const alert = w.find('[data-testid="runtime-partial-failure"]');
    expect(alert.text()).toContain('1 项采样失败');
    expect(alert.text()).toContain('/sim/v2/runtime');
    expect(w.find('[data-testid="runtime-checks-error"]').text()).toContain('服务暂不可用：实例正在重启');
    expect(w.find('[data-testid="runtime-checks-error"]').text()).toContain('requestId req-9');
    const streams = await mountAt('streams');
    expect(streams.find('[data-testid="runtime-streams-empty"]').exists()).toBe(true);
  });

  it('clicking 刷新采样 re-requests all sources and gives visible feedback', async () => {
    const calls: string[] = [];
    const replies: Record<string, Reply> = { runtime: BARE_404, ports: BARE_404, streams: BARE_404, logs: BARE_404 };
    ds2Client.setTransport(async (req) => {
      calls.push(req.operation.operationId);
      const r = replies[req.operation.operationId];
      return { status: r.status, headers: {}, json: r.json };
    });
    const warn = vi.spyOn(message, 'warning').mockImplementation(() => (() => undefined) as never);
    const ok = vi.spyOn(message, 'success').mockImplementation(() => (() => undefined) as never);
    const w = await mountAt('overview');
    expect(calls.sort()).toEqual(['logs', 'ports', 'runtime', 'streams']);

    await w.find('[data-testid="runtime-refresh"]').trigger('click');
    await flushPromises();
    expect(calls).toHaveLength(8);
    expect(warn).toHaveBeenCalledWith(expect.stringContaining('当前入口未挂载运行中心接口'));

    Object.assign(replies, { runtime: { status: 200, json: CONTRACT_RUNTIME }, ports: EMPTY_PAGE, streams: EMPTY_PAGE, logs: EMPTY_PAGE });
    await w.find('[data-testid="runtime-refresh"]').trigger('click');
    await flushPromises();
    expect(ok).toHaveBeenCalledWith(expect.stringContaining('4 项接口均返回成功'));
    expect(w.find('[data-testid="runtime-unmounted"]').exists()).toBe(false);
    expect(w.findAll('[data-testid="runtime-check-row"]')).toHaveLength(1);
  });
});
