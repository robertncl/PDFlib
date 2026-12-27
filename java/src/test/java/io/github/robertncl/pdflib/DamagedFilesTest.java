package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.robertncl.pdflib.SharedObjectsTest.Pdf;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.Adler32;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/**
 * Damaged data is read as far as it goes, and as far in Java as in Python and .NET; and what a file only claims to
 * hold does not cost as if it did.
 */
class DamagedFilesTest {

    private static final Path DATA = Path.of("..", "testdata");

    /** The digest of the images of every kind below, decoded; the Python and .NET suites expect the same. */
    private static final String CONVERSIONS_SHA256 = "733dd38a15f7831eb2174873796c1f375ccbc604954a0b4b29d78d4e0a74fa4a";

    private static byte[] b(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] joined(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Arrays.stream(parts).forEach(out::writeBytes);
        return out.toByteArray();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static byte[] inflate(byte[] data) {
        return Filters.decode(data, new PdfName("FlateDecode"), null);
    }

    /** zlib data of blocks that are not compressed, which is the same for every zlib. */
    private static byte[] stored(byte[]... blocks) {
        ByteBuffer out = ByteBuffer.allocate(20_000).order(ByteOrder.LITTLE_ENDIAN).put((byte) 0x78).put((byte) 1);
        Adler32 sum = new Adler32();
        for (int i = 0; i < blocks.length; i++) {
            out.put((byte) (i == blocks.length - 1 ? 1 : 0)).putShort((short) blocks[i].length)
                    .putShort((short) ~blocks[i].length).put(blocks[i]);
            sum.update(blocks[i]);
        }
        out.order(ByteOrder.BIG_ENDIAN).putInt((int) sum.getValue());
        return Arrays.copyOf(out.array(), out.position());
    }

    private static byte[] changed(byte[] data, int at, int bits) {
        byte[] out = data.clone();
        out[at] ^= (byte) bits;
        return out;
    }

    @Test
    void flateDataIsReadUpToTheDamage() {
        byte[] first = new byte[10_000];
        for (int i = 0; i < first.length; i++) {
            first[i] = (byte) (i % 251);
        }
        byte[] whole = joined(first, b("more"));
        byte[] data = stored(first, b("more"));
        assertArrayEquals(whole, inflate(data));
        assertArrayEquals(whole, inflate(joined(data, b("\r\n"))));
        assertArrayEquals(whole, inflate(changed(data, data.length - 1, 1))); // a wrong checksum
        assertArrayEquals(whole, inflate(Arrays.copyOf(data, data.length - 3)));
        assertArrayEquals(joined(first, b("mo")), inflate(Arrays.copyOf(data, data.length - 6)));
        assertArrayEquals(first, inflate(changed(data, data.length - 10, 1))); // a wrong length of the second block
        // The same with compressed text, in which a changed bit shows at once.
        data = HexFormat.of().parseHex("78da55cf310e80300805d0dd5330ea06b4c5f61e3d820e1ae3fd471370f8ac2f1f3e3031cd83d6e7"
                + "7a4fe28de6bd0892382952752a48c3a9a641736b68dadc0cad446e4f0db1afa359d40eb41ed709a762fedfc87f68643fb8e83aa7");
        String text = IntStream.range(0, 12).mapToObj(i -> i + " 0 Td (line " + i * i + ") Tj\n").collect(Collectors.joining());
        assertArrayEquals(b(text), inflate(data));
        assertArrayEquals(b(text.substring(0, 150)), inflate(changed(data, 69, 0x40)));
    }

    @Test
    void flateDataThatIsDamagedFromTheStart() {
        for (byte[] data : List.of(changed(stored(b("abc")), 0, 1), changed(stored(b("abc")), 4, 1),
                new byte[] {0x78, (byte) 0x9C, -1, -1}, b("no zlib data"))) {
            PdfSyntaxException e = assertThrows(PdfSyntaxException.class, () -> inflate(data));
            assertTrue(e.getMessage().contains("corrupt FlateDecode data"), e.getMessage());
        }
        assertEquals(0, inflate(new byte[0]).length);
        assertEquals(0, inflate(new byte[] {0x78}).length);
    }

    /** A PNG with its compressed data changed. */
    private static Image image(UnaryOperator<byte[]> change) throws Exception {
        ByteBuffer source = ByteBuffer.wrap(Files.readAllBytes(DATA.resolve("adam7-rgb.png")));
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        png.write(source.array(), 0, 8);
        source.position(8);
        while (source.hasRemaining()) {
            byte[] body = new byte[source.getInt()];
            byte[] kind = new byte[4];
            source.get(kind).get(body).getInt();
            body = Arrays.equals(kind, b("IDAT")) ? change.apply(body) : body;
            CRC32 crc = new CRC32();
            crc.update(joined(kind, body));
            png.writeBytes(ByteBuffer.allocate(body.length + 12).putInt(body.length).put(kind).put(body)
                    .putInt((int) crc.getValue()).array());
        }
        return Image.fromBytes(png.toByteArray());
    }

    @Test
    void pngDataWithAWrongChecksum() throws Exception {
        byte[] whole = inflate(image(data -> data).getXObject().getData());
        // All pixels are there.
        assertArrayEquals(whole, inflate(image(data -> changed(data, data.length - 1, 1)).getXObject().getData()));
        assertThrows(ImageFormatException.class, () -> image(data -> Arrays.copyOf(data, data.length / 2)));
        assertThrows(ImageFormatException.class, () -> image(data -> changed(data, 2, ~data[2])));
    }

    private static String picture(String space, int width, int height, int bits, String decode, String data) {
        if (data == null) {
            int components = space.equals("/DeviceRGB") ? 3 : space.equals("/DeviceCMYK") ? 4 : 1;
            data = IntStream.range(0, (width * components * bits + 7) / 8 * height)
                    .mapToObj(i -> String.valueOf((char) ((i * i + 41 * i) % 251))).collect(Collectors.joining());
        }
        return "<</Type/XObject/Subtype/Image/Width " + width + "/Height " + height + "/BitsPerComponent " + bits
                + "/ColorSpace" + space + decode + "/Length " + data.length() + ">>stream\n" + data + "\nendstream";
    }

    private static List<PageImage> images(List<String> pictures) {
        Pdf pdf = new Pdf().put(5001, pictures.size(), pictures::get);
        pdf.page = "/Resources<</XObject<<" + IntStream.range(0, pictures.size())
                .mapToObj(i -> "/Im" + i + " " + (5001 + i) + " 0 R").collect(Collectors.joining()) + ">>>>";
        return pdf.open().getImages(0);
    }

    @Test
    void imagesOfEveryKindAsPng() throws Exception {
        String colors = IntStream.range(0, 200).mapToObj(i -> "%02X".formatted((37 * i + 11) % 256))
                .collect(Collectors.joining());
        List<String> pictures = new ArrayList<>();
        for (int bits : new int[] {1, 2, 4, 8, 16}) {
            for (String space : List.of("/DeviceGray", "/DeviceRGB", "/DeviceCMYK", "[/Indexed/DeviceCMYK 40<" + colors + ">]")) {
                int n = space.equals("/DeviceRGB") ? 3 : space.equals("/DeviceCMYK") ? 4 : 1;
                for (String range : List.of("", "1 0 ", "0.25 0.75 ", "1 -0.5 ")) {
                    pictures.add(picture(space, 13, 3, bits, range.isEmpty() ? "" : "/Decode[" + range.repeat(n) + "]", null));
                }
            }
        }
        List<PageImage> found = images(pictures);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (int i = 0; i < 80; i++) {
            assertEquals(i < 76 ? "png" : "raw", found.get(i).format()); // no 16-bit indexes
            all.writeBytes(i < 76 ? PageImageTest.pngParts(found.get(i).data()) : found.get(i).data());
        }
        assertEquals(CONVERSIONS_SHA256, sha256(all.toByteArray()));
    }

    @Test
    void aColorTableWithTooHighAnEnd() throws Exception {
        PageImage image = images(List.of(picture("[/Indexed/DeviceGray " + Long.MAX_VALUE + "<102030>]", 4, 1, 2, "",
                "\u001B"))).get(0);
        assertEquals("00000004" + "00000001" + "0203000000" + "101010202020303030000000" + "001b",
                HexFormat.of().formatHex(PageImageTest.pngParts(image.data())));
    }

    @Test
    void imagesThatClaimToBeHuge() {
        List<PageImage> found = images(List.of(
                picture("/DeviceGray", 9, 100_000_000, 1, "", "abcd"), // rows of 2 bytes
                picture("/DeviceRGB", 30_000, 3000, 1, "", "abcd"), // 32 MiB, but 258 MiB with 8 bits
                picture("/DeviceGray", 100_000, 3000, 1, "/Decode[0 0.5]", "abcd"), // so is this
                picture("/DeviceGray", Integer.MAX_VALUE, Integer.MAX_VALUE, 16, "", "abcd")));
        assertEquals(4, found.size());
        for (PageImage image : found) {
            assertEquals("raw", image.format());
            assertArrayEquals(b("abcd"), image.data());
        }
    }

    @Test
    void savingAFileWithADamagedHeader() {
        byte[] data = new Pdf().bytes();
        System.arraycopy(b("\u00B1\u00FF7"), 0, data, 5, 3);
        Editor editor = new Editor(new PdfReader(data));
        editor.page(0).drawLine(0, 0, 9, 9, 1, Paint.rgb(0, 0, 0));
        assertArrayEquals(b("%PDF-1.7\n%"), Arrays.copyOf(editor.toBytes(false), 10));
        assertArrayEquals(data, Arrays.copyOf(editor.toBytes(true), data.length));
    }

    @Test
    void damagedJpeg2000Data() throws Exception {
        // A changed byte makes the register of the arithmetic decoder overflow.
        byte[] data = Files.readAllBytes(DATA.resolve("jpeg2000").resolve("bypass-lossy.jp2"));
        data[4735] = -1;
        assertEquals("a569d350d853114d7b570881bc01f8d3e609d5ffd9a68ae1751e5358586887b4",
                sha256(Filters.decode(data, new PdfName("JPXDecode"), null)));
    }

    /** The cases of testdata/damaged-files.txt, which says how they are written. */
    @Test
    void damagedFiles() throws Exception {
        String name = null;
        StringBuilder data = new StringBuilder();
        List<String> pages = new ArrayList<>();
        List<String> objects = new ArrayList<>();
        int count = 0;
        List<String> lines = new ArrayList<>(Files.readAllLines(DATA.resolve("damaged-files.txt")));
        lines.add("= end");
        for (String line : lines) {
            String[] parts = line.split(" ", 2);
            String rest = parts.length > 1 ? parts[1] : "";
            if (parts[0].equals("=")) {
                if (name != null) {
                    damagedFile(name, data.toString(), objects, pages);
                    count++;
                }
                name = rest;
                data.setLength(0);
                pages.clear();
                objects.clear();
            } else if (name != null && parts[0].equals("|")) {
                data.append(BYTE.matcher(rest).replaceAll(found -> Character.toString(Integer.parseInt(found.group(1), 16))))
                        .append('\n');
            } else if (name != null && parts[0].equals("?")) {
                objects.add(rest);
            } else if (name != null && parts[0].equals(">")) {
                pages.add(rest);
            }
        }
        assertTrue(count > 10);
    }

    private static final Pattern BYTE = Pattern.compile("\\\\u([0-9A-F]{4})");

    private static void damagedFile(String name, String data, List<String> objects, List<String> pages) {
        PdfReader reader = new PdfReader(b(data));
        assertEquals(pages, IntStream.range(0, reader.getPages().size()).mapToObj(reader::extractText).toList(), name);
        for (String object : objects) {
            int number = Integer.parseInt(object.substring(0, object.indexOf(' ')));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            reader.get(number).writeTo(out);
            assertEquals(object, number + " " + out.toString(StandardCharsets.ISO_8859_1), name);
        }
        assertTrue(reader.isRepaired());
        PdfReader saved = new PdfReader(new Editor(reader).toBytes());
        assertEquals(pages, IntStream.range(0, saved.getPages().size()).mapToObj(saved::extractText).toList(), name);
        assertFalse(saved.isRepaired() && !pages.isEmpty(), name);
    }

    @Test
    void aFileWithoutAHeader() {
        assertEquals("1.7", new PdfReader(b("1 0 obj<</Type/Catalog/Pages<<>>>>endobj")).getVersion());
        for (String data : new String[] {"", "no PDF", "1 0 object", " ".repeat(1025) + "%PDF-1.7"}) {
            PdfSyntaxException error = assertThrows(PdfSyntaxException.class, () -> new PdfReader(b(data)));
            assertTrue(error.getMessage().contains("not a PDF file"), error.getMessage());
        }
    }
}
