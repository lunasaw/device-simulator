import type { DS2Lab } from '@/api/types';
import { isDeviceOn, isExternalPeer, peerIdOf, peerRoleOf, channelOf } from './labContract';
import { bindingOf, resolvePair, selectedChannels } from './labPairing';

type Pair = NonNullable<ReturnType<typeof resolvePair>>;
export type LabCapability = { action: string; support: string; available: boolean; reason?: string };

export function capabilityTarget(lab: DS2Lab, { managed, controller, protocol, channelId }: Pair) {
  return {
    sceneId: lab.sceneId, labId: lab.labId, protocol, channelId,
    ...(managed.device ? { deviceId: managed.id } : { managedPeerId: managed.id }),
    peerId: peerIdOf(controller), role: peerRoleOf(controller), source: String(controller.active.source),
    profileToken: protocol === 'ONVIF' && typeof lab.pair.profileToken === 'string' ? lab.pair.profileToken : undefined,
  };
}

export function labAccess(pair: Pair | undefined, capabilities: LabCapability[]) {
  const { managed, controller, protocol, channelId } = pair || {};
  const device = managed?.device;
  const service = protocol === 'ONVIF' ? device?.status.onvif ?? device?.status.onvifState : device?.status.gb;
  const localReady = isDeviceOn(device) && service === 'READY' && device?.status.network === 'UP';
  const binding = pair && protocol === 'GB28181' ? bindingOf(pair.managed, pair.controller) : undefined;
  const validChannel = Boolean(pair && channelId && selectedChannels(pair).includes(channelId)
    && channelOf(device, channelId)?.online === true);
  const external = isExternalPeer(controller);
  const controllerReady = Boolean(controller && !external && controller.status.state === 'READY');
  const registered = protocol === 'ONVIF' || binding?.state === 'REGISTERED';
  const controllerReason = !pair ? '配对对象或协议已失效，请重新选择'
    : external ? '请在外部主控端发起协议操作，本页仅观察对方请求'
    : !device ? '当前阶段仅支持观察该测试端配对'
    : !controllerReady ? '请先启动本地主控端'
    : !localReady ? '设备协议服务未就绪'
    : !registered ? '设备未绑定当前上级或注册已失效'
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
  const canFault = localReady && validChannel && available('injectFault');
  return {
    reason: controllerReason || (!channelId ? '请明确选择通道后再点播或控制'
      : profileRequired ? '查询媒体配置后，请选择该设备的 Profile'
      : !canPlay ? capability('play')?.reason || '当前目标暂不可点播' : ''),
    canQuery: (type: string) => !controllerReason && available('query')
      && (channelControl || !['POSITION', 'PRESETS', 'PTZ_STATUS', 'STREAM_URI', 'RECORDINGS'].includes(type)),
    canPlay,
    canPtz: channelControl && available('remotePtz'),
    canStop: controllerReady && available('stopSession'),
    canSubscribe: protocol === 'ONVIF' && !controllerReason && available('subscribe'),
    canManageSubscription: protocol === 'ONVIF' && controllerReady && available('subscriptionControl'),
    canRegister: localReady && !!binding && available('registration'),
    canAlarm: localReady && validChannel && available('alarm'),
    canFault,
    canVerifyTimeout: canPlay && canFault && available('recoverFault'),
    canRecover: !!device && available('recoverFault'),
    canPreview: localReady && validChannel && available('openPreview'),
  };
}
