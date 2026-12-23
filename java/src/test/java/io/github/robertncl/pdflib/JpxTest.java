package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class JpxTest {

    private static final Path TESTDATA = Path.of("..", "testdata", "jpeg2000");
    /** OpenJPEG has floating-point numbers of 32 bits. */
    private static final Set<String> LOSSY = Set.of("bypass-lossy", "lossy", "lossy-gray", "tiles");

    /** All the samples, the same in the Python and .NET suites. */
    private static final String SAMPLES_SHA256 = "7e0ec721ba5d71e17981a8e22538b518f736fdc0fba3bb2c6f4d33d51320865a";

    private static List<String> names() throws Exception {
        try (Stream<Path> files = Files.list(TESTDATA)) {
            return files.map(path -> path.getFileName().toString()).filter(name -> name.endsWith(".jp2"))
                    .map(name -> name.substring(0, name.length() - 4)).sorted().toList();
        }
    }

    private static byte[] file(String name) throws Exception {
        return Files.readAllBytes(TESTDATA.resolve(name + ".jp2"));
    }

    /** The samples as OpenJPEG decodes them. */
    private static byte[] raw(String name) throws Exception {
        return Files.readAllBytes(TESTDATA.resolve(name + ".raw"));
    }

    @Test
    void likeOpenjpeg() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String name : names()) {
            byte[] samples = Filters.decode(file(name), new PdfName("JPXDecode"), null);
            byte[] reference = raw(name);
            assertEquals(reference.length, samples.length, name);
            for (int i = 0; i < samples.length; i++) {
                assertTrue(Math.abs((samples[i] & 0xFF) - (reference[i] & 0xFF)) <= (LOSSY.contains(name) ? 1 : 0), name);
            }
            digest.update(samples);
        }
        assertEquals(35, names().size());
        assertEquals(SAMPLES_SHA256, HexFormat.of().formatHex(digest.digest()));
    }

    @Test
    void size() throws Exception {
        assertEquals(new Jpx.Size(61, 47, 3, 8, true), Jpx.size(file("rgba")));
        assertEquals(new Jpx.Size(61, 47, 3, 8, true), Jpx.size(file("palette")));
        assertEquals(new Jpx.Size(61, 47, 1, 16, true), Jpx.size(file("deep")));
        byte[] data = file("rgb-unmixed");
        data[42] = 3; // 4 bits, so scaled
        assertEquals(new Jpx.Size(61, 47, 3, 8, false), Jpx.size(data));
    }

    private static void damaged(byte[] data) {
        try {
            Jpx.decode(data, 1 << 20);
        } catch (PdfSyntaxException | PdfUnsupportedException e) {
            // refused
        }
    }

    @Test
    void damage() throws Exception {
        for (String name : names()) {
            byte[] data = file(name);
            for (int i = 0; i < data.length; i += i < 260 ? 3 : 101) {
                data[i] ^= 0x5A;
                damaged(data);
                data[i] ^= 0x5A;
                damaged(Arrays.copyOf(data, i));
            }
        }
    }

    private static void refused(String message, byte[] data, int maxSize) {
        String found = assertThrows(PdfException.class, () -> Jpx.decode(data, maxSize)).getMessage();
        assertTrue(found.contains(message), found);
    }

    @Test
    void refused() throws Exception {
        refused("larger than 100 bytes", file("rgb-unmixed"), 100);
        byte[] large = file("rgb-unmixed");
        for (int at : new int[] {8, 12, 24, 28}) {
            java.nio.ByteBuffer.wrap(large).putInt(at, 15000);
        }
        refused("too little data for its size", large, 1 << 30);
        byte[] deep = file("rgb-unmixed");
        deep[42] = 0x17;
        refused("more than 16 bits", deep, 1 << 20);
        refused("not a JPEG 2000 image", new byte[0], 1 << 20);
    }

    // -- in PDF files

    private static PdfReader sample() throws Exception {
        return new PdfReader(Files.readAllBytes(TESTDATA.resolve("sample.pdf")));
    }

    /** The samples of a PNG, read by putting it in a PDF. */
    private static byte[] samples(PageImage image) throws Exception {
        assertEquals("png", image.format());
        return sample().decodeStream(Image.fromBytes(image.data()).getXObject());
    }

    @Test
    void imagesDecoded() throws Exception {
        assertTrue(sample().getImages(0).stream().allMatch(image -> image.format().equals("jp2")));
        Map<String, PageImage> images = new TreeMap<>();
        sample().getImages(0, true).forEach(image -> images.put(image.name(), image));
        assertEquals(Set.of("C", "G", "D", "W"), images.keySet());
        assertArrayEquals(raw("rgb"), samples(images.get("C")));
        assertArrayEquals(raw("layers-cut"), samples(images.get("G")));
        assertArrayEquals(raw("deep"), samples(images.get("D")));
        assertEquals("jp2", images.get("W").format());
    }

    @Test
    void redactionBlanksPixels() throws Exception {
        Editor editor = new Editor(sample());
        for (int i = 0; i < 4; i++) {
            editor.page(0).redact(30.5, 30.5 + 100 * i, 19, 9); // pixels 10 to 20 across and 32 to 37 down
        }
        byte[] out = editor.toBytes();
        assertTrue(!new String(out, StandardCharsets.ISO_8859_1).contains("JPXDecode"));
        Map<String, PageImage> images = new TreeMap<>();
        new PdfReader(out).getImages(0).forEach(image -> images.put(image.name(), image));
        // of 16 bits, or with its pixels not where the PDF says: gone
        assertEquals(Set.of("CR1", "GR1"), images.keySet());
        for (String name : images.keySet()) {
            int n = name.equals("CR1") ? 3 : 1;
            byte[] expected = raw(n == 3 ? "rgb" : "layers-cut");
            for (int y = 32; y < 37; y++) {
                Arrays.fill(expected, (61 * y + 10) * n, (61 * y + 20) * n, (byte) 0);
            }
            assertArrayEquals(expected, samples(images.get(name)));
        }
    }
}
