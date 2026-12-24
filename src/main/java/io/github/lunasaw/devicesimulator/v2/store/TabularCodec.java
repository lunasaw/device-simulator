package io.github.lunasaw.devicesimulator.v2.store;

import io.github.lunasaw.devicesimulator.v2.http.V2Exception;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Zero-dependency UTF-8 CSV and macro-free/formula-free XLSX codec with XXE protection. */
public final class TabularCodec {
    private static final int MAX_ROWS = 20_000;
    private static final int MAX_UNCOMPRESSED_BYTES = 16 * 1024 * 1024;

    private TabularCodec() {}

    public record Table(List<String> headers, List<Map<String, String>> rows) {}

    public static byte[] writeCsv(List<String> headers, List<Map<String, String>> rows) {
        StringBuilder sb = new StringBuilder();
        appendCsvRow(sb, headers);
        for (Map<String, String> row : rows) {
            List<String> vals = new ArrayList<>(headers.size());
            for (String h : headers) vals.add(row.getOrDefault(h, ""));
            appendCsvRow(sb, vals);
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendCsvRow(StringBuilder sb, List<String> vals) {
        for (int i = 0; i < vals.size(); i++) {
            if (i > 0) sb.append(',');
            String v = vals.get(i) == null ? "" : vals.get(i);
            if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
                sb.append('"').append(v.replace("\"", "\"\"")).append('"');
            } else {
                sb.append(v);
            }
        }
        sb.append("\r\n");
    }

    public static Table parseCsv(byte[] bytes) {
        String text = io.github.lunasaw.devicesimulator.v2.http.StrictJson.decodeUtf8Strict(bytes);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        List<List<String>> parsed = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cell.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    row.add(cell.toString());
                    cell.setLength(0);
                } else if (c == '\r') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                    row.add(cell.toString());
                    cell.setLength(0);
                    if (!isBlankRow(row)) parsed.add(row);
                    row = new ArrayList<>();
                } else if (c == '\n') {
                    row.add(cell.toString());
                    cell.setLength(0);
                    if (!isBlankRow(row)) parsed.add(row);
                    row = new ArrayList<>();
                } else {
                    cell.append(c);
                }
            }
        }
        if (inQuotes) throw V2Exception.invalidInput("CSV 引号未闭合", "/fileId");
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            if (!isBlankRow(row)) parsed.add(row);
        }
        return toTable(parsed);
    }

    public static byte[] writeXlsx(List<String> headers, List<Map<String, String>> rows) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            writeZipEntry(zos, "[Content_Types].xml", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                      <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                      <Default Extension="xml" ContentType="application/xml"/>
                      <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                      <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                    </Types>
                    """);
            writeZipEntry(zos, "_rels/.rels", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                    </Relationships>
                    """);
            writeZipEntry(zos, "xl/workbook.xml", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                      <sheets><sheet name="Inventory" sheetId="1" r:id="rId1"/></sheets>
                    </workbook>
                    """);
            writeZipEntry(zos, "xl/_rels/workbook.xml.rels", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                      <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                    </Relationships>
                    """);
            StringBuilder sheet = new StringBuilder();
            sheet.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>");
            sheet.append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
            appendXlsxRow(sheet, 1, headers);
            int r = 2;
            for (Map<String, String> row : rows) {
                List<String> vals = new ArrayList<>(headers.size());
                for (String h : headers) vals.add(row.getOrDefault(h, ""));
                appendXlsxRow(sheet, r++, vals);
            }
            sheet.append("</sheetData></worksheet>");
            writeZipEntry(zos, "xl/worksheets/sheet1.xml", sheet.toString());
        } catch (IOException e) {
            throw V2Exception.persistFailed("生成 XLSX 文件失败: " + e.getMessage());
        }
        return baos.toByteArray();
    }

    public static Table parseXlsx(byte[] bytes) {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        long total = 0;
        int entryCount = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (++entryCount > 256) throw V2Exception.invalidInput("XLSX 条目数量超出上限", "/fileId");
                String name = e.getName();
                if (name.contains("..")) throw V2Exception.invalidInput("XLSX 包含非法路径条目", "/fileId");
                String lower = name.toLowerCase();
                if (lower.contains("vbaproject") || lower.endsWith(".bin") || lower.contains("macrosheet")) {
                    throw V2Exception.invalidInput("禁止上传包含宏的表格文件", "/fileId");
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = zis.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_UNCOMPRESSED_BYTES) {
                        throw V2Exception.invalidInput("XLSX 解压体积超出上限", "/fileId");
                    }
                    out.write(buf, 0, n);
                }
                entries.put(name, out.toByteArray());
            }
        } catch (V2Exception ex) {
            throw ex;
        } catch (Exception ex) {
            throw V2Exception.invalidInput("无法解析 XLSX 文件: " + ex.getMessage(), "/fileId");
        }

        // Reject external relationships (TargetMode="External") in any .rels entry
        for (var en : entries.entrySet()) {
            if (en.getKey().toLowerCase().endsWith(".rels")) {
                Document relsDoc = parseXmlSecure(en.getValue());
                NodeList rels = relsDoc.getElementsByTagNameNS("*", "Relationship");
                for (int i = 0; i < rels.getLength(); i++) {
                    Element rel = (Element) rels.item(i);
                    if ("External".equalsIgnoreCase(rel.getAttribute("TargetMode"))) {
                        throw V2Exception.invalidInput("禁止上传包含外部引用(TargetMode=External)的表格文件", "/fileId");
                    }
                }
            }
        }

        List<String> sharedStrings = new ArrayList<>();
        if (entries.containsKey("xl/sharedStrings.xml")) {
            Document ssDoc = parseXmlSecure(entries.get("xl/sharedStrings.xml"));
            NodeList sis = ssDoc.getElementsByTagNameNS("*", "si");
            for (int i = 0; i < sis.getLength(); i++) {
                sharedStrings.add(sis.item(i).getTextContent());
            }
        }

        // Check all worksheets for formulas before parsing primary sheet
        for (var en : entries.entrySet()) {
            if (en.getKey().startsWith("xl/worksheets/") && en.getKey().endsWith(".xml")) {
                Document wsDoc = parseXmlSecure(en.getValue());
                if (wsDoc.getElementsByTagNameNS("*", "f").getLength() > 0) {
                    throw V2Exception.invalidInput("禁止上传包含公式的表格文件", "/fileId");
                }
            }
        }

        byte[] sheetBytes = entries.get("xl/worksheets/sheet1.xml");
        if (sheetBytes == null) {
            sheetBytes = entries.entrySet().stream()
                    .filter(en -> en.getKey().startsWith("xl/worksheets/sheet") && en.getKey().endsWith(".xml"))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
        }
        if (sheetBytes == null) throw V2Exception.invalidInput("XLSX 缺少工作表 sheet1.xml", "/fileId");

        Document sheetDoc = parseXmlSecure(sheetBytes);

        List<List<String>> parsed = new ArrayList<>();
        NodeList rowNodes = sheetDoc.getElementsByTagNameNS("*", "row");
        for (int i = 0; i < rowNodes.getLength(); i++) {
            Element rowEl = (Element) rowNodes.item(i);
            Map<Integer, String> byCol = new HashMap<>();
            int maxCol = -1;
            NodeList children = rowEl.getChildNodes();
            int sequentialCol = 0;
            for (int j = 0; j < children.getLength(); j++) {
                Node cn = children.item(j);
                if (cn.getNodeType() != Node.ELEMENT_NODE) continue;
                Element c = (Element) cn;
                if (!"c".equals(c.getLocalName()) && !"c".equals(c.getTagName())) continue;
                String ref = c.getAttribute("r");
                int colIdx = ref != null && !ref.isEmpty() ? colIndexFromRef(ref) : sequentialCol;
                sequentialCol = colIdx + 1;
                maxCol = Math.max(maxCol, colIdx);
                byCol.put(colIdx, extractCellText(c, sharedStrings));
            }
            if (maxCol < 0) continue;
            List<String> rowVals = new ArrayList<>(maxCol + 1);
            for (int k = 0; k <= maxCol; k++) rowVals.add(byCol.getOrDefault(k, ""));
            if (!isBlankRow(rowVals)) parsed.add(rowVals);
            if (parsed.size() > MAX_ROWS) throw V2Exception.invalidInput("表格行数超出上限 " + MAX_ROWS, "/fileId");
        }
        return toTable(parsed);
    }

    public static Table parseAuto(String contentType, String fileName, byte[] bytes) {
        boolean isXlsx = (contentType != null && contentType.contains("spreadsheetml"))
                || (fileName != null && fileName.toLowerCase().endsWith(".xlsx"))
                || (bytes.length >= 2 && bytes[0] == 'P' && bytes[1] == 'K');
        return isXlsx ? parseXlsx(bytes) : parseCsv(bytes);
    }

    private static Table toTable(List<List<String>> parsed) {
        if (parsed.isEmpty()) throw V2Exception.invalidInput("表格为空，缺少表头", "/fileId");
        List<String> headers = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String raw : parsed.get(0)) {
            String h = raw == null ? "" : raw.trim();
            if (h.isEmpty()) throw V2Exception.invalidInput("表头包含空列名", "/fileId");
            if (!seen.add(h)) throw V2Exception.invalidInput("表头存在重复列: " + h, "/fileId");
            headers.add(h);
        }
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 1; i < parsed.size(); i++) {
            List<String> vals = parsed.get(i);
            Map<String, String> map = new LinkedHashMap<>();
            for (int c = 0; c < headers.size(); c++) {
                map.put(headers.get(c), c < vals.size() ? vals.get(c).trim() : "");
            }
            rows.add(map);
        }
        return new Table(headers, rows);
    }

    private static boolean isBlankRow(List<String> row) {
        for (String s : row) if (s != null && !s.isBlank()) return false;
        return true;
    }

    private static Document parseXmlSecure(byte[] bytes) {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            f.setExpandEntityReferences(false);
            return f.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            throw V2Exception.invalidInput("XLSX XML 解析失败: " + e.getMessage(), "/fileId");
        }
    }

    private static String extractCellText(Element c, List<String> sharedStrings) {
        String t = c.getAttribute("t");
        if ("inlineStr".equals(t)) {
            NodeList ts = c.getElementsByTagNameNS("*", "t");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < ts.getLength(); i++) sb.append(ts.item(i).getTextContent());
            return sb.toString();
        }
        NodeList vs = c.getElementsByTagNameNS("*", "v");
        if (vs.getLength() == 0) return "";
        String v = vs.item(0).getTextContent();
        if ("s".equals(t)) {
            int idx = Integer.parseInt(v.trim());
            return idx >= 0 && idx < sharedStrings.size() ? sharedStrings.get(idx) : "";
        }
        return v;
    }

    private static int colIndexFromRef(String ref) {
        int col = 0;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') col = col * 26 + (ch - 'A' + 1);
            else if (ch >= 'a' && ch <= 'z') col = col * 26 + (ch - 'a' + 1);
            else break;
        }
        return Math.max(0, col - 1);
    }

    private static void appendXlsxRow(StringBuilder sb, int rowNum, List<String> vals) {
        sb.append("<row r=\"").append(rowNum).append("\">");
        for (int i = 0; i < vals.size(); i++) {
            String ref = colName(i) + rowNum;
            sb.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"><is><t>")
                    .append(xmlEscape(vals.get(i) == null ? "" : vals.get(i)))
                    .append("</t></is></c>");
        }
        sb.append("</row>");
    }

    private static String colName(int idx) {
        StringBuilder sb = new StringBuilder();
        int n = idx + 1;
        while (n > 0) {
            int rem = (n - 1) % 26;
            sb.insert(0, (char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return sb.toString();
    }

    private static String xmlEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    private static void writeZipEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }
}
