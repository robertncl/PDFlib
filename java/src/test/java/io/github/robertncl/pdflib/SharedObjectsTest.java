package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Files where many objects name one big array, dictionary or name. Reading it again for each of them would take
 * seconds and gigabytes for a file of a few hundred kilobytes, so all of these must be quick.
 */
class SharedObjectsTest {

    private static final String WIDGET = "<</Type/Annot/Subtype/Widget/Rect[0 0 9 9]>>";
    private static final String IMAGE = "/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray";

    /** The objects of a file, by number: a catalog (1), a page tree node (2) with its pages (from 10), and more. */
    static final class Pdf {
        final TreeMap<Integer, String> parts = new TreeMap<>();
        final TreeMap<Integer, int[]> compressed = new TreeMap<>();
        String catalog = "";
        String page = "";
        String tree = "";
        int pages = 1;

        Pdf put(int number, String body) {
            parts.put(number, body);
            return this;
        }

        Pdf put(int first, int count, IntFunction<String> body) {
            IntStream.range(0, count).forEach(i -> parts.put(first + i, body.apply(i)));
            return this;
        }

        /** An object that is in an object stream. */
        Pdf in(int number, int stream, int index) {
            compressed.put(number, new int[] {stream, index});
            return this;
        }

        byte[] bytes() {
            parts.putIfAbsent(1, "<</Type/Catalog/Pages 2 0 R" + catalog + ">>");
            parts.putIfAbsent(2, "<</Type/Pages/Kids[" + refs(10, 10 + pages) + "]/Count " + pages + tree + ">>");
            for (int i = 0; i < pages; i++) {
                parts.putIfAbsent(10 + i, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]" + page + ">>");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(b("%PDF-1.7\n"));
            TreeMap<Integer, Integer> offsets = new TreeMap<>();
            parts.forEach((number, body) -> {
                offsets.put(number, out.size());
                out.writeBytes(b(number + " 0 obj\n" + body + "\nendobj\n"));
            });
            int start = out.size();
            if (!compressed.isEmpty()) {
                int count = Math.max(parts.lastKey(), compressed.lastKey()) + 2;
                offsets.put(count - 1, start);
                ByteBuffer entries = ByteBuffer.allocate(7 * count);
                for (int number = 0; number < count; number++) {
                    int[] in = compressed.getOrDefault(number, new int[] {offsets.getOrDefault(number, 0), 0});
                    entries.put((byte) (compressed.containsKey(number) ? 2 : offsets.containsKey(number) ? 1 : 0));
                    entries.putInt(in[0]).putShort((short) in[1]);
                }
                out.writeBytes(b(count - 1 + " 0 obj\n" + stream("/Type/XRef/W[1 4 2]/Size " + count + "/Root 1 0 R",
                        new String(entries.array(), StandardCharsets.ISO_8859_1)) + "\nendobj\nstartxref\n" + start + "\n%%EOF\n"));
                return out.toByteArray();
            }
            int size = parts.lastKey() + 1;
            StringBuilder table = new StringBuilder("xref\n0 " + size + "\n0000000000 65535 f\r\n");
            for (int number = 1; number < size; number++) {
                table.append(offsets.containsKey(number)
                        ? String.format(Locale.ROOT, "%010d 00000 n\r\n", offsets.get(number))
                        : "0000000000 65535 f\r\n");
            }
            out.writeBytes(b(table + "trailer\n<</Size " + size + "/Root 1 0 R>>\nstartxref\n" + start + "\n%%EOF\n"));
            return out.toByteArray();
        }

        PdfReader open() {
            return new PdfReader(bytes());
        }
    }

