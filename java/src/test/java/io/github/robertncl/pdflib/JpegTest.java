package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class JpegTest {

    private static final Path TESTDATA = Path.of("..", "testdata", "jpeg");
    private static final List<String> NAMES = List.of("cmyk", "gray", "gray-progressive", "rgb", "ycc-420-progressive",
            "ycc-420-restarts", "ycc-422", "ycc-444", "ycck");

    /** All the samples, the same in the Python and .NET suites. */
    private static final String SAMPLES_SHA256 = "7bb0cf77c1f6cd81131e1b17abd46dd37f0a7b64ed0f2e4838f3333747e009ed";

    private static byte[] jpeg(String name) throws Exception {
        return Files.readAllBytes(TESTDATA.resolve(name + ".jpg"));
    }

    private static byte[] samples(String name) throws Exception {
        return Filters.decode(jpeg(name), new PdfName("DCTDecode"), null);
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String name : NAMES) {
            digest.update(samples(name));
        }
        assertEquals(SAMPLES_SHA256, HexFormat.of().formatHex(digest.digest()));
    }

    @Test
    void likeLibjpeg() throws Exception {
        for (String name : NAMES) {
            byte[] decoded = samples(name);
            byte[] reference = Files.readAllBytes(TESTDATA.resolve(name + ".raw"));
            assertEquals(reference.length, decoded.length);
            for (int i = 0; i < decoded.length; i++) {
                assertTrue(Math.abs((decoded[i] & 0xFF) - (reference[i] & 0xFF)) <= 3, name);
            }
        }
    }

    @Test
    void damage() throws Exception {
        for (String name : NAMES) {
            byte[] data = jpeg(name);
            for (int i = 2; i < data.length; i += 5) {
                byte[] damaged = data.clone();
                damaged[i] ^= 0x5A;
                try {
                    Jpeg.decode(damaged, null, 1 << 20);
                } catch (PdfSyntaxException | PdfUnsupportedException e) {
                    // refused
                }
            }
        }
        byte[] gray = jpeg("gray");
        assertTrue(assertThrows(PdfSyntaxException.class, () -> Jpeg.decode(gray, null, 100)).getMessage()
                .contains("larger than 100 bytes"));
        byte[] large = gray.clone();
        int frame = new String(gray, java.nio.charset.StandardCharsets.ISO_8859_1).indexOf("\u00ff\u00c0");
        large[frame + 5] = large[frame + 7] = 0x3a;
        assertTrue(assertThrows(PdfSyntaxException.class, () -> Jpeg.decode(large, null, 1 << 28)).getMessage()
                .contains("too little data for its size"));
    }

    // -- in PDF files

    private static byte[] page(String name, boolean wrongSize) throws Exception {
        Document doc = new Document();
        Image image = Image.fromBytes(jpeg(name));
        if (wrongSize) { // the same number of samples, but in rows of another length
            image.getXObject().getDictionary().put("Width", 35).put("Height", 45);
        }
        doc.addPage(300, 300).drawImage(image, 10, 10, 90.0, 70.0); // 2 points a pixel
        return doc.toBytes();
    }

    private static byte[] redacted(byte[] data) {
        Editor editor = new Editor(new PdfReader(data));
        editor.page(0).redact(30, 30, 20, 10); // pixels 10 to 20 across and 20 to 25 down
        return editor.toBytes();
    }

    @Test
    void imagesDecoded() throws Exception {
        PdfReader reader = new PdfReader(page("ycc-444", false));
        assertEquals("jpg", reader.getImages(0).get(0).format());
        PageImage image = reader.getImages(0, true).get(0);
        assertEquals("png", image.format());
        BufferedImage png = ImageIO.read(new ByteArrayInputStream(image.data()));
        ByteArrayOutputStream pixels = new ByteArrayOutputStream();
        for (int y = 0; y < png.getHeight(); y++) {
            for (int x = 0; x < png.getWidth(); x++) {
                int rgb = png.getRGB(x, y);
                pixels.write(rgb >> 16);
                pixels.write(rgb >> 8);
                pixels.write(rgb);
            }
        }
        assertArrayEquals(samples("ycc-444"), pixels.toByteArray());
        assertEquals("jpg", new PdfReader(page("ycc-444", true)).getImages(0, true).get(0).format());
    }

    @Test
    void redaction() throws Exception {
        PdfReader reader = new PdfReader(redacted(page("ycc-420-progressive", false)));
        PageImage image = reader.getImages(0).get(0);
        assertEquals("FlateDecode", image.filter());
        BufferedImage png = ImageIO.read(new ByteArrayInputStream(image.data()));
        byte[] expected = samples("ycc-420-progressive");
        for (int y = 20; y < 25; y++) {
            Arrays.fill(expected, (45 * y + 10) * 3, (45 * y + 20) * 3, (byte) 0);
        }
        for (int i = 0; i < 45 * 35; i++) {
            int rgb = (expected[3 * i] & 0xFF) << 16 | (expected[3 * i + 1] & 0xFF) << 8 | expected[3 * i + 2] & 0xFF;
            assertEquals(rgb, png.getRGB(i % 45, i / 45) & 0xFFFFFF);
        }
        // One of another size than the PDF says is removed: its pixels are not where the PDF says.
        assertEquals(List.of(), new PdfReader(redacted(page("ycc-444", true))).getImages(0));
    }
}
