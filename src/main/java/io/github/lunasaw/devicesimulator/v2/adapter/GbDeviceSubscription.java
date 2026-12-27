package io.github.lunasaw.devicesimulator.v2.adapter;

import io.github.lunasaw.sip.common.utils.SipRequestUtils;

import javax.sip.header.EventHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.ToHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** One dialog on one registered upstream connection. Retries and refreshes keep both tags. */
final class GbDeviceSubscription {
    final String kind;
    final String target;
    final String callId;
    final String localTag;
    final String remoteTag;
    final EventHeader event;
    final int interval;
    final long expiresAt;
    private ScheduledFuture<?> task;
    private volatile boolean cancelled;
    private String catalog;

    GbDeviceSubscription(Request request, GbDeviceSubscription previous, int expires, long now) throws Exception {
        callId = LoopbackSipSupport.callId(request);
        target = LoopbackSipSupport.requestUser(request);
        remoteTag = ((FromHeader) request.getHeader(FromHeader.NAME)).getTag();
        String tag = ((ToHeader) request.getHeader(ToHeader.NAME)).getTag();
        EventHeader header = (EventHeader) request.getHeader(EventHeader.NAME);
        if (previous != null && (!Objects.equals(remoteTag, previous.remoteTag) || !previous.target.equals(target)
                || tag != null && !previous.localTag.equals(tag)
                || header != null && (!header.getEventType().equalsIgnoreCase(previous.event.getEventType())
                    || !Objects.equals(header.getEventId(), previous.event.getEventId())))) {
            throw new IllegalArgumentException("Mismatched subscription dialog");
        }
        localTag = previous != null ? previous.localTag : tag != null ? tag : UUID.randomUUID().toString().replace("-", "");
        if (header == null && previous != null) header = previous.event;
        if (callId.isBlank() || remoteTag == null || header == null) throw new IllegalArgumentException("Missing dialog");
        event = (EventHeader) header.clone();
        kind = switch (event.getEventType().toLowerCase(Locale.ROOT)) {
            case "catalog", "presence.catalog" -> "Catalog";
            case "presence.mobile", "mobileposition" -> "MobilePosition";
            case "presence.alarm", "alarm" -> "Alarm";
            default -> throw new IllegalArgumentException("Unsupported subscription");
        };
        int seconds = previous == null ? 5 : previous.interval;
        if (request.getRawContent() != null && request.getRawContent().length > 0) {
            var xml = LoopbackSipSupport.parseManscdpXml(request.getRawContent());
            if (!"Query".equals(xml.root()) || !target.equals(xml.deviceId()) || !kind.equals(xml.cmdType())) {
                throw new IllegalArgumentException("Mismatched subscription body");
            }
            if ("MobilePosition".equals(kind)) {
                seconds = Integer.parseInt(xml.fields().getOrDefault("Interval",
                        xml.fields().getOrDefault("interval", String.valueOf(seconds))));
                if (seconds < 1) throw new IllegalArgumentException("Invalid position interval");
            }
        }
        interval = seconds;
        expiresAt = now + TimeUnit.SECONDS.toNanos(expires);
    }

    synchronized void schedule(ScheduledFuture<?> next) {
        if (cancelled) next.cancel(false);
        else task = next;
    }

    synchronized void cancel() {
        if (cancelled) return;
        cancelled = true;
        if (task != null) task.cancel(false);
    }

    boolean active(long now) {
        return !cancelled && expiresAt - now > 0;
    }

    boolean changed(String current) {
        return !current.equals(catalog);
    }

    void delivered(String current) {
        catalog = current;
    }

    void accept(Response ok) throws Exception {
        ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag(localTag);
    }

    void apply(Request notification, long now) throws Exception {
        ((FromHeader) notification.getHeader(FromHeader.NAME)).setTag(localTag);
        ((ToHeader) notification.getHeader(ToHeader.NAME)).setTag(remoteTag);
        notification.setHeader((EventHeader) event.clone());
        notification.setHeader(SipRequestUtils.createHeader("Subscription-State",
                "active;expires=" + Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(expiresAt - now))));
    }
}
