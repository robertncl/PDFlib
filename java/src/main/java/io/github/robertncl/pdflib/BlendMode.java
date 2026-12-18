package io.github.robertncl.pdflib;

/**
 * How what is drawn mixes with what is under it (ISO 32000-1, 11.3.5, Tables 136 and 137): see
 * {@link Page#blend(BlendMode)}.
 */
public enum BlendMode {
    /** The color drawn replaces the color under it. */
    NORMAL("Normal"),
    /** Multiplies the colors: never lighter, black stays black, white changes nothing. */
    MULTIPLY("Multiply"),
    /** Multiplies the complements: never darker, white stays white, black changes nothing. */
    SCREEN("Screen"),
    /** Multiply or screen, by the color under it. */
    OVERLAY("Overlay"),
    /** The darker of the two, component by component. */
    DARKEN("Darken"),
    /** The lighter of the two, component by component. */
    LIGHTEN("Lighten"),
    /** Brightens the color under it to reflect the color drawn. */
    COLOR_DODGE("ColorDodge"),
    /** Darkens the color under it to reflect the color drawn. */
    COLOR_BURN("ColorBurn"),
    /** Multiply or screen, by the color drawn. */
    HARD_LIGHT("HardLight"),
    /** A softer hard light: darkens or lightens, by the color drawn. */
    SOFT_LIGHT("SoftLight"),
    /** The difference of the two, darker subtracted from lighter. */
    DIFFERENCE("Difference"),
    /** Like difference, with lower contrast. */
    EXCLUSION("Exclusion"),
    /** The hue of the color drawn, with the saturation and luminosity under it. */
    HUE("Hue"),
    /** The saturation of the color drawn, with the hue and luminosity under it. */
    SATURATION("Saturation"),
    /** The hue and saturation of the color drawn, with the luminosity under it. */
    COLOR("Color"),
    /** The luminosity of the color drawn, with the hue and saturation under it. */
    LUMINOSITY("Luminosity");

    private final String pdfName;

    BlendMode(String pdfName) {
        this.pdfName = pdfName;
    }

    /** Its name in PDF (the BM entry). */
    public String pdfName() {
        return pdfName;
    }
}
