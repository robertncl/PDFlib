package io.github.robertncl.pdflib;

import static io.github.robertncl.pdflib.FiltersTest.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.Test;

class ImageTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** Same as the Python and .NET suites' image document. */
    static final String IMAGE_SAMPLE_SHA256 = "0270d737521fb08b04c49205ddc14f0a10a3a417eb0bf9236f05475be395ca73";

    static Image load(String name) throws Exception {
        return Image.open(TESTDATA.resolve(name));
    }

    static byte[] decoded(PdfStream stream) {
        PdfDictionary d = stream.getDictionary();
        return Filters.decode(stream.getData(), d.get("Filter"), d.get("DecodeParms"));
    }

    @Test
    void jpegIsEmbeddedUnchanged() throws Exception {
        Image image = load("rgb.jpg");
        assertEquals(16, image.getWidth());
        assertEquals(8, image.getHeight());
        PdfDictionary d = image.getXObject().getDictionary();
        assertEquals(new PdfName("DeviceRGB"), d.get("ColorSpace"));
        assertEquals(new PdfName("DCTDecode"), d.get("Filter"));
        assertEquals(new PdfInteger(8), d.get("BitsPerComponent"));
        assertArrayEquals(Files.readAllBytes(TESTDATA.resolve("rgb.jpg")), image.getXObject().getData());
        assertNull(image.getSMask());
        assertEquals(new PdfName("DeviceGray"), load("gray.jpg").getXObject().getDictionary().get("ColorSpace"));
    }

    static byte[] jpegHeader(int components, boolean adobe, int precision) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(bytes(0xFF, 0xD8));
        if (adobe) {
            out.writeBytes(bytes(0xFF, 0xEE, 0, 14));
            out.writeBytes("Adobe".getBytes(StandardCharsets.US_ASCII));
            out.writeBytes(new byte[7]);
        }
        int length = 8 + 3 * components;
        out.writeBytes(bytes(0xFF, 0xC0, 0, length, precision, 0, 2, 0, 3, components));
        out.writeBytes(new byte[3 * components]);
        out.writeBytes(bytes(0xFF, 0xDA));
        return out.toByteArray();
    }

    @Test
    void cmykJpeg() {
        Image image = Image.fromBytes(jpegHeader(4, true, 8));
        assertEquals(new PdfName("DeviceCMYK"), image.getXObject().getDictionary().get("ColorSpace"));
        assertEquals(PdfArray.of(1, 0, 1, 0, 1, 0, 1, 0), image.getXObject().getDictionary().get("Decode"));
        assertFalse(Image.fromBytes(jpegHeader(4, false, 8)).getXObject().getDictionary().containsKey("Decode"));
    }

    @Test
    void badImages() throws Exception {
        assertThrows(ImageFormatException.class, () -> Image.fromBytes("GIF89a".getBytes(StandardCharsets.US_ASCII)));
        assertThrows(ImageFormatException.class, () -> Image.fromBytes(bytes(0xFF, 0xD8, 0xFF, 0xDA)));
        assertThrows(PdfUnsupportedException.class, () -> Image.fromBytes(jpegHeader(3, false, 12)));
        // Flagged as interlaced, but the data is not.
        assertThrows(ImageFormatException.class, () -> load("interlaced-bad.png"));
        byte[] truncated = java.util.Arrays.copyOf(Files.readAllBytes(TESTDATA.resolve("rgb.png")), 40);
        assertThrows(ImageFormatException.class, () -> Image.fromBytes(truncated));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"rgb", "gray2", "rgba16", "gray-alpha", "palette", "tiny"})
    void interlacedPngGivesTheSamePixels(String name) throws Exception {
        // Each adam7-*.png has the pixels of adam7-*-plain.png, in seven passes.
        Image interlaced = load("adam7-" + name + ".png");
        Image plain = load("adam7-" + name + "-plain.png");
        assertEquals(plain.getWidth(), interlaced.getWidth());
        assertEquals(plain.getHeight(), interlaced.getHeight());
        PdfDictionary a = interlaced.getXObject().getDictionary();
        PdfDictionary b = plain.getXObject().getDictionary();
        for (String key : List.of("ColorSpace", "BitsPerComponent", "Mask")) {
            assertEquals(b.get(key), a.get(key));
        }
        assertFalse(a.containsKey("DecodeParms")); // rows put together, then compressed
        assertArrayEquals(decoded(plain.getXObject()), decoded(interlaced.getXObject()));
        assertEquals(plain.getSMask() == null, interlaced.getSMask() == null);
        if (plain.getSMask() != null) {
            assertArrayEquals(decoded(plain.getSMask()), decoded(interlaced.getSMask()));
        }
    }

    @Test
    void pngRgbKeepsItsCompressedData() throws Exception {
        Image image = load("rgb.png");
        assertEquals(3, image.getWidth());
        assertEquals(5, image.getHeight());
        assertEquals(new PdfInteger(15), ((PdfDictionary) image.getXObject().getDictionary().get("DecodeParms")).get("Predictor"));
        assertNull(image.getSMask());
        assertArrayEquals(bytes(255, 0, 0, 0, 255, 0, 0, 0, 255, 10, 20, 30, 40, 50, 60, 70, 80, 90,
                200, 100, 50, 25, 12, 6, 3, 1, 0, 0, 0, 0, 128, 128, 128, 255, 255, 255, 1, 2, 3, 4, 5, 6, 7, 8, 9),
                decoded(image.getXObject()));
    }

    @Test
    void pngGrayAlphaIsSplit() throws Exception {
        Image image = load("gray-alpha.png");
        assertEquals(new PdfName("DeviceGray"), image.getXObject().getDictionary().get("ColorSpace"));
        assertArrayEquals(bytes(0, 128, 255, 64), decoded(image.getXObject()));
        assertArrayEquals(bytes(255, 0, 128, 32), decoded(image.getSMask()));
    }

    @Test
    void pngRgba16IsSplit() throws Exception {
        Image image = load("rgba16.png");
        assertEquals(new PdfInteger(16), image.getXObject().getDictionary().get("BitsPerComponent"));
        assertArrayEquals(bytes(0xFF, 0xFF, 0, 0, 0, 0, 0x12, 0x34, 0x56, 0x78, 0x9A, 0xBC), decoded(image.getXObject()));
        assertArrayEquals(bytes(0x80, 0x00, 0xFF, 0xFF), decoded(image.getSMask()));
        assertEquals(new PdfInteger(16), image.getSMask().getDictionary().get("BitsPerComponent"));
    }

    @Test
    void pngPaletteWithTransparency() throws Exception {
        Image image = load("palette.png");
        PdfDictionary d = image.getXObject().getDictionary();
        assertEquals(PdfArray.of(new PdfName("Indexed"), new PdfName("DeviceRGB"), 3,
                new PdfString(bytes(255, 0, 0, 0, 255, 0, 0, 0, 255, 255, 255, 255))), d.get("ColorSpace"));
        assertEquals(new PdfInteger(2), d.get("BitsPerComponent"));
        assertArrayEquals(bytes(0b00011011, 0b11100100), decoded(image.getXObject()));
        assertArrayEquals(bytes(0, 128, 255, 255, 255, 255, 128, 0), decoded(image.getSMask()));
    }

    @Test
    void pngGrayColorKey() throws Exception {
        Image image = load("gray-trns.png");
        assertNull(image.getSMask());
        assertEquals(PdfArray.of(100, 100), image.getXObject().getDictionary().get("Mask"));
        assertArrayEquals(bytes(0, 100, 200, 100), decoded(image.getXObject()));
    }

    static Document imageDocument() throws Exception {
        Document doc = new Document();
        Image jpeg = load("rgb.jpg");
        Image png = load("rgb.png");
        Page p1 = doc.addPage(612, 792);
        p1.drawImage(jpeg, 72, 600);
        p1.drawImage(png, 72, 400, 150.0, null);
        Page p2 = doc.addPage(612, 792);
        p2.drawImage(jpeg, 100, 100, 320.0, 160.0);
        p2.drawText("Images", 72, 700);
        return doc;
    }

    @Test
    void imageDocumentIsIdenticalAcrossLanguages() throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(imageDocument().toBytes());
        assertEquals(IMAGE_SAMPLE_SHA256, HexFormat.of().formatHex(hash));
    }

    @Test
    void drawImage() throws Exception {
        PdfReader reader = new PdfReader(imageDocument().toBytes());
        List<PdfDictionary> pages = reader.getPages();
        PdfDictionary x1 = (PdfDictionary) ((PdfDictionary) pages.get(0).get("Resources")).get("XObject");
        assertEquals(List.of("Im1", "Im2"), List.copyOf(x1.keySet()));
        PdfDictionary x2 = (PdfDictionary) ((PdfDictionary) pages.get(1).get("Resources")).get("XObject");
        assertEquals(List.of("Im1"), List.copyOf(x2.keySet()));
        assertEquals(x1.get("Im1"), x2.get("Im1"));
        byte[] content = reader.decodeStream((PdfStream) reader.resolve(pages.get(0).get("Contents")));
        assertEquals("q\n16 0 0 8 72 600 cm\n/Im1 Do\nQ\nq\n150 0 0 250 72 400 cm\n/Im2 Do\nQ\n",
                new String(content, StandardCharsets.US_ASCII));
    }

    @Test
    void drawImageHeightOnlyAndErrors() throws Exception {
        Page page = new Document().addPage();
        page.drawImage(load("rgb.jpg"), 0, 0, null, 4.0);
        assertEquals("q\n8 0 0 4 0 0 cm\n/Im1 Do\nQ\n", new String(page.getContent().getData(), StandardCharsets.US_ASCII));
        Image jpeg = load("rgb.jpg");
        assertThrows(IllegalArgumentException.class, () -> page.drawImage(jpeg, 0, 0, -1.0, null));
    }

    /** PDFBox, an independent reader, decodes our images to the source pixels, alpha included. */
    @Test
    void pdfBoxDecodesPixels() throws Exception {
        Document doc = new Document();
        Page page = doc.addPage();
        String[] names = {"rgb.png", "gray-alpha.png", "rgba16.png", "palette.png", "rgb.jpg"};
        for (String name : names) {
            page.drawImage(load(name), 0, 0);
        }
        try (PDDocument pd = Loader.loadPDF(doc.toBytes())) {
            PDResources resources = pd.getPage(0).getResources();
            BufferedImage rgb = ((PDImageXObject) resources.getXObject(COSName.getPDFName("Im1"))).getImage();
            assertEquals(0xFFFF0000, rgb.getRGB(0, 0));
            assertEquals(0xFFC86432, rgb.getRGB(0, 2));
            assertEquals(0xFF070809, rgb.getRGB(2, 4));
            BufferedImage grayAlpha = ((PDImageXObject) resources.getXObject(COSName.getPDFName("Im2"))).getImage();
            assertEquals(0xFF, grayAlpha.getRGB(0, 0) >>> 24);
            assertEquals(0x00, grayAlpha.getRGB(1, 0) >>> 24);
            assertEquals(0x20, grayAlpha.getRGB(1, 1) >>> 24);
            BufferedImage rgba16 = ((PDImageXObject) resources.getXObject(COSName.getPDFName("Im3"))).getImage();
            assertEquals(0x80FF0000, rgba16.getRGB(0, 0));
            BufferedImage palette = ((PDImageXObject) resources.getXObject(COSName.getPDFName("Im4"))).getImage();
            assertEquals(0x00, palette.getRGB(0, 0) >>> 24);
            assertEquals(0x8000FF00, palette.getRGB(1, 0));
            assertEquals(0xFF0000FF, palette.getRGB(2, 0));
            BufferedImage jpeg = ((PDImageXObject) resources.getXObject(COSName.getPDFName("Im5"))).getImage();
            assertEquals(16, jpeg.getWidth());
            assertEquals(0xFE, (jpeg.getRGB(0, 0) >> 16) & 0xFF, 2.0); // red, within JPEG loss
        }
    }

    @Test
    void pngAlphaInflationIsBoundedByItsSize() throws Exception {
        // 2x2 RGBA whose image data inflates to 8 MiB; only the 18 bytes the size needs
        // are inflated and the rest is ignored, as libpng does.
        Image image = load("alpha-bomb.png");
        assertArrayEquals(new byte[12], decoded(image.getXObject()));
        assertArrayEquals(new byte[4], decoded(image.getSMask()));
        assertEquals(18, Filters.inflate(FiltersTest.zlib(new byte[8 << 20]), 18).length);
    }

    @Test
    void pngTooLargeToSplitAlpha() {
        tooLarge(100_000, 100_000, 8, 6);
        tooLarge(1, 5_000_000, 8, 6); // not much data, but too many rows
        tooLarge(20_000, 20_000, 1, 3); // 50 MB, but its alpha has a byte a pixel
    }

    private static void tooLarge(int width, int height, int depth, int kind) {
        byte[] header = java.nio.ByteBuffer.allocate(13).putInt(width).putInt(height)
                .put(new byte[] {(byte) depth, (byte) kind, 0, 0, 0}).array();
        java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream();
        png.writeBytes(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        png.writeBytes(chunk("IHDR", header));
        png.writeBytes(chunk("PLTE", new byte[6]));
        png.writeBytes(chunk("tRNS", new byte[1]));
        png.writeBytes(chunk("IDAT", FiltersTest.zlib(new byte[1])));
        png.writeBytes(chunk("IEND", new byte[0]));
        ImageFormatException e = assertThrows(ImageFormatException.class, () -> Image.fromBytes(png.toByteArray()));
        org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("too large"), e.getMessage());
    }

    private static byte[] chunk(String kind, byte[] data) {
        byte[] type = kind.getBytes(StandardCharsets.US_ASCII);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(type);
        crc.update(data);
        return java.nio.ByteBuffer.allocate(12 + data.length).putInt(data.length).put(type).put(data)
                .putInt((int) crc.getValue()).array();
    }
}
