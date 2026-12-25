package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The licenses that go into the jar. */
class NoticesTest {

    @ParameterizedTest
    @ValueSource(strings = {"LICENSE", "THIRD_PARTY_NOTICES.md"})
    void theJarHasTheLicenses(String name) throws IOException {
        Path classes = Path.of("target", "classes", "META-INF", name); // what the jar is made from
        assertArrayEquals(Files.readAllBytes(Path.of("..", name)), Files.readAllBytes(classes));
        try (InputStream in = Document.class.getResourceAsStream("/META-INF/" + name)) {
            assertNotNull(in);
        }
    }
}
