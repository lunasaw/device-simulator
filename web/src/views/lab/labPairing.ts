import type { LocationQuery } from 'vue-router';
import type { DS2Binding, DS2Device, DS2Lab, DS2Peer, DS2Registration, DS2Relation, DS2Target, DS2UpperBindingConfig } from '@/api/types';
import {
  buildLabPair, channelOf, channelsOf, deviceIdOf, deviceNameOf, isExternalPeer, pairSides,
  peerIdOf, peerNameOf, peerRoleForProtocol, peerRoleOf, protocolForPeer, type LabProtocol,
} from './labContract';

export type ManagedGroup = 'LOCAL_DEVICE' | 'LOCAL_LOWER' | 'EXTERNAL_MANAGED' | 'DYNAMIC_EXTERNAL';

export const MANAGED_GROUP_ORDER: readonly ManagedGroup[] = [
  'LOCAL_DEVICE',
  'LOCAL_LOWER',
  'EXTERNAL_MANAGED',
  'DYNAMIC_EXTERNAL',
];

export const MANAGED_GROUP_LABELS: Record<ManagedGroup, string> = {
  LOCAL_DEVICE: '本地模拟设备',
  LOCAL_LOWER: '本地国标下级',
  EXTERNAL_MANAGED: '外部设备或下级',
  DYNAMIC_EXTERNAL: '动态注册项',
};

export type Managed = { id: string; name: string; group: ManagedGroup } & (
  | { kind: 'DEVICE'; device: DS2Device; peer?: never; dynamic?: never }
  | { kind: 'PEER'; peer: DS2Peer; device?: never; dynamic?: never }
  | {
      kind: 'PEER';
      dynamic: DS2Registration;
      upperPeerId: string;
      leaseId: string;
      upperGeneration?: number;
      managedRole?: 'GB_DEVICE' | 'GB_LOWER';
      device?: never;
      peer?: never;
    }
);
export type LabSelection = {
  protocol: LabProtocol;
  managed?: Managed;
  controller?: DS2Peer;
  channelId?: string;
  managedRole?: 'GB_DEVICE' | 'GB_LOWER';
  profileToken?: string;
  origin?: string;
  registration?: { bindingId: string; leaseId: string; runId?: string; generation?: string; upperGeneration?: string };
};

export function managedKey(target?: DS2Target | Managed) {
  if (!target) return undefined;
  if ('upperPeerId' in target && target.dynamic) {
    return 'DYNAMIC:' + target.upperPeerId + ':' + target.id + ':' + target.leaseId;
  }
  return target.kind + ':' + target.id;
}

function validPeer(p: DS2Peer, scene: string) {
  const { role, source } = p.active || {};
  return (p.status.sceneId ?? p.sceneId) === scene && peerIdOf(p)
    && (source === 'LOCAL' || source === 'EXTERNAL')
    && (!p.status.role || p.status.role === role) && (!p.status.source || p.status.source === source)
    && (['GB_UPPER', 'GB_LOWER', 'ONVIF_CLIENT'].includes(String(role))
      || (source === 'EXTERNAL' && (role === 'GB_DEVICE' || role === 'ONVIF_DEVICE')));
}

