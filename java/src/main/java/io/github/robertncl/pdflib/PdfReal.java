package io.github.robertncl.pdflib;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;

/** A real number object (7.3.3), written without exponent notation. */
public final class PdfReal extends PdfObject {

    /** Decimal places kept when a real is written. */
    public static final int DECIMALS = 6;

    private final double value;

    public PdfReal(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("PDF cannot represent " + value);
        }
        this.value = value;
    }

    public double getValue() {
        return value;
    }

    /**
     * Formats a real number the way PDF requires: plain decimal, no exponent.
     * The exact binary value is rounded half-to-even to six decimal places and
     * trailing zeros are removed. Negative zero is written as {@code 0}.
     */
    public static String format(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("PDF cannot represent " + value);
        }
        String text = new BigDecimal(value).setScale(DECIMALS, RoundingMode.HALF_EVEN).toPlainString();
        if (text.indexOf('.') >= 0) {
            int end = text.length();
            while (text.charAt(end - 1) == '0') {
                end--;
            }
            if (text.charAt(end - 1) == '.') {
                end--;
            }
            text = text.substring(0, end);
        }
        return text.equals("-0") ? "0" : text;
    }

    @Override
    public void writeTo(ByteArrayOutputStream out) {
        writeAscii(out, format(value));
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PdfReal && Double.compare(((PdfReal) other).value, value) == 0;
    }

    @Override
    public int hashCode() {
        return Double.hashCode(value);
    }

    @Override
    public String toString() {
        return format(value);
    }
}
