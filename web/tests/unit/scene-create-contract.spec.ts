import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import Antd from 'ant-design-vue';
import { flushPromises, mount } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it } from 'vitest';
import { createRouter, createMemoryHistory } from 'vue-router';
import { DS2ApiError, DS2Client, type DS2TransportRequest } from '@/api/client';
import { ds2Client } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import { useInstanceStore } from '@/stores/instance';
import { BUILTIN_SCENE_TEMPLATES, useSceneStore } from '@/stores/scene';
import ScenesView from '@/views/scenes/ScenesView.vue';

type Schema = {
  $ref?: string;
  type?: string;
  properties?: Record<string, Schema>;
  required?: string[];
  additionalProperties?: boolean;
  enum?: string[];
};

const oas = JSON.parse(
  readFileSync(resolve(__dirname, '../../../docs/contracts/product-v1/openapi.json'), 'utf-8'),
) as { paths: Record<string, Record<string, { requestBody: { content: Record<string, { schema: Schema }> } }>> };

function deref(s: Schema): Schema {
  let cur = s;
  while (cur.$ref) {
    cur = cur.$ref
      .split('/')
      .slice(1)
      .reduce<unknown>((acc, k) => (acc as Record<string, unknown>)[k], oas) as Schema;
  }
  return cur;
}

function requestSchema(path: string, method: string): Schema {
  return deref(oas.paths[path][method].requestBody.content['application/json'].schema);
}

/** Minimal strict object check matching OpenApiSchemaValidator for flat bodies. */
function violations(schema: Schema, body: Record<string, unknown>): string[] {
  const out: string[] = [];
  const props = schema.properties || {};
  for (const req of schema.required || []) if (!(req in body)) out.push(`missing ${req}`);
  for (const [k, v] of Object.entries(body)) {
    if (!(k in props)) {
      if (schema.additionalProperties === false) out.push(`unknown ${k}`);
      continue;
    }
    const p = deref(props[k]);
    if (p.enum && !p.enum.includes(String(v))) out.push(`enum ${k}=${String(v)}`);
    if (p.type === 'boolean' && typeof v !== 'boolean') out.push(`type ${k}`);
    if (p.type === 'string' && typeof v !== 'string') out.push(`type ${k}`);
  }
  return out;
}

function recordingMock() {
  const mock = createOfflineMockTransport();
  const sent: DS2TransportRequest[] = [];
  ds2Client.setTransport(async (req) => {
    sent.push(req);
    return mock.transport(req);
  });
  return sent;
}

