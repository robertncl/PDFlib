package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.junit.jupiter.api.Test;

/** Form fields kept with the pages that are merged, split or picked. */
class AssemblerFormsTest {

    // The same documents in the Python and .NET suites.
    private static final Map<String, String> SHA256 = Map.of(
            "merged", "bf2938e52264d109caa2d4e60a38955eb76c171cb97418d37f0c8ddbc8bb3697",
            "picked", "543a7263855c3d30627566de39f14eb3b3700675366731dfd456707a70a34e16",
            "shown", "07dfb4a3195d65253580d249a4aab242cf16fb20dbbc01c9c553b7c47c458857",
            "split", "79728d208663fac25d53d8d84463bedae91fe6705f394ca7872cfdfc2fabafa2");

    private static PdfReader open() throws Exception {
        return new PdfReader(Files.readAllBytes(Path.of("..", "testdata", "form-fields.pdf")));
    }

    private static byte[] built(String name) throws Exception {
        PdfReader first = open();
        PdfReader second = open();
        Assembler out = new Assembler();
        switch (name) {
            case "merged" -> {
                return Assembler.merge(List.of(first, second), null);
            }
            case "picked" -> {
                out.addPages(first, 2, 0);
                out.addPages(second, 0, 1);
            }
            case "shown" -> {
                out.addPages(first, new int[] {0}, true, false);
                out.addPages(first, 1);
                out.addPages(second, new int[] {0, 1, 2}, true, false);
            }
            default -> {
                ByteArrayOutputStream parts = new ByteArrayOutputStream();
                Assembler.split(first, 1).forEach(parts::writeBytes);
                return parts.toByteArray();
            }
        }
        return out.toBytes();
    }

    @Test
    void sameInEveryLanguage() throws Exception {
        for (var entry : SHA256.entrySet()) {
            assertEquals(entry.getValue(), SignatureTest.sha256(built(entry.getKey())), entry.getKey());
        }
    }

    private static String fields(PdfReader reader) {
        return reader.getFields().stream().map(f -> f.name() + "=" + f.value() + " "
                + f.widgets().stream().map(w -> String.valueOf(w.page())).collect(Collectors.joining("+"))).collect(Collectors.joining(", "));
    }

    @Test
    void merged() throws Exception {
        byte[] data = built("merged");
        assertEquals("name=Ann 0, choice=1 0+1+2, group.first=1 0, group.inner.second=null 1, group.inner.third=3 2, unsigned=null 1, "
                + "name_2=Ann 3, choice_2=1 3+4+5, group_2.first=1 3, group_2.inner.second=null 4, group_2.inner.third=3 5, "
                + "unsigned_2=null 4", fields(new PdfReader(data)));
        assertFalse(new String(data, StandardCharsets.ISO_8859_1).contains("PPKLite"));
        try (PDDocument document = Loader.loadPDF(data)) {
            PDAcroForm form = document.getDocumentCatalog().getAcroForm(null);
            assertEquals("Ann", form.getField("name_2").getValueAsString());
            assertEquals("3", form.getField("group_2.inner.third").getValueAsString());
            assertEquals("0 g /Helv 0 Tf", form.getField("name_2").getCOSObject().getString("DA"));
            assertEquals("Mine", form.getDefaultResources().getFont(org.apache.pdfbox.cos.COSName.getPDFName("My Font_2")).getName());
        }
    }

    @Test
    void onlyTheWidgetsOfThePages() throws Exception {
        assertEquals("name=Ann 1, choice=Off 1+0, group.first=1 1, group.inner.third=3 0, name_2=Ann 2, choice_2=1 2+3, "
                + "group_2.first=1 2, group_2.inner.second=null 3, unsigned=null 3", fields(new PdfReader(built("picked"))));
        List<byte[]> parts = Assembler.split(open(), 1);
        assertEquals("choice=0 0, group.inner.second=null 0, unsigned=null 0", fields(new PdfReader(parts.get(1))));
        PdfReader last = new PdfReader(parts.get(2));
        assertEquals("choice=Off 0, group.inner.third=3 0", fields(last));
        assertEquals("[(blue)]", last.getFields().get(0).dictionary().get("Opt").toString().replace("<626c7565>", "(blue)"));
    }

    @Test
    void pagesWithoutTheirFields() throws Exception {
        PdfReader reader = new PdfReader(built("shown"));
        assertEquals("choice=0 1, group.inner.second=null 1, unsigned=null 1", fields(reader));
        assertEquals(List.of(4, 5, 4, 5, 3), reader.getPages().stream()
                .map(p -> (int) ((PdfArray) p.get("Annots")).items().stream().filter(a -> a != PdfNull.INSTANCE).count()).toList());
    }

    @Test
    void fillingTheResult() throws Exception {
        Editor editor = new Editor(new PdfReader(built("merged")));
        editor.setField("name", "Bea");
        editor.setField("name_2", "Cem");
        editor.setField("choice_2", "2");
        String found = fields(new PdfReader(editor.toBytes()));
        assertTrue(found.startsWith("name=Bea 0, choice=1 0+1+2,") && found.contains("name_2=Cem 3, choice_2=2 3+4+5"), found);
    }

