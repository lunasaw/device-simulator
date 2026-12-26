import { DS2_OPERATIONS, type DS2OperationId, type DS2OperationSpec } from './catalog';
import type { DS2Change, DS2Error, DS2Operation, DS2Plan, DS2Receipt } from './types';

export interface DS2InvokeOptions {
  pathParams?: Record<string, string | number>;
  query?: Record<string, string | number | boolean | undefined | null>;
  body?: unknown;
  idempotencyKey?: string;
  revision?: number;
  mode?: 'PREVIEW' | 'EXECUTE';
  planId?: string;
  confirm?: string;
  waitForTerminal?: boolean;
  timeoutMs?: number;
  signal?: AbortSignal;
}

export interface DS2TransportRequest {
  operation: DS2OperationSpec;
  url: string;
  method: string;
  headers: Record<string, string>;
  bodyText?: string;
  signal?: AbortSignal;
}

export interface DS2TransportResponse {
  status: number;
  headers: Record<string, string>;
  json?: unknown;
  blob?: Blob;
  text?: string;
}

export type DS2Transport = (req: DS2TransportRequest) => Promise<DS2TransportResponse>;

export class DS2ApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly requestId?: string;
  readonly runId?: string;
  readonly effect?: string;
  readonly currentRevision?: number;
  readonly changes?: DS2Change[];
  readonly diff?: Array<{ field: string; before?: unknown; after?: unknown }>;
  readonly issues?: Array<{ code?: string; message?: string; field?: string; stage?: string }>;
  readonly payload?: DS2Error;

  constructor(status: number, message: string, payload?: DS2Error) {
    super(payload?.error?.message || message);
    this.name = 'DS2ApiError';
    this.status = status;
    this.code = payload?.error?.code || `HTTP_${status}`;
    this.requestId = payload?.requestId;
    this.runId = payload?.runId;
    this.effect = payload?.effect;
    this.currentRevision = payload?.error?.currentRevision;
    this.changes = payload?.error?.changes;
    this.diff = payload?.error?.diff?.length
      ? payload.error.diff
      : payload?.error?.changes?.map((c) => ({ field: c.path, before: c.before, after: c.after }));
    this.issues = payload?.error?.issues;
    this.payload = payload;
  }

  get isInstanceMismatch(): boolean {
    return this.status === 403 && this.code === 'INSTANCE_MISMATCH';
  }

  get isRevisionConflict(): boolean {
    return this.status === 412 && this.code === 'STALE_REVISION';
  }

  get isPlanRequired(): boolean {
    return this.status === 428 && this.code === 'PLAN_REQUIRED';
  }

  get isStalePlan(): boolean {
    return this.status === 409 && this.code === 'STALE_PLAN';
  }
}

/**
 * Recursively strip undefined and null fields so outgoing JSON strictly satisfies
 * DS2's no-explicit-null rule (400 INVALID_INPUT).
 */
export function stripNullish<T>(value: T): T {
  if (value === null || value === undefined) {
    return undefined as unknown as T;
  }
  if (Array.isArray(value)) {
    return value
      .map((item) => stripNullish(item))
      .filter((item) => item !== undefined) as unknown as T;
  }
  if (typeof value === 'object') {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(value as Record<string, unknown>)) {
      if (v === null || v === undefined) continue;
      const cleaned = stripNullish(v);
      if (cleaned !== undefined) {
        out[k] = cleaned;
      }
    }
    return out as T;
  }
  return value;
}

export function generateIdempotencyKey(prefix = 'web'): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return `${prefix}-${crypto.randomUUID()}`;
  }
  return `${prefix}-${Date.now()}-${Math.random().toString(16).slice(2, 10)}`;
}

export function buildOperationUrl(
  spec: DS2OperationSpec,
  pathParams?: Record<string, string | number>,
  query?: Record<string, string | number | boolean | undefined | null>,
): string {
  let url = spec.path;
  for (const paramName of spec.pathParams) {
    const raw = pathParams?.[paramName];
    if (raw === undefined || raw === null || String(raw).length === 0) {
      throw new Error(`Missing required path parameter "${paramName}" for operation "${spec.operationId}"`);
    }
    url = url.replace(`{${paramName}}`, encodeURIComponent(String(raw)));
  }
  if (query) {
    const sp = new URLSearchParams();
    for (const [k, v] of Object.entries(query)) {
      if (v === undefined || v === null || v === '') continue;
      sp.set(k, typeof v === 'boolean' ? (v ? 'true' : 'false') : String(v));
    }
    const qs = sp.toString();
    if (qs) url += `?${qs}`;
  }
  return url;
}

const TERMINAL_STATES = new Set(['SUCCEEDED', 'FAILED', 'PARTIAL', 'CANCELLED', 'UNCONFIRMED']);

export interface DS2ClientState {
  token: string;
  runId: string;
  onInstanceMismatch?: (newRunId: string) => void;
}

