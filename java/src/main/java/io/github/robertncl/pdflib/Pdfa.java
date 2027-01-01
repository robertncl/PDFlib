package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PDF/A (ISO 19005-2 and -3), levels B and U: documents made to be kept. A PDF/A file is
 * self-contained: every font is embedded, colours are tied to an ICC profile through an output
 * intent, and the document describes itself in XMP metadata. Encryption is not allowed, and every
 * annotation has an appearance. Level U adds that every character maps to Unicode; the TrueType
 * fonts this library embeds always carry a ToUnicode map, so a document that meets level B here
 * meets U too.
 */
final class Pdfa {

    /** The levels this library writes: part 2 or 3, level B or U. */
    static final List<String> LEVELS = List.of("2A", "2B", "2U", "3A", "3B", "3U");

    /** The output condition the profile describes, as the ICC registry names it. */
    static final String OUTPUT_CONDITION = "sRGB IEC61966-2.1";

    private Pdfa() {
    }

    static String checkLevel(String level) {
        String normalized = level == null ? "" : level.toUpperCase(Locale.ROOT);
        if (!LEVELS.contains(normalized)) {
            throw new IllegalArgumentException("PDF/A level must be one of 2A, 2B, 2U, 3A, 3B, 3U, got '" + level + "'");
        }
        return normalized;
    }

    private static byte[] s15(double value) {
        return ByteBuffer.allocate(4).putInt((int) Math.floor(value * 65536 + 0.5)).array();
    }

    private static byte[] xyz(double x, double y, double z) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("XYZ \0\0\0\0".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(s15(x));
        out.writeBytes(s15(y));
        out.writeBytes(s15(z));
        return out.toByteArray();
    }

    private static byte[] text(String value) {
        return ("text\0\0\0\0" + value + "\0").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] desc(String value) {
        byte[] ascii = (value + "\0").getBytes(StandardCharsets.US_ASCII);
        // The ASCII description, then empty Unicode and ScriptCode descriptions (ICC.1:2001 6.5.17).
        ByteBuffer b = ByteBuffer.allocate(12 + ascii.length + 8 + 3 + 67);
        b.put("desc\0\0\0\0".getBytes(StandardCharsets.US_ASCII)).putInt(ascii.length).put(ascii);
        return b.array();
    }

    /**
     * An ICC version 2 display profile for sRGB (IEC 61966-2-1), built from the standard's
     * primaries and transfer function, adapted to D50 as ICC.1 asks.
     */
    static byte[] srgbProfile() {
        int n = 1024;
        ByteBuffer curve = ByteBuffer.allocate(12 + 2 * n);
        curve.put("curv\0\0\0\0".getBytes(StandardCharsets.US_ASCII)).putInt(n);
        for (int i = 0; i < n; i++) {
            double v = (double) i / (n - 1);
            double linear = v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
            curve.putShort((short) Math.floor(linear * 65535 + 0.5));
        }
        byte[] curveBytes = curve.array();
        Map<String, byte[]> tags = new LinkedHashMap<>();
        tags.put("desc", desc(OUTPUT_CONDITION));
        tags.put("cprt", text("No copyright, use freely"));
        tags.put("wtpt", xyz(0.9642, 1.0, 0.8249));
        tags.put("rXYZ", xyz(0.4360747, 0.2225045, 0.0139322));
        tags.put("gXYZ", xyz(0.3850649, 0.7168786, 0.0971045));
        tags.put("bXYZ", xyz(0.1430804, 0.0606169, 0.7141733));
        tags.put("rTRC", curveBytes);
        tags.put("gTRC", curveBytes);
        tags.put("bTRC", curveBytes);
        ByteArrayOutputStream table = new ByteArrayOutputStream();
        table.writeBytes(ByteBuffer.allocate(4).putInt(tags.size()).array());
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int start = 128 + 4 + 12 * tags.size();
        List<byte[]> bodies = new ArrayList<>();
        List<Integer> offsets = new ArrayList<>();
        for (Map.Entry<String, byte[]> tag : tags.entrySet()) {
            byte[] body = tag.getValue();
            int offset = -1;
            for (int i = 0; i < bodies.size(); i++) {
                if (java.util.Arrays.equals(bodies.get(i), body)) {
                    offset = offsets.get(i); // the curves share one copy
                }
            }
            if (offset < 0) {
                offset = start + data.size();
                bodies.add(body);
                offsets.add(offset);
                data.writeBytes(body);
                data.writeBytes(new byte[(4 - body.length % 4) % 4]);
            }
            table.writeBytes(tag.getKey().getBytes(StandardCharsets.US_ASCII));
            table.writeBytes(ByteBuffer.allocate(8).putInt(offset).putInt(body.length).array());
        }
        int size = 128 + table.size() + data.size();
        ByteBuffer header = ByteBuffer.allocate(128);
        header.putInt(size).putInt(0).putInt(0x02100000).put("mntrRGB XYZ ".getBytes(StandardCharsets.US_ASCII));
        header.putShort((short) 2026).putShort((short) 1).putShort((short) 1).putShort((short) 0).putShort((short) 0)
                .putShort((short) 0);
        header.put("acsp".getBytes(StandardCharsets.US_ASCII)).put(new byte[24]).putInt(0);
        header.put(s15(0.9642)).put(s15(1.0)).put(s15(0.8249));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(header.array());
        out.writeBytes(table.toByteArray());
        out.writeBytes(data.toByteArray());
        return out.toByteArray();
    }

