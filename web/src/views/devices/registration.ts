import type { DS2Device, DS2Peer } from '@/api/types';
import { deviceIdOf, peerNameOf, peerRoleOf } from '@/views/lab/labContract';
import { bindingOf, labDirectory, selectedChannels } from '@/views/lab/labPairing';

export function registrationTargets(scene: string, device: DS2Device | null, peers: DS2Peer[]) {
  if (!device?.active.protocols.includes('GB28181')) return [];
  const directory = labDirectory(scene, [device], peers);
  const managed = directory.managed.get('DEVICE:' + deviceIdOf(device));
  if (!managed) return [];
  return [...directory.controllers].flatMap(([peerId, controller]) => {
    if (peerRoleOf(controller) !== 'GB_UPPER') return [];
    const binding = bindingOf(managed, controller);
    if (!binding) return [];
    const channels = selectedChannels({ managed, controller, protocol: 'GB28181' });
    return [{ peerId, name: peerNameOf(controller), bindingId: binding.bindingId, state: binding.state, channels }];
  });
}

type Target = ReturnType<typeof registrationTargets>[number];

export function deviceLabQuery(
  sceneId: string,
  device: DS2Device,
  target: Target | undefined,
  explicit: { peerId?: string; channelId?: string; protocol?: string; role?: string },
) {
  const protocols = device.active.protocols;
  const useTarget = target && (!explicit.protocol || explicit.protocol === 'GB28181')
    && (!explicit.peerId || explicit.peerId === target.peerId)
    && (!explicit.channelId || target.channels.includes(explicit.channelId));
  const protocol = explicit.protocol || (useTarget ? 'GB28181' : protocols.length === 1 ? protocols[0] : undefined);
  const peerId = explicit.peerId || (useTarget ? target.peerId : undefined);
  const channelId = explicit.channelId || (useTarget && target.channels.length === 1 ? target.channels[0] : undefined);
  const role = explicit.role || (protocol === 'GB28181' ? 'GB_DEVICE' : protocol === 'ONVIF' ? 'ONVIF_DEVICE' : undefined);
  return {
    sceneId, deviceId: deviceIdOf(device), channelId, protocol, role, peerId, controllerPeerId: peerId,
    openModal: !peerId || !protocol ? '1' : undefined,
  };
}
