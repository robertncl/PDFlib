package io.github.robertncl.pdflib;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.color.PDColorSpace;
import org.apache.pdfbox.pdmodel.graphics.color.PDLab;
import org.apache.pdfbox.pdmodel.graphics.color.PDSeparation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Spot, Lab and ICC colors (ISO 32000-1, 8.6). */
class ColorSpaceTest {

    /** An ICC profile that is a header (ICC.1:2010, 7.2) and an empty table of tags. */
    private static byte[] profile(String space, int version, String kind) {
        byte[] data = new byte[132];
        data[3] = (byte) 132;
        data[8] = (byte) version;
        System.arraycopy((kind + space + "XYZ ").getBytes(StandardCharsets.ISO_8859_1), 0, data, 12, 12);
        System.arraycopy("acsp".getBytes(StandardCharsets.ISO_8859_1), 0, data, 36, 4);
        return data;
    }

    private static byte[] profile() {
        return profile("RGB ", 2, "mntr");
    }

    private static List<Gradient.Stop> stops(Paint from, Paint to) {
        return List.of(new Gradient.Stop(0, from), new Gradient.Stop(1, to));
    }

    private static byte[] sample() {
        Document doc = new Document();
        SpotColor red = new SpotColor("PANTONE 185 C", Paint.cmyk(0, 0.91, 0.76, 0));
        LabColors lab = new LabColors();
        IccProfile icc = new IccProfile(profile());
        SpotColor green = new SpotColor("Lab ink", lab.color(60, -60, 40));
        SpotColor blue = new SpotColor("Icc ink", icc.color(0.2, 0.4, 1));
        Page page = doc.addPage();
        page.drawText("Sale", 72, 700, "Helvetica", 20, red.tint(1));
        page.drawRect(72, 600, 200, 50, lab.color(20, 60, -60), green.tint(0.5), 2);
        page.drawLine(72, 590, 272, 590, 1, blue.tint(0.25));
        page.drawRect(72, 500, 200, 50, 0, new ShapeStyle().stroke(null)
                .fillPattern(new LinearGradient(72, 0, 272, 0, stops(red.tint(0), red.tint(1)))));
        page.fillGradient(new Shape().rect(72, 440, 200, 50),
                new LinearGradient(72, 0, 272, 0, stops(lab.color(60, 80, 60), lab.color(60, -80, 60))));
        TilingPattern tiles = new TilingPattern(20, 20).fill(new Shape().rect(0, 0, 10, 10), red.tint(1))
                .stroke(new Shape().rect(12, 12, 6, 6), icc.color(0, 0, 1), 2);
        page.drawRect(72, 380, 200, 50, 0, new ShapeStyle().stroke(null).fillPattern(tiles));
        page = doc.addPage();
        page.drawRect(72, 600, 200, 50, red.tint(0.3), icc.color(1, 0.5, 0), 1);
        page.drawRect(72, 500, 200, 50, null, new SpotColor("Varnish", Paint.gray(0.9)).tint(1), 1);
        return doc.toBytes();
    }

    private static byte[] edited() {
        Editor editor = new Editor(new PdfReader(sample()));
        SpotColor red = new SpotColor("PANTONE 185 C", Paint.cmyk(0, 0.91, 0.76, 0));
        for (int index = 0; index < 2; index++) {
            editor.page(index).drawText("Sold", 300, 700, "Helvetica", 20, red.tint(0.5));
        }
        editor.page(0).getUnder().drawRect(290, 690, 80, 30, null, new LabColors().color(90, 0, 20), 1);
        return editor.toBytes();
    }

    // The same documents in the Python and .NET suites.
    @Test
    void sameInEveryLanguage() throws Exception {
        assertEquals("cfa57d30b8f737f8ebb2625c8a641bcd243302385ec1736d043a76c304a82ea2", SignatureTest.sha256(sample()));
        assertEquals("1f807b129aa66561d1effdb65710a53db7b796775087b560298a6caf7e98295a", SignatureTest.sha256(edited()));
    }