export function labDirectory(
  scene: string,
  devices: DS2Device[],
  peers: DS2Peer[],
  registrations: DS2Registration[] = [],
) {
  const managed = new Map<string, Managed>();
  const controllers = new Map<string, DS2Peer>();
  const seen = new Set<string>();
  for (const device of devices) {
    const id = deviceIdOf(device);
    if (!id || (device.status.sceneId ?? device.sceneId) !== scene || !device.active?.protocols) continue;
    const key = 'DEVICE:' + id;
    if (seen.has(key)) managed.delete(key);
    else managed.set(key, { kind: 'DEVICE', id, name: deviceNameOf(device), group: 'LOCAL_DEVICE', device });
    seen.add(key);
  }
  for (const peer of peers) {
    if (!validPeer(peer, scene)) continue;
    const id = peerIdOf(peer);
    const key = 'PEER:' + id;
    if (seen.has(key)) {
      managed.delete(key);
      controllers.delete(id);
    } else if (peerRoleOf(peer) === peerRoleForProtocol(protocolForPeer(peer))) {
      controllers.set(id, peer);
    } else {
      const group: ManagedGroup = isExternalPeer(peer) ? 'EXTERNAL_MANAGED' : 'LOCAL_LOWER';
      managed.set(key, { kind: 'PEER', id, name: peerNameOf(peer), group, peer });
    }
    seen.add(key);
  }
  for (const reg of registrations) {
    if (reg.origin !== 'DYNAMIC_EXTERNAL' || reg.target?.kind !== 'PEER' || !reg.target.id || reg.target.sceneId !== scene) continue;
    const upperPeerId = reg.upperPeerId || reg.state?.peerId;
    const leaseId = reg.leaseId || reg.state?.leaseId;
    if (!upperPeerId || !leaseId || reg.state?.state !== 'REGISTERED') continue;
    const controller = controllers.get(upperPeerId);
    if (!controller || isExternalPeer(controller) || peerRoleOf(controller) !== 'GB_UPPER') continue;
    const upperGeneration = reg.upperGeneration ?? reg.state?.upperGeneration;
    if (upperGeneration != null && controller.status.generation != null && upperGeneration !== controller.status.generation) continue;
    if ([reg.expiresAt, reg.state?.expiresAt].some(time => time && !(Date.parse(time) > Date.now()))) continue;
    const key = 'DYNAMIC:' + upperPeerId + ':' + reg.target.id + ':' + leaseId;
    const gbLabel = reg.deviceGbId || reg.state.gbId || reg.target.id;
    managed.set(key, {
      kind: 'PEER',
      id: reg.target.id,
      name: `${gbLabel}（${reg.resolvedRole || '角色待确认'}）`,
      group: 'DYNAMIC_EXTERNAL',
      dynamic: reg,
      upperPeerId,
      leaseId,
      upperGeneration,
      managedRole: reg.resolvedRole,
    });
  }
  return { scene, managed, controllers };
}
type Directory = ReturnType<typeof labDirectory>;

export function matchesProtocol(target: Managed, protocol: LabProtocol) {
  if (target.device) return target.device.active.protocols.includes(protocol);
  if (target.dynamic) return protocol === 'GB28181';
  return protocolForPeer(target.peer) === protocol;
}

export function legalSides({ managed, controller, protocol }: LabSelection) {
  if (managed && !matchesProtocol(managed, protocol)) return false;
  if (!controller) return true;
  if (peerRoleOf(controller) !== peerRoleForProtocol(protocol)) return false;
  if (managed?.dynamic) {
    return !isExternalPeer(controller) && peerIdOf(controller) === managed.upperPeerId;
  }
  if (managed?.peer && isExternalPeer(managed.peer)) {
    const upperId = managed.peer.active.upperPeerId;
    return !isExternalPeer(controller) && (!upperId || upperId === peerIdOf(controller));
  }
  return true;
}

type Grant = { channelId: string };
function upperConfig(target: Managed, id: string) {
  if (target.dynamic) return undefined;
  const list = (target.device || target.peer).active.uppers as DS2UpperBindingConfig[] | undefined;
  const matches = list?.filter(b => b.peerId === id);
  return matches?.length === 1 ? matches[0] : undefined;
}

export function bindingOf(managed: Managed, controller: DS2Peer) {
  if (managed.dynamic) {
    return managed.upperPeerId === peerIdOf(controller) ? managed.dynamic.state : undefined;
  }
  const id = peerIdOf(controller);
  const upper = upperConfig(managed, id);
  if (!upper) return;
  const status = (managed.device || managed.peer).status;
  const bindings = (status.bindings ?? status.uppers) as DS2Binding[] | undefined;
  const matches = bindings?.filter(b => b.peerId === id);
  if (matches?.length !== 1 || !matches[0].bindingId) return;
  const binding = matches[0];
  if (upper.bindingId && binding.bindingId !== upper.bindingId) return;
  if (managed.device && binding.generation !== managed.device.status.generation) return;
  if (binding.upperGeneration != null && binding.upperGeneration !== controller.status.generation) return;
  return binding;
}

export function selectedChannels({ managed, protocol, controller }: LabSelection): string[] {
  if (!managed) return [];
  if (managed.dynamic) {
    if (controller && peerIdOf(controller) !== managed.upperPeerId) return [];
    return (managed.dynamic.catalogChannels || [])
      .map(c => String(c.target.channelId || c.target.id || ''))
      .filter(Boolean);
  }
  let ids: string[];
  if (managed.device) {
    const device = managed.device;
    ids = channelsOf(device).map(c => String(c.channelId)).filter(id =>
      channelOf(device, id) && device.active.channels.some(c => c.channelId === id && c.enabled !== false));
  } else {
    // A saved external reference is not a verified catalog or Profile mapping.
    if (isExternalPeer(managed.peer)) return [];
    const sources = managed.peer.active.sharedSources as Grant[] | undefined;
    ids = sources?.map(c => c.channelId) ?? [];
  }
  if (!controller || protocol === 'ONVIF') return ids;
  const binding = bindingOf(managed, controller);
  const grants = upperConfig(managed, peerIdOf(controller))?.grants;
  return ids.filter(id => binding?.sharedChannels?.some(c => c.channelId === id)
    && (grants === undefined || grants.some(c => c.channelId === id)));
}

