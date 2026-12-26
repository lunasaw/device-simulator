import { DS2ApiError, type DS2Client } from '@/api/client';
import type { DS2Backup, DS2Operation, DS2SettingsState } from '@/api/types';

/**
 * System settings & backup wiring for docs/contracts/product-v1/openapi.json (DS2 2.0.0-rc.3):
 * - GET  /sim/v2/settings            -> {active, saved, revision, activeRevision, applyState}, config = SettingsConfig
 * - PUT  /sim/v2/settings            -> PREVIEW then EXECUTE + X-DS-Plan, If-Match, body {config, apply}
 * - POST /sim/v2/settings/pending    -> PREVIEW then EXECUTE + X-DS-Plan, If-Match, body {revision, action}
 * - POST /sim/v2/backups             -> body {name} (required, 1..96, non-blank)
 * - POST /sim/v2/backups/{id}/restore-> PREVIEW/EXECUTE with identical body {sha256, confirm: 'RESTORE'}
 * - POST /sim/v2/backups/{id}/delete -> PREVIEW/EXECUTE with If-Match backup revision, body {confirm: 'DELETE'}
 */

export type SettingsConfig = Record<string, any>;

export interface SettingsForm {
  networkMode: string;
  bindIp: string;
  portFirst: number;
  portLast: number;
  gbVersion: string;
  mediaMode: string;
  maxDevices: number;
  maxSessions: number;
  maxConcurrent: number;
  reportDays: number;
  logLevel: string;
  logDays: number;
  scenesDir: string;
  nativeFixturePasswordFile: string;
}

export const BACKUP_NAME_MAX = 96;

/** Maps the contract config onto the editable form; returns null when the server did not supply a config. */
export function formFromConfig(cfg: SettingsConfig | null | undefined): SettingsForm | null {
  if (!cfg || typeof cfg !== 'object' || !cfg.network) return null;
  return {
    networkMode: String(cfg.network.mode ?? ''),
    bindIp: String(cfg.network.bindIp ?? ''),
    portFirst: Number(cfg.portFirst),
    portLast: Number(cfg.portLast),
    gbVersion: String(cfg.gbVersion ?? ''),
    mediaMode: String(cfg.media?.mode ?? ''),
    maxDevices: Number(cfg.maxDevices),
    maxSessions: Number(cfg.maxSessions),
    maxConcurrent: Number(cfg.maxConcurrent),
    reportDays: Number(cfg.reportDays),
    logLevel: String(cfg.logLevel ?? ''),
    logDays: Number(cfg.logDays),
    scenesDir: String(cfg.scenesDir ?? ''),
    nativeFixturePasswordFile: String(cfg.nativeFixturePasswordFile ?? ''),
  };
}

/**
 * Builds a full contract config (all required fields) from the saved config plus form edits.
 * Fields not exposed by the form (profiles, media streams, storage, history, autoStart…) are preserved verbatim.
 */
export function buildConfig(base: SettingsConfig, form: SettingsForm): SettingsConfig {
  // base may be a Vue reactive Proxy from ref(state); deep-clone plain JSON safely.
  const cfg: SettingsConfig = JSON.parse(JSON.stringify(base));
  cfg.network = { ...(cfg.network || {}) };
  if (form.bindIp.trim()) cfg.network.bindIp = form.bindIp.trim();
  else delete cfg.network.bindIp;
  cfg.portFirst = form.portFirst;
  cfg.portLast = form.portLast;
  cfg.gbVersion = form.gbVersion;
  cfg.media = { ...(cfg.media || {}), mode: form.mediaMode };
  cfg.maxDevices = form.maxDevices;
  cfg.maxSessions = form.maxSessions;
  cfg.maxConcurrent = form.maxConcurrent;
  cfg.reportDays = form.reportDays;
  cfg.logLevel = form.logLevel;
  cfg.logDays = form.logDays;
  const scenesDir = form.scenesDir.trim();
  if (scenesDir) cfg.scenesDir = scenesDir;
  else cfg.scenesDir = '';
  const fixturePwd = form.nativeFixturePasswordFile.trim();
  if (fixturePwd) cfg.nativeFixturePasswordFile = fixturePwd;
  else cfg.nativeFixturePasswordFile = '';
  return cfg;
}

export function validateBackupName(raw: string): string | null {
  const name = raw.trim();
  if (!name) return '请输入备份名称';
  if (name.length > BACKUP_NAME_MAX) return `备份名称不能超过 ${BACKUP_NAME_MAX} 个字符`;
  return null;
}

