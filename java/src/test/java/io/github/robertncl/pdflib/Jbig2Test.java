package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class Jbig2Test {

    private static final Path TESTDATA = Path.of("..", "testdata", "jbig2");
    private static final int ROW = 7;

    /** All the images, the same in the Python and .NET suites. */
    private static final String IMAGES_SHA256 = "4e4196b17d46039e2413c80d4cc783ad95d0a76c162f961c17e11efe606d8000";

    private static final Map<String, String> SOURCES = Map.of("G", "generic-0", "T", "text-1", "M", "mmr");

    private static List<String> names() throws Exception {
        try (Stream<Path> files = Files.list(TESTDATA)) {
            return files.map(path -> path.getFileName().toString()).filter(name -> name.endsWith(".jb2"))
                    .map(name -> name.substring(0, name.length() - 4)).sorted().toList();
        }
    }

    private static byte[] data(String name) throws Exception {
        return Files.readAllBytes(TESTDATA.resolve(name + ".jb2"));
    }

    private static byte[] globals(String name) throws Exception {
        Path path = TESTDATA.resolve(name + ".globals");
        return Files.exists(path) ? Files.readAllBytes(path) : new byte[0];
    }

    /** The image as PDFium decodes it. */
    private static byte[] raw(String name) throws Exception {
        return Files.readAllBytes(TESTDATA.resolve(name + ".raw"));
    }

    private static byte[] decoded(byte[] data, byte[] shared, int maxSize) {
        return Jbig2.decode(data, new Jbig2.Shared(shared, maxSize), maxSize);
    }

    @Test
    void likePdfium() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String name : names()) {
            byte[] image = decoded(data(name), globals(name), 1 << 20);
            assertArrayEquals(raw(name), image, name);
            assertArrayEquals(new long[] {53, 37}, Jbig2.size(data(name)));
            digest.update(image);
        }
        assertEquals(25, names().size());
        assertEquals(IMAGES_SHA256, HexFormat.of().formatHex(digest.digest()));
    }

    private static void damaged(byte[] data, byte[] shared) {
        try {
            decoded(data, shared, 1 << 16);
        } catch (PdfSyntaxException | PdfUnsupportedException e) {
            // refused
        }
    }

    @Test
    void damage() throws Exception {
        for (String name : names()) {
            byte[] data = data(name);
            byte[] shared = globals(name);
            for (int i = 0; i < data.length; i++) {
                data[i] ^= 0x5A;
                damaged(data, shared);
                data[i] ^= 0x5A;
                damaged(java.util.Arrays.copyOf(data, i), shared);
            }
            for (int i = 0; i < shared.length; i++) {
                shared[i] ^= 0x5A;
                damaged(data, shared);
                shared[i] ^= 0x5A;
            }
        }
    }

    private static void refused(String message, byte[] data, byte[] shared, int maxSize) {
        String found = assertThrows(PdfSyntaxException.class, () -> decoded(data, shared, maxSize)).getMessage();
        assertTrue(found.contains(message), found);
    }

    /** The data with a width and a height at a place in it. */
    private static byte[] sized(byte[] data, int at, int size) {
        java.nio.ByteBuffer.wrap(data).putInt(at, size).putInt(at + 4, size);
        return data;
    }

    @Test
    void refused() throws Exception {
        refused("larger than 100 bytes", data("generic-0"), new byte[0], 100);
        refused("the JBIG2 image is too large", sized(data("generic-0"), 11, 65535), new byte[0], 1 << 30);
        // regions of 16,000 x 16,000 in a few bytes
        refused("data is cut off", sized(data("generic-0"), 41, 16000), new byte[0], 1 << 20);
        refused("the JBIG2 image is too large", sized(data("halftone-mmr"), 59, 16000), globals("halftone-mmr"), 1 << 20);
        refused("has no page", new byte[0], new byte[0], 100);
        refused("a symbol that does not exist", data("text-0"), new byte[0], 1 << 20); // its globals are missing
    }

    /** A segment with the long form of the count of others it refers to, all of them number 1. */
    private static byte[] segment(int number, int kind, byte[] data, int refers) {
        java.nio.ByteBuffer out = java.nio.ByteBuffer.allocate(14 + (refers + 8) / 8 + refers + data.length);
        out.putInt(number).put((byte) kind).putInt(7 << 29 | refers).put(new byte[(refers + 8) / 8]);
        for (int i = 0; i < refers; i++) {
            out.put((byte) 1);
        }
        return out.put((byte) 1).putInt(data.length).put(data).array();
    }

    @Test
    void smallDataCannotAskForMuchMemory() throws Exception {
        // a Huffman table for all numbers, each with a line of its own, in 2 bits
        byte[] table = java.nio.ByteBuffer.allocate(5009).put((byte) 0).putInt(Integer.MIN_VALUE)
                .putInt(Integer.MAX_VALUE).array();
        refused("has a bad Huffman table", new byte[0], segment(0, 53, table, 0), 1 << 20);
        refused("has too many segments", new byte[11 << 17], new byte[0], 1 << 20);
        // 5 symbols, listed 1,048,580 times by a text region
        refused("has too many symbols", segment(9, 6, new byte[23], 209716), globals("text-0"), 1 << 20);
    }

    // -- in PDF files

    @Test
    void sharedSegmentsAreDecodedOnce() throws Exception {
        PdfReader reader = new PdfReader(Files.readAllBytes(TESTDATA.resolve("sample.pdf")));
        PdfReference entry = new PdfReference(9); // the JBIG2Globals of the image T
        Jbig2.Shared found = reader.sharedSegments(entry);
        assertTrue(found != null && reader.sharedSegments(entry) == found);
        ((PdfStream) reader.resolve(entry)).setData(new byte[0]);
        assertTrue(reader.sharedSegments(entry) != found);
        assertTrue(reader.sharedSegments(null) == null);
    }

    private static Map<String, PageImage> images(PdfReader reader) {
        Map<String, PageImage> images = new TreeMap<>();
        reader.getImages(0).forEach(image -> images.put(image.name(), image));
        return images;
    }

    /** The samples of a PNG, read by putting it in a PDF. */
    private static byte[] samples(PageImage image) throws Exception {
        assertEquals("png", image.format());
        PdfReader any = new PdfReader(Files.readAllBytes(TESTDATA.resolve("sample.pdf")));
        return any.decodeStream(Image.fromBytes(image.data()).getXObject());
    }

    @Test
    void imagesComeBackAsPng() throws Exception {
        Map<String, PageImage> images = images(new PdfReader(Files.readAllBytes(TESTDATA.resolve("sample.pdf"))));
        assertEquals(java.util.Set.of("G", "T", "M", "W"), images.keySet());
        for (String name : SOURCES.keySet()) {
            assertEquals("JBIG2Decode", images.get(name).filter());
            assertArrayEquals(raw(SOURCES.get(name)), samples(images.get(name)));
        }
        assertEquals("raw", images.get("W").format());
    }

    @Test
    void redactionBlanksPixels() throws Exception {
        Editor editor = new Editor(new PdfReader(Files.readAllBytes(TESTDATA.resolve("sample.pdf"))));
        for (int i = 0; i < 4; i++) {
            editor.page(0).redact(30.5, 30.5 + 100 * i, 19, 9); // pixels 10 to 20 across and 22 to 27 down
        }
        byte[] out = editor.toBytes();
        assertTrue(!new String(out, java.nio.charset.StandardCharsets.ISO_8859_1).contains("JBIG2Decode"));
        Map<String, PageImage> images = images(new PdfReader(out));
        // W's pixels are not where the PDF says, so it is gone
        assertEquals(java.util.Set.of("GR1", "TR1", "MR1"), images.keySet());
        for (String name : SOURCES.keySet()) {
            byte[] expected = raw(SOURCES.get(name));
            for (int y = 22; y < 27; y++) {
                for (int x = 10; x < 20; x++) {
                    expected[y * ROW + x / 8] &= (byte) ~(0x80 >> x % 8);
                }
            }
            assertArrayEquals(expected, samples(images.get(name + "R1")));
        }
    }
}
