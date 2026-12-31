package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.SharedObjectsTest.refs;
import static io.github.robertncl.pdflib.SharedObjectsTest.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.robertncl.pdflib.SharedObjectsTest.Pdf;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Actions of links, bookmarks, pages and documents: written, listed, and changed in existing files. */
class ActionsTest {

    // Built the same way in the Python and .NET suites.
    private static final String NEW_SHA256 = "b08a0037355f56b011db27dc0e6b6625d7de7f3938a2d1491bd653ca5d302738";
    private static final String UPDATE_SHA256 = "b887ac32fad4ea15233adc571cdff9142f8c3843dbcfd4f8f92aaae1c7923f41";

    private static final String FORM = "https://example.com/form";

    private static byte[] made() {
        Document doc = new Document();
        Page first = doc.addPage(400, 400);
        Page second = doc.addPage(400, 400);
        Layer plan = doc.addLayer("Plan", false);
        Layer notes = doc.addLayer("Notes");
        first.addLink(10, 10, 80, 12, "https://example.com/", "home");
        List<Action> actions = List.of(
                Action.goTo(second), Action.goTo(second, 300.0), Action.goToFile("annex/b.pdf", 2),
                Action.goToFile("\u00e9.pdf", 0, 100.5, true), Action.launch("notes.txt", false),
                Action.named("Print"), Action.javaScript("app.alert('\u20ac');"),
                Action.submitForm(FORM, "xfdf", List.of("name", "address.city"), false, true),
                Action.submitForm(FORM, "html", List.of("secret"), true, false),
                Action.submitForm(FORM), Action.resetForm(), Action.resetForm(List.of("a", "b"), true),
                Action.hide(List.of("name"), true), Action.hide(List.of("name", "address.city"), false),
                Action.setLayers(List.of(plan), List.of(notes), List.of())
                        .then(Action.named("NextPage"), Action.setLayers(List.of(), List.of(), List.of(plan))),
                Action.uri("https://example.com/a").then(Action.javaScript("1;").then(Action.javaScript("2;"))));
        for (int i = 0; i < actions.size(); i++) {
            first.addActionLink(10, 30 + 20 * i, 80, 12, actions.get(i), i > 0 ? "action " + i : null);
        }
        first.setOnOpen(Action.javaScript("opened();"));
        second.setOnOpen(Action.goTo(first));
        second.setOnClose(second.getOnOpen());
        doc.setOpenAction(Action.goTo(second, 200.0).then(Action.named("Print")));
        doc.addScript("tools", "function opened() {}");
        doc.addScript("a script", "var x = 1;");
        Bookmark top = doc.addBookmark("Second", second);
        top.add("Web", Action.uri("https://example.com/"));
        doc.addBookmark("Print", Action.named("Print"));
        return doc.toBytes();
    }

    private static byte[] edited(boolean incremental) {
        Editor editor = new Editor(new PdfReader(made()));
        EditPage page = editor.page(1);
        page.addActionLink(10, 10, 50, 10, Action.goTo(editor.page(0), 50.0));
        page.addActionLink(10, 30, 50, 10, Action.setLayers(List.of(), List.of(editor.addLayer("New")), List.of()));
        page.setOnClose(Action.javaScript("closed();"));
        editor.setOpenAction(Action.goTo(page));
        editor.addScript("tools", "function opened() { return 1; }"); // in place of the one it has
        editor.addScript("b", "2;");
        return editor.toBytes(incremental);
    }

    private static List<String> listed(byte[] data) {
        return new PdfReader(data).getActions().stream().map(a -> a.place() + (a.page() == null ? "" : " " + a.page())
                + (a.name() == null ? "" : " " + a.name()) + ", " + a.trigger() + ": " + a.kind()
                + (a.value() == null ? "" : " " + a.value()) + (a.target() == null ? "" : " -> " + a.target())).toList();
    }