export function resolvePair(dir: Directory, pair: DS2Lab['pair'], lab?: DS2Lab) {
  const { protocol, channelId } = pair;
  if (protocol !== 'GB28181' && protocol !== 'ONVIF') return;
  const sides = pairSides(pair);
  if (sides.managed?.sceneId !== dir.scene || sides.controller?.sceneId !== dir.scene
      || sides.controller.kind !== 'PEER') return;
  const controller = dir.controllers.get(sides.controller.id || '');
  if (!controller) return;
  const leaseId = typeof pair.leaseId === 'string' && pair.leaseId ? pair.leaseId : undefined;
  const managedRole = pair.managedRole === 'GB_DEVICE' || pair.managedRole === 'GB_LOWER' ? pair.managedRole : undefined;
  let managed: Managed | undefined;
  if (leaseId || managedRole) {
    if (protocol !== 'GB28181' || sides.managed.kind !== 'PEER' || isExternalPeer(controller)) return;
    if (leaseId) {
      managed = dir.managed.get('DYNAMIC:' + peerIdOf(controller) + ':' + sides.managed.id + ':' + leaseId);
    }
    if (!managed) {
      const saved = dir.managed.get('PEER:' + sides.managed.id);
      if (saved?.peer && isExternalPeer(saved.peer) && (!managedRole || peerRoleOf(saved.peer) === managedRole)) {
        managed = saved;
      }
    }
    if (!managed && leaseId && managedRole && lab && lab.leaseId === leaseId && lab.origin === 'DYNAMIC_EXTERNAL' && sides.managed.id) {
      managed = {
        kind: 'PEER',
        id: sides.managed.id,
        name: `${sides.managed.id}（动态注册）`,
        group: 'DYNAMIC_EXTERNAL',
        upperPeerId: peerIdOf(controller),
        leaseId,
        upperGeneration: lab.upperGeneration,
        managedRole,
        dynamic: {
          target: sides.managed,
          origin: 'DYNAMIC_EXTERNAL',
          resolvedRole: managedRole,
          upperPeerId: peerIdOf(controller),
          leaseId,
          upperGeneration: lab.upperGeneration,
          runId: lab.runId,
          authenticated: false,
          channelCount: 0,
          state: {
            bindingId: lab.bindingId || '',
            peerId: peerIdOf(controller),
            generation: 1,
            gbId: '',
            state: 'REGISTERED',
            heartbeat: 'FRESH',
            sharedChannels: [],
          },
        },
      };
    }
  } else {
    managed = dir.managed.get(managedKey(sides.managed)!);
  }
  if (!managed || !legalSides({ managed, controller, protocol })) return;
  if (managed.dynamic && managedRole && managed.managedRole && managed.managedRole !== managedRole) return;
  const profileToken = protocol === 'ONVIF' && typeof pair.profileToken === 'string' ? pair.profileToken : undefined;
  return {
    managed,
    controller,
    protocol: protocol as LabProtocol,
    channelId,
    profileToken,
    leaseId: leaseId ?? (managed.dynamic ? managed.leaseId : undefined),
    managedRole: managedRole ?? (managed.dynamic ? managed.managedRole : undefined),
  };
}

// A local registration link identifies the observation that was selected.
// The lease is checked against a fresh upper read, never sent as an external Pair lease.
const registrationKeys = ['bindingId', 'leaseId', 'generation', 'upperGeneration', 'runId', 'managedRole'];
export function isRegistrationLink(query: LocationQuery) {
  return registrationKeys.some(key => key in query);
}

