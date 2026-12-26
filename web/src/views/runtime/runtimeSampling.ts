import { DS2ApiError } from '@/api/client';

/**
 * Runtime Center sampling helpers.
 *
 * The page must never render a failed request as an empty result: every source keeps an explicit
 * state so "the service answered with nothing" (true empty) and "the service could not answer"
 * (unmounted / unreachable / error) are shown differently.
 */
export type RuntimeSource = 'runtime' | 'ports' | 'streams' | 'logs';

export const RUNTIME_SOURCE_LABELS: Record<RuntimeSource, string> = {
  runtime: '自检与服务',
  ports: '端口占用',
  streams: '全局会话',
  logs: '系统日志',
};

export const RUNTIME_SOURCE_PATHS: Record<RuntimeSource, string> = {
  runtime: '/sim/v2/runtime',
  ports: '/sim/v2/runtime/ports',
  streams: '/sim/v2/runtime/sessions',
  logs: '/sim/v2/runtime/logs',
};

export type SampleFailureKind = 'UNMOUNTED' | 'UNREACHABLE' | 'UNAVAILABLE' | 'ERROR';

export interface SampleFailure {
  kind: SampleFailureKind;
  status?: number;
  code: string;
  message: string;
  requestId?: string;
}

export type SourceState<T> =
  | { status: 'idle' }
  | { status: 'ok'; data: T; at: number }
  | { status: 'failed'; failure: SampleFailure; at: number };

/** Classify a rejected DS2 call. A bare 404 without the DS2 error envelope means the route is not mounted. */
export function classifySampleError(err: unknown): SampleFailure {
  if (err instanceof DS2ApiError) {
    const hasEnvelope = typeof err.payload?.error === 'object' && err.payload?.error !== null;
    if (err.status === 404 && !hasEnvelope) {
      return { kind: 'UNMOUNTED', status: 404, code: 'NOT_MOUNTED', message: '接口未挂载（HTTP 404）' };
    }
    if (err.status === 503 || err.status === 502 || err.status === 504) {
      return {
        kind: 'UNAVAILABLE',
        status: err.status,
        code: err.code,
        message: err.message,
        requestId: err.requestId,
      };
    }
    return { kind: 'ERROR', status: err.status, code: err.code, message: err.message, requestId: err.requestId };
  }
  const message = err instanceof Error ? err.message : String(err);
  return { kind: 'UNREACHABLE', code: 'NETWORK', message: message || '无法连接服务' };
}

export function describeFailure(f: SampleFailure): string {
  const head =
    f.kind === 'UNMOUNTED'
      ? '当前入口未挂载运行中心接口'
      : f.kind === 'UNREACHABLE'
        ? '无法连接模拟器服务'
        : f.kind === 'UNAVAILABLE'
          ? '服务暂不可用'
          : '采样失败';
  const parts = [f.status ? `HTTP ${f.status}` : '', f.code, f.requestId ? `requestId ${f.requestId}` : ''].filter(Boolean);
  const detail = f.kind === 'UNMOUNTED' ? '' : f.message;
  return `${head}${detail ? `：${detail}` : ''}${parts.length ? `（${parts.join(' · ')}）` : ''}`;
}

type Rec = Record<string, unknown>;

function str(v: unknown): string {
  return v === undefined || v === null ? '' : String(v);
}

function targetLabel(t: unknown): string {
  if (!t || typeof t !== 'object') return '';
  const o = t as Rec;
  const base = [str(o.kind), str(o.id)].filter(Boolean).join(':');
  return o.sceneId ? `${base} @${str(o.sceneId)}` : base;
}

function issueMessage(i: unknown): string {
  if (!i || typeof i !== 'object') return '';
  const o = i as Rec;
  return [str(o.code), str(o.message)].filter(Boolean).join(' ');
}

export type Tone = 'green' | 'red' | 'orange' | 'blue' | 'default';

export interface CheckRow {
  label: string;
  state: string;
  detail: string;
  tone: Tone;
}