    private static String xml(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 && ch != '\t' && ch != '\n' && ch != '\r') {
                throw new IllegalArgumentException("document information for PDF/A and PDF/UA cannot hold control characters");
            }
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static boolean present(String value) {
        return value != null && !value.isEmpty();
    }

    /** Describes the PDF/UA identification, as PDF/A asks of properties it does not know (ISO 19005-2 6.6.2.3). */
    private static final List<String> UA_SCHEMA = List.of(
            "<rdf:Description rdf:about=\"\" xmlns:pdfaExtension=\"http://www.aiim.org/pdfa/ns/extension/\""
                    + " xmlns:pdfaSchema=\"http://www.aiim.org/pdfa/ns/schema#\""
                    + " xmlns:pdfaProperty=\"http://www.aiim.org/pdfa/ns/property#\">",
            "<pdfaExtension:schemas><rdf:Bag><rdf:li rdf:parseType=\"Resource\">",
            "<pdfaSchema:schema>PDF/UA identification</pdfaSchema:schema>",
            "<pdfaSchema:namespaceURI>http://www.aiim.org/pdfua/ns/id/</pdfaSchema:namespaceURI>",
            "<pdfaSchema:prefix>pdfuaid</pdfaSchema:prefix>",
            "<pdfaSchema:property><rdf:Seq><rdf:li rdf:parseType=\"Resource\">",
            "<pdfaProperty:name>part</pdfaProperty:name><pdfaProperty:valueType>Integer</pdfaProperty:valueType>",
            "<pdfaProperty:category>internal</pdfaProperty:category>",
            "<pdfaProperty:description>The part of ISO 14289 the document conforms to</pdfaProperty:description>",
            "</rdf:li></rdf:Seq></pdfaSchema:property>",
            "</rdf:li></rdf:Bag></pdfaExtension:schemas>",
            "</rdf:Description>");

