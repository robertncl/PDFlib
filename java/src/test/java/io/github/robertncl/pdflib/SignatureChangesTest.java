package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** What changed in a document after it was signed, and locks on its fields. */
class SignatureChangesTest {

    // The same document in the Python and .NET suites: with a lock, filled in, and signed again.
    private static final String LOCKED_SHA256 = "b7f13bafb4ab47b6597727e1ded2cc491aa132fb1b5a295f16113b4d1ae6eaac";

    private static byte[] form(boolean tagged) {
        Document doc = new Document();
        doc.setTagged(tagged);
        doc.getInfo().setTitle("A form");
        Page page = doc.addPage();
        page.drawText("Contract", 72, 720);
        page.addTextField("name", 72, 650, 200, 20, "Ann");
        page.addTextField("city", 72, 620, 200, 20, "Hanoi");
        page.addCheckbox("agreed", 72, 590, 12, false);
        page.addLink(72, 720, 50, 12, "https://example.com");
        doc.addPage().drawText("Second page", 72, 720);
        return doc.toBytes();
    }

    private static byte[] signed(byte[] data, Certification level, FieldLock lock) throws Exception {
        Editor editor = new Editor(new PdfReader(data));
        editor.sign(SignatureTest.signer(), new SignatureOptions().rect(72, 400, 220, 60).time(SignatureTest.TIME)
                .certify(level).lock(lock));
        return editor.toBytes(true);
    }

    private static byte[] update(byte[] data, Consumer<Editor> change) {
        Editor editor = new Editor(new PdfReader(data));
        change.accept(editor);
        return editor.toBytes(true);
    }

    private static List<String> changes(byte[] data, String name) {
        PdfReader reader = new PdfReader(data);
        SignatureInfo sig = reader.getSignatures().stream().filter(s -> s.name().equals(name)).findFirst()
                .orElseThrow();
        assertTrue(sig.valid());
        return reader.changesSince(sig).stream().map(c -> "= "
                + c.kind().name().toLowerCase(Locale.ROOT).replace('_', ' ') + " | " + c.action() + " | " + c.name() + " | " + (c.page() == null ? "-" : c.page()) + " | "
                + (c.allowed() ? "yes" : "no")).toList();
    }

    private static Consumer<Editor> signAgain() throws Exception {
        Signer signer = SignatureTest.signer();
        return e -> e.sign(signer, new SignatureOptions().field("Approval").rect(320, 400, 200, 50)
                .time(SignatureTest.TIME.plusHours(1)));
    }