/** Terminal operation that did not succeed -> user-facing reason; null when SUCCEEDED. */
export function operationFailure(op: DS2Operation | null | undefined, label: string): string | null {
  if (!op) return `${label}未返回操作结果`;
  if (op.state === 'SUCCEEDED') return null;
  const resultIssue = (op.results || [])
    .map((r) => (r as { issue?: { message?: string } }).issue?.message)
    .find((m) => !!m);
  const reason = op.issue?.message || resultIssue;
  const stateText: Record<string, string> = {
    FAILED: '失败',
    PARTIAL: '部分完成',
    CANCELLED: '已取消',
    UNCONFIRMED: '结果未确认',
  };
  const head = `${label}${stateText[op.state] || `未完成（${op.state}）`}`;
  return reason ? `${head}：${reason}` : `${head}（操作 ${op.operationId}）`;
}

/** Bare 404 without a DS2 error envelope = /sim/v2 not mounted on this server (console entry). */
export function isControlPlaneMissing(e: unknown): boolean {
  return e instanceof DS2ApiError && e.status === 404 && !e.payload?.error?.code;
}

export function describeError(e: unknown, fallback: string): string {
  if (isControlPlaneMissing(e)) {
    return '当前服务未挂载 DS2 控制接口（/sim/v2 返回 404），设置与备份不可用；请以 DS_V2_ENABLED=1 启动服务后刷新';
  }
  if (e instanceof DS2ApiError) {
    const field = e.payload?.error?.field;
    const base = e.payload?.error?.message ? e.message : `${fallback}（HTTP ${e.status}）`;
    return field ? `${base}（${field}）` : base;
  }
  return e instanceof Error && e.message ? e.message : fallback;
}

export class SettingsOperationError extends Error {
  constructor(
    message: string,
    readonly operation?: DS2Operation,
  ) {
    super(message);
    this.name = 'SettingsOperationError';
  }
}

function ensureSucceeded(op: DS2Operation, label: string): DS2Operation {
  const failure = operationFailure(op, label);
  if (failure) throw new SettingsOperationError(failure, op);
  return op;
}

export async function createBackup(client: DS2Client, rawName: string): Promise<DS2Operation> {
  const invalid = validateBackupName(rawName);
  if (invalid) throw new SettingsOperationError(invalid);
  const op = await client.executeAndWait('backup', { body: { name: rawName.trim() } });
  return ensureSucceeded(op, '创建备份');
}

export async function saveSettings(
  client: DS2Client,
  state: DS2SettingsState,
  form: SettingsForm,
  apply: 'NOW' | 'LATER',
): Promise<DS2Operation> {
  const body = { config: buildConfig(state.saved as SettingsConfig, form), apply };
  const plan = await client.preview('configureSettings', { revision: state.revision, body });
  if (!plan.executable) {
    const reason = plan.issues?.map((i) => i.message).filter(Boolean).join('；');
    throw new SettingsOperationError(`设置预检未通过${reason ? `：${reason}` : ''}`);
  }
  const op = await client.executeAndWait('configureSettings', {
    revision: state.revision,
    planId: plan.planId,
    mode: 'EXECUTE',
    body,
  });
  return ensureSucceeded(op, '保存设置');
}

export async function applyPendingSettings(
  client: DS2Client,
  state: DS2SettingsState,
  action: 'APPLY' | 'DISCARD',
): Promise<DS2Operation> {
  const body = { revision: state.revision, action };
  const plan = await client.preview('applySettings', { revision: state.revision, body });
  const op = await client.executeAndWait('applySettings', {
    revision: state.revision,
    planId: plan.planId,
    mode: 'EXECUTE',
    body,
  });
  return ensureSucceeded(op, action === 'APPLY' ? '应用待生效设置' : '放弃待生效设置');
}

export function restoreBody(bk: DS2Backup) {
  return { sha256: bk.sha256, confirm: 'RESTORE' as const };
}

export function deleteBody() {
  return { confirm: 'DELETE' as const };
}

export async function executeRestore(client: DS2Client, bk: DS2Backup, planId: string): Promise<DS2Operation> {
  const op = await client.executeAndWait('restore', {
    pathParams: { backupId: bk.backupId },
    planId,
    mode: 'EXECUTE',
    // HTTP header X-DS-Confirm only accepts "YES"; the typed word goes in body.confirm.
    confirm: 'YES',
    body: restoreBody(bk),
  });
  return ensureSucceeded(op, '覆盖恢复');
}

export async function executeDelete(client: DS2Client, bk: DS2Backup, planId: string): Promise<DS2Operation> {
  const op = await client.executeAndWait('deleteBackup', {
    pathParams: { backupId: bk.backupId },
    revision: bk.revision,
    planId,
    mode: 'EXECUTE',
    // HTTP header X-DS-Confirm only accepts "YES"; the typed word goes in body.confirm.
    confirm: 'YES',
    body: deleteBody(),
  });
  return ensureSucceeded(op, '删除备份');
}