    private static final List<String> NEW = List.of(
            "document, open: GoTo -> 1", "document, open: Named Print", "script a script, open: JavaScript var x = 1;",
            "script tools, open: JavaScript function opened() {}", "page 0, open: JavaScript opened();",
            "annotation 0, click: URI https://example.com/", "annotation 0, click: GoTo -> 1", "annotation 0, click: GoTo -> 1",
            "annotation 0, click: GoToR annex/b.pdf -> 2", "annotation 0, click: GoToR \u00e9.pdf -> 0",
            "annotation 0, click: Launch notes.txt", "annotation 0, click: Named Print",
            "annotation 0, click: JavaScript app.alert('\u20ac');", "annotation 0, click: SubmitForm " + FORM,
            "annotation 0, click: SubmitForm " + FORM, "annotation 0, click: SubmitForm " + FORM,
            "annotation 0, click: ResetForm", "annotation 0, click: ResetForm", "annotation 0, click: Hide",
            "annotation 0, click: Hide", "annotation 0, click: SetOCGState", "annotation 0, click: Named NextPage",
            "annotation 0, click: SetOCGState", "annotation 0, click: URI https://example.com/a",
            "annotation 0, click: JavaScript 1;", "annotation 0, click: JavaScript 2;", "page 1, open: GoTo -> 0",
            "page 1, close: GoTo -> 0", "bookmark Web, click: URI https://example.com/", "bookmark Print, click: Named Print");

    @Test
    void identicalAcrossLanguages() throws Exception {
        assertEquals(NEW_SHA256, SignatureTest.sha256(made()));
        assertEquals(UPDATE_SHA256, SignatureTest.sha256(edited(true)));
    }

    @Test
    void writtenAndListed() {
        byte[] data = made();
        assertEquals(NEW, listed(data));
        PdfReader reader = new PdfReader(data);
        List<String> actions = new ArrayList<>();
        for (PdfObject item : (PdfArray) reader.resolve(reader.getPages().get(0).get("Annots"))) {
            actions.add(((PdfDictionary) reader.resolve(item)).get("A").toString());
        }
        actions.remove(0);
        assertTrue(actions.get(1).endsWith("/XYZ null 300 null] >>"));
        assertEquals("<< /S /GoToR /F << /Type /Filespec /F (annex/b.pdf) /UF (annex/b.pdf) >> /D [2 /Fit] >>", actions.get(2));
        assertTrue(actions.get(3).endsWith("/D [0 /XYZ null 100.5 null] /NewWindow true >>"));
        assertEquals("<< /S /SubmitForm /F << /Type /Filespec /FS /URL /F (https://example.com/form) >> "
                + "/Fields [(name) (address.city)] /Flags 34 >>", actions.get(7));
        assertTrue(actions.get(8).endsWith("/Fields [(secret)] /Flags 5 >>") && !actions.get(9).contains("Flags"));
        assertEquals(List.of("<< /S /ResetForm >>", "<< /S /ResetForm /Fields [(a) (b)] /Flags 1 >>",
                "<< /S /Hide /T [(name)] /H true >>", "<< /S /Hide /T [(name) (address.city)] /H false >>"), actions.subList(10, 14));
        PdfArray groups = (PdfArray) ((PdfDictionary) reader.resolve(reader.getCatalog().get("OCProperties"))).get("OCGs");
        assertEquals("<< /S /SetOCGState /State [/ON " + groups.get(0) + " /OFF " + groups.get(1)
                + "] /Next [<< /S /Named /N /NextPage >> << /S /SetOCGState /State [/Toggle " + groups.get(0) + "] >>] >>",
                actions.get(14));
    }

    @Test
    void otherReaders() throws Exception {
        try (var document = org.apache.pdfbox.Loader.loadPDF(made())) {
            var catalog = document.getDocumentCatalog();
            assertEquals("GoTo", ((org.apache.pdfbox.pdmodel.interactive.action.PDActionGoTo) catalog.getOpenAction()).getSubType());
            assertEquals("var x = 1;", catalog.getNames().getJavaScript().getNames().get("a script").getAction());
            assertEquals("opened();", ((org.apache.pdfbox.pdmodel.interactive.action.PDActionJavaScript)
                    document.getPage(0).getActions().getO()).getAction());
            assertEquals(17, document.getPage(0).getAnnotations().size());
        }
    }