const fetchTransport: DS2Transport = async (req) => {
  const response = await fetch(req.url, {
    method: req.method,
    headers: req.headers,
    body: req.bodyText,
    credentials: 'same-origin',
    cache: 'no-store',
    signal: req.signal,
  });

  const headers: Record<string, string> = {};
  response.headers.forEach((v, k) => {
    headers[k.toLowerCase()] = v;
  });

  const contentType = headers['content-type'] || '';
  if (req.operation.isBinary && response.ok && !contentType.includes('application/json')) {
    return {
      status: response.status,
      headers,
      blob: await response.blob(),
    };
  }

  const text = await response.text();
  if (!text) {
    return { status: response.status, headers, text: '' };
  }
  try {
    return { status: response.status, headers, json: JSON.parse(text), text };
  } catch {
    return { status: response.status, headers, text };
  }
};

export class DS2Client {
  private state: DS2ClientState = { token: '', runId: '' };
  private transport: DS2Transport = fetchTransport;

  configure(partial: Partial<DS2ClientState>): void {
    this.state = { ...this.state, ...partial };
  }

  getState(): Readonly<DS2ClientState> {
    return this.state;
  }

  setTransport(transport: DS2Transport | null): void {
    this.transport = transport || fetchTransport;
  }

  async invoke<T = unknown>(operationId: DS2OperationId, options: DS2InvokeOptions = {}): Promise<T> {
    const spec = DS2_OPERATIONS[operationId];
    if (!spec) {
      throw new Error(`Unknown DS2 operationId: ${String(operationId)}`);
    }

    const url = buildOperationUrl(spec, options.pathParams, options.query);
    const headers: Record<string, string> = {
      Accept: spec.isBinary ? '*/*' : 'application/json',
    };

    if (this.state.token) {
      headers['X-DS-Token'] = this.state.token;
    }
    if (spec.requiresRun && this.state.runId) {
      headers['X-DS-Run'] = this.state.runId;
    }

    let bodyText: string | undefined;
    if (spec.isWrite) {
      headers['Content-Type'] = 'application/json';
      headers['Idempotency-Key'] = options.idempotencyKey || generateIdempotencyKey(operationId);
      if (options.revision !== undefined) {
        headers['If-Match'] = `"${options.revision}"`;
      }
      if (options.mode) {
        headers['X-DS-Mode'] = options.mode;
      }
      if (options.planId) {
        headers['X-DS-Plan'] = options.planId;
      }
      if (options.confirm) {
        headers['X-DS-Confirm'] = options.confirm;
      }
      const cleaned = options.body !== undefined ? stripNullish(options.body) : {};
      bodyText = JSON.stringify(cleaned === undefined ? {} : cleaned);
    }

    const res = await this.transport({
      operation: spec,
      url,
      method: spec.method,
      headers,
      bodyText,
      signal: options.signal,
    });

    if (res.status < 200 || res.status >= 300) {
      const errPayload = res.json as DS2Error | undefined;
      // A bare 404 without the DS2 error envelope means the route itself is not mounted on this server
      // (e.g. the unified console on 18090 started without DS_V2_ENABLED=1), not a missing business object.
      const unmounted = res.status === 404 && !errPayload?.error?.code;
      const err = new DS2ApiError(
        res.status,
        unmounted
          ? `DS2 ${operationId} failed with HTTP 404：当前服务未挂载 /sim/v2 控制接口，请在设备实例控制台或启用 DS_V2_ENABLED=1 的统一控制台中操作`
          : `DS2 ${operationId} failed with HTTP ${res.status}`,
        errPayload,
      );
      if (err.isInstanceMismatch && err.runId && this.state.onInstanceMismatch) {
        this.state.onInstanceMismatch(err.runId);
      }
      throw err;
    }

    if (spec.isBinary && res.blob) {
      return res.blob as unknown as T;
    }

    if (res.status === 202 && options.waitForTerminal && options.mode !== 'PREVIEW') {
      const receipt = res.json as DS2Receipt;
      if (receipt?.operationId) {
        return (await this.waitForOperation(receipt.operationId, options.timeoutMs ?? 20_000, options.signal)) as unknown as T;
      }
    }

    return res.json as T;
  }

  async preview(operationId: DS2OperationId, options: Omit<DS2InvokeOptions, 'mode'> = {}): Promise<DS2Plan> {
    return this.invoke<DS2Plan>(operationId, { ...options, mode: 'PREVIEW', waitForTerminal: false });
  }

  async executeAndWait(operationId: DS2OperationId, options: DS2InvokeOptions = {}): Promise<DS2Operation> {
    return this.invoke<DS2Operation>(operationId, {
      ...options,
      mode: options.mode ?? (options.planId ? 'EXECUTE' : undefined),
      waitForTerminal: true,
    });
  }

  async waitForOperation(operationId: string, timeoutMs = 20_000, signal?: AbortSignal): Promise<DS2Operation> {
    const deadline = Date.now() + timeoutMs;
    let last: DS2Operation | null = null;
    while (Date.now() <= deadline) {
      if (signal?.aborted) {
        throw new Error('Operation wait aborted');
      }
      const op = await this.invoke<DS2Operation>('operation', {
        pathParams: { operationId },
        signal,
      });
      last = op;
      if (TERMINAL_STATES.has(op.state)) {
        return op;
      }
      await new Promise((r) => setTimeout(r, 120));
    }
    if (last) return last;
    throw new Error(`Timed out waiting for operation ${operationId}`);
  }
}

export const ds2Client = new DS2Client();
