import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import * as catalog from '@/api/catalog';
import { DS2Client } from '@/api/client';
import { createOfflineMockTransport } from '@/api/mock-transport';

const base = resolve(__dirname, '../../../docs/contracts/product-v1');
const raw = readFileSync(resolve(base, 'openapi.json'));
const doc = JSON.parse(raw.toString('utf-8'));
const lock = JSON.parse(readFileSync(resolve(base, 'review-index.json'), 'utf-8'));

describe('rc.4 control-plane consumer', () => {
  it('binds to the exact OpenAPI generation and all query filters', () => {
    expect(doc.info.version).toBe('2.0.0-rc.4');
    expect(catalog.DS2_CONTRACT_VERSION).toBe(doc.info.version);
    expect(catalog.DS2_CONTRACT_SHA256).toBe(createHash('sha256').update(raw).digest('hex'));
    expect(catalog.DS2_CONTRACT_SHA256).toBe(lock.openapiSHA256);
    expect(catalog.DS2_OPERATION_LIST).toHaveLength(138);
    for (const route of catalog.DS2_OPERATION_LIST) {
      const op = doc.paths[route.path][route.method.toLowerCase()];
      expect(op.operationId).toBe(route.operationId);
      for (const place of ['path', 'query'] as const) {
        const names = op.parameters.filter((p: { in: string }) => p.in === place).map((p: { name: string }) => p.name);
        expect(route[place === 'query' ? 'queryParams' : 'pathParams'], op.operationId).toEqual(names);
      }
    }
  });

  it('offline default reports the same version as the runtime', async () => {
    const client = new DS2Client();
    client.setTransport(createOfflineMockTransport().transport);
    const info = await client.invoke<{ contractVersion: string }>('instance');
    expect(info.contractVersion).toEqual(doc.info.version);
  });
});
