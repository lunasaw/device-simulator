package io.github.lunasaw.devicesimulator.gb;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Bounded per-device history. Never retain SIP payloads, identifiers or authentication headers. */
final class SingleGbMonitor {
    record Event(long at, String method, String detail, String direction, Integer code, Long elapsedMs) {}
    record Sample(long at, long elapsedMs, boolean ok) {}

    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private final ArrayDeque<Sample> heartbeats = new ArrayDeque<>();

    private long requests,successes,failures,timeouts,challenges;

    synchronized void counters(com.fasterxml.jackson.databind.node.ObjectNode out) {
        out.put("challenges",challenges).put("requests",requests).put("successes",successes).put("failures",failures).put("timeouts",timeouts);
    }

    synchronized void record(String method, String detail, String direction, Integer code, Long elapsedMs) {
        if (!"reply".equals(direction)) requests++;
        if (code!=null && code>=200 && code<300) successes++;
        else if ("REGISTER".equals(method) && code!=null && (code==401 || code==407)) challenges++;
        else if (code!=null && code>=300) failures++;
        else if ("out".equals(direction) && code==null) timeouts++;
        long now = System.currentTimeMillis();
        if (events.size() == 100) events.removeLast();
        events.addFirst(new Event(now,method,detail,direction,code,elapsedMs));
        if ("Keepalive".equals(detail) && elapsedMs != null) {
            if (heartbeats.size() == 30) heartbeats.removeFirst();
            heartbeats.addLast(new Sample(now,elapsedMs,code != null && code >= 200 && code < 300));
        }
    }

    synchronized List<Event> events() { return List.copyOf(events); }
    synchronized List<Sample> heartbeats() { return List.copyOf(heartbeats); }

    static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
    }
}