function registeredSelection(choice: LabSelection, query: LocationQuery, relation?: DS2Relation): LabSelection | undefined {
  const { managed, controller } = choice;
  if (!managed || !controller || choice.protocol !== 'GB28181' || query.openModal || query.labId ||
      isExternalPeer(controller)) return;
  if (managed.dynamic || (managed.peer && isExternalPeer(managed.peer))) {
    const requestedRole = typeof query.managedRole === 'string' ? query.managedRole : undefined;
    const role = (requestedRole === 'GB_DEVICE' || requestedRole === 'GB_LOWER' ? requestedRole : undefined)
      ?? (managed.dynamic ? managed.managedRole : (peerRoleOf(managed.peer) as 'GB_DEVICE' | 'GB_LOWER'));
    if (query.role && query.role !== 'GB_UPPER') return;
    if (requestedRole && requestedRole !== 'GB_DEVICE' && requestedRole !== 'GB_LOWER') return;
    if (managed.dynamic?.resolvedRole && role && managed.dynamic.resolvedRole !== role) return;
    const leaseId = relation?.leaseId ?? (typeof query.leaseId === 'string' ? query.leaseId : managed.dynamic?.leaseId);
    const bindingId = relation?.bindingId ?? (typeof query.bindingId === 'string' ? query.bindingId : managed.dynamic?.state.bindingId);
    if (!leaseId || !bindingId || !role) return;
    const { runId, generation, upperGeneration } = query as Record<string, string>;
    return {
      ...choice,
      managedRole: role,
      origin: managed.dynamic ? 'DYNAMIC_EXTERNAL' : 'EXTERNAL_PEER',
      registration: {
        bindingId,
        leaseId,
        generation,
        runId: relation?.runId ?? runId,
        upperGeneration: relation?.upperGeneration?.toString() ?? upperGeneration,
      },
    };
  }
  const role = managed.device ? 'GB_DEVICE' : 'GB_LOWER';
  if ((query.role && query.role !== 'GB_UPPER') || (query.managedRole && query.managedRole !== role)) return;
  if (relation) {
    if (relation.source !== 'LOCAL' || relation.state !== 'READY' ||
        relation.origin !== (managed.device ? 'LOCAL_DEVICE' : 'LOCAL_LOWER') ||
        (relation.resolvedRole && relation.resolvedRole !== role)) return;
    for (const key of ['bindingId', 'leaseId', 'runId', 'upperGeneration'] as const) {
      if (key in query && query[key] !== String(relation[key])) return;
    }
  }
  const bindingId = relation ? relation.bindingId : query.bindingId;
  const leaseId = relation ? relation.leaseId : query.leaseId;
  if (typeof bindingId !== 'string' || !bindingId || typeof leaseId !== 'string' || !leaseId) return;
  const { runId, generation, upperGeneration } = query as Record<string, string>;
  return { ...choice, registration: { bindingId, leaseId, generation, runId: relation?.runId ?? runId,
    upperGeneration: relation?.upperGeneration?.toString() ?? upperGeneration } };
}

export function currentRegistration(scene: string, selection: LabSelection, rows: DS2Registration[], runId?: string) {
  const { managed, controller, registration: link } = selection;
  if (!managed || !controller || !link || controller.status.state !== 'READY' || isExternalPeer(controller)) return false;
  const upperId = peerIdOf(controller);
  const matches = rows.filter(r => r.state?.bindingId === link.bindingId);
  if (matches.length !== 1) return false;
  const row = matches[0];
  const { state, target } = row;
  const upperGeneration = row.upperGeneration ?? state.upperGeneration;

  if (managed.dynamic || (managed.peer && isExternalPeer(managed.peer))) {
    const chosenRole = selection.managedRole ?? (managed.dynamic ? managed.managedRole : (peerRoleOf(managed.peer) as 'GB_DEVICE' | 'GB_LOWER'));
    if (target?.sceneId !== scene || target.kind !== 'PEER' || target.id !== managed.id) return false;
    if (row.origin !== 'DYNAMIC_EXTERNAL' && row.origin !== 'EXTERNAL_PEER') return false;
    if (!chosenRole || (row.resolvedRole && row.resolvedRole !== chosenRole)) return false;
    if (row.upperPeerId !== upperId || state.peerId !== upperId || state.state !== 'REGISTERED') return false;
    if (!upperGeneration || (controller.status.generation != null && upperGeneration !== controller.status.generation) ||
        (state.upperGeneration != null && state.upperGeneration !== upperGeneration) ||
        (link.upperGeneration && link.upperGeneration !== String(upperGeneration)) ||
        (link.runId && row.runId !== link.runId) || (runId && row.runId && row.runId !== runId)) return false;
    if ((row.leaseId ?? state.leaseId) !== link.leaseId ||
        (state.leaseId != null && state.leaseId !== link.leaseId)) return false;
    return [row.expiresAt, state.expiresAt].every(time => time === undefined || Date.parse(time) > Date.now());
  }

  const owner = managed.device || managed.peer;
  if ((managed.device ? owner.status.gb : owner.status.state) !== 'READY') return false;
  const binding = bindingOf(managed, controller);
  if (!binding || binding.bindingId !== link.bindingId || binding.state !== 'REGISTERED' ||
      binding.generation !== owner.status.generation || !(binding.generation > 0)) return false;

  const gbId = upperConfig(managed, upperId)?.gbId ?? (managed.device ? managed.device.active.identity?.gbId : owner.active.gbId);
  if (target?.sceneId !== scene || target.kind !== managed.kind || target.id !== managed.id ||
      (target.bindingId != null && target.bindingId !== link.bindingId) ||
      (target.generation != null && target.generation !== binding.generation) ||
      row.origin !== (managed.device ? 'LOCAL_DEVICE' : 'LOCAL_LOWER') ||
      row.resolvedRole !== (managed.device ? 'GB_DEVICE' : 'GB_LOWER') ||
      row.upperPeerId !== upperId || state.peerId !== upperId || state.state !== 'REGISTERED' ||
      state.generation !== binding.generation || state.gbId !== binding.gbId || row.deviceGbId !== binding.gbId ||
      (gbId !== undefined && gbId !== binding.gbId)) return false;
  if (!upperGeneration || upperGeneration !== controller.status.generation ||
      (state.upperGeneration != null && state.upperGeneration !== upperGeneration) ||
      (link.upperGeneration && link.upperGeneration !== String(upperGeneration)) ||
      (link.generation && link.generation !== String(binding.generation)) ||
      (link.runId && row.runId !== link.runId) || (runId && row.runId !== runId)) return false;
  if ((row.leaseId ?? state.leaseId) !== link.leaseId ||
      (state.leaseId != null && state.leaseId !== link.leaseId) ||
      (binding.leaseId != null && binding.leaseId !== link.leaseId)) return false;
  return [row.expiresAt, state.expiresAt, binding.expiresAt].every(time => time === undefined || Date.parse(time) > Date.now());
}