    @Test
    void editing() {
        for (boolean incremental : new boolean[] {false, true}) {
            List<String> got = listed(edited(incremental));
            assertEquals(List.of("document, open: GoTo -> 1", "script a script, open: JavaScript var x = 1;",
                    "script b, open: JavaScript 2;", "script tools, open: JavaScript function opened() { return 1; }",
                    "page 0, open: JavaScript opened();"), got.subList(0, 5));
            assertEquals(NEW.subList(5, NEW.size() - 4), got.subList(5, got.size() - 6));
            assertEquals(List.of("page 1, open: GoTo -> 0", "page 1, close: JavaScript closed();", "annotation 1, click: GoTo -> 0",
                    "annotation 1, click: SetOCGState", NEW.get(NEW.size() - 2), NEW.get(NEW.size() - 1)),
                    got.subList(got.size() - 6, got.size()));
        }
    }

    @Test
    void aDeletedPage() {
        Editor editor = new Editor(new PdfReader(made()));
        editor.setOpenAction(Action.goTo(editor.page(1)));
        editor.deletePage(1);
        assertThrows(IllegalStateException.class, editor::toBytes);
        editor.setOpenAction(null);
        assertEquals("script a script, open: JavaScript var x = 1;", listed(editor.toBytes()).get(0)); // that of the file is gone
    }

    @Test
    void whatIsRefused() {
        Document doc = new Document();
        Document other = new Document();
        Page page = doc.addPage();
        Page foreign = other.addPage();
        doc.addScript("a", "1");
        for (Executable wrong : List.<Executable>of(
                () -> Action.uri("a b\n"), () -> Action.named("Quit"), () -> Action.javaScript(""), () -> Action.launch(""),
                () -> Action.goToFile("a.pdf", -1), () -> Action.goTo(page, Double.NaN),
                () -> Action.submitForm("x", "doc", null, false, false), () -> Action.submitForm("\u00e9"),
                () -> Action.resetForm(List.of(), false), () -> Action.resetForm(null, true), () -> Action.hide(List.of(), true),
                () -> Action.setLayers(List.of(), List.of(), List.of()), () -> page.addActionLink(0, 0, 1, 1, null),
                () -> page.addActionLink(0, 0, 1, 1, Action.uri("a").then(Action.goTo(foreign))),
                () -> page.addActionLink(0, 0, 1, 1, Action.setLayers(List.of(other.addLayer("x")), List.of(), List.of())),
                () -> doc.setOpenAction(Action.goTo(foreign)), () -> page.setOnOpen(Action.goTo(foreign)),
                () -> doc.addScript("", "1"), () -> doc.addScript("b", ""), () -> doc.addScript("a", "2"))) {
            assertThrows(IllegalArgumentException.class, wrong);
        }
    }

    @Test
    void permissions() {
        Document doc = new Document();
        doc.addPage();
        doc.encrypt("", "owner", Permission.ANNOTATE);
        byte[] data = doc.toBytes();
        Editor links = new Editor(new PdfReader(data));
        links.page(0).addActionLink(0, 0, 9, 9, Action.named("Print"));
        assertEquals(List.of("annotation 0, click: Named Print"), listed(links.toBytes()));
        for (Consumer<Editor> change : List.<Consumer<Editor>>of(e -> e.setOpenAction(Action.named("Print")),
                e -> e.addScript("a", "1"), e -> e.page(0).setOnOpen(Action.named("Print")))) {
            Editor editor = new Editor(new PdfReader(data));
            change.accept(editor);
            assertThrows(PdfPermissionException.class, editor::toBytes);
        }
    }

