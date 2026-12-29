package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class StructureReaderTest {

    private static final Path DATA = Path.of("..", "testdata");

    // Built the same way in the Python and .NET suites.
    private static final String ROLES_SHA256 = "5865df8566184bb44fe04d430185cd162579a2e81d635c9cfbfadbf5ac6449f2";

    private static void walk(StructureKid kid, String indent, List<String> lines) {
        if (kid instanceof StructureElement e) {
            lines.add(indent + Arrays.asList(e.type(), e.role(), e.title(), e.alt(), e.actualText(), e.language(), e.id())
                    .stream().map(f -> f == null ? "-" : f).collect(Collectors.joining("|")) + "|" + e.attributes().size());
            e.kids().forEach(inner -> walk(inner, indent + " ", lines));
        } else if (kid instanceof StructureContent c) {
            lines.add(indent + "#" + (c.page() == null ? "-" : c.page()) + " " + c.form() + " " + c.mcid());
        } else if (kid instanceof StructureObject o) {
            lines.add(indent + "@" + (o.page() == null ? "-" : o.page()) + " "
                    + ((PdfName) o.dictionary().get("Subtype")).getValue());
        }
    }

    /** The tree and its text; testdata/structure.txt holds what every language gives. */
    @Test
    void sameInEveryLanguage() throws Exception {
        PdfReader reader = new PdfReader(Files.readAllBytes(DATA.resolve("structure.pdf")));
        List<String> lines = new ArrayList<>();
        for (StructureElement top : reader.getStructure()) {
            walk(top, "", lines);
            lines.add("--");
            lines.add(reader.structureText(top));
        }
        assertEquals(Files.readString(DATA.resolve("structure.txt")), String.join("\n", lines) + "\n");
        StructureElement paragraph = reader.getStructure().get(0).children().get(0).children().get(1);
        assertEquals("The first line and the second line of it, a fish and more that goes on overleaf.",
                reader.structureText(paragraph));
    }

    @Test
    void roleMap() throws Exception {
        TrueTypeFont font = TrueTypeFont.open(DATA.resolve("font.ttf"));
        Document doc = new Document();
        doc.setPdfUa(true);
        doc.setLanguage("en");
        doc.getInfo().setTitle("Roles");
        doc.addRole("Chapter", "Sect");
        doc.addRole("Heading", "H1");
        doc.addRole("Aside", "Note");
        Page page = doc.addPage();
        try (var chapter = doc.group("Chapter")) {
            try (var h = page.mark("Heading")) {
                page.drawText("Hello", 72, 700, font, 12);
            }
            try (var a = page.mark("Aside")) {
                page.drawText("world", 72, 680, font, 12);
            }
        }
        assertEquals(ROLES_SHA256,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(doc.toBytes())));
        assertThrows(IllegalArgumentException.class, () -> page.mark("Other"));
        assertThrows(IllegalArgumentException.class, () -> doc.addRole("P", "H1"));
        assertThrows(IllegalArgumentException.class, () -> doc.addRole("Mine", "Yours"));
        assertThrows(IllegalArgumentException.class, () -> doc.addRole("Chapter", "Part"));
    }

    @Test
    void roleMapHoldsForStandardTypesToo() {
        List<String> types = List.of("Caption", "P", "Span", "X", "A");
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf();
        pdf.catalog = "/StructTreeRoot 6 0 R";
        pdf.put(6, "<</K[20 0 R 21 0 R 22 0 R 23 0 R 24 0 R]/RoleMap<</Caption/P/P/P/X/Title/Title/H1/A/B/B/A>>>>")
                .put(20, types.size(), i -> "<</S/" + types.get(i) + "/Pg 10 0 R/K 0>>");
        assertEquals(List.of("P", "P", "Span", "H1", "A"), pdf.open().getStructure().stream().map(StructureElement::role).toList());
    }

    @Test
    void untaggedAndDeep() {
        Document plain = new Document();
        plain.addPage();
        assertTrue(new PdfReader(plain.toBytes()).getStructure().isEmpty());
        Document doc = new Document();
        doc.setTagged(true);
        Page page = doc.addPage();
        java.util.ArrayDeque<StructureGroup> groups = new java.util.ArrayDeque<>();
        for (int i = 0; i < 500; i++) {
            groups.push(doc.group("Sect"));
        }
        page.drawText("deep", 72, 700, "Helvetica", 12);
        groups.forEach(StructureGroup::close);
        StructureElement element = new PdfReader(doc.toBytes()).getStructure().get(0);
        int depth = 1;
        for (; !element.children().isEmpty(); depth++) {
            element = element.children().get(0);
        }
        assertEquals(StructureReader.MAX_DEPTH, depth);
    }

    @Test
    void spacesBetweenPieces() {
        // The widths of the glyphs of a Type 3 font say how much room is a space, as its matrix may be any; and in
        // the other font code 32 has a width that no space has.
        String content = "/P <</MCID 0>> BDC BT /F0 .125 Tf (AB) Tj 13 0 Td (C) Tj 9 0 Td (D) Tj 10 -20 Td "
                + "/F1 10 Tf (AB) Tj 11 0 Td (C) Tj 7 0 Td (D) Tj ET EMC";
        SharedObjectsTest.Pdf pdf = new SharedObjectsTest.Pdf()
                .put(5, "<</Length " + content.length() + ">>stream\n" + content + "\nendstream")
                .put(6, "<</Type/StructTreeRoot/K 7 0 R/ParentTree<</Nums[0[7 0 R]]>>>>")
                .put(7, "<</Type/StructElem/S/P/P 6 0 R/Pg 10 0 R/K 0>>")
                .put(20, "<</Type/Font/Subtype/Type3/FontMatrix[1 0 0 1 0 0]/FirstChar 65/Widths[48 48 48 48]>>")
                .put(21, "<</Type/Font/Subtype/Type1/BaseFont/X/FirstChar 32/Widths[2000]"
                        + "/FontDescriptor<</MissingWidth 500>>>>");
        pdf.catalog = "/StructTreeRoot 6 0 R/MarkInfo<</Marked true>>";
        pdf.page = "/StructParents 0/Contents 5 0 R/Resources<</Font<</F0 20 0 R/F1 21 0 R>>>>";
        PdfReader reader = pdf.open();
        assertEquals("ABC D ABC D", reader.structureText(reader.getStructure().get(0)));
    }
}
