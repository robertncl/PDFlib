package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.robertncl.pdflib.SharedObjectsTest.Pdf;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Small pages and their text: the cases of testdata/page-text.txt, which the Python and .NET suites read too. */
class PageTextTest {

    private static final Pattern CHARACTER = Pattern.compile("\\\\u([0-9A-F]{4})");

    private static Pdf empty() {
        Pdf pdf = new Pdf();
        pdf.page = "/Contents 5 0 R/Resources<</Font<<" + IntStream.range(0, 10)
                .mapToObj(i -> "/F" + i + " " + (20 + i) + " 0 R").collect(Collectors.joining()) + ">>>>";
        return pdf;
    }

    @Test
    void pageText() throws Exception {
        String name = "";
        Pdf pdf = empty();
        int count = 0;
        for (String line : Files.readAllLines(Path.of("..", "testdata", "page-text.txt"))) {
            String[] parts = line.split(" ", 2);
            String rest = parts.length > 1 ? parts[1] : "";
            if (parts[0].equals("=")) {
                name = rest;
                pdf = empty();
            } else if (parts[0].equals(">")) {
                String text = CHARACTER.matcher(rest.replace("\\n", "\n"))
                        .replaceAll(found -> Character.toString(Integer.parseInt(found.group(1), 16)));
                assertEquals(text, pdf.open().extractText(0), name);
                count++;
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
