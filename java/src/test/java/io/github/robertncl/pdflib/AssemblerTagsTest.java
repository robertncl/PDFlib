package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.documentinterchange.logicalstructure.PDStructureElement;
import org.junit.jupiter.api.Test;

/** The structure tree kept with the pages that are merged, split or picked. */
class AssemblerTagsTest {

    // The same documents in the Python and .NET suites.
    private static final Map<String, String> SHA256 = Map.of(
            "merged", "c9f186f4fa4e3e4c6a9257ee9defdfbb70df0d6d40a1dae14f56b4de911b053f",
            "picked", "286f54a2bdd4a834fc04c415e7d585fddd65abdb073b621a9ed72312becd1fad",
            "plain", "6648cc6857861e137a33ec7b351224b603f161db93c6aad365cc329da9300880",
            "split", "212b7af4fc80356d1234fae0f9201092ff282face9d169899fbc427aa2b5ef88");

    private static final String ALL = "Document[Heading=H1[0.0] Body=P[0.1 2.0] Unknown=Other[] "
            + "Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4] TD[1.0]] TR[TD[1.1] TD[]]] Note#n1[1.2] "
            + "Figure[1.0x Caption[1.1x]] Link[0@] Body=P[2.2 Form[2@]]]";

    private static PdfReader open(String name) throws Exception {
        return new PdfReader(Files.readAllBytes(Path.of("..", "testdata", "tags", name)));
    }

