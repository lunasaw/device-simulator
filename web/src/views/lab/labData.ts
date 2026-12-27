import { ds2Api } from '@/api/ds2';
import type { DS2Device, DS2ListResponse, DS2Peer, DS2Registration, DS2Relation } from '@/api/types';
import { deviceIdOf, peerIdOf } from './labContract';
import { readPeer } from '../peers/peerOperations';

async function allPages<T>(load: (cursor?: string) => Promise<DS2ListResponse<T>>) {
  const items: T[] = [];
  const cursors = new Set<string>();
  let cursor: string | undefined;
  do {
    const page = await load(cursor);
    items.push(...page.items);
    cursor = page.nextCursor;
    if (cursor && cursors.has(cursor)) throw new Error('列表分页异常，请重新加载');
    if (cursor) cursors.add(cursor);
  } while (cursor);
  return items;
}

export function loadRelations(sceneId: string) {
  return allPages(cursor => ds2Api.relations<DS2ListResponse<DS2Relation>>({
    pathParams: { sceneId }, query: { cursor, limit: 200, includeCandidates: false },
  }));
}

export function loadRegistrations(sceneId: string, peerId: string, bindingId?: string) {
  return allPages(cursor => ds2Api.registrations<DS2ListResponse<DS2Registration>>({
    pathParams: { sceneId, peerId }, query: { ...(bindingId ? { bindingId } : {}), cursor, limit: 200 },
  }));
}

export async function loadUpperRegistrations(sceneId: string, peers: DS2Peer[]) {
  const uppers = peers.filter(p => p.active?.source === 'LOCAL' && p.active?.role === 'GB_UPPER');
  const pages = await Promise.all(
    uppers.map(p => {
      const id = peerIdOf(p);
      return id ? loadRegistrations(sceneId, id).catch(() => [] as DS2Registration[]) : Promise.resolve([] as DS2Registration[]);
    }),
  );
  return pages.flat();
}

// The rc.4 lists return state rows. Old offline transports already supply the
// complete detail. Bound concurrency when resolving multiple active configs.
async function details<T extends DS2Device | DS2Peer>(
  rows: (T | T['status'])[], idOf: (item: T) => string, key: 'deviceId' | 'peerId',
  load: (id: string, row: T | T['status']) => Promise<T>,
) {
  const result: T[] = [];
  for (let start = 0; start < rows.length; start += 8) {
    const batch = await Promise.all(rows.slice(start, start + 8).map(async row => {
      if (row.active && row.status) return row as T;
      const id = row[key];
      if (typeof id !== 'string' || !id) throw new Error('对象标识缺失，请重新选择');
      const detail = await load(id, row);
      if (idOf(detail) !== id || detail.status.sceneId !== row.sceneId) throw new Error('对象已变更，请重新选择');
      return detail;
    }));
    result.push(...batch);
  }
  return result;
}

export async function loadLabPeers(sceneId: string) {
  const rows = await allPages(cursor => ds2Api.peers<DS2ListResponse<DS2Peer | DS2Peer['status']>>({
    pathParams: { sceneId }, query: { cursor, limit: 200 },
  }));
  return details<DS2Peer>(rows, peerIdOf, 'peerId', (peerId, row) => readPeer(sceneId, peerId, row));
}

export async function loadLabDevices(sceneId: string) {
  const rows = await allPages(cursor => ds2Api.devices<DS2ListResponse<DS2Device | DS2Device['status']>>({
    pathParams: { sceneId }, query: { cursor, limit: 200 },
  }));
  return details<DS2Device>(rows, deviceIdOf, 'deviceId', deviceId => ds2Api.device<DS2Device>({ pathParams: { sceneId, deviceId } }));
}