    /** The document with an update, as testdata/signature-changes.txt describes it. */
    private static byte[] append(byte[] data, List<String> edits, boolean tagged) {
        String file = new String(data, StandardCharsets.ISO_8859_1);
        Map<Integer, String> bodies = new LinkedHashMap<>();
        int catalog = tagged ? 25 : 16;
        String root = "/Root " + catalog + " 0 R /Info " + (catalog + 1) + " 0 R";
        for (String edit : edits) {
            String[] parts = edit.split(" \\| ", -1);
            if (parts[0].equals("trailer")) {
                root = parts[1];
                continue;
            }
            int number = Integer.parseInt(parts[0].split(" ")[1]);
            if (parts[0].startsWith("new ")) {
                bodies.put(number, parts[1]);
                continue;
            }
            String body = bodies.get(number);
            if (body == null) {
                String header = "\n" + number + " 0 obj\n";
                int start = file.lastIndexOf(header) + header.length();
                body = file.substring(start, file.indexOf("\nendobj", start));
            }
            int at = body.indexOf(parts[1]);
            assertTrue(at >= 0, edit);
            bodies.put(number, body.substring(0, at) + (parts[2].equals("-") ? "" : parts[2])
                    + body.substring(at + parts[1].length()));
        }
        StringBuilder out = new StringBuilder(file);
        StringBuilder xref = new StringBuilder("xref\n");
        bodies.forEach((number, body) -> {
            xref.append(number).append(String.format(Locale.ROOT, " 1\n%010d 00000 n\r\n", out.length()));
            out.append(number).append(" 0 obj\n").append(body).append("\nendobj\n");
        });
        String previous = file.substring(file.lastIndexOf("startxref") + 9, file.lastIndexOf("%%EOF")).strip();
        int start = out.length();
        out.append(xref).append("trailer\n<< /Size 5000 /Prev ").append(previous).append(' ').append(root)
                .append(" >>\nstartxref\n").append(start).append("\n%%EOF\n");
        return out.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static List<String> runCase(String options, List<String> edits) throws Exception {
        boolean tagged = false;
        Certification level = null;
        FieldLock lock = null;
        for (String option : options.isEmpty() ? new String[0] : options.split(" ")) {
            String value = option.substring(option.indexOf('=') + 1);
            if (option.equals("tagged")) {
                tagged = true;
            } else if (option.startsWith("level=")) {
                level = Certification.values()[Integer.parseInt(value) - 1];
            } else if (option.equals("all")) {
                lock = FieldLock.all();
            } else {
                List<String> names = List.of(value.split(","));
                lock = option.startsWith("only=") ? FieldLock.only(names) : FieldLock.allBut(names);
            }
        }
        byte[] data = form(tagged);
        List<String> before = edits.stream().filter(e -> e.startsWith("before ")).map(e -> e.substring(7)).toList();
        if (!before.isEmpty()) {
            data = append(data, before, tagged);
        }
        data = append(signed(data, level, lock), edits.stream().filter(e -> !e.startsWith("before ")).toList(), tagged);
        return changes(data, "Signature1");
    }

    @Test
    void sharedCases() throws Exception {
        String name = null;
        String options = "";
        List<String> edits = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        int count = 0;
        List<String> lines = new ArrayList<>(Files.readAllLines(Path.of("..", "testdata", "signature-changes.txt")));
        lines.add("case ");
        for (String line : lines) {
            if (line.startsWith("case ")) {
                if (name != null) {
                    assertEquals(expected, runCase(options, edits), name);
                    count++;
                }
                String[] parts = line.substring(5).split(" \\| ");
                name = parts[0];
                options = parts.length > 1 ? parts[1] : "";
                edits.clear();
                expected.clear();
            } else if (line.startsWith("= ")) {
                expected.add(line);
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                edits.add(line);
            }
        }
        assertTrue(count > 70);
    }

    @Test
    void lockAndDigest() throws Exception {
        byte[] data = signed(form(false), Certification.FORM_FILLING, FieldLock.only(List.of("name", "agreed")));
        data = update(update(data, e -> e.setField("city", "Hue")), signAgain());
        assertEquals(LOCKED_SHA256, SignatureTest.sha256(data));
        PdfReader reader = new PdfReader(data);
        List<SignatureInfo> sigs = reader.getSignatures();
        assertEquals(FieldLock.only(List.of("name", "agreed")), sigs.get(0).lock());
        assertNull(sigs.get(1).lock());
        assertEquals("SHA-256", sigs.get(0).digest());
        assertEquals(List.of("= field value | changed | city | 0 | yes", "= signature | added | Approval | 0 | yes"),
                changes(data, "Signature1"));
        assertEquals(List.of(), changes(data, "Approval"));
    }

    @Test
    void whatALockCovers() {
        List<String> names = List.of("a", "b.c");
        for (String covered : List.of("a", "a.x", "a.x.y", "b.c", "b.c.d")) {
            assertTrue(FieldLock.only(names).covers(covered) && !FieldLock.allBut(names).covers(covered));
        }
        for (String free : List.of("ab", "b", "b.cd", "")) {
            assertTrue(!FieldLock.only(names).covers(free) && FieldLock.allBut(names).covers(free));
            assertTrue(FieldLock.all().covers(free));
        }
        assertThrows(IllegalArgumentException.class, () -> FieldLock.only(List.of()));
        assertThrows(IllegalArgumentException.class, () -> FieldLock.allBut(List.of("a", "")));
    }

    @Test
    void updatesKeepToALock() throws Exception {
        byte[] data = signed(form(false), null, FieldLock.allBut(List.of("city")));
        update(data, e -> e.setField("city", "Hue"));
        update(data, signAgain()); // a new field has no value that was locked
        Editor editor = new Editor(new PdfReader(data));
        editor.setField("name", "Bo");
        String message = assertThrows(PdfPermissionException.class, () -> editor.toBytes(true)).getMessage();
        assertTrue(message.contains("locks the field 'name'"), message);
        editor.toBytes(); // whole, without the signatures
    }

    @Test
    void anEmptyFieldSaysWhatItLocks() throws Exception {
        byte[] data = append(form(false), List.of("edit 16 | /Fields [ | /Fields [41 0 R ",
                "edit 2 | /Annots [ | /Annots [41 0 R ", "new 41 | << /Type /Annot /Subtype /Widget /FT /Sig /T (here) "
                        + "/Rect [0 0 9 9] /Lock << /Action /Include /Fields [(other)] >> >>"), false);
        Editor editor = new Editor(new PdfReader(data));
        SignatureOptions options = new SignatureOptions().field("here").time(SignatureTest.TIME);
        Signer signer = SignatureTest.signer();
        assertThrows(IllegalArgumentException.class, () -> editor.sign(signer, new SignatureOptions().field("here")
                .lock(FieldLock.all())));
        editor.sign(signer, options);
        SignatureInfo sig = new PdfReader(editor.toBytes()).getSignatures().get(0);
        assertTrue(sig.valid());
        assertEquals(FieldLock.only(List.of("other")), sig.lock());
    }

    @Test
    void encrypted() throws Exception {
        Document doc = new Document();
        doc.addPage().addTextField("name", 72, 650, 200, 20, "Ann");
        doc.encrypt("user", "owner", Permission.ALL);
        Editor editor = new Editor(new PdfReader(doc.toBytes(), "user"));
        editor.sign(SignatureTest.signer());
        editor = new Editor(new PdfReader(editor.toBytes(true), "user"));
        editor.setField("name", "Bo");
        PdfReader reader = new PdfReader(editor.toBytes(true), "user");
        List<DocumentChange> changes = reader.changesSince(reader.getSignatures().get(0));
        assertEquals(List.of(new DocumentChange(ChangeKind.FIELD_VALUE, "changed", "name", 0, true)), changes);
    }

    @Test
    void whatCannotBeCompared() throws Exception {
        byte[] data = signed(form(false), null, null);
        byte[] updated = update(data, e -> e.setField("name", "Bo"));
        PdfReader reader = new PdfReader(updated);
        SignatureInfo sig = new PdfReader(update(updated, signAgain())).getSignatures().get(1);
        SignatureInfo early = new SignatureInfo("Another", "", null, null, null, null, "", List.of(), data.length, false,
                true, true, null, List.of(), null, null, null, null, null);
        assertEquals("Approval", sig.name());
        assertThrows(PdfSyntaxException.class, () -> reader.changesSince(early));
        byte[] tampered = updated.clone();
        tampered[SignatureTest.indexOf(updated, "(Contract)") + 1] = 'K';
        PdfReader other = new PdfReader(tampered);
        assertThrows(IllegalArgumentException.class, () -> other.changesSince(other.getSignatures().get(0)));
        String file = new String(updated, StandardCharsets.ISO_8859_1);
        PdfReader repaired = new PdfReader((file.substring(0, file.lastIndexOf("startxref"))
                + "startxref\n99999999\n%%EOF\n").getBytes(StandardCharsets.ISO_8859_1));
        assertThrows(PdfSyntaxException.class, () -> repaired.changesSince(repaired.getSignatures().get(0)));
    }

    private static List<String> crossed(int first, int count, int power) {
        List<String> out = new ArrayList<>();
        for (int n = 0; n < count; n++) {
            int base = power == 2 ? n * n : n;
            out.add("new " + (first + n) + " | [" + IntStream.range(0, count)
                    .mapToObj(i -> first + (base + power * i) % count + " 0 R").collect(Collectors.joining(" ")) + "]");
        }
        return out;
    }

    /** Objects that all refer to each other, and an update with as many that do so in another order. */
    @Test
    void versionsThatTakeTooLongToCompare() throws Exception {
        List<String> edits = crossed(1000, 250, 1);
        edits.add("edit 3 | /Contents | /X 1000 0 R /Contents");
        List<String> after = crossed(2000, 250, 2);
        after.add("edit 3 | /X 1000 0 R | /X 2000 0 R");
        PdfReader reader = new PdfReader(append(signed(append(form(false), edits, false), null, null), after, false));
        SignatureInfo sig = reader.getSignatures().get(0);
        assertThrows(PdfUnsupportedException.class, () -> reader.changesSince(sig));
    }

    /** Whatever an update does, there is an answer or an error. */
    @Test
    void damagedUpdates() throws Exception {
        byte[] data = signed(form(true), null, FieldLock.only(List.of("name")));
        byte[] updated = append(data, List.of("edit 9 | /V (Ann) | /V (Bob)", "edit 17 | 20 0 R | 20 0 R 61 0 R",
                "edit 2 | /Annots [ | /Annots [41 0 R ", "new 41 | << /Subtype /Text /Rect [0 0 9 9] >>",
                "new 61 | << /Type /StructElem /S /P /P 17 0 R >>", "edit 24 | 1 [23 0 R] | 1 [23 0 R]",
                "edit 25 | /Type /Catalog | /Type /Catalog"), true);
        Random random = new Random(3);
        byte[] bytes = "0123456789 /<>[]()R".getBytes(StandardCharsets.US_ASCII);
        int compared = 0;
        for (int i = 0; i < 400; i++) {
            byte[] damaged = updated.clone();
            for (int j = random.nextInt(3); j >= 0; j--) {
                damaged[data.length + random.nextInt(damaged.length - data.length)] = bytes[random.nextInt(bytes.length)];
            }
            try {
                PdfReader reader = new PdfReader(damaged);
                for (SignatureInfo sig : reader.getSignatures()) {
                    reader.changesSince(sig);
                    compared++;
                }
            } catch (PdfException e) {
                // an answer as well
            }
        }
        assertTrue(compared > 50, "compared " + compared);
    }
}
