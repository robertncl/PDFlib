package io.github.robertncl.pdflib;

import java.util.List;
import java.util.stream.Collectors;

/**
 * The scripts of a text field or combo box: how it shows a number, what may be typed in it, and a value worked out
 * from other fields (ISO 32000-1:2008, 12.6.3 and Table 196). Each is null or the code of one. Make them from code,
 * or with the functions here; {@link #plus} joins two.
 *
 * <p>The library writes scripts and never runs them: a viewer does, when a person fills in the form. The ready-made
 * ones call functions with names that start with {@code AF}. They are not part of the standard, but viewers that run
 * scripts have them: Acrobat Reader, Firefox, Chrome and Edge among others. Other viewers leave the fields as they are.
 *
 * <pre>{@code
 * FieldScripts price = FieldScripts.number(2, "$");
 * page.addTextField("price", 72, 700, 90, 20, "", new FieldOptions().scripts(price));
 * page.addTextField("postage", 72, 670, 90, 20, "", new FieldOptions().scripts(price));
 * page.addTextField("total", 72, 640, 90, 20, "", new FieldOptions().readOnly(true)
 *         .scripts(price.plus(FieldScripts.calculation("sum", List.of("price", "postage")))));
 * }</pre>
 *
 * @param keystroke runs when something is typed or chosen
 * @param format runs before the value is shown
 * @param validate runs when the value has changed
 * @param calculate runs when the value of any field has changed
 */
public record FieldScripts(String keystroke, String format, String validate, String calculate) {

    private static final List<String> STYLES = List.of("1,234.56", "1234.56", "1.234,56", "1234,56", "1'234.56");
    private static final List<String> FUNCTIONS = List.of("sum", "product", "average", "minimum", "maximum");

    public FieldScripts {
        if (isEmpty(keystroke) || isEmpty(format) || isEmpty(validate) || isEmpty(calculate)) {
            throw new IllegalArgumentException("a script needs code");
        }
        if (keystroke == null && format == null && validate == null && calculate == null) {
            throw new IllegalArgumentException("give at least one script");
        }
    }

    private static boolean isEmpty(String code) {
        return code != null && code.isEmpty();
    }

    /** Takes numbers only, and shows them as {@code 1,234.56} with so many decimals. */
    public static FieldScripts number(int decimals) {
        return number(decimals, "");
    }

    /** Takes numbers only, and shows them as {@code 1,234.56} with so many decimals, after the currency. */
    public static FieldScripts number(int decimals, String currency) {
        return number(decimals, "1,234.56", currency, false);
    }

    /**
     * Takes numbers only, and shows them with {@code decimals} decimals and {@code currency}.
     *
     * @param style shows what is between the digits: {@code "1,234.56"}, {@code "1234.56"}, {@code "1.234,56"},
     *     {@code "1234,56"} or {@code "1'234.56"}
     */
    public static FieldScripts number(int decimals, String style, String currency, boolean currencyAfter) {
        String arguments = "(" + checkDecimals(decimals) + ", " + styleNumber(style) + ", 0, 0, " + quoted(currency)
                + ", " + !currencyAfter + ");";
        return new FieldScripts("AFNumber_Keystroke" + arguments, "AFNumber_Format" + arguments, null, null);
    }

    /** As {@link #percent(int, String)}, with numbers as {@code 1,234.56}. */
    public static FieldScripts percent(int decimals) {
        return percent(decimals, "1,234.56");
    }

    /** Takes numbers only, and shows them as a percentage: 0.25 as 25%. */
    public static FieldScripts percent(int decimals, String style) {
        String arguments = "(" + checkDecimals(decimals) + ", " + styleNumber(style) + ");";
        return new FieldScripts("AFPercent_Keystroke" + arguments, "AFPercent_Format" + arguments, null, null);
    }

