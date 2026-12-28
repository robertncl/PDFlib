package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/**
 * Colors of the device or the standard space that an ICC profile describes (ISO 32000-1:2008,
 * 8.6.5.5). The profile is embedded in the document. Profiles for gray, RGB and CMYK are supported,
 * up to version 4.
 */
public final class IccProfile extends ColorSpace {

    private static final Map<String, Integer> SPACES = Map.of("GRAY", 1, "RGB ", 3, "CMYK", 4);
    // What 8.6.5.5 allows: input, display, output, color space.
    private static final Set<String> CLASSES = Set.of("scnr", "mntr", "prtr", "spac");

    private final byte[] data;
    private final int components;

    /** The profile in {@code data}, as in an {@code .icc} or {@code .icm} file. */
    public IccProfile(byte[] data) {
        // The header (ICC.1:2010, 7.2): the size of the profile, its version, class, color space and signature.
        if (data.length < 128 || !text(data, 36).equals("acsp")) {
            throw new IllegalArgumentException("not an ICC profile");
        }
        long size = (data[0] & 255L) << 24 | (data[1] & 255) << 16 | (data[2] & 255) << 8 | data[3] & 255;
        if (size < 128 || size > data.length) {
            throw new IllegalArgumentException("the ICC profile is cut short: it has " + data.length + " of " + size + " bytes");
        }
        if ((data[8] & 255) > 4) {
            throw new IllegalArgumentException("PDF supports ICC profiles up to version 4, not " + (data[8] & 255));
        }
        if (!CLASSES.contains(text(data, 12))) {
            throw new IllegalArgumentException("the ICC profile is not for a device or a color space");
        }
        if (!SPACES.containsKey(text(data, 16))) {
            throw new IllegalArgumentException("the ICC profile is not for gray, RGB or CMYK");
        }
        this.data = Arrays.copyOf(data, (int) size);
        components = SPACES.get(text(data, 16));
    }

    /** The profile in a file. */
    public static IccProfile open(Path path) throws IOException {
        return new IccProfile(Files.readAllBytes(path));
    }

    private static String text(byte[] data, int at) {
        return new String(data, at, 4, StandardCharsets.ISO_8859_1);
    }

    /** How many numbers a color has: 1 for gray, 3 for RGB and 4 for CMYK. */
    public int getComponents() {
        return components;
    }

    /** The color with these components, each from 0 to 1. */
    public SpaceColor color(double... components) {
        if (components.length != this.components || !Arrays.stream(components).allMatch(c -> c >= 0 && c <= 1)) {
            throw new IllegalArgumentException("a color of this ICC profile is " + this.components + " numbers from 0 to 1, got "
                    + Arrays.toString(components));
        }
        return new SpaceColor(this, components.clone());
    }

    @Override
    double[] white() {
        return deviceWhite(components);
    }

    @Override
    PdfObject toObject(Written spaces) {
        return PdfArray.of(new PdfName("ICCBased"), spaces.add(new PdfStream(data, new PdfDictionary().put("N", components))));
    }

    @Override
    public String toString() {
        return "IccProfile[" + components + " components, " + data.length + " bytes]";
    }
}
