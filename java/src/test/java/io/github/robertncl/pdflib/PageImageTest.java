package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.zip.Inflater;
import javax.imageio.ImageIO;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.Test;

class PageImageTest {

    static final Path TESTDATA = Path.of("..", "testdata");

    /** The digest of every image's description and decoded pixels; the Python and .NET suites expect the same. */
    static final String IMAGES_SHA256 = "673787cc68afd2a9091cbfb9fa37776c6bcdbd629bcaafb01a7135caf30cb607";

    static List<PageImage> images() throws Exception {
        return new PdfReader(TESTDATA.resolve("images.pdf")).getImages(0);
    }

    /** A PNG's IHDR and PLTE data and its inflated IDAT data, one after another. */
    static byte[] pngParts(byte[] data) throws Exception {
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        int pos = 8;
        while (pos < data.length) {
            int length = java.nio.ByteBuffer.wrap(data, pos, 4).getInt();
            String kind = new String(data, pos + 4, 4, StandardCharsets.US_ASCII);
            if (kind.equals("IHDR") || kind.equals("PLTE")) {
                header.write(data, pos + 8, length);
            } else if (kind.equals("IDAT")) {
                idat.write(data, pos + 8, length);
            }
            pos += 12 + length;
        }
        Inflater inflater = new Inflater();
        inflater.setInput(idat.toByteArray());
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        byte[] buffer = new byte[65536];
        while (!inflater.finished()) {
            raw.write(buffer, 0, inflater.inflate(buffer));
        }
        header.writeBytes(raw.toByteArray());
        return header.toByteArray();
    }

    @Test
    void identicalAcrossLanguages() throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        for (PageImage im : images()) {
            sha.update(String.format(Locale.ROOT, "%s|%d|%d|%d|%s|%s|%s\n", im.name(), im.width(), im.height(),
                    im.bitsPerComponent(),
                    im.colorSpace(), im.filter() == null ? "" : im.filter(), im.format()).getBytes(StandardCharsets.UTF_8));
            sha.update(im.format().equals("png") ? pngParts(im.data()) : im.data());
        }
        assertEquals(IMAGES_SHA256, HexFormat.of().formatHex(sha.digest()));
    }

    @Test
    void namesAndFormats() throws Exception {
        List<PageImage> found = images();
        assertEquals(List.of("Im1", "Im2", "Im3", "Im4", "Im5", "Im17", "Im6", "Im7", "Im8", "Im9", "Im10", "Im11",
                "Im12", "Im14", "Im15", "Im16", "Fm1/Im13"), found.stream().map(PageImage::name).toList());
        PageImage jpeg = found.get(6);
        assertEquals("jpg", jpeg.format());
        assertArrayEquals(Files.readAllBytes(TESTDATA.resolve("rgb.jpg")), jpeg.data());
        assertEquals("raw", found.get(13).format());
    }

    @Test
    void pixelsMatchPdfbox() throws Exception {
        // PDFBox decodes the images itself (its own CCITT decoder included); every gray, RGB and
        // indexed image here must give the same colors. CMYK and masks are left out: PDFBox
        // color-manages CMYK and draws masks with transparency. Im16 too: its Decode array
        // [0.25 0.75] makes sample 0 a quarter gray, which PDFBox draws black.
        try (PDDocument pdf = Loader.loadPDF(TESTDATA.resolve("images.pdf").toFile())) {
            PDResources resources = pdf.getPage(0).getResources();
            int compared = 0;
            for (PageImage im : images()) {
                if (!im.format().equals("png") || im.colorSpace().equals("DeviceCMYK")
                        || im.colorSpace().equals("ImageMask") || im.name().equals("Im16")) {
                    continue;
                }
                String[] path = im.name().split("/");
                PDResources r = resources;
                if (path.length == 2) {
                    r = ((PDFormXObject) resources.getXObject(COSName.getPDFName(path[0]))).getResources();
                }
                BufferedImage theirs = ((PDImageXObject) r.getXObject(COSName.getPDFName(path[path.length - 1])))
                        .getImage();
                BufferedImage ours = ImageIO.read(new ByteArrayInputStream(im.data()));
                assertEquals(theirs.getWidth(), ours.getWidth(), im.name());
                assertEquals(theirs.getHeight(), ours.getHeight(), im.name());
                for (int y = 0; y < ours.getHeight(); y++) {
                    for (int x = 0; x < ours.getWidth(); x++) {
                        // ImageIO reads an 8-bit gray PNG as linear gray, which getRGB would gamma-convert.
                        int a = ours.getType() == BufferedImage.TYPE_BYTE_GRAY
                                ? ours.getRaster().getSample(x, y, 0) * 0x010101 : ours.getRGB(x, y) & 0xFFFFFF;
                        int b = theirs.getRGB(x, y) & 0xFFFFFF;
                        if (im.bitsPerComponent() == 16) {
                            assertTrue(Math.abs((a >> 16) - (b >> 16)) <= 1, im.name()); // rounding to 8 bits
                        } else {
                            assertEquals(b, a, im.name() + " at " + x + "," + y);
                        }
                    }
                }
                compared++;
            }
            assertEquals(12, compared);
        }
    }

    @Test
    void writtenImagesComeBack() throws Exception {
        Document doc = new Document();
        doc.addPage().drawImage(Image.open(TESTDATA.resolve("gray.jpg")), 72, 600, 100.0, 50.0);
        List<PageImage> found = new PdfReader(doc.toBytes()).getImages(0);
        assertEquals("jpg", found.get(0).format());
        assertArrayEquals(Files.readAllBytes(TESTDATA.resolve("gray.jpg")), found.get(0).data());
    }

    @Test
    void sharedColorTable() {
        PdfWriter writer = new PdfWriter();
        PdfReference table = writer.add(new PdfStream(new byte[] {0, 0, 0, (byte) 255, (byte) 255, (byte) 255}));
        PdfArray space = PdfArray.of(new PdfName("Indexed"), new PdfName("DeviceRGB"), 1, table);
        PdfDictionary xobjects = new PdfDictionary();
        for (int i = 0; i < 20; i++) {
            xobjects.put("Im" + i, writer.add(new PdfStream(new byte[] {(byte) 0x80}, new PdfDictionary()
                    .put("Type", new PdfName("XObject")).put("Subtype", new PdfName("Image")).put("Width", 1)
                    .put("Height", 1).put("BitsPerComponent", 1).put("ColorSpace", space))));
        }
        PdfReference pages = writer.reserve();
        PdfReference page = writer.add(new PdfDictionary().put("Type", new PdfName("Page")).put("Parent", pages)
                .put("MediaBox", PdfArray.of(0, 0, 1, 1)).put("Resources", new PdfDictionary().put("XObject", xobjects)));
        writer.set(pages, new PdfDictionary().put("Type", new PdfName("Pages")).put("Kids", PdfArray.of(page))
                .put("Count", 1));
        PdfReader reader = new PdfReader(writer.toBytes(writer.add(new PdfDictionary().put("Type", new PdfName("Catalog"))
                .put("Pages", pages)), null));
        List<PageImage> found = reader.getImages(0);
        assertEquals(20, found.size());
        for (PageImage image : found) {
            assertEquals("png", image.format());
        }
    }

    @Test
    void ccittWithAsManyColumnsAsThereCanBe() {
        org.junit.jupiter.api.Assertions.assertThrows(PdfSyntaxException.class, () -> Ccitt.decode(new byte[1], 0,
                false, false, Integer.MAX_VALUE, 2, true, false, 1 << 28));
    }
}