    private static Document archived(Consumer<Document> change) {
        Document doc = new Document();
        doc.setPdfA("2b");
        doc.addPage();
        change.accept(doc);
        return doc;
    }

    private static void refused(String message, Consumer<Document> change) {
        Document doc = archived(change);
        String got = assertThrows(IllegalStateException.class, doc::toBytes).getMessage();
        assertTrue(got.contains(message), got);
    }

    @Test
    void pdfaAndPdfua() {
        refused("scripts", d -> d.addScript("a", "1"));
        refused("opening and closing", d -> d.getPages().get(0).setOnClose(Action.uri("a")));
        refused("Launch", d -> d.setOpenAction(Action.named("NextPage").then(Action.launch("a"))));
        refused("Print", d -> d.addBookmark("a", Action.uri("a")).add("b", Action.named("Print")));
        refused("JavaScript", d -> d.getPages().get(0).addActionLink(0, 0, 1, 1, Action.javaScript("1")));
        assertEquals(2, listed(archived(d -> d.getPages().get(0).addActionLink(0, 0, 1, 1,
                Action.goToFile("a.pdf", 0).then(Action.submitForm("b")))).toBytes()).size());
        Document doc = new Document();
        doc.setPdfUa(true);
        doc.setLanguage("en");
        doc.getInfo().setTitle("Title");
        Page page = doc.addPage();
        page.addActionLink(0, 0, 1, 1, Action.goToFile("annex.pdf", 0)); // its path describes it
        assertEquals("annex.pdf", new PdfReader(doc.toBytes()).getAnnotations(0).get(0).contents());
        page.addActionLink(0, 0, 1, 1, Action.named("Print"));
        String got = assertThrows(IllegalStateException.class, doc::toBytes).getMessage();
        assertTrue(got.contains("description, for each link"), got);
    }

    @Test
    void whatFilesHave() {
        Pdf pdf = new Pdf().put(3, "<</S/JavaScript/JS 4 0 R/Next 5 0 R>>").put(4, stream("", "app.alert(1);"))
                .put(5, "<</S/Launch/Win<</F(cmd.exe)>>/Next[3 0 R 6 0 R]>>")
                .put(6, "<</S/GoTo/D(there)/Next<</S/ImportData/F(\\\\\\\\host\\\\a.fdf)>>>>").put(7, "<</Names[(there)[10 0 R/Fit]]>>")
                .put(20, "<</T(a)/Kids[21 0 R]>>")
                .put(21, "<</Parent 20 0 R/T(b)/FT/Tx/Subtype/Widget/AA<</K 3 0 R/E<</S/URI/URI(x)>>>>/A<</S/ResetForm>>>>")
                .put(22, "<</T(c)/FT/Tx/Kids[23 0 R]/AA<</C<</S/JavaScript/JS(sum)>>>>>>").put(23, "<</Parent 22 0 R/Subtype/Widget>>")
                .put(26, "<</T(d)/FT/Tx/Subtype/Widget/AA<</F<</S/JavaScript/JS(no)>>>>>>") // on no page
                .put(24, "<</Title(t)/A<</S/Rendition/JS(r)>>/First 25 0 R>>").put(25, "<</Title(u)/Dest[10 0 R/Fit]/Next 24 0 R>>");
        pdf.catalog = "/OpenAction[10 0 R/Fit]/AA<</WP<</S/JavaScript/JS(p)>>>>/Names<</Dests 7 0 R/JavaScript<</Kids[<</Names[(s)3 0 R]>>]"
                + ">>>>/AcroForm<</Fields[20 0 R 22 0 R 26 0 R]>>/Outlines<</First 24 0 R>>";
        pdf.page = "/Annots[21 0 R 23 0 R<</Subtype/Link/A<</S/GoToR/F<</F(o.pdf)>>/D(n)>>>>]/AA<</C<</S/URI/URI(y)>>>>";
        List<String> fromThree = List.of("JavaScript app.alert(1);", "Launch cmd.exe", "GoTo -> 0", "ImportData \\\\host\\a.fdf");
        List<String> expected = new ArrayList<>(List.of("document, open: GoTo -> 0", "document, will_print: JavaScript p"));
        fromThree.forEach(x -> expected.add("script s, open: " + x));
        expected.addAll(List.of("page 0, close: URI y", "field 0 a.b, click: ResetForm", "field 0 a.b, enter: URI x"));
        fromThree.forEach(x -> expected.add("field 0 a.b, keystroke: " + x));
        expected.addAll(List.of("annotation 0, click: GoToR o.pdf", "field c, calculate: JavaScript sum",
                "field d, format: JavaScript no", "bookmark t, click: Rendition r"));
        assertEquals(expected, listed(pdf.bytes()));
    }