    private static byte[] b(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    static String refs(int first, int end) {
        return IntStream.range(first, end).mapToObj(i -> i + " 0 R").collect(Collectors.joining(" "));
    }

    static String stream(String entries, String data) {
        return "<<" + entries + "/Length " + data.length() + ">>stream\n" + data + "\nendstream";
    }

    private static Pdf form(String fields) {
        Pdf pdf = new Pdf();
        pdf.catalog = "/AcroForm<</Fields[" + fields + "]>>";
        return pdf;
    }

    @Test
    void fieldsWithTheSameKids() {
        List<FormField> fields = form(refs(6000, 7000)).put(5000, "[" + "5001 0 R ".repeat(50_000) + "]")
                .put(5001, WIDGET).put(6000, 1000, i -> "<</FT/Tx/T(k" + i + ")/Kids 5000 0 R>>").open().getFields();
        assertEquals(10, fields.size()); // half a million kids
        fields.forEach(f -> assertEquals(50_000, f.widgets().size()));
    }

    @Test
    void fieldsWithTheSameOptionsValuesAndStates() {
        String states = IntStream.range(0, 20_000).mapToObj(i -> "/s" + i + " 0").collect(Collectors.joining());
        List<FormField> fields = form(refs(6000, 8001)).put(5000, "[" + "(a)".repeat(20_000) + "]")
                .put(5001, "<<" + states + "/Off 0>>").put(5002, "[" + "1 ".repeat(100_000) + "]")
                .put(6000, 1000, i -> "<</FT/Ch/T(c" + i + ")/Opt 5000 0 R/V 5000 0 R/Rect 5002 0 R>>")
                .put(7000, 1000, i -> "<</FT/Btn/T(b" + i + ")/AP<</N 5001 0 R>>>>")
                .put(8000, "<</FT/Btn/Ff 32768/T(r)/Kids[" + "<</AP<</N 5001 0 R>>>>".repeat(1000) + "]>>")
                .open().getFields();
        assertEquals(2001, fields.size());
        assertEquals(Collections.nCopies(20_000, "a"), fields.get(999).options());
        assertEquals(fields.get(999).options(), fields.get(999).values());
        assertNull(fields.get(999).widgets().get(0).rect());
        assertEquals(IntStream.range(0, 20_000).mapToObj(i -> "s" + i).toList(), fields.get(1999).options());
        assertEquals(fields.get(1999).options(), fields.get(2000).options());
        assertEquals(1000, fields.get(2000).widgets().size());
    }

    @Test
    void kidsOfAFieldWithALongName() {
        List<FormField> fields = form("5000 0 R")
                .put(5000, "<</FT/Tx/T(" + "a".repeat(1_000_000) + ")/Kids[" + refs(6000, 6100) + "]>>")
                .put(6000, 100, i -> "<</T(b)/Rect[0 0 9 9]>>").open().getFields();
        assertEquals(66, fields.size()); // 64 MiB of names
        assertEquals("a".repeat(1_000_000) + ".b", fields.get(65).name());
    }

    @Test
    void aFieldNameOfDots() {
        Editor editor = new Editor(form("5000 0 R")
                .put(5000, "<</FT/Tx/T(" + "a.".repeat(50_000) + "b)/Rect[0 0 9 9]>>").open());
        for (int i = 0; i < 2; i++) {
            Exception e = assertThrows(IllegalArgumentException.class,
                    () -> editor.page(0).addTextField("a", 9, 9, 50, 12, ""));
            assertTrue(e.getMessage().contains("already has a field named 'a'"));
        }
        editor.page(0).addTextField("ab", 9, 9, 50, 12, "");
        assertThrows(IllegalArgumentException.class, () -> editor.page(0).addTextField("ab", 9, 9, 50, 12, ""));
        assertEquals("ab", new PdfReader(editor.toBytes()).getFields().get(1).name());
    }

    @Test
    void pagesWithTheSameAnnotations() {
        Pdf pdf = form("5002 0 R").put(5000, "[" + "5001 0 R ".repeat(10_000) + "5002 0 R]")
                .put(5001, "<</Type/Annot/Subtype/Link/Rect[0 0 9 9]>>")
                .put(5002, WIDGET.replace("/Rect", "/FT/Tx/T(a)/Rect"));
        pdf.pages = 2000;
        pdf.page = "/Annots 5000 0 R";
        PdfReader reader = pdf.open();
        assertEquals(0, reader.getFields().get(0).widgets().get(0).page());
        Editor editor = new Editor(reader);
        editor.page(1999).drawText("a", 9, 9);
        editor.page(1998).rotate(90);
        assertEquals(10_001, new PdfReader(editor.toBytes()).getAnnotations(1999).size());
        editor.flattenFields();
        Exception e = assertThrows(PdfSyntaxException.class, editor::toBytes); // each page would get a copy of its own
        assertTrue(e.getMessage().contains("copies more than 10000000 entries"));
        Editor all = new Editor(reader);
        for (int index = 0; index < 1000; index++) {
            all.page(index).drawText("a", 9, 9);
        }
        assertThrows(PdfSyntaxException.class, all::toBytes);
    }

    @Test
    void treeNodesWithTheSameKids() {
        Pdf pdf = new Pdf().put(3, "<</Type/Pages/Kids[" + refs(6000, 8000) + "]>>")
                .put(6000, 2000, i -> "<</Type/Pages/Kids 5000 0 R>>").put(5000, "[" + "10 0 R ".repeat(20_000) + "]")
                .put(5001, "[" + "5002 0 R ".repeat(20_000) + "]").put(5002, "<</Names 5003 0 R>>")
                .put(5003, "[(d)[10 0 R/Fit]]").put(5004, "<</Kids[" + refs(8000, 10_000) + "]>>")
                .put(8000, 2000, i -> "<</Kids 5001 0 R/Names 5003 0 R>>").put(5005, "<</First 5006 0 R>>")
                .put(5006, "<</Title(t)/Dest(d)>>");
        pdf.catalog = "/Pages 3 0 R/Outlines 5005 0 R/Names<</Dests 5004 0 R/EmbeddedFiles 5004 0 R>>/PageLabels 5004 0 R";
        PdfReader reader = pdf.open();
        assertEquals(20_000, reader.getPages().size()); // not 2,000 times as many
        assertEquals(List.of(0), reader.getOutline().stream().map(OutlineItem::page).toList());
        assertEquals(List.of(), reader.getAttachments());
        assertEquals(List.of("1", "2"), reader.getPageLabels().subList(0, 2));
    }

    @Test
    void imagesWithTheSameDecodeArrayAndFilters() {
        Pdf pdf = new Pdf().put(5000, "[1 0 " + "0 1 ".repeat(50_000) + "]").put(5001, "[" + "/AHx".repeat(50_000) + "]")
                .put(6000, 500, i -> stream(IMAGE + "/Decode 5000 0 R", "\2"))
                .put(6500, 500, i -> stream(IMAGE + "/Filter 5001 0 R", "02>"));
        pdf.page = "/Resources<</XObject<<" + IntStream.range(0, 1000).mapToObj(i -> "/I" + i + " " + (6000 + i) + " 0 R")
                .collect(Collectors.joining()) + ">>>>";
        List<PageImage> images = pdf.open().getImages(0);
        assertEquals(1000, images.size());
        for (int i = 0; i < 1000; i++) {
            assertEquals(i < 500 ? "png" : "raw", images.get(i).format());
            assertArrayEquals(images.get(i < 500 ? 0 : 999).data(), images.get(i).data());
        }
        assertArrayEquals(b("02>"), images.get(999).data());
        assertNull(images.get(999).filter());
    }

    @Test
    void imagesInAFormWithALongName() {
        String names = IntStream.range(0, 100).mapToObj(i -> "/I" + i + " " + (6000 + i) + " 0 R")
                .collect(Collectors.joining());
        Pdf pdf = new Pdf().put(5000, stream("/Subtype/Form/Resources<</XObject<<" + names + ">>>>", ""))
                .put(6000, 100, i -> stream(IMAGE, "a"));
        pdf.page = "/Resources<</XObject<</" + "a".repeat(1_000_000) + " 5000 0 R>>>>";
        List<PageImage> images = pdf.open().getImages(0);
        assertEquals(66, images.size()); // 64 MiB of names
        assertEquals("a".repeat(1_000_000) + "/I65", images.get(65).name());
    }

    @Test
    void imagesOfFormsThatShareTheResourcesOfThePage() {
        String forms = IntStream.range(0, 3000).mapToObj(i -> "/F" + i + " " + (6000 + i) + " 0 R")
                .collect(Collectors.joining());
        Pdf pdf = new Pdf().put(5000, "<</XObject<<" + forms + "/I 5001 0 R>>>>").put(5001, stream(IMAGE, "a"))
                .put(6000, 3000, i -> stream("/Subtype/Form/Resources 5000 0 R", ""));
        pdf.page = "/Resources 5000 0 R";
        assertEquals(List.of("I"), pdf.open().getImages(0).stream().map(PageImage::name).toList());
    }

    @Test
    void aDictionaryOfManyEntries() {
        int count = 100_000;
        String entries = IntStream.range(0, count).mapToObj(i -> "/k" + i + " " + i).collect(Collectors.joining());
        PdfDictionary found = (PdfDictionary) new Pdf().put(5000, "<<" + entries + "/k5 50/k6 null>>").open().get(5000);
        List<String> keys = List.copyOf(found.keySet());
        assertEquals(count - 1, keys.size());
        assertEquals(new PdfInteger(50), found.get("k5"));
        assertEquals(List.of("k0", "k1", "k2", "k3", "k4", "k5", "k7"), keys.subList(0, 7));
        assertEquals("k" + (count - 1), keys.get(keys.size() - 1));
        PdfDictionary expected = new PdfDictionary().put("k4", 4);
        for (int i = 0; i < count; i++) {
            if (i % 2 == 0) {
                found.remove("k" + i);
            } else {
                expected.put("k" + i, i == 5 ? 50 : i);
            }
        }
        found.put("k4", 4);
        keys = List.copyOf(found.keySet());
        assertEquals(count / 2 + 1, keys.size());
        assertEquals(List.of("k1", "k3", "k5"), keys.subList(0, 3));
        assertEquals(List.of("k" + (count - 1), "k4"), keys.subList(keys.size() - 2, keys.size()));
        assertEquals(expected, found);
    }

    @Test
    void aStreamHasAtMost32Filters() {
        PdfArray names = new PdfArray(Collections.nCopies(32, new PdfName("ASCIIHexDecode")));
        assertEquals(0, Filters.decode(b(">"), names, null).length);
        names.add(new PdfName("ASCIIHexDecode"));
        Exception e = assertThrows(PdfSyntaxException.class, () -> Filters.decode(b(">"), names, null));
        assertTrue(e.getMessage().contains("more than 32 filters"));
    }

    @Test
    void mergedPagesShareTheResourcesTheyInherit() throws Exception {
        Pdf pdf = new Pdf().put(5000, stream("/Subtype/Form/BBox[0 0 9 9]", ""))
                .put(3, "<</Type/Pages/MediaBox[0 0 50 50]>>");
        pdf.pages = 3;
        pdf.tree = "/Parent 3 0 R/Rotate 90/Resources<</XObject<</Fm1 5000 0 R/Fm2 5000 0 R>>>>";
        byte[] out = Assembler.merge(List.of(pdf.open()), null);
        List<PdfDictionary> pages = new PdfReader(out).getPages();
        assertTrue(pages.get(0).get("Resources") instanceof PdfReference);
        for (PdfDictionary page : pages) {
            assertEquals(pages.get(0).get("Resources"), page.get("Resources"));
            assertEquals(new PdfInteger(90), page.get("Rotate"));
        }
        assertEquals("d8546d6972c0041a2e5869ad06b174466e5e9337acc98fb7c2a2ab793e959cb5",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out)));
    }