    /**
     * Takes dates only, and shows them as {@code pattern} says: {@code yyyy}, {@code mm} and {@code dd} are the year,
     * month and day, {@code mmm} the month's short name, {@code HH} and {@code MM} the hour and minute.
     */
    public static FieldScripts date(String pattern) {
        if (pattern == null || pattern.isEmpty()) {
            throw new IllegalArgumentException("a date needs a pattern");
        }
        return new FieldScripts("AFDate_KeystrokeEx(" + quoted(pattern) + ");",
                "AFDate_FormatEx(" + quoted(pattern) + ");", null, null);
    }

    /** Takes numbers from {@code minimum} to {@code maximum} only; null sets no limit. */
    public static FieldScripts range(Double minimum, Double maximum) {
        if (minimum == null && maximum == null) {
            throw new IllegalArgumentException("a range needs a minimum or a maximum");
        }
        if (minimum != null && maximum != null && minimum > maximum) {
            throw new IllegalArgumentException("the minimum is more than the maximum");
        }
        return new FieldScripts(null, null, "AFRange_Validate(" + limit(minimum) + ", " + limit(maximum) + ");", null);
    }

    /**
     * Works out the value from other fields, by their full names: their {@code "sum"}, {@code "product"},
     * {@code "average"}, {@code "minimum"} or {@code "maximum"}. Fields are calculated in the order that they are
     * made, so make one after those that it needs. The library does not calculate: give the field its first value.
     */
    public static FieldScripts calculation(String function, List<String> fields) {
        if (function == null || !FUNCTIONS.contains(function)) {
            throw new IllegalArgumentException(
                    "a calculation is one of " + String.join(", ", FUNCTIONS) + ", got '" + function + "'");
        }
        if (fields.isEmpty() || fields.stream().anyMatch(name -> name == null || name.isEmpty())) {
            throw new IllegalArgumentException("a calculation needs the names of fields");
        }
        String name = List.of("SUM", "PRD", "AVG", "MIN", "MAX").get(FUNCTIONS.indexOf(function));
        return new FieldScripts(null, null, null, "AFSimple_Calculate(\"" + name + "\", ["
                + fields.stream().map(FieldScripts::quoted).collect(Collectors.joining(", ")) + "]);");
    }

    /** These scripts and {@code other}'s, which are for other events. */
    public FieldScripts plus(FieldScripts other) {
        return new FieldScripts(either(keystroke, other.keystroke), either(format, other.format),
                either(validate, other.validate), either(calculate, other.calculate));
    }

    private static String either(String a, String b) {
        if (a != null && b != null) {
            throw new IllegalArgumentException("both have a script for the same event");
        }
        return a != null ? a : b;
    }

    /** The additional actions (AA) of the field. */
    PdfDictionary dictionary() {
        PdfDictionary d = new PdfDictionary();
        put(d, "K", keystroke);
        put(d, "F", format);
        put(d, "V", validate);
        put(d, "C", calculate);
        return d;
    }

    private static void put(PdfDictionary d, String event, String code) {
        if (code != null) {
            d.put(event, Action.javaScript(code).dictionary(null));
        }
    }

    private static int checkDecimals(int decimals) {
        if (decimals < 0 || decimals > 10) {
            throw new IllegalArgumentException("a number has from 0 to 10 decimals");
        }
        return decimals;
    }

    private static int styleNumber(String style) {
        if (style == null || !STYLES.contains(style)) {
            throw new IllegalArgumentException(
                    "the style of a number is one of " + String.join(" ", STYLES) + ", got '" + style + "'");
        }
        return STYLES.indexOf(style);
    }

    /** Whether there is a limit, and the limit. */
    private static String limit(Double value) {
        if (value == null) {
            return "false, 0";
        }
        String text = Double.isInfinite(value) || Double.isNaN(value) ? "NaN" : PdfReal.format(value);
        if (Double.parseDouble(text) != value) {
            throw new IllegalArgumentException("a limit is a number with few decimals");
        }
        return "true, " + text;
    }

    /** {@code text} as a string in a script, in ASCII. */
    private static String quoted(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c >= 0x20 && c < 0x7F) {
                out.append(c);
            } else {
                out.append("\\u").append(Integer.toHexString(0x10000 | c).substring(1));
            }
        }
        return out.append('"').toString();
    }
}
