import { DS2ApiError } from '@/api/client';
import type { DS2Operation } from '@/api/types';

export interface CreateDeviceOutcome {
  level: 'success' | 'warning' | 'error';
  /** Device exists after this outcome; caller refreshes the tree and closes the drawer. */
  created: boolean;
  message: string;
}

function issueText(op: DS2Operation): string {
  const issue = op.issue;
  const parts = [issue?.message, issue?.hint].filter((s): s is string => Boolean(s && String(s).trim()));
  return parts.length ? parts.join('；') : '';
}

/** Interprets the terminal (or last polled) createDevice operation instead of assuming success. */
export function describeCreateDeviceOutcome(op: DS2Operation, startNow: boolean): CreateDeviceOutcome {
  const detail = issueText(op);
  switch (op.state) {
    case 'SUCCEEDED':
      return {
        level: 'success',
        created: true,
        message: startNow ? '设备已创建并启动' : '设备配置已保存（保持关机）',
      };
    case 'PARTIAL':
      return {
        level: 'warning',
        created: true,
        message: `设备已创建，但部分步骤未完成${detail ? `：${detail}` : '，请在设备详情查看状态'}`,
      };
    case 'FAILED':
    case 'CANCELLED':
    case 'UNCONFIRMED':
      return {
        level: 'error',
        created: Boolean(op.deviceId) && op.state !== 'FAILED',
        message: `创建设备${op.state === 'CANCELLED' ? '已取消' : op.state === 'UNCONFIRMED' ? '结果未确认' : '失败'}${detail ? `：${detail}` : ''}（操作 ${op.operationId}）`,
      };
    default:
      return {
        level: 'warning',
        created: true,
        message: `创建仍在处理中（操作 ${op.operationId}，状态 ${op.state}），请勿重复提交，稍后刷新设备树查看结果`,
      };
  }
}

/** Human-readable error for transport/HTTP failures of createDevice. */
export function describeCreateDeviceError(e: unknown): string {
  if (e instanceof DS2ApiError) {
    if (e.status === 404 && e.code === 'HTTP_404' && !e.message.includes('/sim/v2')) {
      return '控制面接口不可用（HTTP 404）：服务未挂载 /sim/v2，请确认已启用 DS2 控制面';
    }
    const first = e.issues?.find((i) => i.message)?.message;
    const base = e.message || `HTTP ${e.status}`;
    return first && first !== base ? `${base}：${first}` : base;
  }
  if (e instanceof TypeError) {
    return `无法连接控制面：${e.message}`;
  }
  return e instanceof Error && e.message ? e.message : '创建设备失败';
}
