package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SharedObjectsTest.stream;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Names whose bytes are not UTF-8 (7.3.5). They are kept as they are: content streams name resources by the same bytes. */
class NameBytesTest {

    /** What a name is in a file, and its value. */
    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("/Caf#E9", "Caf\udce9"),
            Map.entry("/#CB#CE#CC#E5", "\udccb\udcce\udccc\udce5"),
            Map.entry("/#C3#A9#E9", "é\udce9"),
            Map.entry("/#E2#82A", "\udce2\udc82A"), // cut short
            Map.entry("/#E2#82#AC", "€"),
            Map.entry("/#C0#AF", "\udcc0\udcaf"), // a long form
            Map.entry("/#ED#A0#80", "\udced\udca0\udc80"), // half of a surrogate pair
            Map.entry("/#ED#9F#BF", "\ud7ff"),
            Map.entry("/#E0#9F#BF", "\udce0\udc9f\udcbf"),
            Map.entry("/#F0#90#82#80", "\ud800\udc80"),
            Map.entry("/#F0#8F#BF#BF", "\udcf0\udc8f\udcbf\udcbf"),
            Map.entry("/#F4#8F#BF#BF", "\udbff\udfff"),
            Map.entry("/#F4#90#80#80", "\udcf4\udc90\udc80\udc80"),
            Map.entry("/#F0#90#82", "\udcf0\udc90\udc82"),
            Map.entry("/#FF#80", "\udcff\udc80"));

    private static final String IMAGE = "/Subtype/Image/Width 1/Height 1/BitsPerComponent 8/ColorSpace/DeviceGray";

    private static PdfReader file() {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        pdf.catalog = "/AcroForm<</Fields[24 0 R]>>";
        pdf.page = "/Contents 20 0 R/Annots[24 0 R]"
                + "/Resources<</XObject<</\u00cb\u00ce\u00cc\u00e5 21 0 R/\u00c3\u00a9 22 0 R/\u00e9 23 0 R>>>>";
        pdf.put(20, stream("", "q 9 0 0 9 0 0 cm /\u00cb\u00ce\u00cc\u00e5 Do Q /\u00c3\u00a9 Do /#E9 Do"));
        pdf.put(21, stream(IMAGE, "a")).put(22, stream(IMAGE, "b")).put(23, stream(IMAGE, "c"));
        pdf.put(24, "<</Type/Annot/Subtype/Widget/FT/Btn/T(c)/Rect[9 9 20 20]/AS/Off/P 10 0 R"
                + "/AP<</N<</\u00e9 25 0 R/Off 25 0 R>>>>>>");
        pdf.put(25, stream("/Subtype/Form/BBox[0 0 1 1]", ""));
        return new PdfReader(pdf.bytes());
    }

    private static String latin1(byte[] data) {
        return new String(data, StandardCharsets.ISO_8859_1);
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static PdfObject parse(String text) {
        return new Parser(text.getBytes(StandardCharsets.ISO_8859_1)).parseObject();
    }

    @Test
    void bytesAreKept() {
        NAMES.forEach((raw, value) -> {
            assertEquals(new PdfName(value), parse(raw), raw);
            assertEquals(raw, latin1(new PdfName(value).toBytes()));
        });
    }

    @Test
    void twoNamesStayTwoKeys() {
        PdfDictionary d = (PdfDictionary) parse("<</#E9 1/#C3#A9 2>>");
        assertEquals(2, d.size());
        assertEquals("<< /#E9 1 /#C3#A9 2 >>", latin1(d.toBytes()));
    }

    @Test
    void resourcesAfterAMergeAndAnEdit() throws Exception {
        Editor editor = new Editor(file());
        editor.getInfo().setTitle("t");
        byte[] merged = Assembler.merge(List.of(file()), null);
        for (byte[] data : List.of(merged, editor.toBytes())) {
            for (String name : List.of("/#CB#CE#CC#E5 ", "/#C3#A9 ", "/#E9 ")) {
                assertTrue(latin1(data).contains(name), name);
            }
            List<PageImage> images = new PdfReader(data).getImages(0);
            assertEquals(List.of("\u00cb\u00ce\u00cc\u00e5", "é", "é"), images.stream().map(PageImage::name).toList()); // as Latin-1
            for (int i = 0; i < 3; i++) {
                assertArrayEquals(file().getImages(0).get(i).data(), images.get(i).data());
            }
        }
        assertEquals("2e9eeb56cbd95c306b0dceb47cbc50d667cf738a459945b0a78054fcc2805b6c", sha256(merged));
    }

    @Test
    void theStateOfACheckBox() throws Exception {
        assertEquals(List.of("é"), file().getFields().get(0).options());
        for (Object value : List.of(true, "é")) {
            Editor editor = new Editor(file());
            if (value instanceof String s) {
                editor.setField("c", s);
            } else {
                editor.setField("c", true);
            }
            byte[] data = editor.toBytes();
            assertTrue(latin1(data).contains("/V /#E9") && latin1(data).contains("/AS /#E9"));
            assertEquals("é", new PdfReader(data).getFields().get(0).value());
        }
        Editor editor = new Editor(file());
        String message = assertThrows(IllegalArgumentException.class, () -> editor.setField("c", "è")).getMessage();
        assertTrue(message.contains("it has: é, Off"), message);
        editor.setField("c", "é");
        assertEquals("66401664fe9bd6452aaedd4c22411c4cbb2fcd77eb57946b3a84ea7565d7bec4", sha256(editor.toBytes()));
    }

    @Test
    void theFontOfAField() {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        pdf.catalog = "/AcroForm<</Fields[24 0 R]/DR<</Font<</F\u00e9 25 0 R>>>>>>";
        pdf.page = "/Annots[24 0 R]";
        pdf.put(24, "<</Type/Annot/Subtype/Widget/FT/Tx/T(t)/Rect[9 9 99 30]/DA(/#46\u00e9 9 Tf 0 g)>>");
        pdf.put(25, "<</Type/Font/Subtype/Type1/BaseFont/Courier>>");
        Editor editor = new Editor(new PdfReader(pdf.bytes()));
        editor.setField("t", "x");
        String out = latin1(editor.toBytes());
        assertTrue(out.contains("/BaseFont /Courier") && out.contains("/F#E9 9 Tf"));
        assertFalse(out.contains("Helvetica"));
    }
}
