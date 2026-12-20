package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

/** GIF and BMP images. The decoded pixels of each test file are the same in every language. */
class BitmapTest {

    /** The same in the Python and .NET suites; see pixelDigest. */
    static final Map<String, String> PIXELS_SHA256 = new TreeMap<>(Map.ofEntries(
            Map.entry("bgra-v4.bmp", "cc8b05437574b412ee2ecf68c7ccce9106897a6ef173653ff66acc6c76213405"),
            Map.entry("bgrx32.bmp", "0fdbbe19d55829ed9d2ad81a7e3aa84ebec63ccc49b1abe77cb3e6233dc9ff49"),
            Map.entry("interlaced.gif", "270f28d8d1a4b444bd0c3f63aa30fe486bd37ae29706a9647ebb22c3c416cb0a"),
            Map.entry("mono1.bmp", "4950b67a24a6955b4723265fd109a3c8d7956c608b067de90bcbd80a9e8bd2a4"),
            Map.entry("os2-core.bmp", "acdf94d9ad03002b8d4108e9b91cb63bd9b1895ded18673ef13aae1baa4f276a"),
            Map.entry("pal.gif", "2423e9d82262d63ce5d67208e5e66d63c21859c3daf00dbcf9277a7230773a2a"),
            Map.entry("pal4.bmp", "0992a56c83d694fc7e7d00456f1876c04c93627f50fd64faf4e00b161d2daa4a"),
            Map.entry("pal8.bmp", "727f74e885e6e9ee7eb23574b89672d82c771f414552efa29ee2b5ee381205d2"),
            Map.entry("rgb24.bmp", "0fdbbe19d55829ed9d2ad81a7e3aa84ebec63ccc49b1abe77cb3e6233dc9ff49"),
            Map.entry("rgb565.bmp", "bf9817d818a88a5bf2e5edc8a3270b464f309759858d3b9df9b3f692afb2e563"),
            Map.entry("rle4.bmp", "b4969ce91565fbce46f7c161ccb1ad06ed8ece8f81fda09d6b723483a1e3e896"),
            Map.entry("rle8.bmp", "778a389c0b4c64c2f052cd7e82798a40ae64c3255b2315ff384d896c55a3b6ca"),
            Map.entry("topdown24.bmp", "251388b8e86524fdc6c5bad44831b4b25013459d4190820c5ef2ea4ab2249539"),
            Map.entry("transparent.gif", "77ba107504c593699e6b963f7e0e651c83a4f6b73a47eae6b0ae741447a15ebc")));

    /**
     * SHA-256 of the width and height (4 bytes each, big-endian), then "I" and the palette for
     * indexed color or "R" for RGB, the decoded samples, then "A" and the decoded soft mask if there
     * is one, then "M" and the color key if there is one.
     */
    static String pixelDigest(Image image) throws Exception {
        MessageDigest h = MessageDigest.getInstance("SHA-256");
        h.update(ByteBuffer.allocate(8).putInt(image.getWidth()).putInt(image.getHeight()).array());
        PdfDictionary d = image.getXObject().getDictionary();
        if (d.get("ColorSpace") instanceof PdfArray space) {
            h.update((byte) 'I');
            h.update(((PdfString) space.get(3)).getValue());
        } else {
            h.update((byte) 'R');
        }
        h.update(ImageTest.decoded(image.getXObject()));
        if (image.getSMask() != null) {
            h.update((byte) 'A');
            h.update(ImageTest.decoded(image.getSMask()));
        }
        if (d.get("Mask") instanceof PdfArray mask) {
            h.update((byte) 'M');
            for (PdfObject v : mask) {
                h.update((byte) ((PdfInteger) v).getValue());
            }
        }
        return HexFormat.of().formatHex(h.digest());
    }

    static Image load(String name) throws Exception {
        return ImageTest.load(name);
    }

    @Test
    void pixelsAreTheSameInEveryLanguage() throws Exception {
        for (var e : PIXELS_SHA256.entrySet()) {
            assertEquals(e.getValue(), pixelDigest(load(e.getKey())), e.getKey());
        }
    }