describe('Scene creation and template workflow contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('BUILTIN_SCENE_TEMPLATES covers 100% of OpenAPI createScene template enum values', () => {
    const schema = requestSchema('/sim/v2/scenes', 'post');
    const oasEnum = deref(schema.properties!.template).enum!;
    const ids = BUILTIN_SCENE_TEMPLATES.map((t) => t.id);
    expect(new Set(ids).size).toBe(ids.length);
    expect([...ids].sort()).toEqual([...oasEnum].sort());
  });

  it('createScene sends only {name, template} accepted by the strict OpenAPI schema and provisions DUAL objects', async () => {
    const sent = recordingMock();
    const store = useSceneStore();
    const id = await store.createScene({ name: 'Skydive测试场景', template: 'DUAL', autoStart: false });

    const posts = sent.filter((r) => r.operation.operationId === 'createScene');
    expect(posts).toHaveLength(1);
    const body = JSON.parse(posts[0].bodyText || '{}');
    expect(body).toEqual({ name: 'Skydive测试场景', template: 'DUAL' });
    expect(violations(requestSchema('/sim/v2/scenes', 'post'), body)).toEqual([]);
    // No autoStart requested -> no follow-up edit.
    expect(sent.some((r) => r.operation.operationId === 'editScene')).toBe(false);
    const created = store.scenes.find((s) => s.sceneId === id);
    expect(created?.name).toBe('Skydive测试场景');
    expect(created?.state).toBe('STOPPED');
    expect(created?.autoStart).toBe(false);
    expect(created?.deviceCount).toBe(1);
    expect(created?.peerCount).toBe(2);
    expect(store.currentSceneId).toBe(id);
  });

  it('every scene template creates the expected stopped device/peer counts', async () => {
    recordingMock();
    const store = useSceneStore();
    const expected: Array<[string, number, number, boolean]> = [
      ['EMPTY', 0, 0, false],
      ['DEMO', 1, 2, true],
      ['GB28181', 1, 1, false],
      ['ONVIF', 1, 1, false],
      ['DUAL', 1, 2, false],
      ['NVR', 2, 2, false],
      ['CASCADE', 1, 2, false],
      ['MOBILE', 1, 2, false],
      ['ALARM', 1, 2, false],
      ['FAULT', 1, 2, false],
      ['LOAD', 0, 1, false],
    ];
    for (const [tpl, devCount, peerCount, demo] of expected) {
      const id = await store.createScene({
        name: `tpl-${tpl}`,
        template: tpl as (typeof BUILTIN_SCENE_TEMPLATES)[number]['id'],
      });
      const sc = store.scenes.find((s) => s.sceneId === id);
      expect(sc, tpl).toBeDefined();
      expect(sc?.state, `${tpl}.state`).toBe('STOPPED');
      expect(sc?.demo, `${tpl}.demo`).toBe(demo);
      expect(sc?.deviceCount, `${tpl}.deviceCount`).toBe(devCount);
      expect(sc?.peerCount, `${tpl}.peerCount`).toBe(peerCount);
    }
  });

  it('the legacy {templateId, autoStart} body and unknown template are rejected by strict mock', async () => {
    const legacy = { name: 'Skydive测试场景', templateId: 'DUAL', autoStart: false };
    expect(violations(requestSchema('/sim/v2/scenes', 'post'), legacy)).toEqual(['unknown templateId', 'unknown autoStart']);

    const mock = createOfflineMockTransport();
    const client = new DS2Client();
    client.setTransport(mock.transport);
    const before = (await client.invoke<{ items: unknown[] }>('scenes')).items.length;
    const err = await client.executeAndWait('createScene', { body: legacy }).catch((e) => e);
    expect(err).toBeInstanceOf(DS2ApiError);
    expect((err as DS2ApiError).status).toBe(400);
    expect((err as DS2ApiError).code).toBe('INVALID_INPUT');

    const badTpl = await client.executeAndWait('createScene', { body: { name: 'Bad', template: 'NO_SUCH_TPL' } }).catch((e) => e);
    expect(badTpl).toBeInstanceOf(DS2ApiError);
    expect((badTpl as DS2ApiError).status).toBe(400);
    expect((await client.invoke<{ items: unknown[] }>('scenes')).items.length).toBe(before);
  });

  it('autoStart=true is applied through editScene with If-Match of the created revision', async () => {
    const sent = recordingMock();
    const store = useSceneStore();
    const id = await store.createScene({ name: '自启场景', template: 'GB28181', autoStart: true });

    const edit = sent.find((r) => r.operation.operationId === 'editScene');
    expect(edit).toBeDefined();
    expect(edit!.url).toContain(`/sim/v2/scenes/${id}`);
    expect(edit!.headers['If-Match']).toBe('"1"');
    const editBody = JSON.parse(edit!.bodyText || '{}');
    expect(editBody).toEqual({ name: '自启场景', autoStart: true });
    expect(violations(requestSchema('/sim/v2/scenes/{sceneId}', 'put'), editBody)).toEqual([]);
    const created = store.scenes.find((s) => s.sceneId === id);
    expect(created?.autoStart).toBe(true);
    expect(created?.revision).toBe(2);
  });

  it('copyScene previews first and passes If-Match and X-DS-Plan on EXECUTE', async () => {
    const sent = recordingMock();
    const store = useSceneStore();
    const srcId = await store.createScene({ name: '源双协议', template: 'DUAL' });
    const copyId = await store.copyScene(srcId!, { name: '副本', identity: 'REALLOCATE' });

    const copyReqs = sent.filter((r) => r.operation.operationId === 'copyScene');
    expect(copyReqs).toHaveLength(2);
    expect(copyReqs[0].headers['X-DS-Mode']).toBe('PREVIEW');
    expect(copyReqs[0].headers['If-Match']).toBe('"1"');
    expect(copyReqs[1].headers['X-DS-Mode']).toBe('EXECUTE');
    expect(copyReqs[1].headers['If-Match']).toBe('"1"');
    expect(copyReqs[1].headers['X-DS-Plan']).toBeTruthy();
    expect(store.scenes.find((s) => s.sceneId === copyId)?.deviceCount).toBe(1);
    expect(store.scenes.find((s) => s.sceneId === copyId)?.peerCount).toBe(2);
  });

  it('ScenesView start button previews runScene with If-Match and X-DS-Plan before executing', async () => {
    const sent = recordingMock();
    const instanceStore = useInstanceStore();
    instanceStore.entryMode = 'v2';
    const sceneStore = useSceneStore();
    await sceneStore.loadScenes();
    const sid = await sceneStore.createScene({ name: 'Skydive测试场景', template: 'DUAL' });

    const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }] });
    const wrapper = mount(ScenesView, { global: { plugins: [Antd, router] } });
    await flushPromises();

    // Find the card for our newly created DUAL scene and verify counts + click 启动
    const cards = wrapper.findAll('.ds-card');
    const targetCard = cards.find((c) => c.text().includes('Skydive测试场景'));
    expect(targetCard).toBeDefined();
    expect(targetCard!.text()).toContain('1');
    expect(targetCard!.text()).toContain('2');
    expect(targetCard!.text()).toContain('已停止');

    const startBtn = targetCard!.findAll('button').find((b) => b.text().includes('启动'));
    expect(startBtn).toBeDefined();
    await startBtn!.trigger('click');
    await flushPromises();

    const runReqs = sent.filter((r) => r.operation.operationId === 'runScene');
    expect(runReqs).toHaveLength(2);
    expect(runReqs[0].headers['X-DS-Mode']).toBe('PREVIEW');
    expect(runReqs[0].headers['If-Match']).toBe('"1"');
    expect(runReqs[1].headers['X-DS-Mode']).toBe('EXECUTE');
    expect(runReqs[1].headers['If-Match']).toBe('"1"');
    expect(runReqs[1].headers['X-DS-Plan']).toBeTruthy();
    expect(sceneStore.scenes.find((s) => s.sceneId === sid)?.state).toBe('RUNNING');
  });

  it('a non-SUCCEEDED terminal operation is surfaced as an error instead of a false success', async () => {
    const mock = createOfflineMockTransport();
    ds2Client.setTransport(async (req) => {
      if (req.operation.operationId === 'operation') {
        return {
          status: 200,
          headers: {},
          json: { operationId: 'op-x', state: 'FAILED', issue: { code: 'SCENE_LIMIT', message: '场景数已达上限' } },
        };
      }
      return mock.transport(req);
    });
    const store = useSceneStore();
    await expect(store.createScene({ name: 'X', template: 'EMPTY' })).rejects.toThrow('创建场景未成功：场景数已达上限');
  });

  it('a bare 404 (route not mounted) explains the missing /sim/v2 mount; enveloped 404 keeps the server message', async () => {
    const client = new DS2Client();
    client.setTransport(async () => ({ status: 404, headers: {}, json: { error: 'NOT_FOUND' } }));
    const bare = (await client.executeAndWait('createScene', { body: { name: 'A' } }).catch((e) => e)) as DS2ApiError;
    expect(bare.status).toBe(404);
    expect(bare.message).toContain('DS2 createScene failed with HTTP 404');
    expect(bare.message).toContain('未挂载 /sim/v2');

    client.setTransport(async () => ({
      status: 404,
      headers: {},
      json: { runId: 'r', effect: 'NONE', error: { code: 'NOT_FOUND', message: '场景不存在' } },
    }));
    const enveloped = (await client.invoke('scene', { pathParams: { sceneId: 'S9' } }).catch((e) => e)) as DS2ApiError;
    expect(enveloped.message).toBe('场景不存在');
  });

  it('console entry without /sim/v2: ScenesView warns, disables create and does not call the scenes API', async () => {
    const sent = recordingMock();
    const instanceStore = useInstanceStore();
    instanceStore.entryMode = 'console';
    instanceStore.offlineMock = false;
    const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }] });
    const wrapper = mount(ScenesView, { global: { plugins: [Antd, router] } });
    await flushPromises();

    expect(wrapper.find('[data-testid="scenes-v2-unavailable"]').exists()).toBe(true);
    expect(wrapper.find('[data-testid="create-scene-btn"]').attributes('disabled')).toBeDefined();
    expect(sent).toHaveLength(0);
  });

  it('v2 entry: ScenesView loads scenes and shows no unavailable warning', async () => {
    const sent = recordingMock();
    const instanceStore = useInstanceStore();
    instanceStore.entryMode = 'v2';
    const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:p(.*)*', component: { template: '<div />' } }] });
    const wrapper = mount(ScenesView, { global: { plugins: [Antd, router] } });
    await flushPromises();

    expect(wrapper.find('[data-testid="scenes-v2-unavailable"]').exists()).toBe(false);
    expect(wrapper.find('[data-testid="create-scene-btn"]').attributes('disabled')).toBeUndefined();
    expect(sent.some((r) => r.operation.operationId === 'scenes')).toBe(true);
  });
});