    @Test
    void aScriptThatCannotBeRead() {
        Pdf pdf = new Pdf().put(3, "<</S/JavaScript/JS 4 0 R>>").put(4, stream("/Filter/Unknown", "x"));
        pdf.catalog = "/OpenAction 3 0 R";
        List<ActionInfo> actions = pdf.open().getActions();
        assertEquals(1, actions.size());
        assertEquals("JavaScript", actions.get(0).kind());
        assertNull(actions.get(0).value());
    }

    @Test
    void scriptsOfTheSameName() {
        Pdf pdf = new Pdf().put(3, "<</Names[(a)4 0 R(a)5 0 R(c)5 0 R]>>").put(4, "<</S/JavaScript/JS(4)>>")
                .put(5, "<</S/JavaScript/JS(5)>>");
        pdf.catalog = "/Names<</JavaScript<</Kids[3 0 R 3 0 R<</Names[(b)5 0 R]>>]>>>>";
        Editor editor = new Editor(pdf.open());
        editor.addScript("bb", "6");
        assertEquals(List.of("a4", "b5", "bb6", "c5"),
                new PdfReader(editor.toBytes()).getActions().stream().map(a -> a.name() + a.value()).toList());
    }

    @Test
    void hostileActionsAreQuick() {
        int many = 20_000;
        assertTimeout(Duration.ofSeconds(10), () -> {
            Pdf pdf = new Pdf().put(3, "<</S/JavaScript/JS 4 0 R/Next 5 0 R>>").put(4, stream("", "x".repeat(100_000)))
                    .put(5, "[3 0 R 1]").put(6, "[" + "7 0 R ".repeat(many) + "]")
                    .put(7, "<</Subtype/Link/A 3 0 R/AA<</E 3 0 R/X 3 0 R>>>>").put(8, "[" + refs(100, 100 + many) + "]")
                    .put(100, many, i -> "<</Subtype/Link/A 3 0 R>>").put(11, "<</Type/Page/Parent 2 0 R/Annots 8 0 R>>");
            pdf.catalog = "/OpenAction 3 0 R";
            pdf.page = "/Annots 6 0 R/AA<</O 3 0 R/C 3 0 R>>";
            pdf.pages = 500;
            List<ActionInfo> actions = pdf.open().getActions();
            assertTrue(actions.size() > many);
            actions.forEach(a -> assertSame(actions.get(0).value(), a.value())); // one copy of the script
            // Not cut short, which could hide a script: refused.
            pdf.put(5, "[" + "3 0 R 1 ".repeat(many) + "]");
            assertThrows(PdfSyntaxException.class, () -> pdf.open().getActions());
            Pdf chain = new Pdf().put(5000, many, i -> "<</S/URI/URI(a)/Next " + (5001 + i) + " 0 R>>")
                    .put(5000 + many, "<</S/Named/N/Print/Next 5000 0 R>>");
            chain.catalog = "/OpenAction 5000 0 R";
            chain.page = "/Annots[" + "<</A 5000 0 R>>".repeat(100) + "]";
            PdfSyntaxException error = assertThrows(PdfSyntaxException.class, () -> chain.open().getActions());
            assertTrue(error.getMessage().contains("more than 500000 actions"));
        });
    }
}