    private static byte[] built(String name) throws Exception {
        PdfReader report = open("report.pdf");
        PdfReader letter = open("letter.pdf");
        Assembler out = new Assembler();
        switch (name) {
            case "merged" -> {
                return Assembler.merge(List.of(report, letter), null);
            }
            case "picked" -> {
                out.addPages(report, 2, 0);
                out.addPages(letter, 0);
                out.addPages(report, 1, 0, 0);
                out.addPages(letter, new int[] {1}, true, true, false);
            }
            case "plain" -> out.addPages(report, new int[] {0, 1, 2}, true, true, false);
            default -> {
                ByteArrayOutputStream parts = new ByteArrayOutputStream();
                Assembler.split(report, 1).forEach(parts::writeBytes);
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

    /** An element as its type, =role, #ID and what is in it: a page and an MCID, or @ for an object. */
    static String shown(StructureKid kid) {
        if (kid instanceof StructureContent content) {
            return content.page() + "." + content.mcid() + (content.form() != 0 ? "x" : "");
        }
        if (kid instanceof StructureObject object) {
            return object.page() + "@";
        }
        StructureElement e = (StructureElement) kid;
        return e.type() + (e.role().equals(e.type()) ? "" : "=" + e.role()) + (e.id() == null ? "" : "#" + e.id())
                + e.kids().stream().map(AssemblerTagsTest::shown).collect(Collectors.joining(" ", "[", "]"));
    }

    static String tree(PdfReader reader) {
        return reader.getStructure().stream().map(AssemblerTagsTest::shown).collect(Collectors.joining(" "));
    }

    private static String tree(byte[] data) {
        PdfReader reader = new PdfReader(data);
        check(reader);
        return tree(reader);
    }

    private static PdfDictionary dictionary(PdfReader reader, PdfObject obj) {
        PdfObject found = reader.resolve(obj);
        return found instanceof PdfStream stream ? stream.getDictionary() : (PdfDictionary) found;
    }

    private static PdfDictionary root(PdfReader reader) {
        return dictionary(reader, reader.getCatalog().get("StructTreeRoot"));
    }

    private static List<PdfObject> list(PdfObject obj) {
        return obj instanceof PdfArray array ? array.items() : obj == null ? List.of() : List.of(obj);
    }

    private static int number(PdfObject obj) {
        return (int) ((PdfInteger) obj).getValue();
    }

    private record Kid(PdfReference element, PdfObject above, PdfObject page) {
    }

    /** The keys and values of a number tree. */
    private static List<PdfObject> numbers(PdfReader reader, PdfObject tree) {
        PdfDictionary node = dictionary(reader, tree);
        List<PdfObject> all = new ArrayList<>(list(reader.resolve(node.get("Nums"))));
        all.removeIf(item -> item == PdfNull.INSTANCE);
        if (reader.resolve(node.get("Kids")) instanceof PdfArray kids) {
            kids.forEach(kid -> all.addAll(numbers(reader, kid)));
        }
        return all;
    }

    /** Every content's element is the one that the parent tree has for it, and everything there is reachable. */
    static void check(PdfReader reader) {
        PdfDictionary root = root(reader);
        List<PdfObject> nums = numbers(reader, root.get("ParentTree"));
        TreeMap<Integer, PdfObject> parents = new TreeMap<>();
        TreeMap<Integer, PdfObject> found = new TreeMap<>();
        for (int i = 0; i < nums.size(); i += 2) {
            assertTrue(parents.isEmpty() || parents.lastKey() < number(nums.get(i)));
            PdfObject value = reader.resolve(nums.get(i + 1)) instanceof PdfArray entry ? entry : nums.get(i + 1);
            parents.put(number(nums.get(i)), value);
            found.put(number(nums.get(i)), value instanceof PdfArray entry
                    ? new PdfArray(Collections.nCopies(entry.size(), PdfNull.INSTANCE)) : PdfNull.INSTANCE);
        }
        assertTrue(number(root.get("ParentTreeNextKey")) > parents.lastKey());
        ArrayDeque<Kid> stack = new ArrayDeque<>();
        list(root.get("K")).forEach(kid -> stack.push(new Kid((PdfReference) kid, reader.getCatalog().get("StructTreeRoot"), null)));
        while (!stack.isEmpty()) {
            Kid next = stack.pop();
            PdfDictionary element = dictionary(reader, next.element());
            assertEquals(next.above(), element.get("P"));
            PdfObject page = element.containsKey("Pg") ? element.get("Pg") : next.page();
            PdfObject kids = reader.resolve(element.get("K")) instanceof PdfArray array ? array : element.get("K");
            for (PdfObject kid : list(kids)) {
                if (kid instanceof PdfReference ref) {
                    stack.push(new Kid(ref, next.element(), page));
                } else if (kid instanceof PdfInteger mcid) {
                    int key = number(dictionary(reader, page).get("StructParents"));
                    ((PdfArray) found.get(key)).set(number(mcid), next.element());
                } else if (((PdfDictionary) kid).containsKey("Obj")) {
                    found.put(number(dictionary(reader, ((PdfDictionary) kid).get("Obj")).get("StructParent")), next.element());
                } else {
                    PdfDictionary content = (PdfDictionary) kid;
                    PdfDictionary holder = dictionary(reader, content.containsKey("Stm") ? content.get("Stm")
                            : content.containsKey("Pg") ? content.get("Pg") : page);
                    ((PdfArray) found.get(number(holder.get("StructParents")))).set(number(content.get("MCID")), next.element());
                }
            }
        }
        assertEquals(parents, found);
    }

    private static String text(PdfObject obj) {
        return new String(obj.toBytes(), StandardCharsets.ISO_8859_1);
    }

    private static List<String> languages(PdfReader reader) {
        return reader.getStructure().stream().map(StructureElement::language).toList();
    }

    @Test
    void merged() throws Exception {
        assertEquals(ALL, tree(open("report.pdf")));
        assertEquals(ALL + " Heading_3=H2[3.0] Table[Caption_2=P[3.3] TR[TH#h1_2[3.1] TD[3.2]]] Unknown_2=P[4.0]",
                tree(built("merged")));
        PdfReader reader = new PdfReader(built("merged"));
        PdfDictionary root = root(reader);
        assertEquals("<< /Heading /H1 /Body /P /Unknown /Other /Heading_3 /H2 /Caption_2 /P /Unknown_2 /P >>",
                text(root.get("RoleMap")));
        PdfDictionary classes = (PdfDictionary) root.get("ClassMap");
        assertEquals(List.of("intro", "plain", "intro_2"), List.copyOf(classes.keySet()));
        assertEquals("<< /O /Layout /SpaceBefore 12 >>", text(reader.resolve(classes.get("intro"))));
        assertEquals("<< /O /Layout /SpaceBefore 24 >>", text(reader.resolve(classes.get("intro_2"))));
        assertEquals("<< /Marked true /UserProperties true >>", text(reader.getCatalog().get("MarkInfo")));
        assertEquals(1, ((PdfArray) root.get("Namespaces")).size());
        assertFalse(reader.getCatalog().containsKey("Lang"));
        assertEquals(List.of("en", "de", "de", "de-AT"), languages(reader));
        assertTrue(reader.structureText(reader.getStructure().get(0)).startsWith("Report\nText that goes on on the last page\nYear"));
        try (PDDocument document = Loader.loadPDF(built("merged"))) {
            var tree = document.getDocumentCatalog().getStructureTreeRoot();
            var ids = tree.getIDTree().getNames();
            assertEquals(List.of("h1", "h1_2", "h2", "n1"), List.copyOf(new TreeSet<>(ids.keySet())));
            var cell = (PDStructureElement) ((PDStructureElement) ids.get("h1_2").getParent()).getKids().get(1); // letter.pdf's
            var headers = (COSArray) cell.getAttributes().getObject(0).getCOSObject().getDictionaryObject("Headers");
            assertEquals("h1_2", headers.getString(0));
            assertEquals("P", tree.getRoleMap().get("Caption_2"));
        }
    }

    @Test
    void parts() throws Exception {
        List<byte[]> parts = Assembler.split(open("report.pdf"), 1);
        assertEquals(List.of("Document[Heading=H1[0.0] Body=P[0.1] Table[TR[TH#h1[0.2] TH#h2[0.3]] TR[TD[0.4]]] Link[0@]]",
                "Document[Table[TR[TD[0.0]] TR[TD[0.1] TD[]]] Note#n1[0.2] Figure[0.0x Caption[0.1x]]]",
                "Document[Body=P[0.0] Unknown=Other[] Body=P[0.2 Form[0@]]]"), parts.stream().map(AssemblerTagsTest::tree).toList());
        PdfReader first = new PdfReader(parts.get(0));
        assertEquals("(en)", text(first.getCatalog().get("Lang")));
        PdfDictionary document = dictionary(first, root(first).get("K"));
        assertEquals("[null null]", text(dictionary(first, ((PdfArray) document.get("K")).get(3)).get("Ref")));
        byte[] again = Assembler.merge(List.of(new PdfReader(Assembler.merge(List.of(open("report.pdf")), null))), null);
        assertEquals(ALL, tree(again));
        assertArrayEquals(again, Assembler.merge(List.of(new PdfReader(again)), null));
    }

    @Test
    void picked() throws Exception {
        assertEquals("Document[Body=P[0.0 1.1] Unknown=Other[] Body=P[0.2 Form[0@]] Heading=H1[1.0] "
                + "Table[TR[TH#h1[1.2] TH#h2[1.3]] TR[TD[1.4]]] Link[1@]] "
                + "Heading_3=H2[2.0] Table[Caption_2=P[2.3] TR[TH#h1_2[2.1] TD[2.2]]] "
                + "Document[Table[TR[TD[3.0] TD[4.4]] TR[TD[3.1] TD[]] TR[TH#h1_3[4.2] TH#h2_2[4.3]]] Note#n1[3.2] "
                + "Figure[3.0x Caption[3.1x]] Heading=H1[4.0] Body=P[4.1]] "
                + "Document[Heading=H1[5.0] Body=P[5.1] Table[TR[TH#h1_4[5.2] TH#h2_3[5.3]] TR[TD[5.4]]]]", tree(built("picked")));
        PdfReader reader = new PdfReader(built("picked"));
        // The last page has no tags: the file does not say that it has them, and each element says its language.
        assertEquals("<< /UserProperties true >>", text(reader.getCatalog().get("MarkInfo")));
        assertFalse(reader.getCatalog().containsKey("Lang"));
        assertEquals(List.of("en", "de", "de", "en", "en"), languages(reader));
        assertFalse(reader.getPages().get(6).containsKey("StructParents"));
    }

    /** Two pages, with elements that say what is on both of them, on one, or on none. */
    private static PdfReader cutDocument() {
        return tagged(2, "20 0 R", "")
                .put(20, "<</S/Document/K[21 0 R 22 0 R 23 0 R 24 0 R]/T(both T)/Alt(both Alt)/ActualText(both ActualText)/E(both E)"
                    + "/Phoneme(both Phoneme)/AF[30 0 R]/Lang(en)/A[<</O/Table/Summary(both Summary)/RowSpan 1>>0"
                    + "<</O/UserProperties/P[<</N(n)/V(both V)>>]>>1 31 0 R]>>")
                .put(21, "<</S/P/K 0/Pg 10 0 R/Alt(one Alt)/A 32 0 R>>")
                .put(22, "<</S/Figure/Pg 11 0 R/Alt(two Alt)>>").put(23, "<</S/Figure/Alt(none Alt)>>")
                .put(24, "<</S/Table/K[<</S/TD/K 1/Pg 11 0 R/A 33 0 R>><</S/TD/T(two T)>>]"
                    + "/ActualText(two ActualText)/A 31 0 R>>")
                .put(30, "<</Type/Filespec/F(both F)>>").put(31, "<</O/PrintField/Desc(any Desc)/Role/tv>>")
                .put(32, "<</O/UserProperties/P[<</N(n)/V(one V)>>]>>")
                .put(33, "<</O/UserProperties/P[<</N(n)/V(two V)>>]>>").open();
    }

    private static String said(byte[] data) {
        return Pattern.compile("(?<=\\()(any|both|none|one|two) \\w+(?=\\))").matcher(new String(data, StandardCharsets.ISO_8859_1))
                .results().map(MatchResult::group).distinct().sorted().collect(Collectors.joining(", "));
    }

    @Test
    void elementsThatAreCutDoNotSayWhatIsLeftOut() throws Exception {
        List<byte[]> parts = Assembler.split(cutDocument(), 1);
        assertEquals(List.of("one Alt, one V", "any Desc, two ActualText, two T, two V"),
                parts.stream().map(AssemblerTagsTest::said).toList());
        assertEquals(List.of("Document[P[0.0] Figure[] Figure[]]", "Document[Table[TD[0.1] TD[]]]"),
                parts.stream().map(AssemblerTagsTest::tree).toList());
        ByteArrayOutputStream both = new ByteArrayOutputStream();
        parts.forEach(both::writeBytes);
        assertEquals("e1853be8b7e090ed6ceb9595e73c65859e291aaa83cf5f0cce8761b2422ee8e1", SignatureTest.sha256(both.toByteArray())); // as in Python and .NET
        // With all of the pages nothing is left out, in any order; pages that are added apart are cut.
        String every = "any Desc, both ActualText, both Alt, both E, both F, both Phoneme, both Summary, both T, both V, "
                + "none Alt, one Alt, one V, two ActualText, two Alt, two T, two V";
        assertEquals(every, said(Assembler.merge(List.of(cutDocument()), null)));
        Assembler turned = new Assembler();
        turned.addPages(cutDocument(), 1, 0);
        assertEquals(every, said(turned.toBytes()));
        Assembler apart = new Assembler();
        PdfReader reader = cutDocument();
        apart.addPages(reader, 0);
        apart.addPages(reader, 1);
        assertEquals("any Desc, one Alt, one V, two ActualText, two T, two V", said(apart.toBytes()));
    }

    @Test
    void withoutTags() throws Exception {
        PdfReader reader = new PdfReader(built("plain"));
        assertFalse(reader.getCatalog().containsKey("StructTreeRoot") || reader.getCatalog().containsKey("MarkInfo"));
        assertFalse(new String(built("plain"), StandardCharsets.ISO_8859_1).contains("/Struct"));
    }

    private static PdfReader document(String types, String roleMap) {
        String[] names = types.split(" ");
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        pdf.catalog = "/StructTreeRoot 4 0 R";
        return pdf.put(4, "<</K[" + refs(20, names.length) + "]/RoleMap<<" + roleMap + ">>>>")
                .put(20, names.length, i -> "<</S/" + names[i] + "/Pg 10 0 R/K " + (20 + i) + ">>").open();
    }

    private static String refs(int first, int count) {
        return IntStream.range(first, first + count).mapToObj(i -> i + " 0 R").collect(Collectors.joining(" "));
    }

    @Test
    void typesThatStandForOthers() {
        byte[] data = Assembler.merge(List.of(document("X Y Caption", "/X/Title/Caption/P"),
                document("X Title Caption Y", "/X/Title/Title/H1/Y/X"), document("Title X", "/Title/H1/X/X"),
                document("Y X", "/Y/X")), null);
        assertEquals("X=Title Y=Y Caption_2=P X_2=H1 Title_2=H1 Caption=Caption Y_2=H1 Title_2=H1 X_3=X_3 Y_3=X_3 X_3=X_3",
                new PdfReader(data).getStructure().stream().map(e -> e.type() + "=" + e.role()).collect(Collectors.joining(" ")));
    }

    private static SharedObjectsTest.Pdf tagged(int pages, String top, String more) {
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        pdf.catalog = "/StructTreeRoot 3 0 R";
        pdf.pages = pages;
        return pdf.put(3, "<</K[" + top + "]" + more + ">>");
    }

    @Test
    void damagedTreesStaySmall() {
        assertTimeout(Duration.ofSeconds(10), () -> {
            // Loops, elements that several others have, content that is on no page, and what is no element.
            PdfReader odd = tagged(1, "20 0 R 20 0 R 21 0 R 23 0 R 24 0 R 3 0 R 0", "")
                    .put(20, "<</S/P/K[20 0 R 21 0 R 22 0 R 0 [1 [2]] null (a)]/Pg 10 0 R>>").put(21, "<</S/Span/K 20 0 R>>")
                    .put(22, "<</S/Span/K[<</Type/MCR/MCID 5/Pg 99 0 R>><</Type/MCR/MCID -1/Pg 10 0 R>>"
                            + "<</Type/OBJR/Obj 10 0 R>>7]>>")
                    .put(23, "<</K 1/Pg 10 0 R>>").put(24, "<</S/Div/K[]>>").open();
            assertEquals("P[Span[0.7] 0.0] Div[]", tree(Assembler.merge(List.of(odd), null)));
            // A number that is large needs no list that is as long.
            List<byte[]> large = Assembler.split(tagged(50, refs(100, 50), "")
                    .put(100, 50, i -> "<</S/P/K 2147483647/Pg " + (10 + i) + " 0 R>>").open(), 1);
            assertTrue(large.size() == 50 && large.stream().allMatch(part -> part.length < 40_000));
            // One list of what many elements have, and one list of attributes with an ID that gets a new name.
            PdfReader cells = tagged(1, refs(100, 300), "/ClassMap<</big 94 0 R>>")
                    .put(100, 300, i -> "<</S/TD/K 90 0 R/Pg 10 0 R/ID(a)/A 91 0 R/Lang 94 0 R/C 95 0 R>>")
                    .put(90, "[" + "0 ".repeat(100) + "]").put(91, "[" + "92 0 R ".repeat(200) + "]")
                    .put(92, "<</O/Table/Headers 93 0 R/X(" + "x".repeat(9000) + ")>>").put(93, "[" + "(a)".repeat(3000) + "]")
                    .put(94, "(" + "y".repeat(50_000) + ")").put(95, "[" + "/big ".repeat(200) + "]").open();
            assertTrue(Assembler.merge(List.of(cells, cells), null).length < 1_500_000);
            // One list of attributes that are left out of many elements.
            PdfReader tables = tagged(2, refs(100, 300), "")
                    .put(100, 300, i -> "<</S/Table/K[0<</Type/MCR/MCID 0/Pg 11 0 R>>]/Pg 10 0 R/A 91 0 R>>")
                    .put(91, "[" + "92 0 R ".repeat(200) + "]")
                    .put(92, "<</O/Table/Summary(a)/X(" + "x".repeat(9000) + ")>>").open();
            assertTrue(Assembler.split(tables, 1).stream().allMatch(part -> part.length < 100_000));
            PdfReader deep = tagged(2, "100 0 R", "").put(100, 5000, i -> "<</S/P/K[" + (101 + i) + " 0 R]/Pg 11 0 R>>").open();
            assertFalse(new PdfReader(Assembler.merge(List.of(deep), null)).getCatalog().containsKey("StructTreeRoot"));
        });
    }

    private static PdfReader longNames(int size) {
        return tagged(1, refs(100, 600), "/ClassMap<</big<</O/Layout/Size " + size + ">>>>")
                .put(100, 300, i -> "<</S/TD/K 0/Pg 10 0 R/ID(a)/C 95 0 R>>")
                .put(400, 300, i -> "<</S/TD/K 0/Pg 10 0 R/C[/big 95 0 R 1]/A<</O/Table/Headers[(a) 94 0 R]>>>>")
                .put(94, "(" + "y".repeat(50_000) + ")").put(95, "/" + "x".repeat(50_000)).open();
    }

    @Test
    void longNamesAndIdsAreNotCopiedForEachElement() throws Exception {
        byte[] data = Assembler.merge(List.of(longNames(1), longNames(2)), null);
        assertTrue(data.length < 600_000);
        assertEquals("acbe3f032b1f25651e5dbe762bbde635058d5f85f5cde348b20399af41ce4229", SignatureTest.sha256(data));
    }

    @Test
    void splittingALargeTreeIsQuick() {
        int pages = 1500;
        PdfReader reader = tagged(pages, "4 0 R", "/Namespaces[" + "5 0 R ".repeat(20_000) + "]")
                .put(4, "<</S/Document/K[" + refs(2000, 20 * pages) + "]>>").put(5, "<</NS(a)>>")
                .put(2000, 20 * pages, i -> "<</S/P/P 4 0 R/K " + i % 20 + "/Pg " + (10 + i / 20) + " 0 R>>").open();
        List<byte[]> parts = assertTimeout(Duration.ofSeconds(15), () -> Assembler.split(reader, 1));
        assertEquals(IntStream.range(0, 20).mapToObj(i -> "P[0." + i + "]").collect(Collectors.joining(" ", "Document[", "]")),
                tree(parts.get(pages - 1)));
    }
}
