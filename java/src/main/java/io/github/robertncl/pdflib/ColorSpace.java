package io.github.robertncl.pdflib;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * A color space that is not a device's own (ISO 32000-1:2008, 8.6): a {@link SpotColor},
 * {@link LabColors} or an {@link IccProfile}. Each makes colors, which go wherever a {@link Paint}
 * does: text, shapes, lines, gradients and the cells of tiling patterns.
 *
 * <p>Make one object for each ink, white point or profile and use it throughout a document: it is
 * written once, however many pages use it.
 */
public abstract sealed class ColorSpace permits SpotColor, LabColors, IccProfile {

    ColorSpace() {
    }

    /** Whether its colors end up as CMYK of an unknown device, which PDF/A with an sRGB intent forbids. */
    boolean usesCmyk() {
        return false;
    }

    /** The components of paper without ink. */
    abstract double[] white();

    abstract PdfObject toObject(Written spaces);

    static PdfArray reals(double... values) {
        PdfArray array = new PdfArray();
        for (double v : values) {
            array.add(new PdfReal(v));
        }
        return array;
    }

    static PdfName device(int components) {
        return new PdfName(components == 1 ? "DeviceGray" : components == 3 ? "DeviceRGB" : "DeviceCMYK");
    }

    static double[] deviceWhite(int components) {
        double[] white = new double[components];
        java.util.Arrays.fill(white, components == 4 ? 0 : 1);
        return white;
    }

    /** The color spaces of one document that is being written, each written once. */
    static final class Written {

        private final Function<PdfObject, PdfReference> add;
        private final boolean pdfa;
        private final Map<ColorSpace, PdfReference> refs = new IdentityHashMap<>();
        private final Map<String, SpotColor> inks = new HashMap<>();

        Written(Function<PdfObject, PdfReference> add, boolean pdfa) {
            this.add = add;
            this.pdfa = pdfa;
        }

        PdfReference add(PdfObject object) {
            return add.apply(object);
        }

        PdfReference ref(ColorSpace space) {
            PdfReference ref = refs.get(space);
            if (ref == null) {
                // One ink looks the same everywhere in a PDF/A file (ISO 19005-2, 6.2.4.4).
                if (pdfa && space instanceof SpotColor ink && !ink.looksLike(inks.computeIfAbsent(ink.getName(), n -> ink))) {
                    throw new IllegalArgumentException("PDF/A needs one look for the spot color '" + ink.getName()
                            + "'; use one SpotColor for it");
                }
                ref = add(space.toObject(this));
                refs.put(space, ref);
            }
            return ref;
        }

        /** The ColorSpace resources. */
        PdfDictionary resources(Used used) {
            PdfDictionary resources = new PdfDictionary();
            used.names.forEach((space, name) -> resources.put(name, ref(space)));
            return resources;
        }
    }

    /** The color spaces that a page or a pattern's cell uses, with their resource names, in order of first use. */
    static final class Used {

        private final Map<ColorSpace, String> names = new LinkedHashMap<>(); // a ColorSpace is equal to itself only

        boolean isEmpty() {
            return names.isEmpty();
        }

        /** Sets the fill or stroke color. Returns whether it is, or stands for, a color of DeviceCMYK. */
        boolean setPaint(ContentBuilder content, Paint paint, boolean stroke) {
            if (!(paint instanceof SpaceColor color)) {
                content.setPaint(paint, stroke);
                return paint instanceof Paint.Cmyk;
            }
            String name = names.computeIfAbsent(color.getSpace(), s -> "CS" + (names.size() + 1));
            if (stroke) {
                content.setStrokeColor(name, color.components());
            } else {
                content.setFillColor(name, color.components());
            }
            return color.getSpace().usesCmyk();
        }
    }
}