    @Test
    void otherReadersFindTheColors() throws Exception {
        try (PDDocument document = Loader.loadPDF(sample())) {
            var resources = document.getPage(0).getResources();
            PDSeparation red = assertInstanceOf(PDSeparation.class, resources.getColorSpace(COSName.getPDFName("CS1")));
            assertEquals("PANTONE 185 C", red.getColorantName());
            assertEquals("DeviceCMYK", red.getAlternateColorSpace().getName());
            float[] white = red.toRGB(new float[] {0});
            assertTrue(white[0] > 0.99 && white[1] > 0.99 && white[2] > 0.99, Arrays.toString(white));
            PDColorSpace lab = resources.getColorSpace(COSName.getPDFName("CS2"));
            float[] color = assertInstanceOf(PDLab.class, lab).toRGB(new float[] {60, 80, 60});
            assertTrue(color[0] > 0.9 && color[1] < 0.3 && color[2] < 0.3, Arrays.toString(color)); // red
            PDSeparation green = assertInstanceOf(PDSeparation.class, resources.getColorSpace(COSName.getPDFName("CS3")));
            assertEquals("Lab", green.getAlternateColorSpace().getName());
        }
    }

    private static void pdfa(Paint... fills) {
        Document doc = new Document();
        doc.setPdfA("2B");
        Page page = doc.addPage();
        for (Paint fill : fills) {
            page.drawRect(72, 600, 50, 50, null, fill, 1);
        }
        doc.toBytes();
    }

    private static void refused(String message, Executable make) {
        String found = assertThrows(IllegalArgumentException.class, make, message).getMessage();
        assertTrue(found.contains(message), found);
    }

    @Test
    void pdfaRules() {
        // Lab and ICC colors, CMYK ones too, need no output intent of their own.
        pdfa(new LabColors().color(50, 10, 10), new IccProfile(profile("CMYK", 4, "prtr")).color(0, 1, 1, 0), Paint.gray(0.5));
        SpotColor red = new SpotColor("Red", new Color(1, 0, 0));
        pdfa(red.tint(1), new SpotColor("Red", Paint.rgb(1, 0, 0)).tint(0.5));
        assertThrows(RuntimeException.class, () -> pdfa(new SpotColor("Red", Paint.cmyk(0, 1, 1, 0)).tint(1)));
        refused("one look for the spot color 'Red'", () -> pdfa(red.tint(1), new SpotColor("Red", Paint.rgb(0.9, 0, 0)).tint(1)));
    }

    @Test
    void whatIsRefused() {
        SpotColor ink = new SpotColor("Red", Paint.gray(0));
        Map<String, Executable> cases = new LinkedHashMap<>();
        cases.put("name of its ink", () -> new SpotColor("a\0b", Paint.gray(0)));
        cases.put("never shows", () -> new SpotColor("None", Paint.gray(0)));
        cases.put("another spot color", () -> new SpotColor("Blue", ink.tint(1)));
        cases.put("a tint is a number from 0 to 1", () -> ink.tint(Double.NaN));
        cases.put("white point", () -> new LabColors(0, 1));
        cases.put("a lightness from 0 to 100", () -> new LabColors().color(50, 0, -129));
        cases.put("not an ICC profile", () -> new IccProfile(new byte[200]));
        cases.put("cut short", () -> new IccProfile(Arrays.copyOf(profile(), 131)));
        cases.put("up to version 4", () -> new IccProfile(profile("RGB ", 5, "mntr")));
        cases.put("not for a device", () -> new IccProfile(profile("RGB ", 2, "link")));
        cases.put("not for gray, RGB or CMYK", () -> new IccProfile(profile("Lab ", 2, "mntr")));
        cases.put("3 numbers", () -> new IccProfile(profile()).color(1, 1));
        cases.put("one color space", () -> new LinearGradient(0, 0, 9, 9, stops(ink.tint(1), Paint.gray(1))));
        cases.put("gray", () -> new Document().addPage().softMask(new LinearGradient(0, 0, 9, 9, stops(ink.tint(1), ink.tint(0)))));
        cases.put("setFillColor", () -> new ContentBuilder().setPaint(ink.tint(1), false));
        cases.forEach(ColorSpaceTest::refused);
        assertArrayEquals(new double[] {0.5}, new IccProfile(profile("GRAY", 2, "mntr")).color(0.5).components());
    }
}
