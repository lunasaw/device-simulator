import type { DS2Peer, DS2Relation, DS2Target } from '@/api/types';
import { readPeerId, readPeerRole, readPeerSource } from '@/components/deviceCreateContract';
import type { Upper } from './peerConfig';

function sides(pair: DS2Relation['pair']) {
  const onvif = pair.protocol === 'ONVIF';
  return { managed: onvif ? pair.responder : pair.initiator, controller: onvif ? pair.initiator : pair.responder };
}

export function entryForPeer(peer: DS2Peer, peers: DS2Peer[], relations: DS2Relation[]) {
  const peerId = readPeerId(peer);
  const role = readPeerRole(peer);
  const protocol = role.startsWith('GB_') ? 'GB28181' : 'ONVIF';
  const isController = role === 'GB_UPPER' || role === 'ONVIF_CLIENT';
  const query: Record<string, string> = { peerId, role, protocol,
    [isController ? 'controllerPeerId' : 'managedPeerId']: peerId };
  const targets = new Map<string, DS2Target>();
  const add = (target?: DS2Target) => {
    if (!target?.id || target.sceneId && target.sceneId !== (peer.status.sceneId || peer.sceneId)) return;
    if (target.kind === 'PEER') {
      const candidate = peers.find(p => readPeerId(p) === target.id);
      if (!candidate || (readPeerSource(peer) === 'EXTERNAL' && readPeerSource(candidate) === 'EXTERNAL')) return;
      const allowed = isController ? protocol === 'ONVIF' ? ['ONVIF_DEVICE'] : ['GB_DEVICE', 'GB_LOWER'] :
        [protocol === 'ONVIF' ? 'ONVIF_CLIENT' : 'GB_UPPER'];
      if (!allowed.includes(readPeerRole(candidate))) return;
    } else if (target.kind !== 'DEVICE' || !isController) return;
    targets.set(target.kind + '/' + target.id, target);
  };
  if (role === 'GB_LOWER' && readPeerSource(peer) === 'LOCAL') {
    for (const u of (peer.active?.uppers as Upper[] || [])) add({ kind: 'PEER', id: u.peerId });
  } else {
    for (const r of relations) {
      if (!r.eligible || r.state === 'EXPIRED' || r.pair.protocol !== protocol || r.origin === 'DYNAMIC_EXTERNAL') continue;
      const { managed, controller } = sides(r.pair);
      const self = isController ? controller : managed;
      if (self?.kind === 'PEER' && self.id === peerId) add(isController ? managed : controller);
    }
  }
  // Card navigation chooses a unique counterpart only. A relation's channel is not a card selection.
  if (targets.size !== 1) query.openModal = '1';
  else {
    const [target] = targets.values();
    query[target.kind === 'DEVICE' ? 'deviceId' : isController ? 'managedPeerId' : 'controllerPeerId'] = target.id!;
  }
  return query;
}

export function entryForRelation(rel: DS2Relation) {
  const { managed, controller } = sides(rel.pair);
  if (controller?.kind !== 'PEER' || !controller.id || !managed?.id ||
    !['DEVICE', 'PEER'].includes(managed.kind) || !rel.pair.protocol || !rel.eligible ||
    rel.state === 'EXPIRED' || rel.origin === 'DYNAMIC_EXTERNAL' || (rel.leaseId && rel.source !== 'LOCAL')) return;
  return {
    protocol: rel.pair.protocol, relationId: rel.relationId, peerId: controller.id,
    role: rel.pair.protocol === 'ONVIF' ? 'ONVIF_CLIENT' : 'GB_UPPER', controllerPeerId: controller.id,
    [managed.kind === 'DEVICE' ? 'deviceId' : 'managedPeerId']: managed.id,
    ...(rel.leaseId && { sceneId: controller.sceneId, bindingId: rel.bindingId, leaseId: rel.leaseId,
      runId: rel.runId, upperGeneration: rel.upperGeneration?.toString(), managedRole: rel.resolvedRole }),
    channelId: rel.pair.channelId || managed.channelId, profileToken: rel.pair.profileToken as string | undefined,
  };
}
