import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { createPinia, setActivePinia } from 'pinia';
import { beforeEach, describe, expect, it } from 'vitest';
import { DS2_OPERATION_COUNT, DS2_OPERATIONS } from '@/api/catalog';
import { DS2ApiError, DS2Client, stripNullish } from '@/api/client';
import { ds2Api } from '@/api/ds2';
import { createOfflineMockTransport } from '@/api/mock-transport';
import { buildLabReuseKey } from '@/stores/lab';
import { resolveWorkbenchLayout, useSceneStore } from '@/stores/scene';

describe('DS2 2.0.0-rc.3 OpenAPI contract alignment', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('covers 100% of all 138 OpenAPI operations in catalog and ds2Api', () => {
    const oasPath = resolve(__dirname, '../../../docs/contracts/product-v1/openapi.json');
    const oas = JSON.parse(readFileSync(oasPath, 'utf-8'));
    const expectedIds: string[] = [];
    for (const methods of Object.values(oas.paths as Record<string, Record<string, any>>)) {
      for (const m of ['get', 'post', 'put', 'patch', 'delete']) {
        if (methods[m]?.operationId) expectedIds.push(methods[m].operationId);
      }
    }
    expect(expectedIds).toHaveLength(138);
    expect(DS2_OPERATION_COUNT).toBe(138);
    for (const id of expectedIds) {
      expect(DS2_OPERATIONS).toHaveProperty(id);
      expect(typeof (ds2Api as Record<string, unknown>)[id]).toBe('function');
    }
  });

  it('recursively strips explicit null and undefined fields before sending JSON', () => {
    const input = {
      name: 'IPC-01',
      optionalNull: null,
      nested: {
        keep: 0,
        keepFalse: false,
        dropNull: null,
        dropUndef: undefined,
        arr: ['a', null, { x: 1, y: null }],
      },
    };
    expect(stripNullish(input)).toEqual({
      name: 'IPC-01',
      nested: {
        keep: 0,
        keepFalse: false,
        arr: ['a', { x: 1 }],
      },
    });
  });

  it('sends X-DS-Token, X-DS-Run, Idempotency-Key, If-Match, and X-DS-Confirm headers accurately', async () => {
    const client = new DS2Client();
    const captured: Array<{ headers: Record<string, string>; body?: string; url: string }> = [];
    client.configure({ token: 'mem-page-token', runId: 'run-42' });
    client.setTransport(async (req) => {
      captured.push({ headers: req.headers, body: req.bodyText, url: req.url });
      return {
        status: 202,
        headers: { 'content-type': 'application/json' },
        json: {
          runId: 'run-42',
          operationId: 'op-1',
          requestId: req.headers['Idempotency-Key'],
          action: 'deleteScene',
          state: 'ACCEPTED',
          replayed: false,
          acceptedAt: new Date().toISOString(),
        },
      };
    });

    await client.invoke('deleteScene', {
      pathParams: { sceneId: 'scene-1' },
      revision: 7,
      mode: 'EXECUTE',
      planId: 'plan-99',
      confirm: 'DELETE',
      idempotencyKey: 'idem-fixed-1',
      body: { reason: null, note: 'cleanup' },
    });

    expect(captured).toHaveLength(1);
    expect(captured[0].url).toBe('/sim/v2/scenes/scene-1/delete');
    expect(captured[0].headers['X-DS-Token']).toBe('mem-page-token');
    expect(captured[0].headers['X-DS-Run']).toBe('run-42');
    expect(captured[0].headers['Idempotency-Key']).toBe('idem-fixed-1');
    expect(captured[0].headers['If-Match']).toBe('"7"');
    expect(captured[0].headers['X-DS-Mode']).toBe('EXECUTE');
    expect(captured[0].headers['X-DS-Plan']).toBe('plan-99');
    expect(captured[0].headers['X-DS-Confirm']).toBe('DELETE');
    expect(JSON.parse(captured[0].body || '{}')).toEqual({ note: 'cleanup' });
  });

  it('triggers onInstanceMismatch callback on 403 INSTANCE_MISMATCH and exposes diff on 412 STALE_REVISION', async () => {
    const client = new DS2Client();
    let mismatchSeen = '';
    client.configure({
      token: 'tok',
      runId: 'old-run',
      onInstanceMismatch: (newRunId) => {
        mismatchSeen = newRunId;
      },
    });
    client.setTransport(async () => ({
      status: 403,
      headers: {},
      json: {
        runId: 'new-run-99',
        requestId: 'err-1',
        at: new Date().toISOString(),
        effect: 'NONE',
        error: { code: 'INSTANCE_MISMATCH', message: '实例已重启' },
      },
    }));

    await expect(client.invoke('scenes')).rejects.toMatchObject({
      status: 403,
      code: 'INSTANCE_MISMATCH',
      isInstanceMismatch: true,
    });
    expect(mismatchSeen).toBe('new-run-99');

    client.setTransport(async () => ({
      status: 412,
      headers: {},
      json: {
        runId: 'new-run-99',
        requestId: 'req-2',
        at: new Date().toISOString(),
        effect: 'NONE',
        error: {
          code: 'STALE_REVISION',
          message: '配置版本已过期',
          currentRevision: 5,
          diff: [{ field: '/uppers/0/peerId', before: 'p1', after: 'p2' }],
        },
      },
    }));

    try {
      await client.invoke('configureDevice', { pathParams: { sceneId: 's1', deviceId: 'd1' }, revision: 4, body: {} });
      expect.unreachable('should throw');
    } catch (e) {
      expect(e).toBeInstanceOf(DS2ApiError);
      const err = e as DS2ApiError;
      expect(err.isRevisionConflict).toBe(true);
      expect(err.currentRevision).toBe(5);
      expect(err.diff).toHaveLength(1);
    }
  });

  it('resolves Page Decision 01/17 workbench layout boundaries and isolates preferences per scene', () => {
    expect(resolveWorkbenchLayout('auto', 0)).toBe('empty');
    expect(resolveWorkbenchLayout('auto', 1)).toBe('single');
    expect(resolveWorkbenchLayout('auto', 2)).toBe('card');
    expect(resolveWorkbenchLayout('auto', 8)).toBe('card');
    expect(resolveWorkbenchLayout('auto', 9)).toBe('list');
    expect(resolveWorkbenchLayout('card', 12)).toBe('card');
    expect(resolveWorkbenchLayout('list', 1)).toBe('list');

    const store = useSceneStore();
    store.setViewPref('card', 'scene-a');
    store.setViewPref('list', 'scene-b');
    expect(store.getViewPref('scene-a')).toBe('card');
    expect(store.getViewPref('scene-b')).toBe('list');
    expect(store.getViewPref('scene-c')).toBe('auto');
  });

  it('builds deterministic Lab reuse keys and exercises offline mock transport end-to-end', async () => {
    expect(
      buildLabReuseKey({
        sceneId: 's1',
        protocol: 'GB28181',
        initiatorId: 'p1',
        responderId: 'd1',
        channelId: 'c1',
      }),
    ).toBe('s1|GB28181|p1|d1|c1');

    // Preserve the archived rc.3 instance response. The default rc.4 transport is checked separately.
    const archived = resolve(__dirname, '../../../docs/contracts/product-v1-rc.3/mock.json');
    const { cases } = JSON.parse(readFileSync(archived, 'utf-8'));
    const mock = createOfflineMockTransport({ instance: cases['ds.v2.instance.ok'].body });
    const client = new DS2Client();
    client.setTransport(mock.transport);
    const info = await client.invoke<{ contractVersion: string }>('instance');
    expect(info.contractVersion).toBe('2.0.0-rc.3');
    const scenes = await client.invoke<{ items: Array<{ sceneId: string }> }>('scenes');
    expect(scenes.items.length).toBeGreaterThanOrEqual(3);
  });
});