    /** The color of pixel (x, y) from the top left, as 0xRRGGBB. */
    static int rgbAt(Image image, int x, int y) {
        byte[] data = ImageTest.decoded(image.getXObject());
        int i = y * image.getWidth() + x;
        if (image.getXObject().getDictionary().get("ColorSpace") instanceof PdfArray space) {
            byte[] palette = ((PdfString) space.get(3)).getValue();
            int index = data[i] & 0xFF;
            return (palette[3 * index] & 0xFF) << 16 | (palette[3 * index + 1] & 0xFF) << 8 | palette[3 * index + 2] & 0xFF;
        }
        return (data[3 * i] & 0xFF) << 16 | (data[3 * i + 1] & 0xFF) << 8 | data[3 * i + 2] & 0xFF;
    }

    @Test
    void imageIoDecodesTheSamePixels() throws Exception {
        for (String name : PIXELS_SHA256.keySet()) {
            byte[] bytes = Files.readAllBytes(ImageTest.TESTDATA.resolve(name));
            BufferedImage reference = ImageIO.read(new ByteArrayInputStream(bytes));
            Image image = Image.fromBytes(bytes);
            assertEquals(reference.getWidth(), image.getWidth(), name);
            assertEquals(reference.getHeight(), image.getHeight(), name);
            // ImageIO scales 5- and 6-bit channels down; we round, so allow one step there.
            int tolerance = name.equals("rgb565.bmp") ? 1 : 0;
            byte[] alpha = image.getSMask() != null ? ImageTest.decoded(image.getSMask()) : null;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int expected = reference.getRGB(x, y);
                    int actual = rgbAt(image, x, y);
                    for (int shift = 0; shift <= 16; shift += 8) {
                        int a = (actual >> shift) & 0xFF;
                        int e = (expected >> shift) & 0xFF;
                        assertTrue(Math.abs(a - e) <= tolerance, name + " at " + x + "," + y);
                    }
                    if (alpha != null) {
                        assertEquals((expected >>> 24) & 0xFF, alpha[y * image.getWidth() + x] & 0xFF, name);
                    }
                }
            }
        }
    }

    @Test
    void pixelsAndTransparency() throws Exception {
        assertEquals(0xE4DE9E, rgbAt(load("rgb24.bmp"), 12, 6)); // (19x, 37y, 23(x + y)), each mod 256
        assertEquals(0x643C12, rgbAt(load("topdown24.bmp"), 2, 3));
        assertEquals(0x31 << 16 | 0x24 << 8 | 0x21, rgbAt(load("rgb565.bmp"), 3, 1)); // (6, 9, 4), rounded
        Image bgra = load("bgra-v4.bmp");
        byte[] alpha = ImageTest.decoded(bgra.getSMask());
        assertEquals(255, alpha[5] & 0xFF);
        assertEquals(80, alpha[6] & 0xFF);
        Image gif = load("transparent.gif");
        assertEquals(PdfArray.of(3, 3), gif.getXObject().getDictionary().get("Mask"));
        assertNull(gif.getSMask());
    }

    static byte[] gif(int width, int height, byte[] lzw, int minSize, byte[] table, int flags) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("GIF89a".getBytes());
        out.writeBytes(ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN).putShort((short) width)
                .putShort((short) height).put((byte) flags).put((byte) 0).put((byte) 0).array());
        out.writeBytes(table);
        out.write(0x2C);
        out.writeBytes(ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0).putShort((short) 0)
                .putShort((short) width).putShort((short) height).put((byte) 0).array());
        out.write(minSize);
        for (int i = 0; i < lzw.length; i += 255) {
            int n = Math.min(255, lzw.length - i);
            out.write(n);
            out.write(lzw, i, n);
        }
        out.write(0);
        out.write(0x3B);
        return out.toByteArray();
    }

    static final byte[] TABLE = {0, 0, 0, (byte) 255, (byte) 255, (byte) 255, (byte) 255, 0, 0, 0, (byte) 255, 0};

    static byte[] gif(int width, int height, byte[] lzw) {
        return gif(width, height, lzw, 2, TABLE, 0x81);
    }

    static byte[] packCodes(int[] codes, int[] sizes) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int bits = 0;
        int nbits = 0;
        for (int i = 0; i < codes.length; i++) {
            bits |= codes[i] << nbits;
            nbits += sizes[i];
            while (nbits >= 8) {
                out.write(bits & 255);
                bits >>>= 8;
                nbits -= 8;
            }
        }
        if (nbits > 0) {
            out.write(bits);
        }
        return out.toByteArray();
    }

    @Test
    void gifLzw() {
        // Clear, 1, 1 (adds 6 = 1 1), 6 (adds 7 = 1 1; codes are now 4 bits), 8 = the code being made, end.
        byte[] lzw = packCodes(new int[] {4, 1, 1, 6, 8, 5}, new int[] {3, 3, 3, 3, 4, 4});
        assertArrayEquals(new byte[] {1, 1, 1, 1, 1, 1, 1}, ImageTest.decoded(Image.fromBytes(gif(7, 1, lzw)).getXObject()));
        byte[] short_ = packCodes(new int[] {4, 2, 2}, new int[] {3, 3, 3});
        assertArrayEquals(new byte[] {2, 2, 0, 0, 0, 0, 0, 0}, ImageTest.decoded(Image.fromBytes(gif(4, 2, short_)).getXObject()));
        byte[] bad = packCodes(new int[] {4, 7}, new int[] {3, 3});
        assertTrue(assertThrows(ImageFormatException.class, () -> Image.fromBytes(gif(4, 1, bad))).getMessage().contains("corrupt"));
    }

    @Test
    void gifDataMustBeAbleToHoldItsPixels() {
        // 4000 x 4000 pixels from 2 bytes: LZW cannot encode that, so the image is refused.
        byte[] tiny = packCodes(new int[] {4, 5}, new int[] {3, 3});
        assertTrue(assertThrows(ImageFormatException.class, () -> Image.fromBytes(gif(4000, 4000, tiny)))
                .getMessage().contains("too short"));
        // Short data is still fine while LZW could have encoded the pixels in it.
        assertArrayEquals(new byte[120 * 120], ImageTest.decoded(Image.fromBytes(gif(120, 120, tiny)).getXObject()));
    }

    private static byte[] bmpHeader(int width, int height, int bits, int compression, int extra) {
        return ByteBuffer.allocate(54 + extra).order(ByteOrder.LITTLE_ENDIAN).put((byte) 'B').put((byte) 'M')
                .putInt(0).putInt(0).putInt(54).putInt(40).putInt(width).putInt(height).putShort((short) 1)
                .putShort((short) bits).putInt(compression).array();
    }

    @Test
    void badImages() {
        Object[][] cases = {
            {"GIF89a\u0001".getBytes(), "truncated"},
            {gif(4, 1, new byte[0], 2, new byte[0], 0), "no color table"},
            {gif(4, 1, new byte[] {0}, 12, TABLE, 0x81), "code size"},
            {gif(0, 1, new byte[] {0}), "no pixels"},
            {gif(16385, 16384, new byte[] {0}), "too large"},
            {bmpHeader(4, 4, 2, 0, 0), "bit depth"},
            {bmpHeader(4, 4, 24, 4, 0), "compression"},
            {bmpHeader(4, 4, 8, 2, 0), "compression"},
            {bmpHeader(0, 4, 24, 0, 0), "no pixels"},
            {bmpHeader(60000, 60000, 24, 0, 0), "too large"},
            {bmpHeader(4, 4, 24, 0, 10), "too short"},
            {bmpHeader(4, 4, 8, 0, 0), "palette"},
        };
        for (Object[] c : cases) {
            ImageFormatException e = assertThrows(ImageFormatException.class, () -> Image.fromBytes((byte[]) c[0]));
            assertTrue(e.getMessage().contains((String) c[1]), e.getMessage() + " / " + c[1]);
        }
    }

    @Test
    void truncatedFilesNeverReadPastTheEnd() throws Exception {
        for (String name : PIXELS_SHA256.keySet()) {
            byte[] data = Files.readAllBytes(ImageTest.TESTDATA.resolve(name));
            for (int cut = 0; cut < data.length; cut += 7) {
                try {
                    Image.fromBytes(java.util.Arrays.copyOf(data, cut));
                } catch (ImageFormatException expected) {
                    // refused, never an index out of bounds
                }
            }
        }
    }

    @Test
    void documents() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage(300, 300);
        String[] names = {"pal.gif", "transparent.gif", "rgb24.bmp", "bgra-v4.bmp", "rle4.bmp"};
        for (int i = 0; i < names.length; i++) {
            page.drawImage(load(names[i]), 10 + 50 * i, 10, 40.0, 40.0);
        }
        PdfReader reader = new PdfReader(doc.toBytes());
        PdfDictionary xobjects = (PdfDictionary) ((PdfDictionary) reader.resolve(reader.getPages().get(0).get("Resources"))).get("XObject");
        assertEquals(5, xobjects.size());
        assertTrue(((PdfStream) reader.resolve(xobjects.get("Im4"))).getDictionary().containsKey("SMask"));
    }
}
