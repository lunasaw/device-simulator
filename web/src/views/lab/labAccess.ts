import type { DS2Lab } from '@/api/types';
import { isDeviceOn, isExternalPeer, peerIdOf, peerRoleOf, channelOf } from './labContract';
import { bindingOf, resolvePair, selectedChannels } from './labPairing';

type Pair = NonNullable<ReturnType<typeof resolvePair>>;
export type LabCapability = { action: string; support: string; available: boolean; reason?: string };

export function capabilityTarget(lab: DS2Lab, { managed, controller, protocol, channelId, leaseId }: Pair) {
  return {
    sceneId: lab.sceneId, labId: lab.labId, protocol, channelId,
    ...(managed.device ? { deviceId: managed.id } : { managedPeerId: managed.id }),
    peerId: peerIdOf(controller), role: peerRoleOf(controller), source: String(controller.active.source),
    profileToken: protocol === 'ONVIF' && typeof lab.pair.profileToken === 'string' ? lab.pair.profileToken : undefined,
    ...(leaseId ? { leaseId } : {}),
  };
}

export function labAccess(
  pair: Pair | undefined,
  capabilities: LabCapability[],
  opts: { hasSessions?: boolean; approvedExternalChannels?: string[] } = {},
) {
  const { managed, controller, protocol, channelId } = pair || {};
  const device = managed?.device;
  const managedIsDynamic = Boolean(managed?.dynamic);
  const managedIsExternal = managedIsDynamic || Boolean(managed?.peer && isExternalPeer(managed.peer));
  const managedIsLocalLower = Boolean(managed?.peer && !isExternalPeer(managed.peer));
  const service = protocol === 'ONVIF' ? device?.status.onvif ?? device?.status.onvifState : device?.status.gb;
  const localReady = isDeviceOn(device) && service === 'READY' && device?.status.network === 'UP';
  const lowerReady = Boolean(managedIsLocalLower && managed?.peer?.status.state === 'READY');
  const binding = pair && protocol === 'GB28181' ? bindingOf(pair.managed, pair.controller) : undefined;
  const dynamicActive = !managedIsDynamic || (
    managed?.dynamic?.state.state === 'REGISTERED' &&
    (!managed.dynamic.upperGeneration || !controller?.status.generation || managed.dynamic.upperGeneration === controller.status.generation) &&
    [managed.dynamic.expiresAt, managed.dynamic.state.expiresAt].every(t => !t || Date.parse(t) > Date.now())
  );
  const validChannel = Boolean(
    pair && channelId && (
      device
        ? selectedChannels(pair).includes(channelId) && channelOf(device, channelId)?.online === true
        : managedIsExternal
          ? (!opts.approvedExternalChannels?.length || opts.approvedExternalChannels.includes(channelId))
          : selectedChannels(pair).includes(channelId)
    ),
  );
  const external = isExternalPeer(controller);
  const controllerReady = Boolean(controller && !external && controller.status.state === 'READY');
  const registered = protocol === 'ONVIF' || (managedIsExternal ? dynamicActive : binding?.state === 'REGISTERED');
  const controllerReason = !pair ? '配对对象或协议已失效，请重新选择'
    : external ? '请在外部系统发起协议操作，本页仅观察真实入站信令与本地发送证据'
    : !controllerReady ? '请先启动本地主控端'
    : device && !localReady ? '设备协议服务未就绪'
    : managedIsLocalLower && !lowerReady ? '本地国标下级尚未启动'
    : !registered ? (managedIsDynamic ? '动态注册租约已失效，请刷新上级注册列表' : '被管对象未绑定当前上级或注册已失效')
    : channelId && !validChannel ? '当前通道未共享、已失效或离线' : '';
  function capability(action: string) {
    const rows = capabilities.filter(c => c.action === action);
    return rows.length === 1 ? rows[0] : undefined;
  }
  function available(action: string) {
    const row = capability(action);
    return row?.available === true && (row.support === 'SUPPORTED' || row.support === 'CONDITIONAL');
  }
  const profileRequired = protocol === 'ONVIF' && !pair?.profileToken;
  const channelControl = !controllerReason && validChannel && !profileRequired;
  const canPlay = channelControl && available('play');
  const canFault = Boolean(device && localReady && validChannel && available('injectFault'));
  const canPreviewLocal = Boolean(device && localReady && validChannel && available('openPreview'));
  const canPreviewReceiver = Boolean(
    !external && controllerReady && (device ? localReady : true) &&
    (validChannel || opts.hasSessions) && available('openPreview'),
  );
  return {
    managedSource: managedIsDynamic ? 'DYNAMIC_EXTERNAL' : managedIsExternal ? 'EXTERNAL' : 'LOCAL',
    managedIsExternal,
    managedIsLocalLower,
    reason: controllerReason || (!channelId ? '请明确选择通道后再点播或控制'
      : profileRequired ? '查询媒体配置后，请选择该设备的 Profile'
      : !canPlay ? capability('play')?.reason || '当前目标暂不可点播' : ''),
    canQuery: (type: string) => !controllerReason && available('query')
      && (channelControl || !['POSITION', 'PRESETS', 'PTZ_STATUS', 'STREAM_URI', 'RECORDINGS'].includes(type)),
    canPlay,
    canPtz: channelControl && available('remotePtz'),
    canStop: controllerReady && available('stopSession'),
    canSubscribe: !controllerReason && available('subscribe'),
    canManageSubscription: controllerReady && available('subscriptionControl'),
    canRegister: Boolean(device && localReady && binding && available('registration')),
    canLowerRegister: Boolean(managedIsLocalLower && lowerReady && binding && available('lowerRegistration')),
    canAlarm: Boolean(device && localReady && validChannel && available('alarm')),
    canFault,
    canVerifyTimeout: canPlay && canFault && available('recoverFault'),
    canRecover: Boolean(device && available('recoverFault')),
    canDeviceStop: Boolean(device && isDeviceOn(device) && available('power')),
    canPreview: canPreviewLocal,
    canPreviewLocal,
    canPreviewReceiver,
  };
}
