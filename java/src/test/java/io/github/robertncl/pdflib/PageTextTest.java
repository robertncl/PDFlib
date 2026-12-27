package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.robertncl.pdflib.SharedObjectsTest.Pdf;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Small pages and their text: the cases of testdata/page-text.txt and program-text.txt, which the Python and .NET suites
 * read too. And what redaction leaves of it: those of testdata/redacted-text.txt.
 */
class PageTextTest {

    private static final Pattern CHARACTER = Pattern.compile("\\\\u([0-9A-F]{4})");

    private static Pdf empty() {
        Pdf pdf = new Pdf();
        pdf.page = "/Contents 5 0 R/Resources<</Font<<" + IntStream.range(0, 10)
                .mapToObj(i -> "/F" + i + " " + (20 + i) + " 0 R").collect(Collectors.joining()) + ">>>>";
        return pdf;
    }

    @ParameterizedTest
    @ValueSource(strings = {"page-text.txt", "program-text.txt", "redacted-text.txt"})
    void pageText(String file) throws Exception {
        String name = "";
        Pdf pdf = empty();
        PdfReader reader = null;
        double[] area = null;
        int count = 0;
        for (String line : Files.readAllLines(Path.of("..", "testdata", file))) {
            String[] parts = line.split(" ", 2);
            String rest = parts.length > 1 ? parts[1] : "";
            if (parts[0].equals("=")) {
                name = rest;
                pdf = empty();
            } else if (parts[0].equals("@")) {
                area = Arrays.stream(rest.split(" ")).mapToDouble(Double::parseDouble).toArray();
            } else if (parts[0].equals(">") && area != null) {
                Editor editor = new Editor(pdf.open());
                editor.page(0).redact(area[0], area[1], area[2], area[3], null);
                reader = new PdfReader(editor.toBytes());
                byte[] content = TextExtractor.pageContent(reader, reader.getPages().get(0));
                assertEquals(rest, new String(content, StandardCharsets.ISO_8859_1).replace('\n', ' ').strip(), name);
                count++;
            } else if (parts[0].equals(">")) {
                String text = CHARACTER.matcher(rest.replace("\\n", "\n"))
                        .replaceAll(found -> Character.toString(Integer.parseInt(found.group(1), 16)));
                reader = pdf.open();
                assertEquals(text, reader.extractText(0), name);
                count++;
            } else if (parts[0].equals("!")) { // the work that the programs of the fonts count as
                assertEquals(Integer.parseInt(rest), TextExtractor.extract(reader, reader.getPages().get(0)).programWork, name);
            } else if (parts[0].matches("[0-9]+")) {
                int start = rest.indexOf("stream ");
                String data = start >= 0 ? rest.substring(start + 7) : "";
                String entries = start > 0 ? rest.substring(2, start - 3) : "";
                pdf.put(Integer.parseInt(parts[0]), start < 0 ? rest
                        : "<<" + entries + "/Length " + data.length() + ">>stream\n" + data + "\nendstream");
            }
        }
        assertTrue(count > 0);
    }
}
