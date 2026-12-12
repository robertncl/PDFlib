package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;

class PdfWriterTest {

    private PdfWriter writer;
    private PdfReference root;
    private PdfReference info;

    private void buildOnePageDocument() {
        writer = new PdfWriter();
        PdfReference pages = writer.reserve();
        PdfReference content = writer.add(new PdfStream("0 0 m 100 100 l S".getBytes(StandardCharsets.US_ASCII)));
        PdfReference page = writer.add(new PdfDictionary()
                .put("Type", new PdfName("Page"))
                .put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 612, 792))
                .put("Contents", content));
        writer.set(pages, new PdfDictionary()
                .put("Type", new PdfName("Pages"))
                .put("Kids", PdfArray.of(page))
                .put("Count", 1));
        root = writer.add(new PdfDictionary().put("Type", new PdfName("Catalog")).put("Pages", pages));
        info = writer.add(new PdfDictionary()
                .put("Title", PdfString.text("Test"))
                .put("Producer", PdfString.text("pdflib")));
    }

    @Test
    void fileStructure() {
        buildOnePageDocument();
        String data = new String(writer.toBytes(root, info), StandardCharsets.ISO_8859_1);

        assertTrue(data.startsWith("%PDF-1.7\n%"));
        assertTrue(data.endsWith("%%EOF\n"));

        Matcher m = Pattern.compile("startxref\n(\\d+)\n%%EOF\n$").matcher(data);
        assertTrue(m.find());
        int startxref = Integer.parseInt(m.group(1));
        String header = "xref\n0 6\n";
        assertTrue(data.startsWith(header + "0000000000 65535 f\r\n", startxref));

        // Every in-use entry is 20 bytes and points at "<n> 0 obj".
        int table = startxref + header.length();
        for (int number = 1; number <= 5; number++) {
            String entry = data.substring(table + number * 20, table + (number + 1) * 20);
            assertTrue(entry.endsWith(" 00000 n\r\n"), entry);
            int offset = Integer.parseInt(entry.substring(0, 10));
            assertTrue(data.startsWith(number + " 0 obj\n", offset));
        }

        assertTrue(data.contains("trailer\n<< /Size 6 /Root 4 0 R /Info 5 0 R >>"));
        assertTrue(data.contains("<< /Length 17 >>\nstream\n0 0 m 100 100 l S\nendstream"));
    }

    @Test
    void versionHeader() {
        PdfWriter w = new PdfWriter("2.0");
        PdfReference r = w.add(new PdfDictionary().put("Type", new PdfName("Catalog")));
        assertTrue(new String(w.toBytes(r, null), StandardCharsets.ISO_8859_1).startsWith("%PDF-2.0\n"));
        assertThrows(IllegalArgumentException.class, () -> new PdfWriter("3.0"));
    }

    @Test
    void unsetReservationIsAnError() {
        PdfWriter w = new PdfWriter();
        w.reserve();
        PdfReference r = w.add(new PdfDictionary().put("Type", new PdfName("Catalog")));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> w.toBytes(r, null));
        assertTrue(e.getMessage().contains("never set"));
    }

    @Test
    void foreignReferenceIsAnError() {
        PdfWriter w = new PdfWriter();
        assertThrows(IllegalArgumentException.class, () -> w.toBytes(new PdfReference(1), null));
        assertThrows(IllegalArgumentException.class, () -> w.set(new PdfReference(9), 1));
    }

    @Test
    void writeToStream() throws Exception {
        buildOnePageDocument();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writer.write(out, root, info);
        assertArrayEquals(writer.toBytes(root, info), out.toByteArray());
    }

    /** Cross-checks the output with PDFBox, a separately written PDF reader. */
    @Test
    void independentReaderAcceptsOutput() throws Exception {
        buildOnePageDocument();
        try (PDDocument doc = Loader.loadPDF(writer.toBytes(root, info))) {
            assertEquals(1, doc.getNumberOfPages());
            PDPage page = doc.getPage(0);
            assertEquals(612f, page.getMediaBox().getWidth());
            assertEquals(792f, page.getMediaBox().getHeight());
            assertEquals("Test", doc.getDocumentInformation().getTitle());
            assertArrayEquals("0 0 m 100 100 l S".getBytes(StandardCharsets.US_ASCII),
                    page.getContents().readAllBytes());
        }
    }
}
