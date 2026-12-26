package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class CjkTest {

    /** The pages of cjk-cmaps.pdf (see testdata/make_cjk.py); the Python and .NET suites expect the same. */
    static final List<String> EXPECTED = List.of("日本語テキストabc", "日本語", "日本", "日本", "日本😀", "日本", "中文文本",
            "中文㐂", "中文😀", "繁體中文", "한국어", "한국", "「縦書き」→ｶﾅ", "（直排）", "香港嘅字㗎", "中文", "한국어똠방각하");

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
        try (PDDocument pdf = Loader.loadPDF(fixture())) {
            // PDFBox lacks the UTF-8, UTF-32, Johab and some newer CMaps; those pages are left out.
            for (int i : new int[] {0, 1, 2, 3, 6, 9, 10, 11, 14, 15}) {
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(i + 1);
                stripper.setEndPage(i + 1);
                assertEquals(EXPECTED.get(i), stripper.getText(pdf).strip(), "page " + i);
            }
        }
    }

    @Test
    void theTablesAreThoseOfAdobesFiles() throws Exception {
        // The checksums are of what tools/gen_cjk.py found in the files, before it packed that into cjk.bin.
        for (String line : Files.readAllLines(Path.of("..", "testdata", "cjk-tables.txt"))) {
            String[] words = line.split(" ");
            StringBuilder data = new StringBuilder();
            if (words[0].equals("cmap")) {
                CMap cmap = CMap.predefined(words[1]);
                for (long code = Long.parseLong(words[2], 16); code <= Long.parseLong(words[3], 16); code++) {
                    long cid = cmap.cid(CMap.key(words[2].length() / 2, code));
                    if (cid >= 0) {
                        data.append(code).append(' ').append(cid).append('\n');
                    }
                }
            } else if (words[0].equals("text")) {
                Cjk.Collection collection = Cjk.collection(words[1]);
                int count = Integer.parseInt(words[2]);
                for (int cid = 0; cid < count; cid++) {
                    data.append(collection.text(cid)).append('\n');
                }
                assertEquals("", collection.text(count) + collection.text(-1));
            } else {
                continue;
            }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data.toString().getBytes(StandardCharsets.UTF_8));
            assertEquals(words[words.length - 1], HexFormat.of().formatHex(digest), line);
        }
    }

    @Test
    void names() {
        assertSame(CMap.IDENTITY, CMap.predefined("Identity-H"));
        assertSame(CMap.IDENTITY, CMap.predefined("Identity-V"));
        for (String name : List.of("Unknown", "Japan1", "UniJIS", "UniJIS-UTF64-H", "Identity", "")) {
            assertNull(CMap.predefined(name));
        }
        for (String name : List.of("Identity", "H", "UCS", "")) {
            assertNull(Cjk.collection(name));
        }
        assertSame(CMap.predefined("H"), CMap.predefined("H"));
        assertNotSame(CMap.predefined("UniKS-UTF8-H"), CMap.predefined("UniKS-UTF16-H"));
    }
}
