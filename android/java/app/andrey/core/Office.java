package app.andrey.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Makes, reads and edits Word / Excel / PowerPoint files (Office Open XML) with no libraries. */
public final class Office {
    private Office() {}

    // =================================================================== zip helpers
    public static Map<String, byte[]> unzip(byte[] data) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            byte[] buf = new byte[16384];
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                int n;
                while ((n = z.read(buf)) > 0) b.write(buf, 0, n);
                out.put(e.getName(), b.toByteArray());
            }
        }
        return out;
    }

    public static byte[] zip(Map<String, byte[]> parts) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(b)) {
            // [Content_Types].xml first, as Office expects
            List<String> names = new ArrayList<>(parts.keySet());
            names.remove("[Content_Types].xml");
            names.add(0, "[Content_Types].xml");
            for (String n : names) {
                if (!parts.containsKey(n)) continue;
                z.putNextEntry(new ZipEntry(n));
                z.write(parts.get(n));
                z.closeEntry();
            }
        }
        return b.toByteArray();
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String str(byte[] b) {
        return b == null ? "" : new String(b, StandardCharsets.UTF_8);
    }

    public static String esc(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                default:
                    if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') continue; // invalid in XML
                    b.append(c);
            }
        }
        return b.toString();
    }

    public static String unesc(String s) {
        if (s.indexOf('&') < 0) return s;
        Matcher m = Pattern.compile("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);").matcher(s);
        StringBuffer b = new StringBuffer();
        while (m.find()) {
            String g = m.group(1);
            String r;
            switch (g) {
                case "amp": r = "&"; break;
                case "lt": r = "<"; break;
                case "gt": r = ">"; break;
                case "quot": r = "\""; break;
                case "apos": r = "'"; break;
                default:
                    int cp = g.startsWith("#x") ? Integer.parseInt(g.substring(2), 16) : Integer.parseInt(g.substring(1));
                    r = new String(Character.toChars(cp));
            }
            m.appendReplacement(b, Matcher.quoteReplacement(r));
        }
        m.appendTail(b);
        return b.toString();
    }

    private static final String XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n";

    private static String core(String title) {
        String now = java.time.Instant.now().toString().replaceAll("\\.\\d+Z$", "Z");
        return XML + "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:dcterms=\"http://purl.org/dc/terms/\" "
                + "xmlns:dcmitype=\"http://purl.org/dc/dcmitype/\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">"
                + "<dc:title>" + esc(title) + "</dc:title><dc:creator>Andrey</dc:creator>"
                + "<dcterms:created xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:created>"
                + "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">" + now + "</dcterms:modified></cp:coreProperties>";
    }

    private static String app(String application) {
        return XML + "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\">"
                + "<Application>" + application + "</Application></Properties>";
    }

    private static final String RELS_ROOT = XML
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"%s\"/>"
            + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>"
            + "<Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties\" Target=\"docProps/app.xml\"/>"
            + "</Relationships>";

    // =================================================================== Word
    private static final String W_NS = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" "
            + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"";

    /** A Word document from simple Markdown: #/##/### headings, -/* bullets, 1. lists, |tables|, **bold**, *italic*. */
    public static byte[] docx(String title, String markdown) throws IOException {
        StringBuilder body = new StringBuilder();
        if (title != null && !title.trim().isEmpty() && !markdown.trim().startsWith("# ")) {
            body.append(para("Title", null, title.trim()));
        }
        body.append(markdownToWordXml(markdown));
        body.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/><w:pgMar w:top=\"1134\" w:right=\"1134\" w:bottom=\"1134\" w:left=\"1134\" "
                + "w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/></w:sectPr>");
        Map<String, byte[]> p = new LinkedHashMap<>();
        p.put("[Content_Types].xml", utf8(XML + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                + "<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>"
                + "<Override PartName=\"/word/numbering.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml\"/>"
                + "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>"
                + "<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>"
                + "</Types>"));
        p.put("_rels/.rels", utf8(String.format(RELS_ROOT, "word/document.xml")));
        p.put("word/_rels/document.xml.rels", utf8(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
                + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/numbering\" Target=\"numbering.xml\"/>"
                + "</Relationships>"));
        p.put("word/document.xml", utf8(XML + "<w:document " + W_NS + "><w:body>" + body + "</w:body></w:document>"));
        p.put("word/styles.xml", utf8(WORD_STYLES));
        p.put("word/numbering.xml", utf8(WORD_NUMBERING));
        p.put("docProps/core.xml", utf8(core(title == null ? "" : title)));
        p.put("docProps/app.xml", utf8(app("Andrey")));
        return zip(p);
    }

    static String markdownToWordXml(String md) {
        StringBuilder out = new StringBuilder();
        String[] lines = md.replace("\r\n", "\n").split("\n", -1);
        List<String[]> table = new ArrayList<>();
        int numberedList = 0;
        for (int li = 0; li <= lines.length; li++) {
            String line = li < lines.length ? lines[li] : "";
            String t = line.trim();
            boolean isRow = t.startsWith("|") && t.endsWith("|") && t.length() > 1;
            if (isRow) {
                if (!t.matches("\\|[\\s:|-]+\\|")) table.add(splitRow(t));
                continue;
            } else if (!table.isEmpty()) {
                out.append(wordTable(table));
                table.clear();
            }
            if (li == lines.length) break;
            if (t.isEmpty()) continue;
            if (t.startsWith("### ")) out.append(para("Heading3", null, t.substring(4)));
            else if (t.startsWith("## ")) out.append(para("Heading2", null, t.substring(3)));
            else if (t.startsWith("# ")) out.append(para("Heading1", null, t.substring(2)));
            else if (t.startsWith("- ") || t.startsWith("* ") || t.startsWith("• ")) out.append(para("ListParagraph", "1", t.substring(2)));
            else if (t.matches("\\d+[.)] .*")) {
                numberedList++;
                out.append(para("ListParagraph", "2", t.replaceFirst("\\d+[.)] ", "")));
            } else out.append(para(null, null, t));
        }
        return out.toString();
    }

    private static String[] splitRow(String t) {
        String inner = t.substring(1, t.length() - 1);
        String[] cells = inner.split("\\|", -1);
        for (int i = 0; i < cells.length; i++) cells[i] = cells[i].trim();
        return cells;
    }

    private static String wordTable(List<String[]> rows) {
        int cols = 0;
        for (String[] r : rows) cols = Math.max(cols, r.length);
        int w = 9638 / Math.max(cols, 1);
        StringBuilder b = new StringBuilder("<w:tbl><w:tblPr><w:tblStyle w:val=\"TableGrid\"/><w:tblW w:w=\"0\" w:type=\"auto\"/>"
                + "<w:tblBorders><w:top w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"999999\"/><w:left w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"999999\"/>"
                + "<w:bottom w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"999999\"/><w:right w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"999999\"/>"
                + "<w:insideH w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"999999\"/><w:insideV w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"999999\"/>"
                + "</w:tblBorders></w:tblPr><w:tblGrid>");
        for (int c = 0; c < cols; c++) b.append("<w:gridCol w:w=\"").append(w).append("\"/>");
        b.append("</w:tblGrid>");
        for (int r = 0; r < rows.size(); r++) {
            b.append("<w:tr>");
            for (int c = 0; c < cols; c++) {
                String text = c < rows.get(r).length ? rows.get(r)[c] : "";
                b.append("<w:tc><w:tcPr><w:tcW w:w=\"").append(w).append("\" w:type=\"dxa\"/></w:tcPr>");
                b.append("<w:p>").append(runs(r == 0 ? "**" + text.replace("**", "") + "**" : text)).append("</w:p></w:tc>");
            }
            b.append("</w:tr>");
        }
        return b.append("</w:tbl><w:p/>").toString();
    }

    static String para(String style, String numId, String text) {
        StringBuilder b = new StringBuilder("<w:p>");
        if (style != null || numId != null) {
            b.append("<w:pPr>");
            if (style != null) b.append("<w:pStyle w:val=\"").append(style).append("\"/>");
            if (numId != null) b.append("<w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"").append(numId).append("\"/></w:numPr>");
            b.append("</w:pPr>");
        }
        return b.append(runs(text)).append("</w:p>").toString();
    }

    /** **bold** and *italic* runs. */
    static String runs(String text) {
        StringBuilder b = new StringBuilder();
        Matcher m = Pattern.compile("\\*\\*(.+?)\\*\\*|(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![*\\w])").matcher(text);
        int at = 0;
        while (m.find()) {
            if (m.start() > at) b.append(run(text.substring(at, m.start()), false, false));
            if (m.group(1) != null) b.append(run(m.group(1), true, false));
            else b.append(run(m.group(2), false, true));
            at = m.end();
        }
        if (at < text.length()) b.append(run(text.substring(at), false, false));
        return b.toString();
    }

    private static String run(String t, boolean bold, boolean italic) {
        String rpr = bold || italic ? "<w:rPr>" + (bold ? "<w:b/>" : "") + (italic ? "<w:i/>" : "") + "</w:rPr>" : "";
        return "<w:r>" + rpr + "<w:t xml:space=\"preserve\">" + esc(t) + "</w:t></w:r>";
    }

    private static final String WORD_STYLES = XML + "<w:styles " + W_NS + ">"
            + "<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:eastAsia=\"Calibri\" w:cs=\"Calibri\"/>"
            + "<w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/><w:lang w:val=\"en-GB\"/></w:rPr></w:rPrDefault>"
            + "<w:pPrDefault><w:pPr><w:spacing w:after=\"160\" w:line=\"264\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault></w:docDefaults>"
            + "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/><w:qFormat/></w:style>"
            + "<w:style w:type=\"paragraph\" w:styleId=\"Title\"><w:name w:val=\"Title\"/><w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:qFormat/>"
            + "<w:pPr><w:spacing w:after=\"240\"/></w:pPr><w:rPr><w:sz w:val=\"52\"/><w:szCs w:val=\"52\"/><w:color w:val=\"1F3864\"/></w:rPr></w:style>"
            + heading(1, 36, "2F5496", 360) + heading(2, 28, "2F5496", 240) + heading(3, 24, "1F3763", 200)
            + "<w:style w:type=\"paragraph\" w:styleId=\"ListParagraph\"><w:name w:val=\"List Paragraph\"/><w:basedOn w:val=\"Normal\"/><w:qFormat/>"
            + "<w:pPr><w:spacing w:after=\"60\"/><w:ind w:left=\"720\"/><w:contextualSpacing/></w:pPr></w:style>"
            + "<w:style w:type=\"table\" w:default=\"1\" w:styleId=\"TableNormal\"><w:name w:val=\"Normal Table\"/><w:tblPr><w:tblInd w:w=\"0\" w:type=\"dxa\"/>"
            + "<w:tblCellMar><w:top w:w=\"0\" w:type=\"dxa\"/><w:left w:w=\"108\" w:type=\"dxa\"/><w:bottom w:w=\"0\" w:type=\"dxa\"/><w:right w:w=\"108\" w:type=\"dxa\"/></w:tblCellMar></w:tblPr></w:style>"
            + "<w:style w:type=\"table\" w:styleId=\"TableGrid\"><w:name w:val=\"Table Grid\"/><w:basedOn w:val=\"TableNormal\"/><w:pPr><w:spacing w:after=\"0\"/></w:pPr></w:style>"
            + "</w:styles>";

    private static String heading(int level, int size, String color, int before) {
        return "<w:style w:type=\"paragraph\" w:styleId=\"Heading" + level + "\"><w:name w:val=\"heading " + level + "\"/>"
                + "<w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:qFormat/><w:pPr><w:keepNext/><w:spacing w:before=\"" + before
                + "\" w:after=\"80\"/><w:outlineLvl w:val=\"" + (level - 1) + "\"/></w:pPr><w:rPr><w:b/><w:sz w:val=\"" + size
                + "\"/><w:szCs w:val=\"" + size + "\"/><w:color w:val=\"" + color + "\"/></w:rPr></w:style>";
    }

    private static final String WORD_NUMBERING = XML + "<w:numbering " + W_NS + ">"
            + "<w:abstractNum w:abstractNumId=\"0\"><w:multiLevelType w:val=\"singleLevel\"/><w:lvl w:ilvl=\"0\"><w:start w:val=\"1\"/>"
            + "<w:numFmt w:val=\"bullet\"/><w:lvlText w:val=\"•\"/><w:lvlJc w:val=\"left\"/><w:pPr><w:ind w:left=\"720\" w:hanging=\"360\"/></w:pPr></w:lvl></w:abstractNum>"
            + "<w:abstractNum w:abstractNumId=\"1\"><w:multiLevelType w:val=\"singleLevel\"/><w:lvl w:ilvl=\"0\"><w:start w:val=\"1\"/>"
            + "<w:numFmt w:val=\"decimal\"/><w:lvlText w:val=\"%1.\"/><w:lvlJc w:val=\"left\"/><w:pPr><w:ind w:left=\"720\" w:hanging=\"360\"/></w:pPr></w:lvl></w:abstractNum>"
            + "<w:num w:numId=\"1\"><w:abstractNumId w:val=\"0\"/></w:num><w:num w:numId=\"2\"><w:abstractNumId w:val=\"1\"/></w:num>"
            + "</w:numbering>";

    // =================================================================== Excel
    /** A cell: a number, TRUE/FALSE, a formula starting with "=", or text. */
    public static byte[] xlsx(List<String> sheetNames, List<List<List<String>>> sheets) throws IOException {
        Map<String, byte[]> p = new LinkedHashMap<>();
        StringBuilder ct = new StringBuilder(XML + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                + "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>"
                + "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>"
                + "<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>");
        StringBuilder wb = new StringBuilder(XML + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>");
        StringBuilder rels = new StringBuilder(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
        List<String> used = new ArrayList<>();
        for (int i = 0; i < sheets.size(); i++) {
            String name = sheetName(i < sheetNames.size() ? sheetNames.get(i) : null, i, used);
            used.add(name);
            ct.append("<Override PartName=\"/xl/worksheets/sheet").append(i + 1)
                    .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
            wb.append("<sheet name=\"").append(esc(name)).append("\" sheetId=\"").append(i + 1).append("\" r:id=\"rId").append(i + 1).append("\"/>");
            rels.append("<Relationship Id=\"rId").append(i + 1)
                    .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet")
                    .append(i + 1).append(".xml\"/>");
            p.put("xl/worksheets/sheet" + (i + 1) + ".xml", utf8(sheetXml(sheets.get(i))));
        }
        rels.append("<Relationship Id=\"rId").append(sheets.size() + 1)
                .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/></Relationships>");
        wb.append("</sheets><calcPr calcId=\"191029\" fullCalcOnLoad=\"1\"/></workbook>");
        ct.append("</Types>");
        p.put("[Content_Types].xml", utf8(ct.toString()));
        p.put("_rels/.rels", utf8(String.format(RELS_ROOT, "xl/workbook.xml")));
        p.put("xl/workbook.xml", utf8(wb.toString()));
        p.put("xl/_rels/workbook.xml.rels", utf8(rels.toString()));
        p.put("xl/styles.xml", utf8(XLSX_STYLES));
        p.put("docProps/core.xml", utf8(core(used.isEmpty() ? "" : used.get(0))));
        p.put("docProps/app.xml", utf8(app("Andrey")));
        return zip(p);
    }

    private static String sheetName(String n, int i, List<String> used) {
        String s = n == null || n.trim().isEmpty() ? "Sheet" + (i + 1) : n.replaceAll("[\\\\/?*\\[\\]:]", " ").trim();
        if (s.length() > 31) s = s.substring(0, 31);
        String base = s;
        int k = 2;
        while (used.contains(s)) s = (base.length() > 28 ? base.substring(0, 28) : base) + " " + k++;
        return s;
    }

    static String sheetXml(List<List<String>> rows) {
        int cols = 0;
        for (List<String> r : rows) cols = Math.max(cols, r.size());
        StringBuilder b = new StringBuilder(XML + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">");
        if (cols > 0) {
            b.append("<cols>");
            for (int c = 0; c < cols; c++) {
                int w = 8;
                for (List<String> r : rows) if (c < r.size() && r.get(c) != null) w = Math.max(w, Math.min(60, r.get(c).length() + 2));
                b.append("<col min=\"").append(c + 1).append("\" max=\"").append(c + 1).append("\" width=\"").append(w).append("\" customWidth=\"1\"/>");
            }
            b.append("</cols>");
        }
        b.append("<sheetData>");
        for (int r = 0; r < rows.size(); r++) {
            b.append("<row r=\"").append(r + 1).append("\">");
            List<String> row = rows.get(r);
            boolean header = r == 0 && rows.size() > 1 && allText(row);
            for (int c = 0; c < row.size(); c++) {
                String v = row.get(c);
                if (v == null || v.isEmpty()) continue;
                b.append(cellXml(colName(c) + (r + 1), v, header ? 1 : 0));
            }
            b.append("</row>");
        }
        return b.append("</sheetData></worksheet>").toString();
    }

    private static boolean allText(List<String> row) {
        for (String v : row) if (v != null && !v.isEmpty() && (isNumber(v) || v.startsWith("="))) return false;
        return true;
    }

    static String cellXml(String ref, String v, int style) {
        String s = style > 0 ? " s=\"" + style + "\"" : "";
        if (v.startsWith("=") && v.length() > 1) return "<c r=\"" + ref + "\"" + s + "><f>" + esc(v.substring(1)) + "</f></c>";
        if (isNumber(v)) return "<c r=\"" + ref + "\"" + s + "><v>" + v.trim() + "</v></c>";
        if (v.equalsIgnoreCase("true") || v.equalsIgnoreCase("false"))
            return "<c r=\"" + ref + "\"" + s + " t=\"b\"><v>" + (v.equalsIgnoreCase("true") ? 1 : 0) + "</v></c>";
        return "<c r=\"" + ref + "\"" + s + " t=\"inlineStr\"><is><t xml:space=\"preserve\">" + esc(v) + "</t></is></c>";
    }

    static boolean isNumber(String v) {
        return v.trim().matches("-?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?");
    }

    public static String colName(int c) {
        StringBuilder b = new StringBuilder();
        c++;
        while (c > 0) {
            int m = (c - 1) % 26;
            b.insert(0, (char) ('A' + m));
            c = (c - 1) / 26;
        }
        return b.toString();
    }

    /** "C12" -> {column index 2, row 12}. */
    public static int[] parseRef(String ref) {
        Matcher m = Pattern.compile("^\\$?([A-Za-z]{1,3})\\$?(\\d+)$").matcher(ref.trim());
        if (!m.find()) throw new IllegalArgumentException("Not a cell reference: " + ref);
        int c = 0;
        for (char ch : m.group(1).toUpperCase().toCharArray()) c = c * 26 + (ch - 'A' + 1);
        return new int[]{c - 1, Integer.parseInt(m.group(2))};
    }

    private static final String XLSX_STYLES = XML + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
            + "<fonts count=\"2\"><font><sz val=\"11\"/><name val=\"Calibri\"/><family val=\"2\"/></font>"
            + "<font><b/><sz val=\"11\"/><name val=\"Calibri\"/><family val=\"2\"/></font></fonts>"
            + "<fills count=\"3\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill>"
            + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFDDEBF7\"/><bgColor indexed=\"64\"/></patternFill></fill></fills>"
            + "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>"
            + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
            + "<cellXfs count=\"2\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
            + "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\"/></cellXfs>"
            + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles></styleSheet>";

    // =================================================================== PowerPoint
    public static final class Slide {
        public String title = "";
        public List<String> bullets = new ArrayList<>();
        public String notes = "";
    }

    private static final String P_NS = "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
            + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
            + "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\"";
    private static final long SW = 12192000L, SH = 6858000L; // 16:9

    public static byte[] pptx(String title, List<Slide> slides) throws IOException {
        Map<String, byte[]> p = new LinkedHashMap<>();
        int n = slides.size();
        StringBuilder ct = new StringBuilder(XML + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/ppt/presentation.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml\"/>"
                + "<Override PartName=\"/ppt/slideMasters/slideMaster1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml\"/>"
                + "<Override PartName=\"/ppt/slideLayouts/slideLayout1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml\"/>"
                + "<Override PartName=\"/ppt/notesMasters/notesMaster1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.notesMaster+xml\"/>"
                + "<Override PartName=\"/ppt/theme/theme1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.theme+xml\"/>"
                + "<Override PartName=\"/ppt/theme/theme2.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.theme+xml\"/>"
                + "<Override PartName=\"/ppt/presProps.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.presProps+xml\"/>"
                + "<Override PartName=\"/ppt/viewProps.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.viewProps+xml\"/>"
                + "<Override PartName=\"/ppt/tableStyles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.tableStyles+xml\"/>"
                + "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>"
                + "<Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>");
        StringBuilder presRels = new StringBuilder(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + rel("rId1", "slideMaster", "slideMasters/slideMaster1.xml")
                + rel("rId2", "notesMaster", "notesMasters/notesMaster1.xml")
                + rel("rId3", "theme", "theme/theme1.xml")
                + rel("rId4", "presProps", "presProps.xml")
                + rel("rId5", "viewProps", "viewProps.xml")
                + rel("rId6", "tableStyles", "tableStyles.xml"));
        StringBuilder sldIds = new StringBuilder();
        for (int i = 0; i < n; i++) {
            int k = i + 1;
            Slide s = slides.get(i);
            ct.append("<Override PartName=\"/ppt/slides/slide").append(k)
                    .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/>");
            ct.append("<Override PartName=\"/ppt/notesSlides/notesSlide").append(k)
                    .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml\"/>");
            presRels.append(rel("rId" + (10 + k), "slide", "slides/slide" + k + ".xml"));
            sldIds.append("<p:sldId id=\"").append(255 + k).append("\" r:id=\"rId").append(10 + k).append("\"/>");
            p.put("ppt/slides/slide" + k + ".xml", utf8(slideXml(s, i == 0 && n > 1 && s.bullets.isEmpty())));
            p.put("ppt/slides/_rels/slide" + k + ".xml.rels", utf8(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + rel("rId1", "slideLayout", "../slideLayouts/slideLayout1.xml")
                    + rel("rId2", "notesSlide", "../notesSlides/notesSlide" + k + ".xml") + "</Relationships>"));
            p.put("ppt/notesSlides/notesSlide" + k + ".xml", utf8(notesXml(s.notes)));
            p.put("ppt/notesSlides/_rels/notesSlide" + k + ".xml.rels", utf8(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + rel("rId1", "notesMaster", "../notesMasters/notesMaster1.xml")
                    + rel("rId2", "slide", "../slides/slide" + k + ".xml") + "</Relationships>"));
        }
        presRels.append("</Relationships>");
        ct.append("</Types>");
        p.put("[Content_Types].xml", utf8(ct.toString()));
        p.put("_rels/.rels", utf8(String.format(RELS_ROOT, "ppt/presentation.xml")));
        p.put("ppt/presentation.xml", utf8(XML + "<p:presentation " + P_NS + " saveSubsetFonts=\"1\">"
                + "<p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst>"
                + "<p:notesMasterIdLst><p:notesMasterId r:id=\"rId2\"/></p:notesMasterIdLst>"
                + "<p:sldIdLst>" + sldIds + "</p:sldIdLst>"
                + "<p:sldSz cx=\"" + SW + "\" cy=\"" + SH + "\"/><p:notesSz cx=\"6858000\" cy=\"9144000\"/>"
                + "<p:defaultTextStyle><a:lvl1pPr marL=\"0\" algn=\"l\" defTabSz=\"914400\"><a:defRPr sz=\"1800\" kern=\"1200\">"
                + "<a:solidFill><a:schemeClr val=\"tx1\"/></a:solidFill><a:latin typeface=\"+mn-lt\"/><a:ea typeface=\"+mn-ea\"/><a:cs typeface=\"+mn-cs\"/>"
                + "</a:defRPr></a:lvl1pPr></p:defaultTextStyle></p:presentation>"));
        p.put("ppt/_rels/presentation.xml.rels", utf8(presRels.toString()));
        p.put("ppt/presProps.xml", utf8(XML + "<p:presentationPr " + P_NS + "/>"));
        p.put("ppt/viewProps.xml", utf8(XML + "<p:viewPr " + P_NS + "><p:normalViewPr><p:restoredLeft sz=\"15620\"/><p:restoredTop sz=\"94660\"/></p:normalViewPr>"
                + "<p:gridSpacing cx=\"76200\" cy=\"76200\"/></p:viewPr>"));
        p.put("ppt/tableStyles.xml", utf8(XML + "<a:tblStyleLst xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" def=\"{5C22544A-7EE6-4342-B048-85BDC9FD1C3A}\"/>"));
        p.put("ppt/theme/theme1.xml", utf8(theme("Andrey")));
        p.put("ppt/theme/theme2.xml", utf8(theme("Notes")));
        p.put("ppt/slideMasters/slideMaster1.xml", utf8(MASTER));
        p.put("ppt/slideMasters/_rels/slideMaster1.xml.rels", utf8(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + rel("rId1", "slideLayout", "../slideLayouts/slideLayout1.xml") + rel("rId2", "theme", "../theme/theme1.xml") + "</Relationships>"));
        p.put("ppt/slideLayouts/slideLayout1.xml", utf8(LAYOUT));
        p.put("ppt/slideLayouts/_rels/slideLayout1.xml.rels", utf8(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + rel("rId1", "slideMaster", "../slideMasters/slideMaster1.xml") + "</Relationships>"));
        p.put("ppt/notesMasters/notesMaster1.xml", utf8(NOTES_MASTER));
        p.put("ppt/notesMasters/_rels/notesMaster1.xml.rels", utf8(XML + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + rel("rId1", "theme", "../theme/theme2.xml") + "</Relationships>"));
        p.put("docProps/core.xml", utf8(core(title == null ? "" : title)));
        p.put("docProps/app.xml", utf8(app("Andrey")));
        return zip(p);
    }

    private static String rel(String id, String type, String target) {
        return "<Relationship Id=\"" + id + "\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/" + type
                + "\" Target=\"" + target + "\"/>";
    }

    private static String xfrm(long x, long y, long cx, long cy) {
        return "<a:xfrm><a:off x=\"" + x + "\" y=\"" + y + "\"/><a:ext cx=\"" + cx + "\" cy=\"" + cy + "\"/></a:xfrm>";
    }

    private static String slideXml(Slide s, boolean titleSlide) {
        StringBuilder b = new StringBuilder(XML + "<p:sld " + P_NS + "><p:cSld><p:spTree>"
                + "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>"
                + "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>");
        String titleXfrm = titleSlide ? "<p:spPr>" + xfrm(838200, 2130000, 10515600, 1470000) + "</p:spPr>" : "<p:spPr/>";
        String sz = titleSlide ? " sz=\"5400\"" : "";
        b.append("<p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"Title 1\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr>"
                + "<p:nvPr><p:ph type=\"title\"/></p:nvPr></p:nvSpPr>" + titleXfrm
                + "<p:txBody><a:bodyPr/><a:lstStyle/><a:p>" + (titleSlide ? "<a:pPr algn=\"ctr\"/>" : "")
                + "<a:r><a:rPr lang=\"en-GB\" dirty=\"0\"" + sz + "/><a:t>" + esc(s.title) + "</a:t></a:r></a:p></p:txBody></p:sp>");
        if (!s.bullets.isEmpty()) {
            b.append("<p:sp><p:nvSpPr><p:cNvPr id=\"3\" name=\"Content 2\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr>"
                    + "<p:nvPr><p:ph idx=\"1\"/></p:nvPr></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr><a:normAutofit/></a:bodyPr><a:lstStyle/>");
            for (String line : s.bullets) {
                int lvl = 0;
                String t = line;
                while (t.startsWith("  ") && lvl < 4) { lvl++; t = t.substring(2); }
                t = t.replaceFirst("^[-*•]\\s+", "");
                b.append("<a:p>").append(lvl > 0 ? "<a:pPr lvl=\"" + lvl + "\"/>" : "")
                        .append("<a:r><a:rPr lang=\"en-GB\" dirty=\"0\"/><a:t>").append(esc(t.trim())).append("</a:t></a:r></a:p>");
            }
            b.append("</p:txBody></p:sp>");
        }
        return b.append("</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>").toString();
    }

    private static String notesXml(String notes) {
        StringBuilder paras = new StringBuilder();
        String[] lines = (notes == null ? "" : notes).split("\n", -1);
        for (String l : lines) paras.append("<a:p><a:r><a:rPr lang=\"en-GB\" dirty=\"0\"/><a:t>").append(esc(l)).append("</a:t></a:r></a:p>");
        return XML + "<p:notes " + P_NS + "><p:cSld><p:spTree>"
                + "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>"
                + "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>"
                + "<p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"Slide Image Placeholder 1\"/><p:cNvSpPr><a:spLocks noGrp=\"1\" noRot=\"1\" noChangeAspect=\"1\"/></p:cNvSpPr>"
                + "<p:nvPr><p:ph type=\"sldImg\"/></p:nvPr></p:nvSpPr><p:spPr/></p:sp>"
                + "<p:sp><p:nvSpPr><p:cNvPr id=\"3\" name=\"Notes Placeholder 2\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr>"
                + "<p:nvPr><p:ph type=\"body\" idx=\"1\"/></p:nvPr></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/>" + paras + "</p:txBody></p:sp>"
                + "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:notes>";
    }

    private static final String CLR_MAP = "<p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" "
            + "accent3=\"accent3\" accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/>";
    private static final String GRP = "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>"
            + "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>";

    private static String lvl(int i, long marL, int sz) {
        return "<a:lvl" + i + "pPr marL=\"" + marL + "\" indent=\"-228600\" algn=\"l\" defTabSz=\"914400\" rtl=\"0\" eaLnBrk=\"1\" latinLnBrk=\"0\" hangingPunct=\"1\">"
                + "<a:lnSpc><a:spcPct val=\"90000\"/></a:lnSpc><a:spcBef><a:spcPts val=\"1000\"/></a:spcBef><a:buFont typeface=\"Arial\"/><a:buChar char=\"•\"/>"
                + "<a:defRPr sz=\"" + sz + "\" kern=\"1200\"><a:solidFill><a:schemeClr val=\"tx1\"/></a:solidFill>"
                + "<a:latin typeface=\"+mn-lt\"/><a:ea typeface=\"+mn-ea\"/><a:cs typeface=\"+mn-cs\"/></a:defRPr></a:lvl" + i + "pPr>";
    }

    private static final String MASTER = XML + "<p:sldMaster " + P_NS + "><p:cSld><p:bg><p:bgRef idx=\"1001\"><a:schemeClr val=\"bg1\"/></p:bgRef></p:bg><p:spTree>" + GRP
            + "<p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"Title Placeholder 1\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr><p:nvPr><p:ph type=\"title\"/></p:nvPr></p:nvSpPr>"
            + "<p:spPr>" + xfrm(838200, 365125, 10515600, 1325563) + "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr>"
            + "<p:txBody><a:bodyPr vert=\"horz\" lIns=\"91440\" tIns=\"45720\" rIns=\"91440\" bIns=\"45720\" rtlCol=\"0\" anchor=\"ctr\"><a:normAutofit/></a:bodyPr><a:lstStyle/>"
            + "<a:p><a:r><a:rPr lang=\"en-GB\"/><a:t>Title</a:t></a:r></a:p></p:txBody></p:sp>"
            + "<p:sp><p:nvSpPr><p:cNvPr id=\"3\" name=\"Text Placeholder 2\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr><p:nvPr><p:ph type=\"body\" idx=\"1\"/></p:nvPr></p:nvSpPr>"
            + "<p:spPr>" + xfrm(838200, 1825625, 10515600, 4351338) + "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr>"
            + "<p:txBody><a:bodyPr vert=\"horz\" lIns=\"91440\" tIns=\"45720\" rIns=\"91440\" bIns=\"45720\" rtlCol=\"0\"><a:normAutofit/></a:bodyPr><a:lstStyle/>"
            + "<a:p><a:pPr lvl=\"0\"/><a:r><a:rPr lang=\"en-GB\"/><a:t>Text</a:t></a:r></a:p></p:txBody></p:sp>"
            + "</p:spTree></p:cSld>" + CLR_MAP
            + "<p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/></p:sldLayoutIdLst>"
            + "<p:txStyles><p:titleStyle><a:lvl1pPr algn=\"l\" defTabSz=\"914400\" rtl=\"0\" eaLnBrk=\"1\" latinLnBrk=\"0\" hangingPunct=\"1\">"
            + "<a:lnSpc><a:spcPct val=\"90000\"/></a:lnSpc><a:spcBef><a:spcPct val=\"0\"/></a:spcBef><a:buNone/>"
            + "<a:defRPr sz=\"4000\" b=\"1\" kern=\"1200\"><a:solidFill><a:schemeClr val=\"accent1\"><a:lumMod val=\"75000\"/></a:schemeClr></a:solidFill>"
            + "<a:latin typeface=\"+mj-lt\"/><a:ea typeface=\"+mj-ea\"/><a:cs typeface=\"+mj-cs\"/></a:defRPr></a:lvl1pPr></p:titleStyle>"
            + "<p:bodyStyle>" + lvl(1, 228600, 2600) + lvl(2, 685800, 2200) + lvl(3, 1143000, 2000) + lvl(4, 1600200, 1800) + lvl(5, 2057400, 1800) + "</p:bodyStyle>"
            + "<p:otherStyle><a:defPPr><a:defRPr lang=\"en-GB\"/></a:defPPr><a:lvl1pPr marL=\"0\" algn=\"l\" defTabSz=\"914400\"><a:defRPr sz=\"1800\" kern=\"1200\">"
            + "<a:solidFill><a:schemeClr val=\"tx1\"/></a:solidFill><a:latin typeface=\"+mn-lt\"/><a:ea typeface=\"+mn-ea\"/><a:cs typeface=\"+mn-cs\"/></a:defRPr></a:lvl1pPr>"
            + "</p:otherStyle></p:txStyles></p:sldMaster>";

    private static final String LAYOUT = XML + "<p:sldLayout " + P_NS + " type=\"obj\" preserve=\"1\"><p:cSld name=\"Title and Content\"><p:spTree>" + GRP
            + "<p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"Title 1\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr><p:nvPr><p:ph type=\"title\"/></p:nvPr></p:nvSpPr><p:spPr/>"
            + "<p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:rPr lang=\"en-GB\"/><a:t>Title</a:t></a:r></a:p></p:txBody></p:sp>"
            + "<p:sp><p:nvSpPr><p:cNvPr id=\"3\" name=\"Content Placeholder 2\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr><p:nvPr><p:ph idx=\"1\"/></p:nvPr></p:nvSpPr><p:spPr/>"
            + "<p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:pPr lvl=\"0\"/><a:r><a:rPr lang=\"en-GB\"/><a:t>Text</a:t></a:r></a:p></p:txBody></p:sp>"
            + "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>";

    private static final String NOTES_MASTER = XML + "<p:notesMaster " + P_NS + "><p:cSld><p:bg><p:bgRef idx=\"1001\"><a:schemeClr val=\"bg1\"/></p:bgRef></p:bg><p:spTree>" + GRP
            + "<p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"Slide Image Placeholder 1\"/><p:cNvSpPr><a:spLocks noGrp=\"1\" noRot=\"1\" noChangeAspect=\"1\"/></p:cNvSpPr>"
            + "<p:nvPr><p:ph type=\"sldImg\" idx=\"2\"/></p:nvPr></p:nvSpPr><p:spPr>" + xfrm(685800, 1143000, 5486400, 3086100)
            + "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom><a:noFill/><a:ln w=\"12700\"><a:solidFill><a:prstClr val=\"black\"/></a:solidFill></a:ln></p:spPr></p:sp>"
            + "<p:sp><p:nvSpPr><p:cNvPr id=\"3\" name=\"Notes Placeholder 2\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr><p:nvPr><p:ph type=\"body\" sz=\"quarter\" idx=\"3\"/></p:nvPr></p:nvSpPr>"
            + "<p:spPr>" + xfrm(685800, 4400550, 5486400, 3600450) + "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr>"
            + "<p:txBody><a:bodyPr vert=\"horz\" lIns=\"91440\" tIns=\"45720\" rIns=\"91440\" bIns=\"45720\" rtlCol=\"0\"/><a:lstStyle/>"
            + "<a:p><a:pPr lvl=\"0\"/><a:r><a:rPr lang=\"en-GB\"/><a:t>Notes</a:t></a:r></a:p></p:txBody></p:sp>"
            + "</p:spTree></p:cSld>" + CLR_MAP
            + "<p:notesStyle><a:lvl1pPr marL=\"0\" algn=\"l\" defTabSz=\"914400\" rtl=\"0\" eaLnBrk=\"1\" latinLnBrk=\"0\" hangingPunct=\"1\">"
            + "<a:defRPr sz=\"1200\" kern=\"1200\"><a:solidFill><a:schemeClr val=\"tx1\"/></a:solidFill><a:latin typeface=\"+mn-lt\"/><a:ea typeface=\"+mn-ea\"/>"
            + "<a:cs typeface=\"+mn-cs\"/></a:defRPr></a:lvl1pPr></p:notesStyle></p:notesMaster>";

    private static String theme(String name) {
        String fill = "<a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>";
        String line = "<a:ln w=\"6350\" cap=\"flat\" cmpd=\"sng\" algn=\"ctr\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:prstDash val=\"solid\"/><a:miter lim=\"800000\"/></a:ln>";
        String font = "<a:ea typeface=\"\"/><a:cs typeface=\"\"/>";
        return XML + "<a:theme xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" name=\"" + name + "\"><a:themeElements>"
                + "<a:clrScheme name=\"Office\"><a:dk1><a:sysClr val=\"windowText\" lastClr=\"000000\"/></a:dk1><a:lt1><a:sysClr val=\"window\" lastClr=\"FFFFFF\"/></a:lt1>"
                + "<a:dk2><a:srgbClr val=\"0E2841\"/></a:dk2><a:lt2><a:srgbClr val=\"E8E8E8\"/></a:lt2><a:accent1><a:srgbClr val=\"156082\"/></a:accent1>"
                + "<a:accent2><a:srgbClr val=\"E97132\"/></a:accent2><a:accent3><a:srgbClr val=\"196B24\"/></a:accent3><a:accent4><a:srgbClr val=\"0F9ED5\"/></a:accent4>"
                + "<a:accent5><a:srgbClr val=\"A02B93\"/></a:accent5><a:accent6><a:srgbClr val=\"4EA72E\"/></a:accent6><a:hlink><a:srgbClr val=\"467886\"/></a:hlink>"
                + "<a:folHlink><a:srgbClr val=\"96607D\"/></a:folHlink></a:clrScheme>"
                + "<a:fontScheme name=\"Office\"><a:majorFont><a:latin typeface=\"Calibri Light\"/>" + font + "</a:majorFont>"
                + "<a:minorFont><a:latin typeface=\"Calibri\"/>" + font + "</a:minorFont></a:fontScheme>"
                + "<a:fmtScheme name=\"Office\"><a:fillStyleLst>" + fill + fill + fill + "</a:fillStyleLst>"
                + "<a:lnStyleLst>" + line + line + line + "</a:lnStyleLst>"
                + "<a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst>"
                + "<a:bgFillStyleLst>" + fill + fill + fill + "</a:bgFillStyleLst></a:fmtScheme></a:themeElements>"
                + "<a:objectDefaults/><a:extraClrSchemeLst/></a:theme>";
    }

    // =================================================================== reading
    /** Plain text of a .docx, .xlsx or .pptx (by extension), for the AI to read. */
    public static String extractText(String fileName, byte[] data) throws IOException {
        String ext = ext(fileName);
        Map<String, byte[]> z = unzip(data);
        switch (ext) {
            case "docx": return wordText(str(z.get("word/document.xml")));
            case "xlsx": return excelText(z);
            case "pptx": return slidesText(z);
            default: throw new IOException("Not an Office file: " + fileName);
        }
    }

    public static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase();
    }

    private static final Pattern W_P = Pattern.compile("<w:p[ >].*?</w:p>|<w:p/>", Pattern.DOTALL);
    private static final Pattern W_T = Pattern.compile("<w:t(?: [^>]*)?>(.*?)</w:t>|<w:t(?: [^>]*)?/>|<w:tab/>|<w:br/>", Pattern.DOTALL);

    static String wordText(String xml) {
        StringBuilder out = new StringBuilder();
        Matcher p = W_P.matcher(xml);
        while (p.find()) {
            String para = p.group();
            String style = match(para, "<w:pStyle w:val=\"([^\"]+)\"");
            String t = paraText(para);
            if (style != null && style.startsWith("Heading")) t = hashes(Math.max(1, digit(style))) + " " + t;
            else if (para.contains("<w:numPr>")) t = "- " + t;
            out.append(t).append('\n');
        }
        return out.toString().trim();
    }

    private static String hashes(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append('#');
        return b.toString();
    }

    private static int digit(String s) {
        for (char c : s.toCharArray()) if (Character.isDigit(c)) return c - '0';
        return 1;
    }

    static String paraText(String para) {
        StringBuilder b = new StringBuilder();
        Matcher t = W_T.matcher(para);
        while (t.find()) {
            String g = t.group();
            if (g.startsWith("<w:tab")) b.append('\t');
            else if (g.startsWith("<w:br")) b.append('\n');
            else if (t.group(1) != null) b.append(unesc(t.group(1)));
        }
        return b.toString();
    }

    private static String match(String s, String re) {
        Matcher m = Pattern.compile(re).matcher(s);
        return m.find() ? m.group(1) : null;
    }

    static List<String> sharedStrings(Map<String, byte[]> z) {
        List<String> out = new ArrayList<>();
        Matcher si = Pattern.compile("<si>(.*?)</si>", Pattern.DOTALL).matcher(str(z.get("xl/sharedStrings.xml")));
        while (si.find()) {
            StringBuilder b = new StringBuilder();
            Matcher t = Pattern.compile("<t(?: [^>]*)?>(.*?)</t>", Pattern.DOTALL).matcher(si.group(1));
            while (t.find()) b.append(unesc(t.group(1)));
            out.add(b.toString());
        }
        return out;
    }

    /** Sheet names in order with their part paths. */
    static Map<String, String> sheets(Map<String, byte[]> z) {
        Map<String, String> rid = new LinkedHashMap<>();
        Matcher r = Pattern.compile("<Relationship [^>]*?Id=\"([^\"]+)\"[^>]*?Target=\"([^\"]+)\"|<Relationship [^>]*?Target=\"([^\"]+)\"[^>]*?Id=\"([^\"]+)\"")
                .matcher(str(z.get("xl/_rels/workbook.xml.rels")));
        while (r.find()) {
            String id = r.group(1) != null ? r.group(1) : r.group(4);
            String target = r.group(2) != null ? r.group(2) : r.group(3);
            if (target.startsWith("/")) target = target.substring(1);
            else target = "xl/" + target;
            rid.put(id, target);
        }
        Map<String, String> out = new LinkedHashMap<>();
        Matcher s = Pattern.compile("<sheet [^>]*?name=\"([^\"]*)\"[^>]*?r:id=\"([^\"]+)\"").matcher(str(z.get("xl/workbook.xml")));
        while (s.find()) out.put(unesc(s.group(1)), rid.get(s.group(2)));
        return out;
    }

    private static final Pattern CELL = Pattern.compile("<c ([^>]*?)(?:/>|>(.*?)</c>)", Pattern.DOTALL);

    static String excelText(Map<String, byte[]> z) {
        List<String> ss = sharedStrings(z);
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : sheets(z).entrySet()) {
            out.append("## Sheet: ").append(e.getKey()).append('\n');
            TreeMap<Integer, TreeMap<Integer, String>> grid = new TreeMap<>();
            Matcher c = CELL.matcher(str(z.get(e.getValue())));
            while (c.find()) {
                String attrs = c.group(1), inner = c.group(2) == null ? "" : c.group(2);
                String ref = match(attrs, "r=\"([A-Z]+\\d+)\"");
                if (ref == null) continue;
                int[] rc = parseRef(ref);
                String f = match(inner, "<f(?: [^>]*)?>(.*?)</f>");
                String v = match(inner, "<v>(.*?)</v>");
                String t = match(attrs, "t=\"([^\"]+)\"");
                String text;
                if ("s".equals(t) && v != null) text = ss.get(Integer.parseInt(v.trim()));
                else if ("inlineStr".equals(t)) {
                    StringBuilder b = new StringBuilder();
                    Matcher tt = Pattern.compile("<t(?: [^>]*)?>(.*?)</t>", Pattern.DOTALL).matcher(inner);
                    while (tt.find()) b.append(unesc(tt.group(1)));
                    text = b.toString();
                } else text = v == null ? "" : unesc(v);
                if (f != null) text = "=" + unesc(f) + (text.isEmpty() ? "" : " (" + text + ")");
                TreeMap<Integer, String> rowMap = grid.get(rc[1]);
                if (rowMap == null) grid.put(rc[1], rowMap = new TreeMap<>());
                rowMap.put(rc[0], text);
            }
            for (Map.Entry<Integer, TreeMap<Integer, String>> row : grid.entrySet()) {
                StringBuilder line = new StringBuilder();
                for (Map.Entry<Integer, String> cell : row.getValue().entrySet()) {
                    if (line.length() > 0) line.append(" | ");
                    line.append(colName(cell.getKey())).append(row.getKey()).append(": ").append(cell.getValue());
                }
                out.append(line).append('\n');
            }
        }
        return out.toString().trim();
    }

    private static final Pattern A_P = Pattern.compile("<a:p>.*?</a:p>|<a:p/>", Pattern.DOTALL);

    static String slidesText(Map<String, byte[]> z) {
        StringBuilder out = new StringBuilder();
        for (int k = 1; z.containsKey("ppt/slides/slide" + k + ".xml"); k++) {
            out.append("## Slide ").append(k).append('\n');
            out.append(drawingText(str(z.get("ppt/slides/slide" + k + ".xml"))));
            String notes = str(z.get("ppt/notesSlides/notesSlide" + k + ".xml"));
            if (!notes.isEmpty()) {
                String nt = drawingText(notes.replaceAll("(?s)<p:sp>(?:(?!</p:sp>).)*?type=\"sldImg\".*?</p:sp>", "")).trim();
                if (!nt.isEmpty()) out.append("Speaker notes: ").append(nt).append('\n');
            }
        }
        return out.toString().trim();
    }

    static String drawingText(String xml) {
        StringBuilder b = new StringBuilder();
        Matcher p = A_P.matcher(xml);
        while (p.find()) {
            StringBuilder line = new StringBuilder();
            Matcher t = Pattern.compile("<a:t>(.*?)</a:t>", Pattern.DOTALL).matcher(p.group());
            while (t.find()) line.append(unesc(t.group(1)));
            if (line.length() > 0) b.append(line).append('\n');
        }
        return b.toString();
    }

    // =================================================================== editing
    /** One change: op is "replace", "append", "delete" or "set_cell". */
    public static final class Edit {
        public String op, find, replace, text, sheet, cell, value;
        public boolean all = true;
    }

    public static final class EditResult {
        public byte[] data;
        public final List<String> notes = new ArrayList<>();
    }

    public static EditResult edit(String fileName, byte[] data, List<Edit> edits) throws IOException {
        String ext = ext(fileName);
        EditResult r = new EditResult();
        switch (ext) {
            case "docx": r.data = editDocx(data, edits, r.notes); break;
            case "xlsx": r.data = editXlsx(data, edits, r.notes); break;
            case "pptx": r.data = editPptx(data, edits, r.notes); break;
            default: r.data = utf8(editText(str(data), edits, r.notes));
        }
        return r;
    }

    public static String editText(String s, List<Edit> edits, List<String> notes) {
        for (Edit e : edits) {
            switch (e.op) {
                case "replace":
                case "delete": {
                    String rep = "delete".equals(e.op) ? "" : nz(e.replace);
                    if (e.find == null || e.find.isEmpty() || !s.contains(e.find)) { notes.add("Not found: \"" + e.find + "\""); break; }
                    int count = count(s, e.find);
                    s = e.all ? s.replace(e.find, rep) : s.replaceFirst(Pattern.quote(e.find), Matcher.quoteReplacement(rep));
                    notes.add((e.op.equals("delete") ? "Deleted " : "Replaced ") + (e.all ? count : 1) + "x \"" + e.find + "\"");
                    break;
                }
                case "append":
                    s = s + (s.endsWith("\n") || s.isEmpty() ? "" : "\n") + nz(e.text);
                    notes.add("Appended text");
                    break;
                default:
                    notes.add("Can't do \"" + e.op + "\" on a text file");
            }
        }
        return s;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static int count(String s, String f) {
        int n = 0, i = 0;
        while ((i = s.indexOf(f, i)) >= 0) { n++; i += f.length(); }
        return n;
    }

    /** Replace text inside paragraphs, also when the text is split over several runs. */
    static String replaceInParagraphs(String xml, Pattern paraPat, String tTag, String find, String rep, boolean all, int[] hits) {
        Matcher p = paraPat.matcher(xml);
        StringBuffer out = new StringBuffer();
        Pattern tPat = Pattern.compile("(<" + tTag + "(?: [^>]*)?>)(.*?)(</" + tTag + ">)", Pattern.DOTALL);
        while (p.find()) {
            String para = p.group();
            if (!all && hits[0] > 0) { p.appendReplacement(out, Matcher.quoteReplacement(para)); continue; }
            // collect text nodes
            List<int[]> spans = new ArrayList<>();
            StringBuilder full = new StringBuilder();
            Matcher t = tPat.matcher(para);
            while (t.find()) {
                spans.add(new int[]{t.start(2), t.end(2), full.length()});
                full.append(unesc(t.group(2)));
            }
            String text = full.toString();
            if (!text.contains(find)) { p.appendReplacement(out, Matcher.quoteReplacement(para)); continue; }
            int n = all ? count(text, find) : 1;
            hits[0] += n;
            String newText = all ? text.replace(find, rep) : text.replaceFirst(Pattern.quote(find), Matcher.quoteReplacement(rep));
            // put all text in the first node (keeps its formatting), empty the rest
            StringBuilder np = new StringBuilder(para);
            for (int i = spans.size() - 1; i >= 0; i--) {
                int[] sp = spans.get(i);
                np.replace(sp[0], sp[1], i == 0 ? esc(newText) : "");
            }
            String fixed = np.toString();
            if (tTag.equals("w:t")) fixed = fixed.replaceFirst("<w:t(?=[ >])(?![^>]*xml:space)", "<w:t xml:space=\"preserve\"");
            p.appendReplacement(out, Matcher.quoteReplacement(fixed));
        }
        p.appendTail(out);
        return out.toString();
    }

    static byte[] editDocx(byte[] data, List<Edit> edits, List<String> notes) throws IOException {
        Map<String, byte[]> z = unzip(data);
        String doc = str(z.get("word/document.xml"));
        for (Edit e : edits) {
            switch (e.op) {
                case "replace":
                case "delete": {
                    int[] hits = {0};
                    doc = replaceInParagraphs(doc, W_P, "w:t", nz(e.find), "delete".equals(e.op) ? "" : nz(e.replace), e.all, hits);
                    if ("delete".equals(e.op)) doc = doc.replaceAll("<w:p>(?:<w:pPr>(?:(?!</w:pPr>).)*</w:pPr>)?<w:r>(?:<w:rPr>(?:(?!</w:rPr>).)*</w:rPr>)?<w:t xml:space=\"preserve\"></w:t></w:r></w:p>", "");
                    notes.add(hits[0] == 0 ? "Not found: \"" + e.find + "\"" : ("delete".equals(e.op) ? "Deleted " : "Replaced ") + hits[0] + "x \"" + e.find + "\"");
                    break;
                }
                case "append": {
                    String add = markdownToWordXml(nz(e.text));
                    int at = doc.lastIndexOf("<w:sectPr");
                    if (at < 0 || at < doc.lastIndexOf("</w:p>")) at = doc.lastIndexOf("</w:body>");
                    doc = doc.substring(0, at) + add + doc.substring(at);
                    // the appended paragraphs may use styles/numbering this document lacks: Word falls back to Normal
                    notes.add("Appended text");
                    break;
                }
                default:
                    notes.add("Can't do \"" + e.op + "\" in a Word file");
            }
        }
        z.put("word/document.xml", utf8(doc));
        return zip(z);
    }

    static byte[] editPptx(byte[] data, List<Edit> edits, List<String> notes) throws IOException {
        Map<String, byte[]> z = unzip(data);
        for (Edit e : edits) {
            if (!"replace".equals(e.op) && !"delete".equals(e.op)) {
                notes.add("Can't do \"" + e.op + "\" in a PowerPoint file (replace and delete work)");
                continue;
            }
            int[] hits = {0};
            for (String k : new ArrayList<>(z.keySet())) {
                if (!(k.startsWith("ppt/slides/slide") || k.startsWith("ppt/notesSlides/notesSlide")) || !k.endsWith(".xml")) continue;
                z.put(k, utf8(replaceInParagraphs(str(z.get(k)), A_P, "a:t", nz(e.find), "delete".equals(e.op) ? "" : nz(e.replace), e.all, hits)));
            }
            notes.add(hits[0] == 0 ? "Not found: \"" + e.find + "\"" : ("delete".equals(e.op) ? "Deleted " : "Replaced ") + hits[0] + "x \"" + e.find + "\"");
        }
        return zip(z);
    }

    static byte[] editXlsx(byte[] data, List<Edit> edits, List<String> notes) throws IOException {
        Map<String, byte[]> z = unzip(data);
        Map<String, String> sheets = sheets(z);
        for (Edit e : edits) {
            switch (e.op) {
                case "set_cell": {
                    String part = null;
                    String name = e.sheet;
                    if (name == null || name.isEmpty()) {
                        Map.Entry<String, String> first = sheets.entrySet().iterator().next();
                        name = first.getKey();
                        part = first.getValue();
                    } else {
                        for (Map.Entry<String, String> s : sheets.entrySet()) if (s.getKey().equalsIgnoreCase(name)) { part = s.getValue(); name = s.getKey(); }
                    }
                    if (part == null) { notes.add("No sheet called \"" + e.sheet + "\""); break; }
                    z.put(part, utf8(setCell(str(z.get(part)), e.cell, nz(e.value))));
                    notes.add("Set " + name + "!" + e.cell.toUpperCase() + " = " + e.value);
                    break;
                }
                case "replace":
                case "delete": {
                    int hits = 0;
                    String rep = "delete".equals(e.op) ? "" : nz(e.replace);
                    String f = esc(nz(e.find));
                    for (String k : new ArrayList<>(z.keySet())) {
                        if (!(k.equals("xl/sharedStrings.xml") || k.startsWith("xl/worksheets/sheet"))) continue;
                        String x = str(z.get(k));
                        Matcher m = Pattern.compile("(<t(?: [^>]*)?>)(.*?)(</t>)", Pattern.DOTALL).matcher(x);
                        StringBuffer b = new StringBuffer();
                        while (m.find()) {
                            String t = m.group(2);
                            if (!f.isEmpty() && t.contains(f)) { hits += count(t, f); t = t.replace(f, esc(rep)); }
                            m.appendReplacement(b, Matcher.quoteReplacement(m.group(1) + t + m.group(3)));
                        }
                        m.appendTail(b);
                        z.put(k, utf8(b.toString()));
                    }
                    notes.add(hits == 0 ? "Not found: \"" + e.find + "\"" : ("delete".equals(e.op) ? "Deleted " : "Replaced ") + hits + "x \"" + e.find + "\"");
                    break;
                }
                default:
                    notes.add("Can't do \"" + e.op + "\" in an Excel file (set_cell, replace and delete work)");
            }
        }
        // make Excel recalculate formulas when the file opens
        String wb = str(z.get("xl/workbook.xml"));
        if (wb.contains("<calcPr")) wb = wb.replaceFirst("<calcPr([^>]*?)(/?)>", "<calcPr$1 fullCalcOnLoad=\"1\"$2>").replaceAll("( fullCalcOnLoad=\"[01]\")(.*?) fullCalcOnLoad=\"1\"", "$2 fullCalcOnLoad=\"1\"");
        else wb = wb.replace("</workbook>", "<calcPr fullCalcOnLoad=\"1\"/></workbook>");
        z.put("xl/workbook.xml", utf8(wb));
        z.remove("xl/calcChain.xml");
        String ct = str(z.get("[Content_Types].xml")).replaceAll("<Override PartName=\"/xl/calcChain.xml\"[^>]*/>", "");
        z.put("[Content_Types].xml", utf8(ct));
        String rels = str(z.get("xl/_rels/workbook.xml.rels")).replaceAll("<Relationship [^>]*calcChain[^>]*/>", "");
        z.put("xl/_rels/workbook.xml.rels", utf8(rels));
        return zip(z);
    }

    /** Set one cell in a worksheet's XML, creating the row/cell in order if needed. */
    static String setCell(String sheet, String ref, String value) {
        int[] rc = parseRef(ref);
        String r = colName(rc[0]) + rc[1];
        // keep the existing style of the cell
        String style = "";
        Matcher old = Pattern.compile("<c r=\"" + r + "\"([^>]*?)(?:/>|>.*?</c>)", Pattern.DOTALL).matcher(sheet);
        if (old.find()) {
            String s = match(old.group(1), "s=\"(\\d+)\"");
            if (s != null) style = s;
        }
        String cell = value.isEmpty() ? "" : cellXml(r, value, 0);
        if (!style.isEmpty() && !cell.isEmpty()) cell = cell.replaceFirst("<c r=\"" + r + "\"", "<c r=\"" + r + "\" s=\"" + style + "\"");
        if (old.find(0)) return sheet.substring(0, old.start()) + cell + sheet.substring(old.end());
        if (!sheet.contains("<sheetData")) return sheet;
        sheet = sheet.replace("<sheetData/>", "<sheetData></sheetData>");
        Matcher row = Pattern.compile("<row [^>]*?r=\"" + rc[1] + "\"[^>]*?(?:/>|>(.*?)</row>)", Pattern.DOTALL).matcher(sheet);
        if (row.find()) {
            String rowXml = row.group();
            if (rowXml.endsWith("/>")) rowXml = rowXml.substring(0, rowXml.length() - 2) + "></row>";
            // insert in column order
            Matcher c = Pattern.compile("<c r=\"([A-Z]+)\\d+\"").matcher(rowXml);
            int insertAt = rowXml.lastIndexOf("</row>");
            while (c.find()) {
                if (parseRef(c.group(1) + "1")[0] > rc[0]) { insertAt = c.start(); break; }
            }
            rowXml = rowXml.substring(0, insertAt) + cell + rowXml.substring(insertAt);
            return sheet.substring(0, row.start()) + rowXml + sheet.substring(row.end());
        }
        // new row in order
        Matcher rows = Pattern.compile("<row [^>]*?r=\"(\\d+)\"").matcher(sheet);
        int insertAt = sheet.indexOf("</sheetData>");
        while (rows.find()) {
            if (Integer.parseInt(rows.group(1)) > rc[1]) { insertAt = rows.start(); break; }
        }
        String newRow = "<row r=\"" + rc[1] + "\">" + cell + "</row>";
        return sheet.substring(0, insertAt) + newRow + sheet.substring(insertAt);
    }

    /** "report.docx" -> "report (edited).docx", avoiding names already taken. */
    public static String editedName(String name, java.util.function.Predicate<String> taken) {
        int dot = name.lastIndexOf('.');
        String base = dot < 0 ? name : name.substring(0, dot), ext = dot < 0 ? "" : name.substring(dot);
        String n = base + " (edited)" + ext;
        for (int k = 2; taken != null && taken.test(n); k++) n = base + " (edited " + k + ")" + ext;
        return n;
    }

    public static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }
}