export function observation(scene: string, selection: LabSelection) {
  const { protocol, managed, controller, channelId } = selection;
  if (!managed || !controller || !legalSides(selection)) return;
  if (managed.dynamic) {
    const role = selection.managedRole ?? managed.managedRole;
    if (!role || !managed.leaseId) return;
    if (channelId && !selectedChannels(selection).includes(channelId)) return;
    const pair = buildLabPair(scene, 'GB28181', managed, peerIdOf(controller), channelId);
    if (managed.upperGeneration) pair.responder = { ...pair.responder, generation: managed.upperGeneration };
    pair.managedRole = role;
    pair.leaseId = managed.leaseId;
    return pair;
  }
  if (channelId && !(managed.peer && isExternalPeer(managed.peer)) && !selectedChannels(selection).includes(channelId)) return;
  const pair = buildLabPair(scene, protocol, managed, peerIdOf(controller), channelId);
  if (protocol === 'ONVIF' && selection.profileToken) pair.profileToken = selection.profileToken;
  return pair;
}

// A single endpoint may only inherit a unique actual association. A relation's
// channel is not an operator selection, and unrelated local peers are not bindings.
function associations(dir: Directory, choice: LabSelection, relations: DS2Relation[], fixedProtocol?: string) {
  const candidates = new Map<string, LabSelection>();
  function consider(managed: Managed, controller: DS2Peer) {
    const protocol = protocolForPeer(controller);
    if (fixedProtocol && fixedProtocol !== protocol) return;
    if ((choice.managed && choice.managed !== managed) || (choice.controller && choice.controller !== controller)) return;
    const option = { ...choice, managed, controller, protocol };
    if (!legalSides(option)) return;
    if (protocol === 'GB28181' && !managed.dynamic && !isExternalPeer(managed.peer)) {
      const binding = bindingOf(managed, controller);
      if (!binding || binding.state === 'EXPIRED') return;
    }
    candidates.set(managedKey(managed) + '|' + peerIdOf(controller), option);
  }
  for (const target of choice.managed ? [choice.managed] : dir.managed.values()) {
    if (target.dynamic) continue;
    const uppers = (target.device || target.peer).active.uppers as DS2UpperBindingConfig[] | undefined;
    for (const upper of uppers || []) {
      const controller = dir.controllers.get(upper.peerId);
      if (controller && peerRoleOf(controller) === 'GB_UPPER') consider(target, controller);
    }
  }
  for (const relation of relations) {
    if (!relation.eligible || relation.state !== 'READY' || relation.leaseId || !relation.pair.protocol) continue;
    const pair = resolvePair(dir, relation.pair as DS2Lab['pair']);
    if (pair) consider(pair.managed, pair.controller);
  }
  return candidates.size === 1 ? candidates.values().next().value : undefined;
}