/** DS2Result (contract) with fallback for the legacy offline-mock shape {name,status,detail}. */
export function normalizeCheck(c: Rec): CheckRow {
  const state = str(c.state ?? c.status) || 'UNKNOWN';
  const label = str(c.name) || targetLabel(c.target) || '未命名自检项';
  const detail =
    str(c.detail) || issueMessage(c.issue) || (c.effect ? `effect ${str(c.effect)}` : '');
  const tone: Tone = ['SUCCEEDED', 'PASS'].includes(state)
    ? 'green'
    : ['FAILED', 'PARTIAL', 'FAIL'].includes(state)
      ? 'red'
      : ['ACCEPTED', 'RUNNING'].includes(state)
        ? 'blue'
        : 'orange';
  return { label, state, detail, tone };
}

export interface ServiceRow {
  name: string;
  state: string;
  detail: string;
  tone: Tone;
}

export function normalizeService(s: Rec): ServiceRow {
  const state = str(s.state) || 'UNKNOWN';
  const legacy = [str(s.protocol), str(s.bind)].filter(Boolean).join(' · ');
  const detail = [legacy || targetLabel(s.owner), issueMessage(s.issue)].filter(Boolean).join(' · ');
  const tone: Tone = ['READY', 'RUNNING'].includes(state)
    ? 'green'
    : state === 'FAILED'
      ? 'red'
      : ['STARTING', 'STOPPING'].includes(state)
        ? 'orange'
        : 'default';
  return { name: str(s.name) || '未命名服务', state, detail, tone };
}

export interface ResourceSummary {
  cpuPercent: number | null;
  memoryMb: number | null;
  portsUsed: number | null;
  activeStreams: number | null;
  warnings: string[];
}

function num(v: unknown): number | null {
  return typeof v === 'number' && Number.isFinite(v) ? v : null;
}

export function normalizeResources(r: unknown): ResourceSummary {
  const o = (r && typeof r === 'object' ? r : {}) as Rec;
  const bytes = num(o.memoryBytes);
  const memoryMb = bytes !== null ? Math.round((bytes / 1048576) * 10) / 10 : num(o.memoryMb);
  const warnings = Array.isArray(o.warnings) ? (o.warnings as unknown[]).map((w) => issueMessage(w) || str(w)) : [];
  return {
    cpuPercent: num(o.cpuPercent),
    memoryMb,
    portsUsed: num(o.portsUsed),
    activeStreams: num(o.activeStreams) ?? num(o.activeSessions),
    warnings: warnings.filter(Boolean),
  };
}

export interface PortRow {
  key: string;
  addr: string;
  transport: string;
  purpose: string;
  state: string;
  owners: string;
}

export function normalizePort(p: Rec, idx: number): PortRow {
  const ip = str(p.ip ?? p.bindIp);
  const owners = Array.isArray(p.owners)
    ? (p.owners as unknown[]).map(targetLabel).filter(Boolean).join('，')
    : [str(p.sceneName), str(p.ownerName)].filter(Boolean).join(' / ');
  const transport = [str(p.protocol), str(p.transport)].filter(Boolean).join(' / ');
  const state = [str(p.state), p.shared === true ? '共享' : ''].filter(Boolean).join(' · ');
  return { key: `${ip}:${str(p.port)}:${str(p.transport)}:${idx}`, addr: `${ip}:${str(p.port)}`, transport, purpose: str(p.purpose), state, owners };
}

export interface LogRow {
  key: string;
  at: string;
  level: string;
  source: string;
  message: string;
}

export function normalizeLog(l: Rec, idx: number): LogRow {
  const source = str(l.component) || targetLabel(l.target) || str(l.operationId);
  return { key: str(l.seq) || String(idx), at: str(l.at), level: str(l.level) || 'INFO', source, message: str(l.message) };
}

export function formatClock(ms: number): string {
  const d = new Date(ms);
  const p = (n: number) => String(n).padStart(2, '0');
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}