    @Test
    void aPageUnderManyParents() {
        Pdf pdf = new Pdf().put(6000, 20_000, i -> "<</Type/Pages/Parent " + (6001 + i) + " 0 R>>")
                .put(6060, "<</Type/Pages/Rotate 90/Parent 6061 0 R>>")
                .put(6070, "<</Type/Pages/CropBox[1 1 9 9]/Parent 6071 0 R>>"); // the 72nd: too far
        pdf.pages = 200;
        pdf.tree = "/Parent 6000 0 R";
        List<PdfDictionary> pages = new PdfReader(Assembler.merge(List.of(pdf.open()), null)).getPages();
        assertEquals(200, pages.size());
        for (PdfDictionary page : pages) {
            assertEquals(new TreeSet<>(List.of("MediaBox", "Parent", "Rotate", "Type")), new TreeSet<>(page.keySet()));
        }
    }

    @Test
    void objectsWithTheWrongIndexInTheirStream() {
        int count = 20_000;
        StringBuilder numbers = new StringBuilder();
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < count; i++) {
            numbers.append(i == 0 ? "" : " ").append(100 + i).append(' ').append(3 * i);
            values.append(String.format(Locale.ROOT, "%02d ", i % 100));
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(b("%PDF-1.7\n"));
        byte[] table = new byte[5 * (100 + count)];
        Map<Integer, String> objects = new TreeMap<>(Map.of(1, "<</Type/Catalog/Pages 2 0 R>>",
                2, "<</Type/Pages/Kids[3 0 R]/Count 1>>", 3, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 9 9]>>",
                4, stream("/Type/ObjStm/N " + count + "/First " + (numbers.length() + 1), numbers + "\n" + values)));
        for (int number = 1; number <= 5; number++) {
            table[5 * number] = 1;
            for (int k = 0; k < 3; k++) {
                table[5 * number + 1 + k] = (byte) (out.size() >> 16 - 8 * k);
            }
            if (number < 5) {
                out.writeBytes(b(number + " 0 obj\n" + objects.get(number) + "\nendobj\n"));
            }
        }
        for (int i = 0; i < count; i++) { // all of them say they are the first
            table[5 * (100 + i)] = 2;
            table[5 * (100 + i) + 3] = 4;
        }
        int start = out.size();
        out.writeBytes(b("5 0 obj\n" + stream("/Type/XRef/W[1 3 1]/Size " + (100 + count) + "/Root 1 0 R",
                new String(table, StandardCharsets.ISO_8859_1)) + "\nendobj\nstartxref\n" + start + "\n%%EOF\n"));
        for (boolean damaged : new boolean[] {false, true}) { // then without its table, so that it is repaired
            PdfReader reader = new PdfReader(damaged ? Arrays.copyOf(out.toByteArray(), start) : out.toByteArray());
            assertEquals(damaged, reader.isRepaired());
            for (int i = 0; i < count; i++) {
                assertEquals(new PdfInteger(i % 100), reader.get(100 + i));
            }
        }
    }
}
