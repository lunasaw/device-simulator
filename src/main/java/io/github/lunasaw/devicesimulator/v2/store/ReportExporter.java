package io.github.lunasaw.devicesimulator.v2.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.devicesimulator.v2.http.Redaction;
import io.github.lunasaw.devicesimulator.v2.http.StrictJson;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Zero-dependency report exporter supporting JSON (DS2ReportDocument), HTML, XLSX, and valid PDF 1.4. */
public final class ReportExporter {
    private ReportExporter() {}

    public static byte[] export(String format, ObjectNode input) {
        ObjectNode reportDocument = Redaction.clean(input);
        return switch (format) {
            case "JSON" -> StrictJson.toBytes(reportDocument);
            case "HTML" -> exportHtml(reportDocument);
            case "XLSX" -> exportXlsx(reportDocument);
            case "PDF" -> exportPdf(reportDocument);
            default -> StrictJson.toBytes(reportDocument);
        };
    }

    /** Export only measured fields. A missing receiver measurement must stay absent in every format. */
    private static Map<String, String> pressureSummary(JsonNode r) {
        Map<String, String> fields = new LinkedHashMap<>();
        if (!"PRESSURE".equals(r.path("type").asText())) return fields;
        var conditions = r.path("conditions");
        var pressure = conditions.path("pressure");
        add(fields, pressure, "peerId", "protocol", "role", "version");
        add(fields, pressure.path("load"), "mode", "action", "ratePerSecond", "durationSeconds");
        add(fields, conditions, "identityPolicy", "actualDurationMs");
        add(fields, r.path("metrics"), "attempts", "registered", "online", "heartbeatAcks", "reconnects",
                "requests", "accepted", "requestedConcurrency", "concurrency", "receiverObservation",
                "firstPackets", "firstFrames", "successRate", "p50Ms", "p95Ms", "p99Ms", "released", "cleanupPending");
        add(fields, r.path("cleanup"), "local", "remote", "restored");
        return fields;
    }

    private static void add(Map<String, String> fields, JsonNode object, String... keys) {
        for (var key : keys) if (object.hasNonNull(key)) fields.put(key, object.path(key).asText());
    }

