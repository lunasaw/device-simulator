/**
 * Lightweight client for ConsoleServer (/api/*) and SingleGbWeb (/manual/api/*)
 * used when the SPA is served by ConsoleServer (compose.yaml / web.Main) or SingleGbWeb.
 */

export interface LegacyConsoleStatus {
  state: string;
  runId?: string;
  gb: number;
  onvif: number;
  initialized?: number;
  registered?: number;
  failed?: number;
  released?: number;
  remoteUnconfirmed?: number;
  allocated?: number;
  inFlight?: number;
  localCleanup?: string;
  remoteCleanup?: string;
  error?: string;
  [k: string]: unknown;
}

export interface NativeConfigResponse {
  available?: boolean;
  profiles?: Array<Record<string, unknown>>;
  [k: string]: unknown;
}

function baselineHeaders(): Record<string, string> {
  const token = document.querySelector<HTMLMetaElement>('meta[name="ds-page-token"]')?.content;
  return token && token !== 'PAGE_ACCESS' ? { 'X-DS-Token': token } : {};
}

export async function fetchConsoleStatus(): Promise<LegacyConsoleStatus> {
  const res = await fetch('/api/status', { cache: 'no-store', headers: baselineHeaders() });
  if (!res.ok) throw new Error(`GET /api/status failed (${res.status})`);
  return res.json();
}

export async function postConsoleInit(params: {
  gb: number;
  onvif: number;
  rate: number;
  steady: number;
}): Promise<LegacyConsoleStatus> {
  const q = new URLSearchParams({
    gb: String(params.gb),
    onvif: String(params.onvif),
    rate: String(params.rate),
    steady: String(params.steady),
  });
  const res = await fetch(`/api/init?${q.toString()}`, { method: 'POST', cache: 'no-store', headers: baselineHeaders() });
  const body = await res.json();
  if (!res.ok) throw new Error(body?.error || `POST /api/init failed (${res.status})`);
  return body;
}

export async function postConsoleStart(): Promise<LegacyConsoleStatus> {
  const res = await fetch('/api/start', { method: 'POST', cache: 'no-store', headers: baselineHeaders() });
  const body = await res.json();
  if (!res.ok) throw new Error(body?.error || `POST /api/start failed (${res.status})`);
  return body;
}

export async function postConsoleStop(): Promise<LegacyConsoleStatus> {
  const res = await fetch('/api/stop', { method: 'POST', cache: 'no-store', headers: baselineHeaders() });
  const body = await res.json();
  if (!res.ok) throw new Error(body?.error || `POST /api/stop failed (${res.status})`);
  return body;
}

export async function fetchNativeConfig(): Promise<NativeConfigResponse | null> {
  const res = await fetch('/api/native/config', { cache: 'no-store' });
  if (res.status === 404) return null;
  if (!res.ok) return null;
  return res.json();
}

export async function fetchNativeStatus(): Promise<Record<string, unknown> | null> {
  const res = await fetch('/api/native/status', { cache: 'no-store' });
  if (!res.ok) return null;
  return res.json();
}

export async function postNativeStart(payload: Record<string, unknown>): Promise<Record<string, unknown>> {
  const res = await fetch('/api/native/start', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
    cache: 'no-store',
  });
  const body = await res.json();
  if (!res.ok) throw new Error(body?.error || `POST /api/native/start failed (${res.status})`);
  return body;
}

export async function postNativeStop(): Promise<Record<string, unknown>> {
  const res = await fetch('/api/native/stop', { method: 'POST', cache: 'no-store' });
  const body = await res.json();
  if (!res.ok) throw new Error(body?.error || `POST /api/native/stop failed (${res.status})`);
  return body;
}
