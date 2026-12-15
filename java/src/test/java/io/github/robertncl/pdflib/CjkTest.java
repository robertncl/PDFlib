package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class CjkTest {

    /** The pages of cjk-cmaps.pdf (see testdata/make_cjk.py); the Python and .NET suites expect the same. */
    static final List<String> EXPECTED = List.of("日本語テキストabc", "日本語", "日本", "日本", "日本😀", "日本", "中文文本",
            "中文𠀀", "中文😀", "繁體中文", "한국어", "한국");

    static byte[] fixture() throws Exception {
        return Files.readAllBytes(Path.of("..", "testdata", "cjk-cmaps.pdf"));
    }

    @Test
    void predefinedCmapsWithoutToUnicode() throws Exception {
        PdfReader reader = new PdfReader(fixture());
        for (int i = 0; i < EXPECTED.size(); i++) {
            assertEquals(EXPECTED.get(i), reader.extractText(i), "page " + i);
        }
        assertEquals(EXPECTED.size(), reader.getPages().size());
    }

    @Test
    void pdfboxReadsTheSameText() throws Exception {
        // PDFBox decodes through Adobe's CMap and CID-to-Unicode data, which this library does without.
        try (PDDocument pdf = Loader.loadPDF(fixture())) {
            // PDFBox lacks the UTF-8, UTF-32 and some newer CMaps; those pages are left out.
            for (int i : new int[] {0, 1, 2, 3, 6, 9, 10, 11}) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(i + 1);
                stripper.setEndPage(i + 1);
                assertEquals(EXPECTED.get(i), stripper.getText(pdf).strip(), "page " + i);
            }
        }
    }

    @Test
    void kindsAndCodes() {
        assertEquals("sjis", Cjk.kind("90msp-RKSJ-V"));
        assertEquals("jis", Cjk.kind("H"));
        assertEquals("utf16", Cjk.kind("UniJIS-UCS2-HW-H"));
        assertEquals("gb18030", Cjk.kind("GBK2K-V"));
        assertEquals("big5hkscs", Cjk.kind("HKscs-B5-H"));
        assertEquals("ksc", Cjk.kind("KSC-H"));
        assertNull(Cjk.kind("Identity-H"));
        assertNull(Cjk.kind("CNS-EUC-H"));
        assertEquals(3, Cjk.codeLength("eucjp", new byte[] {(byte) 0x8F, (byte) 0xA1, (byte) 0xA1}, 0));
        assertEquals(4, Cjk.codeLength("gb18030", new byte[] {(byte) 0x95, 0x32, (byte) 0x82, 0x36}, 0));
        assertEquals("�", Cjk.decode("sjis", new byte[] {(byte) 0x81}));
        assertEquals("�", Cjk.decode("utf16", new byte[] {(byte) 0xD8, 0x3D}));
    }
}