    private static byte[] exportHtml(ObjectNode doc) {
        JsonNode r = doc.path("report");
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\"><title>")
                .append(escHtml(r.path("name").asText()))
                .append("</title></head><body><h1>").append(escHtml(r.path("name").asText())).append("</h1>")
                .append("<p>Report ID: ").append(escHtml(r.path("reportId").asText()))
                .append(" | Type: ").append(escHtml(r.path("type").asText()))
                .append(" | Scene: ").append(escHtml(r.path("sceneId").asText()))
                .append(" | Created: ").append(escHtml(r.path("createdAt").asText())).append("</p>");
        var summary = pressureSummary(r);
        if (!summary.isEmpty()) {
            sb.append("<h2>压测条件和结果</h2><dl>");
            summary.forEach((k,v) -> sb.append("<dt>").append(escHtml(k))
                    .append("</dt><dd>").append(escHtml(v)).append("</dd>"));
            sb.append("</dl><h2>设备明细</h2>");
        }
        sb.append("<table border=\"1\"><tr><th>Item</th><th>Action</th><th>Target</th><th>Verdict</th></tr>");
        for (JsonNode f : doc.path("findings")) {
            sb.append("<tr><td>").append(escHtml(f.path("itemId").asText()))
                    .append("</td><td>").append(escHtml(f.path("action").asText()))
                    .append("</td><td>").append(escHtml(f.path("target").path("id").asText()))
                    .append("</td><td>").append(escHtml(f.path("verdict").asText()))
                    .append("</td></tr>");
        }
        sb.append("</table></body></html>");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] exportXlsx(ObjectNode doc) {
        List<String> headers = new ArrayList<>(List.of("itemId", "action", "targetKind", "targetId", "verdict"));
        var summary = pressureSummary(doc.path("report"));
        for (var key : summary.keySet()) headers.add("task." + key);
        List<Map<String, String>> rows = new ArrayList<>();
        for (JsonNode f : doc.path("findings")) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("itemId", f.path("itemId").asText());
            row.put("action", f.path("action").asText());
            row.put("targetKind", f.path("target").path("kind").asText());
            row.put("targetId", f.path("target").path("id").asText());
            row.put("verdict", f.path("verdict").asText());
            rows.add(row);
        }
        // Show run totals only once, so summing a column cannot multiply them by the fleet size.
        if (!summary.isEmpty()) {
            if (rows.isEmpty()) rows.add(new LinkedHashMap<>());
            summary.forEach((k,v) -> rows.get(0).put("task." + k, v));
        }
        return TabularCodec.writeXlsx(headers, rows);
    }

    /** Generates a compact, structurally valid single-page PDF 1.4 summary document with real xref offsets. */
    private static byte[] exportPdf(ObjectNode doc) {
        JsonNode r = doc.path("report");
        List<String> lines = new ArrayList<>();
        lines.add("Device Simulator v2 Report: " + asciiSafe(r.path("reportId").asText()));
        lines.add("Type: " + asciiSafe(r.path("type").asText()) + "  Scene: " + asciiSafe(r.path("sceneId").asText()));
        lines.add("CreatedAt: " + asciiSafe(r.path("createdAt").asText()));
        JsonNode c = r.path("counts");
        lines.add("Counts: planned=" + c.path("planned").asInt() + " passed=" + c.path("passed").asInt()
                + " failed=" + c.path("failed").asInt() + " unconfirmed=" + c.path("unconfirmed").asInt());
        StringBuilder row = new StringBuilder();
        for (var field : pressureSummary(r).entrySet()) {
            String text = field.getKey() + "=" + asciiSafe(field.getValue());
            if (!row.isEmpty() && row.length() + text.length() > 72) {
                lines.add(row.toString());
                row.setLength(0);
            }
            row.append(text).append("  ");
        }
        if (!row.isEmpty()) lines.add(row.toString());
        int shown = 0;
        int pageLimit = Math.min(30, 48 - lines.size());
        for (JsonNode f : doc.path("findings")) {
            if (++shown > pageLimit) {
                lines.add("More findings in the JSON, HTML and XLSX exports.");
                break;
            }
            lines.add(" - " + asciiSafe(f.path("itemId").asText()) + " " + asciiSafe(f.path("action").asText())
                    + " [" + asciiSafe(f.path("verdict").asText()) + "]");
        }

        StringBuilder stream = new StringBuilder("BT\n/F1 11 Tf\n50 760 Td\n14 TL\n");
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) stream.append("T*\n");
            stream.append("(").append(pdfEscape(lines.get(i))).append(") Tj\n");
        }
        stream.append("ET\n");
        byte[] streamBytes = stream.toString().getBytes(StandardCharsets.US_ASCII);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        writeAscii(out, "%PDF-1.4\n");

        offsets.add(out.size());
        writeAscii(out, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");

        offsets.add(out.size());
        writeAscii(out, "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");

        offsets.add(out.size());
        writeAscii(out, "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>\nendobj\n");

        offsets.add(out.size());
        writeAscii(out, "4 0 obj\n<< /Length " + streamBytes.length + " >>\nstream\n");
        out.writeBytes(streamBytes);
        writeAscii(out, "endstream\nendobj\n");

        offsets.add(out.size());
        writeAscii(out, "5 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n");

        int xrefOffset = out.size();
        writeAscii(out, "xref\n0 " + (offsets.size() + 1) + "\n0000000000 65535 f \n");
        for (int off : offsets) {
            writeAscii(out, String.format("%010d 00000 n \n", off));
        }
        writeAscii(out, "trailer\n<< /Size " + (offsets.size() + 1) + " /Root 1 0 R >>\nstartxref\n" + xrefOffset + "\n%%EOF\n");
        return out.toByteArray();
    }

    private static void writeAscii(ByteArrayOutputStream out, String s) {
        out.writeBytes(s.getBytes(StandardCharsets.US_ASCII));
    }

    private static String asciiSafe(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append((c >= 32 && c <= 126) ? c : '_');
        }
        return sb.toString();
    }

    private static String pdfEscape(String s) {
        return s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)");
    }

    private static String escHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
