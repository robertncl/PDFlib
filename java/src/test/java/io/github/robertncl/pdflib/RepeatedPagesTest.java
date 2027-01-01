package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Pages that the page tree lists more than once, as some files do to show a page again: each time is a page. */
class RepeatedPagesTest {

    /** Pages 10, 11, 10, then in a node of its own 10, 12 and 12, which lack contents. The tree has loops too. */
    private static byte[] sample() throws Exception {
        return Files.readAllBytes(Path.of("..", "testdata", "repeated-pages.pdf"));
    }

    private static String texts(byte[] data) {
        PdfReader reader = new PdfReader(data);
        return IntStream.range(0, reader.getPages().size()).mapToObj(i -> String.join(" ", reader.extractText(i).trim().split("\\s+")))
                .collect(Collectors.joining("|"));
    }

    private static byte[] edited(String name, boolean incremental) throws Exception {
        Editor editor = new Editor(new PdfReader(sample()));
        switch (name) {
            case "draw" -> {
                editor.page(2).drawText("Mark", 20, 20);
                editor.page(0).rotate(90);
            }
            case "repeat" -> editor.deletePage(2);
            case "first" -> editor.deletePage(0);
            case "move" -> editor.movePage(3, 0);
            case "flatten" -> editor.flattenFields();
            case "fill" -> editor.setField("name", "New");
            case "insert" -> editor.insertPages(0, editor.getReader(), 2, 0);
            case "link" -> editor.page(1).addPageLink(0, 0, 9, 9, editor.page(3));
            default -> throw new AssertionError(name);
        }
        return editor.toBytes(incremental);
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @Test
    void reading() throws Exception {
        PdfReader reader = new PdfReader(sample());
        assertEquals("First|Second|First|First||", texts(sample()));
        assertEquals(Arrays.asList(10, 11, null, null, 12, null),
                reader.getPageReferences().stream().map(ref -> ref == null ? null : ref.getNumber()).toList());
        assertEquals(List.of(2, 0, 2, 2, 0, 0), IntStream.range(0, 6).mapToObj(i -> reader.getAnnotations(i).size()).toList());
        assertEquals(List.of(0, 1), reader.getOutline().stream().map(OutlineItem::page).toList());
        assertEquals(0, reader.getFields().get(0).widgets().get(0).page());
    }

    @ParameterizedTest
    @CsvSource({
        "draw, 'First|Second|First Mark|First||', 5a70c1820bd4c0db85a34f3c77cd80dde5768aaaf603fd4cfd30abece3a7fd2a, c2e531f10ab406bfb389eec6a4975e5bfcd2ccfedf48a8bcb6e021a2fd4a5aca",
        "repeat, 'First|Second|First||', 4f54c79be58b515b5f37b1f15c356e7c8725cedf0d60c68999b410be3f2adad6, e7ec380b91dce2df539b27ed262c6df01bc5005e19fdf39120b98b1735cfb784",
        "first, 'Second|First|First||', 0fae1bf7f587e314024f8888194bf98b35a413d2a602e59b0564d40a85e27170, 327311718b45eede6da9644b6ef99160a92aa2bc5042b0191031ceb12b599f7d",
        "move, 'First|First|Second|First||', 193fe93244771d13fc4257a0da9982749bf61c9bec06cbe1723f6e7a641dc0f7, 70b493ffa0aad246cbf2466602ba0ebe5d4ba4dbf24b1071f3cfdd9b9478e07b",
        "flatten, 'First Value|Second|First Value|First Value||', 07229f58ceabf511f3e5bb73694dec872251ca4809df533bf2f2caa79ec80e76, 2f23a89e568cb7158e0257f71d2b512ec69eca734caa5c461601caa62f425bee",
        "fill, 'First|Second|First|First||', 2964d4a23dff6714eac414575c8f2290b4f5ec6cf0ff84d0fcb9eb91ac78dd7b, d5e3abd5008110989cce3496e545d0c4e4c2fd35e41e078928f647b5889cd4cd",
        "insert, 'First|First|First|Second|First|First||', f4c72882d232596ca4645a2e29ef0ead32b22fdef4df1c95fab1e89be609694a, 2448f00c80a007e6831abef148b4d7cefa9fee9f51f38d261102304472e1afd0",
        "link, 'First|Second|First|First||', 9920a07273bd88c349b20110f32be0adb3268a101ce72028b15949f9e9ca46cc, 7dc48d667f806c26c1a18e583a4244be3aedde831b7456dcbe5ac11490ee37a5",
    })
    void whatIsDoneToOneIsNotDoneToTheOthers(String name, String expected, String whole, String update) throws Exception {
        byte[] data = edited(name, false);
        assertEquals(expected, texts(data));
        assertEquals(expected, texts(edited(name, true)));
        assertEquals(whole, sha256(data));
        assertEquals(update, sha256(edited(name, true)));
        assertEquals(name.equals("fill"), new PdfReader(data).getPageReferences().contains(null));
    }

    @Test
    void theRestOfTheDocument() throws Exception {
        assertEquals(List.of(90L, 0L, 0L, 0L, 90L, 90L), new PdfReader(edited("draw", false)).getPages().stream()
                .map(page -> page.get("Rotate") instanceof PdfInteger i ? i.getValue() : 0L).toList()); // the last two inherited it
        PdfReader reader = new PdfReader(edited("repeat", false)); // the first one keeps its tags and bookmark
        assertEquals(List.of(true, true, false, false, false),
                reader.getPages().stream().map(page -> page.containsKey("StructParents")).toList());
        assertEquals(List.of(0, 1), reader.getStructure().get(0).children().stream()
                .map(kid -> ((StructureContent) kid.kids().get(0)).page()).toList());
        assertEquals(List.of(0, 1), reader.getOutline().stream().map(OutlineItem::page).toList());
        assertEquals(List.of(0), new PdfReader(edited("first", false)).getOutline().stream().map(OutlineItem::page).toList());
    }

    @Test
    void redaction() throws Exception {
        Editor editor = new Editor(new PdfReader(sample()));
        editor.page(2).redact(0, 50, 200, 50);
        assertEquals("First|Second||First||", texts(editor.toBytes()));
        editor.page(0).redact(0, 50, 200, 50);
        editor.page(3).redact(0, 50, 200, 50);
        byte[] data = editor.toBytes();
        assertEquals("|Second||||", texts(data));
        assertFalse(new String(data, StandardCharsets.ISO_8859_1).contains("(First)"));
    }

    @Test
    void merging() throws Exception {
        byte[] data = Assembler.merge(List.of(new PdfReader(sample())), null);
        assertEquals("First|Second|First|First||", texts(data));
        assertEquals("7b37bcd4cfabf219bcf1a4248f86dd33a5834be280c7953286280c993deb74b8", sha256(data));
    }

    @Test
    void repeatedPagesHaveALimit() {
        PdfReader reader = new PdfReader(new SharedObjectsTest.Pdf().put(2, "<</Type/Pages/Kids[" + "10 0 R ".repeat(2_000) + "]>>")
                .put(10, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]/X[" + "0 ".repeat(9_000) + "]>>").bytes());
        String message = assertThrows(PdfSyntaxException.class, reader::getPages).getMessage();
        assertTrue(message.contains("the pages that the page tree lists again have more than 10000000 entries"), message);
    }
}