    @Test
    void aSignatureIsLeftBehind() throws Exception {
        Editor editor = new Editor(new PdfReader(SignatureTest.contract()));
        editor.sign(SignatureTest.signer(), new SignatureOptions().rect(72, 560, 220, 60).time(SignatureTest.TIME));
        PdfReader signed = new PdfReader(editor.toBytes());
        PdfReader reader = new PdfReader(Assembler.merge(List.of(signed), null));
        assertTrue(reader.getSignatures().isEmpty());
        assertEquals(signed.getFields().size() - 1, reader.getFields().size());
        assertEquals(signed.getAnnotations(0).size(), reader.getAnnotations(0).size());
    }

    /** Some viewers do not draw a widget that has no field, so it becomes a stamp if it has an appearance. */
    @Test
    void thePictureOfASignature() throws Exception {
        String sig = "/V<</Type/Sig/Filter/Adobe.PPKLite/Contents<00>/ByteRange[0 0 0 0]>>";
        String widget = "<</Type/Annot/Subtype/Widget/Rect[9 9 99 30]/F 132/DA(/Helv 0 Tf)/MK<</BG[1]>>";
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        pdf.catalog = "/AcroForm<</Fields[20 0 R 21 0 R 22 0 R 24 0 R]>>";
        pdf.page = "/Annots[20 0 R 21 0 R 23 0 R 24 0 R]";
        pdf.put(20, widget + "/FT/Sig/T(a)" + sig + "/AP<</N 30 0 R>>>>").put(21, widget + "/FT/Sig/T(b)" + sig + ">>");
        pdf.put(22, "<</FT/Sig/T(c)" + sig + "/Kids[23 0 R]>>").put(23, widget + "/Parent 22 0 R/AP<</N 30 0 R>>>>");
        pdf.put(24, widget + "/FT/Sig/T(d)/AP<</N 30 0 R>>>>");
        pdf.put(30, SharedObjectsTest.stream("/Subtype/Form/BBox[0 0 9 9]", "0 0 9 9 re f"));
        PdfReader source = new PdfReader(pdf.bytes());
        Editor editor = new Editor(new PdfReader(new SharedObjectsTest.Pdf().bytes()));
        editor.insertPages(0, source);
        byte[] merged = Assembler.merge(List.of(source), null);
        for (byte[] data : List.of(merged, Assembler.split(source, 1).get(0), editor.toBytes())) {
            PdfReader reader = new PdfReader(data);
            assertEquals(List.of("Stamp", "Widget", "Stamp", "Widget"),
                    reader.getAnnotations(0).stream().map(Annotation::subtype).toList());
            PdfArray annots = (PdfArray) reader.resolve(reader.getPages().get(0).get("Annots"));
            PdfDictionary first = (PdfDictionary) reader.resolve(annots.get(0));
            assertEquals(List.of("AP", "F", "Rect", "Subtype", "Type"), first.keySet().stream().sorted().toList());
            assertEquals(List.of("d"), reader.getFields().stream().map(FormField::name).toList());
            assertTrue(reader.getSignatures().isEmpty());
        }
        assertEquals("da7ee5b198346fcbb0b22e88d5b1ee628142f088dd481b4115e1535dd5db2bc5", SignatureTest.sha256(merged));
    }

    @Test
    void buttonsThatLoseWidgetsDoNotCopyWhatTheyShare() {
        String look = "<</N<</0 7 0 R/Off 7 0 R>>";
        for (String[] shared : new String[][] {{"[(" + "x".repeat(100_000) + ")(b)]", look + ">>"},
                {"[(a)(b)]", look + "/D[" + "1 ".repeat(50_000) + "]>>"}}) {
            // 200 buttons of two widgets, one on the page, with the same options and looks.
            SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf().put(5, shared[0]).put(6, shared[1])
                    .put(7, "<</Subtype/Form/BBox[0 0 1 1]/Length 0>>\nstream\n\nendstream");
            StringBuilder fields = new StringBuilder();
            StringBuilder annots = new StringBuilder();
            for (int n = 1000; n < 1600; n += 3) {
                pdf.put(n, "<</T(b" + n + ")/FT/Btn/Ff 32768/Opt 5 0 R/Kids[" + (n + 1) + " 0 R " + (n + 2) + " 0 R]>>");
                pdf.put(n + 1, "<</Subtype/Widget/Rect[0 0 9 9]/AS/0/AP 6 0 R/Parent " + n + " 0 R>>");
                pdf.put(n + 2, "<</Subtype/Widget/Rect[0 0 9 9]/Parent " + n + " 0 R>>");
                fields.append(n).append(" 0 R ");
                annots.append(n + 1).append(" 0 R ");
            }
            pdf.catalog = "/AcroForm<</Fields[" + fields + "]>>";
            pdf.page = "/Annots[" + annots + "]";
            byte[] out = Assembler.merge(List.of(pdf.open()), null);
            assertTrue(out.length < 400_000, "length " + out.length);
            assertEquals(200, new PdfReader(out).getFields().size());
        }
    }

    @Test
    void damagedForm() {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf().put(5, "<</T(a)/FT/Tx/Kids[6 0 R 5 0 R]>>")
                .put(6, "<</Subtype/Widget/Rect[0 0 9 9]/Parent 6 0 R/Kids[5 0 R 6 0 R]>>").put(7, "<</T(b)/FT/Tx/Kids[6 0 R]>>");
        pdf.catalog = "/AcroForm<</Fields[5 0 R 7 0 R 10 0 R 99 0 R 3 5 0 R]/DA 7/DR[]/CO[5 0 R 5 0 R]>>";
        pdf.page = "/Annots[6 0 R 6 0 R]";
        assertEquals("a=null 0", fields(new PdfReader(Assembler.merge(List.of(pdf.open()), null))));
    }
}
