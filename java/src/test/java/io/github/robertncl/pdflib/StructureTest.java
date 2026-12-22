package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureElement;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureNode;
import org.apache.pdfbox.pdmodel.documentinterchange.markedcontent.PDMarkedContent;
import org.apache.pdfbox.text.PDFMarkedContentExtractor;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.api.Test;

class StructureTest {

    static final String TAGGED_SHA256 = "57083965e6ec845c283f9b73cb7b13177d7b091950e98ccd4a572d5a5376a194";

    static byte[] sample() {
        Document doc = new Document();
        doc.setTagged(true);
        doc.setLanguage("en-US");
        doc.getInfo().setTitle("Tagged sample");
        Page page = doc.addPage();
        try (MarkedContent h1 = page.mark("H1")) {
            page.drawText("Quarterly report", 72, 780, "Helvetica-Bold", 20);
        }
        page.drawLine(72, 770, 523, 770, 1, null);
        page.drawTextBox("Sales grew in every region. This paragraph wraps onto a second line.", 72, 760, 300,
                "Helvetica", 12);
        try (StructureGroup list = doc.group("L")) {
            String[] items = {"First point", "Second point"};
            for (int i = 0; i < items.length; i++) {
                try (StructureGroup item = doc.group("LI")) {
                    try (MarkedContent label = page.mark("Lbl")) {
                        page.drawText((i + 1) + ".", 72, 700 - 16 * i);
                    }
                    try (MarkedContent body = page.mark("LBody")) {
                        page.drawText(items[i], 90, 700 - 16 * i);
                    }
                }
            }
        }
        try (MarkedContent figure = page.mark("Figure", "A red square")) {
            page.drawRect(450, 650, 60, 60, null, new Color(1, 0, 0), 1);
        }
        try (MarkedContent footer = page.mark("Artifact")) {
            page.drawText("Page 1", 290, 30, "Helvetica", 8);
        }
        page.addLink(72, 620, 100, 14, "https://example.com");
        Table table = new Table(2, 1);
        table.addHeaderRow("Item", "Amount");
        for (int i = 0; i < 40; i++) {
            table.addRow("Row " + (i + 1), new Cell(String.valueOf(i)).align(Page.Align.RIGHT));
        }
        table.addRow(new Cell("Total").colspan(1), "");
        table.addRow(new Cell("Spanning both columns").colspan(2));
        doc.addTable(table, 72, 600, 300, 36, page, 780.0);
        return doc.toBytes();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(TAGGED_SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(sample())));
    }

    /** The text of each marked-content sequence, by page and MCID, as PDFBox extracts it. */
    static Map<String, String> markedText(PDDocument pdf) throws Exception {
        Map<String, String> texts = new HashMap<>();
        for (int i = 0; i < pdf.getNumberOfPages(); i++) {
            PDFMarkedContentExtractor extractor = new PDFMarkedContentExtractor();
            extractor.processPage(pdf.getPage(i));
            for (PDMarkedContent mc : extractor.getMarkedContents()) {
                if (mc.getMCID() >= 0) {
                    StringBuilder text = new StringBuilder();
                    for (Object o : mc.getContents()) {
                        if (o instanceof TextPosition t) {
                            text.append(t.getUnicode());
                        }
                    }
                    texts.put(i + ":" + mc.getMCID(), text.toString().replace(" ", ""));
                }
            }
        }
        return texts;
    }

    /** The element's type and the text of its marked content, in reading order. */
    static void walk(PDDocument pdf, PDStructureNode node, Map<String, String> texts, List<String> out) {
        for (Object kid : node.getKids()) {
            if (kid instanceof PDStructureElement e) {
                out.add("<" + e.getStructureType() + ">");
                walk(pdf, e, texts, out);
            } else if (kid instanceof Integer mcid && node instanceof PDStructureElement e) {
                out.add(texts.get(pdf.getPages().indexOf(e.getPage()) + ":" + mcid));
            } else if (kid instanceof org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDMarkedContentReference r) {
                out.add(texts.get(pdf.getPages().indexOf(r.getPage()) + ":" + r.getMCID()));
            }
        }
    }

    @Test
    void pdfboxReadsTheStructure() throws Exception {
        try (PDDocument pdf = Loader.loadPDF(sample())) {
            assertTrue(pdf.getDocumentCatalog().getMarkInfo().isMarked());
            assertEquals("en-US", pdf.getDocumentCatalog().getLanguage());
            List<String> order = new ArrayList<>();
            walk(pdf, pdf.getDocumentCatalog().getStructureTreeRoot(), markedText(pdf), order);
            String joined = String.join("|", order);
            // Spaces are left out: PDFBox puts none at line breaks.
            assertTrue(joined.startsWith("<Document>|<H1>|Quarterlyreport|<P>|Salesgrewineveryregion.This"
                    + "paragraphwrapsontoasecondline.|<L>|<LI>|<Lbl>|1.|<LBody>|Firstpoint|<LI>|<Lbl>|2.|"
                    + "<LBody>|Secondpoint|<Figure>||<Link>|<Table>|<TR>|<TH>|Item|<TH>|Amount|<TR>|<TD>|Row1|<TD>|0|"),
                    joined.substring(0, 400));
            assertTrue(joined.endsWith("<TD>|Row40|<TD>|39|<TR>|<TD>|Total|<TD>|<TR>|<TD>|Spanningbothcolumns"),
                    joined.substring(joined.length() - 200));
            assertEquals(1, joined.split("<TH>\\|Item", -1).length - 1); // the header once, though drawn twice
            assertFalse(joined.contains("Page1")); // an artifact
            PDStructureElement figure = (PDStructureElement) ((PDStructureElement) pdf.getDocumentCatalog()
                    .getStructureTreeRoot().getKids().get(0)).getKids().get(3);
            assertEquals("A red square", figure.getAlternateDescription());
            PDPage first = pdf.getPage(0);
            assertEquals(0, first.getStructParents());
            assertEquals(1, pdf.getPage(1).getStructParents());
            assertEquals("S", first.getCOSObject().getNameAsString("Tabs"));
            assertNull(pdf.getPage(1).getCOSObject().getNameAsString("Tabs"));
        }
    }

    @Test
    void untaggedDocumentsAreUnchanged() {
        Document doc = new Document();
        Page page = doc.addPage();
        page.drawText("Hello", 72, 700);
        page.drawRect(10, 10, 20, 20, Color.BLACK, null, 1);
        String data = new String(doc.toBytes(), StandardCharsets.ISO_8859_1);
        assertFalse(data.contains("BDC") || data.contains("BMC") || data.contains("StructTreeRoot")
                || data.contains("/Lang"));
        doc.setLanguage("de");
        assertTrue(new String(doc.toBytes(), StandardCharsets.ISO_8859_1).contains("/Lang (de)"));
    }

    @Test
    void checks() {
        Document plain = new Document();
        Page plainPage = plain.addPage();
        assertThrows(IllegalStateException.class, () -> plainPage.mark("P"));
        assertThrows(IllegalStateException.class, () -> plain.group("Sect"));
        assertThrows(IllegalStateException.class, () -> plain.setTagged(true));
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage();
        assertThrows(IllegalArgumentException.class, () -> page.mark("Heading"));
        assertThrows(IllegalArgumentException.class, () -> doc.group("Artifact"));
        MarkedContent mark = page.mark("Span");
        assertThrows(IllegalStateException.class, () -> page.mark("Span"));
        assertThrows(IllegalStateException.class, doc::toBytes);
        mark.close();
        mark.close();
        StructureGroup outer = doc.group("Sect");
        doc.group("P");
        assertThrows(IllegalStateException.class, outer::close);
        assertThrows(IllegalStateException.class, doc::toBytes);
        byte[] before = page.getContent().getData();
        assertThrows(IllegalArgumentException.class, () -> page.drawText("中文", 72, 700));
        assertArrayEquals(before, page.getContent().getData());
    }

    private static byte[] annotated() {
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage();
        Page last = doc.addPage();
        try (var link = page.mark("Link")) {
            page.drawText("our site", 72, 780, "Helvetica", 12);
            page.addLink(72, 777, 44, 14, "https://example.com/a", "Our web site");
        }
        try (var link = doc.group("Link")) { // one link on two lines
            page.drawText("a link on", 72, 760, "Helvetica", 12);
            page.addPageLink(72, 757, 60, 14, last, 700.0, "The last page");
            page.drawText("two lines", 72, 746, "Helvetica", 12);
            page.addPageLink(72, 743, 60, 14, last, 700.0, "The last page");
        }
        try (var p = page.mark("P")) {
            page.drawText("noted", 72, 720, "Helvetica", 12);
            page.addNote(110, 716, "A note", "Me", null, false, "Note", null);
        }
        page.addHighlight(72, 717, 30, 12, new Color(1, 1, 0), "Look here", null, null);
        try (var artifact = page.mark("Artifact")) {
            page.drawText("Page 1", 290, 30, "Helvetica", 8);
            page.addSquare(280, 25, 60, 16);
        }
        try (var form = doc.group("Form", "Your name")) {
            page.addTextField("name", 72, 680, 200, 18, "Ann");
        }
        page.addCheckbox("agree", 72, 650, 12, true);
        page.addRadioGroup("size", List.of(new RadioButton("S", 72, 630), new RadioButton("L", 100, 630)), "L", 12);
        page.addComboBox("color", 72, 600, 100, 18, List.of("red", "blue"), "red");
        last.addLink(10, 10, 20, 20, "https://example.com/b");
        doc.addHtml("<h1 id=\"top\">Links</h1><p>Read <a href=\"https://example.com/r\">our <b>long report</b> about "
                + "very ".repeat(30) + "many lines</a>, or <a href=\"#top\">go up</a><a href=\"#gone\">!</a>.</p>",
                new HtmlOptions().pageSize(300, 400));
        return doc.toBytes();
    }

    @Test
    void annotationsAreInTheStructureTree() throws Exception {
        assertEquals("17abffd50f01a79a7eb8b67346ec517a6f3075754becd564368fef9f46d54e05",
                HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(annotated())));
    }

    @Test
    void deepGroupsAreWrittenWithoutRecursion() {
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage();
        java.util.ArrayDeque<StructureGroup> groups = new java.util.ArrayDeque<>();
        for (int i = 0; i < 20000; i++) {
            groups.push(doc.group("Sect"));
        }
        page.drawText("deep", 72, 700, "Helvetica", 12);
        groups.forEach(StructureGroup::close);
        assertTrue(doc.toBytes().length > 0);
    }
}