    /**
     * The XMP metadata packet: the PDF/A identification if there is a {@code level}, the PDF/UA one
     * with {@code ua}, and the document information, which must match the Info dictionary
     * (ISO 19005-2 6.6.3).
     */
    static byte[] xmp(DocumentInfo info, String level, boolean ua) {
        List<String> lines = new ArrayList<>(List.of(
                "<?xpacket begin=\"﻿\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>",
                "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">",
                "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">",
                "<rdf:Description rdf:about=\"\""
                        + (level != null ? " xmlns:pdfaid=\"http://www.aiim.org/pdfa/ns/id/\"" : "")
                        + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:pdf=\"http://ns.adobe.com/pdf/1.3/\""
                        + " xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\""
                        + (ua ? " xmlns:pdfuaid=\"http://www.aiim.org/pdfua/ns/id/\">" : ">")));
        if (level != null) {
            lines.add("<pdfaid:part>" + level.charAt(0) + "</pdfaid:part>");
            lines.add("<pdfaid:conformance>" + level.charAt(1) + "</pdfaid:conformance>");
        }
        if (ua) {
            lines.add("<pdfuaid:part>1</pdfuaid:part>");
        }
        if (present(info.getTitle())) {
            lines.add("<dc:title><rdf:Alt><rdf:li xml:lang=\"x-default\">" + xml(info.getTitle())
                    + "</rdf:li></rdf:Alt></dc:title>");
        }
        if (present(info.getAuthor())) {
            lines.add("<dc:creator><rdf:Seq><rdf:li>" + xml(info.getAuthor()) + "</rdf:li></rdf:Seq></dc:creator>");
        }
        if (present(info.getSubject())) {
            lines.add("<dc:description><rdf:Alt><rdf:li xml:lang=\"x-default\">" + xml(info.getSubject())
                    + "</rdf:li></rdf:Alt></dc:description>");
        }
        if (present(info.getKeywords())) {
            lines.add("<pdf:Keywords>" + xml(info.getKeywords()) + "</pdf:Keywords>");
        }
        if (present(info.getProducer())) {
            lines.add("<pdf:Producer>" + xml(info.getProducer()) + "</pdf:Producer>");
        }
        if (present(info.getCreator())) {
            lines.add("<xmp:CreatorTool>" + xml(info.getCreator()) + "</xmp:CreatorTool>");
        }
        lines.add("</rdf:Description>");
        if (level != null && ua) {
            lines.addAll(UA_SCHEMA);
        }
        lines.addAll(List.of("</rdf:RDF>", "</x:xmpmeta>", "<?xpacket end=\"w\"?>"));
        return (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    static PdfStream metadataStream(DocumentInfo info, String level, boolean ua) {
        return new PdfStream(xmp(info, level, ua),
                new PdfDictionary().put("Type", new PdfName("Metadata")).put("Subtype", new PdfName("XML")));
    }

    static PdfDictionary outputIntent(PdfReference profile) {
        PdfString condition = new PdfString(OUTPUT_CONDITION.getBytes(StandardCharsets.US_ASCII));
        return new PdfDictionary()
                .put("Type", new PdfName("OutputIntent"))
                .put("S", new PdfName("GTS_PDFA1"))
                .put("OutputConditionIdentifier", condition)
                .put("RegistryName", new PdfString("http://www.color.org".getBytes(StandardCharsets.US_ASCII)))
                .put("Info", condition)
                .put("DestOutputProfile", profile);
    }

    /** The actions that PDF/A allows (ISO 19005-2, 6.5.1); of the commands, all but Print. */
    private static final List<String> ACTIONS = List.of("GoTo", "GoToR", "URI", "SubmitForm", "Named");

    /** Throws IllegalStateException if the document does what PDF/A does not allow; {@code actions} are its own and its bookmarks'. */
    static void checkActions(boolean scripts, List<Page> pages, List<Action> actions) {
        if (scripts) {
            throw new IllegalStateException("PDF/A does not allow scripts");
        }
        if (pages.stream().anyMatch(page -> page.getOnOpen() != null || page.getOnClose() != null)) {
            throw new IllegalStateException("PDF/A does not allow actions for opening and closing a page");
        }
        if (pages.stream().flatMap(page -> page.getFields().stream()) // 6.4.1
                .anyMatch(f -> f.action != null || f.scripts != null)) {
            throw new IllegalStateException("PDF/A does not allow actions of push buttons and scripts of fields");
        }
        List<Action> all = new ArrayList<>(actions);
        pages.forEach(page -> page.getLinks().stream().map(Page.Link::action).filter(java.util.Objects::nonNull).forEach(all::add));
        for (Action first : all) {
            for (Action action : first.all()) {
                if (!ACTIONS.contains(action.getKind()) || "Print".equals(action.getCommand())) {
                    throw new IllegalStateException("PDF/A does not allow "
                            + (action.getCommand() != null ? action.getCommand() : action.getKind()) + " actions");
                }
            }
        }
    }

    static PdfStream profileStream() {
        return new PdfStream(srgbProfile(), new PdfDictionary().put("N", 3));
    }

    /** Throws IllegalStateException if the document holds what this library cannot write as PDF/A. */
    static void check(String level, String version, boolean encrypted, Iterable<Font> fonts, List<Page> pages,
            Iterable<Image> images) {
        if (version.equals("2.0")) {
            throw new IllegalStateException("PDF/A-" + level + " is based on PDF 1.7; the document is version " + version);
        }
        if (encrypted) {
            throw new IllegalStateException("PDF/A does not allow encryption");
        }
        List<String> standard = new ArrayList<>();
        for (Font font : fonts) {
            if (font instanceof StandardFont s) {
                standard.add(s.getName());
            }
        }
        if (!standard.isEmpty()) {
            java.util.Collections.sort(standard);
            throw new IllegalStateException("PDF/A needs every font embedded; use a TrueTypeFont instead of "
                    + String.join(", ", standard));
        }
        for (Page page : pages) {
            if (!(page.getWidth() >= 3 && page.getWidth() <= 14400 && page.getHeight() >= 3 && page.getHeight() <= 14400)) {
                throw new IllegalStateException("PDF/A pages are from 3 to 14400 points wide and high");
            }
            for (Annotation.New a : page.getAnnotations()) {
                if (a instanceof Annotation.Text t && t.font instanceof StandardFont) {
                    throw new IllegalStateException(
                        "free text and stamp annotations need an embedded font for PDF/A: a TrueTypeFont");
                }
            }
            if (page.getFields().stream().anyMatch(f -> f.font instanceof StandardFont)) {
                throw new IllegalStateException("form fields need an embedded font for PDF/A: a TrueTypeFont");
            }
            if (page.cmyk) {
                throw new IllegalStateException("PDF/A with an sRGB output intent cannot use CMYK colors");
            }
        }
        for (Image image : images) {
            if (new PdfName("DeviceCMYK").equals(image.getXObject().getDictionary().get("ColorSpace"))) {
                throw new IllegalStateException("PDF/A with an sRGB output intent cannot hold CMYK images");
            }
        }
    }
}
