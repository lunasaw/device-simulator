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

    private static byte[] exportHtml(ObjectNode doc) {
        JsonNode r = doc.path("report");
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\"><title>")
                .append(escHtml(r.path("name").asText()))
                .append("</title></head><body><h1>").append(escHtml(r.path("name").asText())).append("</h1>")
                .append("<p>Report ID: ").append(escHtml(r.path("reportId").asText()))
                .append(" | Type: ").append(escHtml(r.path("type").asText()))
                .append(" | Scene: ").append(escHtml(r.path("sceneId").asText()))
                .append(" | Created: ").append(escHtml(r.path("createdAt").asText())).append("</p>")
                .append("<table border=\"1\"><tr><th>Item</th><th>Action</th><th>Target</th><th>Verdict</th></tr>");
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
        List<String> headers = List.of("itemId", "action", "targetKind", "targetId", "verdict");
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
        int shown = 0;
        for (JsonNode f : doc.path("findings")) {
            if (++shown > 30) break;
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
