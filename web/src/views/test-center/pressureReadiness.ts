import { DS2ApiError } from '@/api/client';
import type { EntryMode } from '@/api/types';

/** Preview requests that do not answer within this window surface a timeout instead of hanging silently. */
export const PRESSURE_PREVIEW_TIMEOUT_MS = 15_000;

export type PressureBlockerCode =
  | 'V2_UNMOUNTED'
  | 'INSTANCE_LOADING'
  | 'INSTANCE_UNAVAILABLE'
  | 'SCENE_LOADING'
  | 'SCENE_UNAVAILABLE'
  | 'NO_SCENE'
  | 'NO_EXISTING_DEVICES';

export interface PressureBlocker {
  code: PressureBlockerCode;
  type: 'info' | 'warning' | 'error';
  title: string;
  description: string;
}

export interface PressureReadinessInput {
  entryMode: EntryMode;
  offlineMock: boolean;
  instanceLoading: boolean;
  instanceReady: boolean;
  instanceError: string | null;
  sceneLoading: boolean;
  sceneError: string | null;
  sceneId: string;
  source?: 'TEMPORARY' | 'EXISTING';
  /** Configured device count of the current scene; null when unknown. */
  sceneDeviceCount: number | null;
}

/**
 * Explains why a test-center write (pressure preview / compatibility) cannot be sent yet.
 * Returns null when the /sim/v2 control plane, the current scene and the chosen device source are usable.
 */
export function resolvePressureBlocker(input: PressureReadinessInput): PressureBlocker | null {
  if (input.entryMode === 'console' && !input.offlineMock) {
    return {
      code: 'V2_UNMOUNTED',
      type: 'warning',
      title: '当前入口未挂载设备实例接口（/sim/v2），测试中心专项任务不可用',
      description:
        '本页由统一控制台以 console 模式提供，场景、设备、任务和报告接口均未挂载，因此未发送预览请求。请在挂载 /sim/v2 的设备实例控制台中使用（README 示例为以 --web 启动的 http://127.0.0.1:19760/）。“模拟器基线”标签仍可使用。',
    };
  }
  if (!input.offlineMock && input.instanceError) {
    return {
      code: 'INSTANCE_UNAVAILABLE',
      type: 'error',
      title: '无法连接设备实例控制面',
      description: `读取实例信息失败：${input.instanceError}。请确认服务已启动后点击顶部“重试连接”。`,
    };
  }
  if (!input.offlineMock && (input.instanceLoading || !input.instanceReady)) {
    return {
      code: 'INSTANCE_LOADING',
      type: 'info',
      title: '正在连接设备实例控制面',
      description: '实例信息返回前暂不发送预览请求。',
    };
  }
  if (input.sceneError) {
    return {
      code: 'SCENE_UNAVAILABLE',
      type: 'error',
      title: '场景列表加载失败',
      description: `${input.sceneError}。场景不可用时无法预览压测影响范围。`,
    };
  }
  if (!input.sceneId) {
    if (input.sceneLoading) {
      return {
        code: 'SCENE_LOADING',
        type: 'info',
        title: '正在加载场景列表',
        description: '场景返回前暂不发送预览请求。',
      };
    }
    return {
      code: 'NO_SCENE',
      type: 'warning',
      title: '当前没有可用场景',
      description: '压测任务归属于场景。请先在“场景管理”中创建或选择场景，再预览设备身份与影响范围。',
    };
  }
  if (input.source === 'EXISTING' && input.sceneDeviceCount !== null && input.sceneDeviceCount <= 0) {
    return {
      code: 'NO_EXISTING_DEVICES',
      type: 'warning',
      title: '当前场景没有可复用的设备',
      description: '“复用已有设备”需要场景中已配置设备。请先在“模拟设备”中创建设备，或改用“临时生成”。',
    };
  }
  return null;
}

function isAbortError(e: unknown): boolean {
  return (
    (typeof DOMException !== 'undefined' && e instanceof DOMException && e.name === 'AbortError') ||
    (e instanceof Error && (e.name === 'AbortError' || e.message === 'Operation wait aborted'))
  );
}

/** Human readable, non-secret error text for an inline alert (code and requestId kept for troubleshooting). */
export function describeTestCenterError(e: unknown, fallback: string, timedOut = false): string {
  if (timedOut || isAbortError(e)) {
    return `请求 ${Math.round(PRESSURE_PREVIEW_TIMEOUT_MS / 1000)} 秒内未返回，已停止等待。请检查本地服务是否仍在运行。`;
  }
  if (e instanceof DS2ApiError) {
    const firstIssue = e.issues?.find((i) => i?.message || i?.field);
    const issueText = firstIssue
      ? [firstIssue.field ? `[${firstIssue.field}]` : '', firstIssue.message || firstIssue.code || '']
          .filter(Boolean)
          .join(' ')
      : '';
    const meta = [e.code, `HTTP ${e.status}`, e.requestId ? `请求 ${e.requestId}` : ''].filter(Boolean).join(' · ');
    const detail = issueText && issueText !== e.message ? `：${issueText}` : '';
    return `${e.message}${detail}（${meta}）`;
  }
  if (e instanceof TypeError) {
    return `无法连接本地 Device Simulator 服务（${e.message}）`;
  }
  if (e instanceof Error && e.message) return e.message;
  return fallback;
}
