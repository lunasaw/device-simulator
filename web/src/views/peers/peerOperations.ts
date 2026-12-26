import { DS2ApiError, generateIdempotencyKey } from '@/api/client';
import { ds2Api, ds2Client, type DS2InvokeOptions, type DS2OperationId } from '@/api/ds2';
import type { DS2ListResponse, DS2Operation, DS2Peer, DS2Plan } from '@/api/types';

export type EditorAction = 'CREATE' | 'CONFIGURE' | 'APPLY' | 'DISCARD' | 'DELETE';
export const operations = {
  CREATE: 'createPeer', CONFIGURE: 'configurePeer', APPLY: 'applyPeer', DISCARD: 'applyPeer', DELETE: 'deletePeer',
} as const;

export async function readAll<T>(action: DS2OperationId, options: DS2InvokeOptions = {}): Promise<T[]> {
  const items: T[] = [];
  const seen = new Set<string>();
  let cursor: string | undefined;
  do {
    const page: DS2ListResponse<T> = await ds2Api[action]({ ...options, query: { ...options.query, cursor } });
    items.push(...(page.items || []));
    cursor = page.nextCursor;
    if (cursor && seen.has(cursor)) throw new Error('分页标识重复，请重新读取');
    if (cursor) seen.add(cursor);
  } while (cursor);
  return items;
}

export async function readPeer(sceneId: string, peerId: string, listed?: DS2Peer['status']) {
  if (listed?.sceneId && listed.sceneId !== sceneId) throw new Error('测试端状态不属于当前场景');
  const row = await ds2Api.peer<DS2Peer>({ pathParams: { sceneId, peerId } });
  if (!row?.saved || !row.active || (row.status?.peerId || row.peerId) !== peerId ||
    (row.status?.sceneId || row.sceneId) !== sceneId || !row.revision) throw new Error('无法核对当前测试端的场景、身份或版本，请刷新');
  // Name and running state may change between reads, but role and source cannot.
  for (const key of ['role', 'source']) {
    if (listed?.[key] && [row.active, row.saved, row.status].some(part => part?.[key] !== listed[key])) {
      throw new Error('测试端角色或来源已变化，请刷新后重新选择');
    }
  }
  return row;
}

interface Capability { action: string; available: boolean; reason?: string; support?: string }

export async function unavailable(action: DS2OperationId, query: DS2InvokeOptions['query']) {
  let rows: Capability[];
  try {
    rows = await readAll<Capability>('capabilities', { query: { ...query, action } });
  } catch (error) {
    // Older offline catalogues may lack the lookup. An explicit refusal must never enable a write.
    if (error instanceof DS2ApiError && error.status === 404 && !error.isInstanceMismatch) return '';
    return explain(error);
  }
  const blocked = rows.find(c => c.action === action && (c.available === false || c.support === 'UNSUPPORTED'));
  return blocked ? blocked.reason || '目标不支持当前操作' : '';
}

export function redact(text: unknown, password = ''): string {
  const value = String(text ?? '');
  return (password ? value.replaceAll(password, '（已隐藏）') : value)
    .replace(/(?:proxy-)?authorization\s*:[^\r\n]*(?:\r?\n[ \t]+[^\r\n]*)*/gi, '（认证头已隐藏）')
    .replace(/(?:https?|rtsps?|sips?):(?:\/\/)?[^\s<>/]+@[^\s<>]*/gi, '（带凭据地址已隐藏）')
    .replace(/["']?(?:password|secret|token|access_token|api[_-]?key)["']?\s*[:=][^\r\n]*/gi, '（凭据已隐藏）');
}

export function explain(error: unknown, password = '') {
  if (error instanceof DS2ApiError) {
    const field = error.payload?.error.field || error.issues?.find(i => i.field)?.field;
    return redact([error.code, error.message, field, error.isStalePlan ? '请重新预览' : ''].filter(Boolean).join(' · '), password);
  }
  return redact(error instanceof Error ? error.message : '请求失败，请刷新重试', password);
}

export function safeChange(c: { field: string; before?: unknown; after?: unknown }, password: string) {
  const field = redact(c.field, password);
  if (/password|secret|authorization|token/i.test(field)) return { field: '凭据变更（内容隐藏）', before: '—', after: '—' };
  const show = (value: unknown) => typeof value === 'string' && !/^\s*(?:\{|\[)/.test(value)
    ? redact(value, password) : '—';
  return { field, before: show(c.before), after: show(c.after) };
}

export function publicPlan(plan: DS2Plan, password: string): DS2Plan {
  const safe = (s: unknown) => redact(s, password);
  return {
    ...plan,
    changes: (plan.changes || []).map(c => {
      const change = safeChange({ field: String(c.path || c.field || '配置变更'), before: c.before, after: c.after }, password);
      return { summary: change.field + ' · ' + change.before + ' → ' + change.after };
    }),
    issues: (plan.issues || []).map(i => ({ code: i.code, field: safe(i.field), message: safe(i.message) })),
    warnings: (plan.warnings || []).map(w => safe(typeof w === 'string' ? w : w.message)),
  };
}

export class UnknownWrite extends Error {}

export async function execute(action: DS2OperationId, options: DS2InvokeOptions): Promise<DS2Operation> {
  const idempotencyKey = generateIdempotencyKey(action);
  try {
    return await ds2Client.executeAndWait(action, { ...options, idempotencyKey });
  } catch (error) {
    // A 409 for a reused key refers to another payload. Its receipt cannot confirm this write.
    if (error instanceof DS2ApiError && error.status < 500) throw error;
    // A missing response is not a failed write. Only recover by the same request key.
    try {
      const op = await ds2Api.byRequest<DS2Operation>({ pathParams: { requestId: idempotencyKey } });
      if (!op.operationId) throw error;
      return ['ACCEPTED', 'RUNNING'].includes(op.state) ? await ds2Client.waitForOperation(op.operationId) : op;
    } catch {
      throw new UnknownWrite('无法确认操作结果，请用请求标识核对后再试 · ' + idempotencyKey);
    }
  }
}

export function operationFailure(op: DS2Operation, password = '') {
  if (!op?.state || op.state === 'RUNNING' || op.state === 'ACCEPTED')
    throw new UnknownWrite('操作仍待确认，请稍后核对 · ' + (op?.operationId || '未知'));
  const failure = op.results?.find(r => r.state && r.state !== 'SUCCEEDED');
  if (op.state === 'SUCCEEDED' && !failure && !['ROLLED_BACK', 'PARTIAL', 'UNKNOWN'].includes(op.effect)) return '';
  const issue = op.issue || failure?.issue as DS2Operation['issue'];
  return redact([issue?.code, issue?.message || op.state, op.effect === 'ROLLED_BACK' ? '已回退' : op.effect, op.operationId]
    .filter(Boolean).join(' · '), password);
}
