package io.github.lunasaw.devicesimulator.v2.adapter;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.util.Map;

/** RecordInfo uses the device clock for local timestamps. Archive windows are stored as instants. */
record GbRecordingWindow(String start, String end, ZoneId localZone) {
    static GbRecordingWindow parse(Map<String, String> fields, String deviceZone) {
        Instant now = Instant.now();
        // The gateway also emits yyyy-MM-dd HH:mm:ss for legacy Alarm and RecordInfo queries.
        var first = DateTimeFormatter.ISO_DATE_TIME.parse(fields.getOrDefault("StartTime", now.minusSeconds(3600).toString()).replace(' ', 'T'));
        var last = DateTimeFormatter.ISO_DATE_TIME.parse(fields.getOrDefault("EndTime", now.toString()).replace(' ', 'T'));
        boolean absolute = first.isSupported(ChronoField.OFFSET_SECONDS);
        if (absolute != last.isSupported(ChronoField.OFFSET_SECONDS)) {
            throw new DateTimeException("Inconsistent RecordInfo time formats");
        }
        ZoneId zone = absolute ? null : ZoneId.of(deviceZone);
        Instant from = absolute ? Instant.from(first) : LocalDateTime.from(first).atZone(zone).toInstant();
        Instant until = absolute ? Instant.from(last) : LocalDateTime.from(last).atZone(zone).toInstant();
        if (!until.isAfter(from)) throw new DateTimeException("Invalid RecordInfo interval");
        return new GbRecordingWindow(from.toString(), until.toString(), zone);
    }

    String format(String instant) {
        return localZone == null ? instant : DateTimeFormatter.ISO_LOCAL_DATE_TIME
                .format(Instant.parse(instant).atZone(localZone));
    }
}