export function matchesLabLink(dir: Directory, query: LocationQuery, lab: DS2Lab) {
  const selected = resolvePair(dir, lab.pair, lab);
  if (!selected || (lab.leaseId && !selected.managed.dynamic && !isExternalPeer(selected.managed.peer)) || isRegistrationLink(query)) return false;
  const { managed, controller, protocol, channelId, profileToken } = selected;
  const expected: Record<string, unknown> = {
    sceneId: dir.scene, protocol, channelId, profileToken, relationId: lab.relationId,
    deviceId: managed.device && managed.id, managedPeerId: !managed.device && managed.id,
    controllerPeerId: peerIdOf(controller), leaseId: lab.leaseId,
  };
  if ('peerId' in query && query.peerId !== expected.controllerPeerId && query.peerId !== expected.managedPeerId) return false;
  return Object.keys(expected).every(k => !(k in query) || query[k] === expected[k]);
}

export function labEntry(dir: Directory, query: LocationQuery, relations: DS2Relation[]): LabSelection | undefined {
  const keys = ['sceneId', 'labId', 'relationId', 'deviceId', 'peerId', 'controllerPeerId', 'managedPeerId', 'channelId', 'protocol', 'origin', ...registrationKeys];
  if (keys.some(k => k in query && (typeof query[k] !== 'string' || !query[k]))
      || (query.sceneId && query.sceneId !== dir.scene) || 'profileToken' in query) return;
  const { deviceId, peerId, managedPeerId, controllerPeerId, channelId, protocol, relationId, leaseId, origin, managedRole } = query as Record<string, string>;
  if (protocol !== undefined && protocol !== 'GB28181' && protocol !== 'ONVIF') return;
  let managedId = managedPeerId;
  let controllerId = controllerPeerId;
  if (peerId) {
    if (dir.controllers.has(peerId)) {
      if (controllerId && controllerId !== peerId) return;
      controllerId = peerId;
    } else {
      if (managedId && managedId !== peerId) return;
      managedId = peerId;
    }
  }
  if (managedId && deviceId) return;
  const controller = controllerId ? dir.controllers.get(controllerId) : undefined;
  let managed: Managed | undefined;
  if (deviceId) {
    managed = dir.managed.get('DEVICE:' + deviceId);
  } else if (managedId) {
    if (controllerId && leaseId) {
      managed = dir.managed.get('DYNAMIC:' + controllerId + ':' + managedId + ':' + leaseId);
    }
    if (!managed) managed = dir.managed.get('PEER:' + managedId);
  }
  if (((deviceId || managedId) && !managed) || (controllerId && !controller)) return;
  const endpoint = controller || (!managed?.dynamic ? managed?.peer : undefined);
  const choice: LabSelection = {
    protocol: protocol === 'ONVIF' || protocol === 'GB28181' ? protocol
      : endpoint ? protocolForPeer(endpoint)
      : managed && !matchesProtocol(managed, 'GB28181') ? 'ONVIF' : 'GB28181',
    managed,
    controller,
    channelId,
    origin,
    managedRole: managedRole === 'GB_DEVICE' || managedRole === 'GB_LOWER' ? managedRole : undefined,
  };
  if (!legalSides(choice) || (channelId && !managed && !relationId)) return;
  if (relationId) {
    const rows = relations.filter(r => r.relationId === relationId);
    const row = rows[0];
    if (rows.length !== 1 || !row.eligible || row.state === 'EXPIRED') return;
    if (row.origin === 'DYNAMIC_EXTERNAL' && (!row.resolvedRole || !row.leaseId)) return;
    const matched = resolvePair(dir, row.pair as DS2Lab['pair']);
    if (!matched || (managed && matched.managed !== managed) || (controller && matched.controller !== controller)
        || (protocol && protocol !== matched.protocol) || (channelId && matched.channelId && matched.channelId !== channelId)) return;
    const selection = { ...matched, channelId };
    return row.leaseId || isRegistrationLink(query) ? registeredSelection(selection, query, row) : selection;
  }
  if (isRegistrationLink(query)) return registeredSelection(choice, query);
  if (!query.openModal && Boolean(managed) !== Boolean(controller)) {
    return associations(dir, choice, relations, protocol) || choice;
  }
  return choice;
}
