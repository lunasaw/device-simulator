package io.github.lunasaw.devicesimulator.v2.http;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Run-scoped opaque cursor registry enforcing filter stability and TTL expiration (410 EXPIRED). */
public final class CursorCodec {
    public record CursorEntry(String scope, String filterHash, String asOf, int offset, Instant expiresAt) {}
    public record PageSlice<T>(List<T> items, int total, String asOf, String nextCursor) {}

    private final Map<String, CursorEntry> cursors = new ConcurrentHashMap<>();
    private final Duration ttl;

    public CursorCodec() {
        this(Duration.ofMinutes(10));
    }

    public CursorCodec(Duration ttl) {
        this.ttl = ttl;
    }

    public <T> PageSlice<T> paginate(String scope, String filterHash, List<T> allItems, int limit, String cursor) {
        Instant now = Instant.now();
        int offset = 0;
        String asOf = StrictJson.formatUtc(now);
        if (cursor != null && !cursor.isEmpty()) {
            CursorEntry entry = cursors.get(cursor);
            if (entry == null || now.isAfter(entry.expiresAt())) {
                cursors.remove(cursor);
                throw V2Exception.expired("分页游标已过期，请重新从首页查询");
            }
            if (!entry.scope().equals(scope) || !entry.filterHash().equals(filterHash)) {
                throw V2Exception.invalidInput("游标与当前筛选条件或接口范围不匹配", "/cursor");
            }
            offset = entry.offset();
            asOf = entry.asOf();
        }
        int total = allItems.size();
        int from = Math.min(offset, total);
        int to = Math.min(from + limit, total);
        List<T> slice = allItems.subList(from, to);
        String nextCursor = null;
        if (to < total) {
            prune(now);
            nextCursor = "cur_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            cursors.put(nextCursor, new CursorEntry(scope, filterHash, asOf, to, now.plus(ttl)));
        }
        return new PageSlice<>(slice, total, asOf, nextCursor);
    }

    public void invalidateAll() {
        cursors.clear();
    }

    private void prune(Instant now) {
        if (cursors.size() > 2048) {
            cursors.entrySet().removeIf(e -> now.isAfter(e.getValue().expiresAt()));
        }
    }
}
