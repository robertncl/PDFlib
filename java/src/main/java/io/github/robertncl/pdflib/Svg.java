package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An SVG document (Scalable Vector Graphics 1.1, with some of SVG 2), read once and drawn with
 * {@link Page#drawSvg(Svg, double, double)} as often as needed, as vector graphics.
 *
 * <p>What is drawn: the shapes ({@code rect}, {@code circle}, {@code ellipse}, {@code line},
 * {@code polyline}, {@code polygon} and {@code path}, arcs included); groups, nested {@code svg}
 * elements, {@code symbol} and {@code use}; {@code transform}; {@code viewBox} and
 * {@code preserveAspectRatio}; fill and stroke as colors (every CSS form, named colors included),
 * linear and radial gradients and {@code currentColor}; {@code fill-rule}, stroke width, caps,
 * joins and dashes; {@code opacity}, {@code fill-opacity} and {@code stroke-opacity};
 * {@code clip-path} made of shapes; {@code display} and {@code visibility}; {@code text} and
 * {@code tspan} in the standard fonts with {@code text-anchor}; and {@code image} with a
 * {@code data:} URI. Styles come from presentation attributes, {@code style} attributes and
 * {@code <style>} sheets with type, class and id selectors.
 *
 * <p>Not drawn: filters, masks, patterns, markers, {@code textPath}, and images that are not
 * {@code data:} URIs (nothing is read from files or the network). Text runs use their first
 * {@code x} and {@code y} only; {@code opacity} on a group applies to each thing in it; gradients
 * spread as {@code pad} and ignore {@code stop-opacity}; text a standard font cannot show is drawn
 * with {@code ?} in its place.
 *
 * <p>Untrusted input: the XML parser reads no DTD and expands no entities but the five predefined
 * ones and character references; nesting is limited to {@link #MAX_DEPTH}, chains of {@code use}
 * to {@link #MAX_USE_DEPTH}, and the work of drawing to {@link #MAX_WORK}, checked when the SVG is
 * read. A {@code use} of itself or of an element it is in draws nothing. Python, Java and .NET
 * draw the same bytes.
 */
public final class Svg {

    /** The deepest element nesting read, and drawn ({@code use} included). */
    public static final int MAX_DEPTH = 128;
    /** The longest chain of {@code use} elements followed. */
    public static final int MAX_USE_DEPTH = 32;
    /** The most work one drawing may take: elements, characters of attributes and text, and style rules tried. */
    public static final long MAX_WORK = 50_000_000L;

    private static final double[] IDENTITY = {1, 0, 0, 1, 0, 0};
    private static final double KAPPA = 4 * (Math.sqrt(2) - 1) / 3;
    private static final String WS = " \t\n\r";
    private static final String HEX = "0123456789abcdefABCDEF";

    private static final String NAMED_TEXT =
        "aliceblue:f0f8ff antiquewhite:faebd7 aqua:00ffff aquamarine:7fffd4 azure:f0ffff beige:f5f5dc "
        + "bisque:ffe4c4 black:000000 blanchedalmond:ffebcd blue:0000ff blueviolet:8a2be2 brown:a52a2a "
        + "burlywood:deb887 cadetblue:5f9ea0 chartreuse:7fff00 chocolate:d2691e coral:ff7f50 "
        + "cornflowerblue:6495ed cornsilk:fff8dc crimson:dc143c cyan:00ffff darkblue:00008b darkcyan:008b8b "
        + "darkgoldenrod:b8860b darkgray:a9a9a9 darkgreen:006400 darkgrey:a9a9a9 darkkhaki:bdb76b "
        + "darkmagenta:8b008b darkolivegreen:556b2f darkorange:ff8c00 darkorchid:9932cc darkred:8b0000 "
        + "darksalmon:e9967a darkseagreen:8fbc8f darkslateblue:483d8b darkslategray:2f4f4f "
        + "darkslategrey:2f4f4f darkturquoise:00ced1 darkviolet:9400d3 deeppink:ff1493 deepskyblue:00bfff "
        + "dimgray:696969 dimgrey:696969 dodgerblue:1e90ff firebrick:b22222 floralwhite:fffaf0 "
        + "forestgreen:228b22 fuchsia:ff00ff gainsboro:dcdcdc ghostwhite:f8f8ff gold:ffd700 goldenrod:daa520 "
        + "gray:808080 green:008000 greenyellow:adff2f grey:808080 honeydew:f0fff0 hotpink:ff69b4 "
        + "indianred:cd5c5c indigo:4b0082 ivory:fffff0 khaki:f0e68c lavender:e6e6fa lavenderblush:fff0f5 "
        + "lawngreen:7cfc00 lemonchiffon:fffacd lightblue:add8e6 lightcoral:f08080 lightcyan:e0ffff "
        + "lightgoldenrodyellow:fafad2 lightgray:d3d3d3 lightgreen:90ee90 lightgrey:d3d3d3 lightpink:ffb6c1 "
        + "lightsalmon:ffa07a lightseagreen:20b2aa lightskyblue:87cefa lightslategray:778899 "
        + "lightslategrey:778899 lightsteelblue:b0c4de lightyellow:ffffe0 lime:00ff00 limegreen:32cd32 "
        + "linen:faf0e6 magenta:ff00ff maroon:800000 mediumaquamarine:66cdaa mediumblue:0000cd "
        + "mediumorchid:ba55d3 mediumpurple:9370db mediumseagreen:3cb371 mediumslateblue:7b68ee "
        + "mediumspringgreen:00fa9a mediumturquoise:48d1cc mediumvioletred:c71585 midnightblue:191970 "
        + "mintcream:f5fffa mistyrose:ffe4e1 moccasin:ffe4b5 navajowhite:ffdead navy:000080 oldlace:fdf5e6 "
        + "olive:808000 olivedrab:6b8e23 orange:ffa500 orangered:ff4500 orchid:da70d6 palegoldenrod:eee8aa "
        + "palegreen:98fb98 paleturquoise:afeeee palevioletred:db7093 papayawhip:ffefd5 peachpuff:ffdab9 "
        + "peru:cd853f pink:ffc0cb plum:dda0dd powderblue:b0e0e6 purple:800080 rebeccapurple:663399 "
        + "red:ff0000 rosybrown:bc8f8f royalblue:4169e1 saddlebrown:8b4513 salmon:fa8072 sandybrown:f4a460 "
        + "seagreen:2e8b57 seashell:fff5ee sienna:a0522d silver:c0c0c0 skyblue:87ceeb slateblue:6a5acd "
        + "slategray:708090 slategrey:708090 snow:fffafa springgreen:00ff7f steelblue:4682b4 tan:d2b48c "
        + "teal:008080 thistle:d8bfd8 tomato:ff6347 turquoise:40e0d0 violet:ee82ee wheat:f5deb3 "
        + "white:ffffff whitesmoke:f5f5f5 yellow:ffff00 yellowgreen:9acd32";
    private static final Map<String, String> NAMED = new HashMap<>();

    static {
        for (String entry : NAMED_TEXT.split(" ")) {
            int colon = entry.indexOf(':');
            NAMED.put(entry.substring(0, colon), entry.substring(colon + 1));
        }
    }

    private static final Set<String> PROPERTIES = Set.of("fill", "fill-opacity", "fill-rule", "stroke",
            "stroke-width", "stroke-opacity", "stroke-linecap", "stroke-linejoin", "stroke-dasharray",
            "stroke-dashoffset", "opacity", "display", "visibility", "color", "font-family", "font-size",
            "font-weight", "font-style", "text-anchor", "clip-path", "clip-rule", "stop-color", "stop-opacity");
    private static final Set<String> INHERITED = Set.of("fill", "fill-opacity", "fill-rule", "stroke",
            "stroke-opacity", "stroke-linecap", "stroke-linejoin", "visibility", "color", "font-family",
            "font-weight", "font-style", "text-anchor", "clip-rule");
    private static final Map<String, Double> FONT_SIZES = Map.of("xx-small", 9.0, "x-small", 10.0, "small", 13.0,
            "medium", 16.0, "large", 18.0, "x-large", 24.0, "xx-large", 32.0);
    private static final Map<String, Double> UNITS = Map.of("", 1.0, "px", 1.0, "pt", 4.0 / 3, "pc", 16.0,
            "mm", 96 / 25.4, "cm", 96 / 2.54, "in", 96.0);
    private static final Map<Character, Integer> PATH_ARGS = Map.of('M', 2, 'L', 2, 'H', 1, 'V', 1, 'C', 6,
            'S', 4, 'Q', 4, 'T', 2, 'A', 7);
    private static final Set<String> SHAPES = Set.of("rect", "circle", "ellipse", "line", "polyline", "polygon",
            "path");
    private static final Set<String> DRAWN = Set.of("g", "a", "switch", "svg", "use", "text", "image", "rect",
            "circle", "ellipse", "line", "polyline", "polygon", "path");

    // -- small helpers -------------------------------------------------------------

    static String lower(String text) {
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                if (out == null) {
                    out = new StringBuilder(text);
                }
                out.setCharAt(i, (char) (c + 32));
            }
        }
        return out == null ? text : out.toString();
    }

    static String strip(String text, String chars) {
        int start = 0;
        int end = text.length();
        while (start < end && chars.indexOf(text.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && chars.indexOf(text.charAt(end - 1)) >= 0) {
            end--;
        }
        return text.substring(start, end);
    }

    static String strip(String text) {
        return strip(text, WS);
    }

    private static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        for (String part : text.split(" ", -1)) {
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out;
    }

    private static IllegalArgumentException error(String message) {
        return new IllegalArgumentException("the SVG is not well-formed: " + message);
    }

    private static boolean finite(double... values) {
        for (double v : values) {
            if (!Double.isFinite(v)) {
                return false;
            }
        }
        return true;
    }

    private static int codePoints(String text) {
        return text.codePointCount(0, text.length());
    }

    // -- XML -----------------------------------------------------------------------

    static final class Node {
        final String name;
        final Map<String, String> attrs;
        final List<Object> children = new ArrayList<>(); // elements and text, in order
        final List<Node> kids = new ArrayList<>(); // the elements alone
        Node parent;
        private Set<String> classes; // the names in its class attribute, each once
        int index;
        boolean badUse;
        boolean imageRead;
        Image image;

        Node(String name, Map<String, String> attrs) {
            this.name = name;
            this.attrs = attrs;
        }

        String text() {
            StringBuilder out = new StringBuilder();
            for (Object child : children) {
                if (child instanceof String text) {
                    out.append(text);
                }
            }
            return out.toString();
        }

        Set<String> classes() {
            if (classes == null) {
                classes = new LinkedHashSet<>(words(attr("class", "")));
            }
            return classes;
        }

        String attr(String key, String fallback) {
            String value = attrs.get(key);
            return value != null ? value : fallback;
        }
    }

    private static String decode(byte[] data, Charset charset, int offset) {
        try {
            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, offset, data.length - offset)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("the SVG is not valid UTF-8 or UTF-16");
        }
    }

    private static boolean startsWith(byte[] data, int... prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((data[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    static String decodeBytes(byte[] data) {
        if (startsWith(data, 0xEF, 0xBB, 0xBF)) {
            return decode(data, StandardCharsets.UTF_8, 3);
        }
        if (startsWith(data, 0xFE, 0xFF)) {
            return decode(data, StandardCharsets.UTF_16BE, 2);
        }
        if (startsWith(data, 0xFF, 0xFE)) {
            return decode(data, StandardCharsets.UTF_16LE, 2);
        }
        if (startsWith(data, '<', '?', 'x', 'm', 'l')) {
            int end = Parser.indexOf(data, new byte[] {'?', '>'}, 0);
            String declaration = lower(new String(data, 0, Math.max(end, 0), StandardCharsets.ISO_8859_1));
            for (String quote : new String[] {"\"", "'"}) {
                int at = declaration.indexOf("encoding=" + quote);
                if (at >= 0) {
                    int close = declaration.indexOf(quote, at + 10);
                    String name = declaration.substring(at + 10, close >= 0 ? close : declaration.length());
                    if (Set.of("iso-8859-1", "latin1", "latin-1", "us-ascii", "ascii").contains(name)) {
                        return new String(data, StandardCharsets.ISO_8859_1);
                    }
                    if (!name.equals("utf-8") && !name.equals("utf8")) {
                        throw new IllegalArgumentException("the SVG's encoding '" + name
                                + "' is not supported: use UTF-8");
                    }
                }
            }
        }
        return decode(data, StandardCharsets.UTF_8, 0);
    }

    private static String predefined(String name) {
        return switch (name) {
            case "lt" -> "<";
            case "gt" -> ">";
            case "amp" -> "&";
            case "quot" -> "\"";
            case "apos" -> "'";
            default -> null;
        };
    }

    /** Replaces the predefined entities and character references; anything else is left as it is. */
    static String entities(String text) {
        if (text.indexOf('&') < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        int pos = 0;
        while (true) {
            int at = text.indexOf('&', pos);
            if (at < 0) {
                out.append(text, pos, text.length());
                return out.toString();
            }
            out.append(text, pos, at);
            int end = at + 1;
            while (end < text.length() && end < at + 12 && text.charAt(end) != ';') {
                end++;
            }
            String name = end < text.length() && text.charAt(end) == ';' ? text.substring(at + 1, end) : "";
            String value = predefined(name);
            if (value == null && name.length() > 1 && name.charAt(0) == '#') {
                boolean hexadecimal = name.charAt(1) == 'x' || name.charAt(1) == 'X';
                String digits = hexadecimal ? name.substring(2) : name.substring(1);
                boolean valid = !digits.isEmpty();
                for (int i = 0; i < digits.length() && valid; i++) {
                    valid = (hexadecimal ? HEX : "0123456789").indexOf(digits.charAt(i)) >= 0;
                }
                if (valid) {
                    long code = Long.parseLong(digits, hexadecimal ? 16 : 10); // at most 10 digits
                    if (code > 0 && code <= 0x10FFFF && !(code >= 0xD800 && code <= 0xDFFF)) {
                        value = new String(Character.toChars((int) code));
                    }
                }
            }
            if (value == null) {
                out.append('&');
                pos = at + 1;
            } else {
                out.append(value);
                pos = end + 1;
            }
        }
    }

    private static String localName(String name) {
        return name.substring(name.lastIndexOf(':') + 1);
    }

    private static Node parseXml(String text, List<Node> all) {
        Deque<Node> stack = new ArrayDeque<>();
        Node root = null;
        int pos = 0;
        int n = text.length();
        while (pos < n) {
            int lt = text.indexOf('<', pos);
            if (lt < 0) {
                lt = n;
            }
            if (lt > pos) {
                if (!stack.isEmpty()) {
                    stack.peek().children.add(entities(text.substring(pos, lt)));
                }
                pos = lt;
                continue;
            }
            if (text.startsWith("<?", pos)) {
                int end = text.indexOf("?>", pos);
                if (end < 0) {
                    throw error("an unclosed processing instruction");
                }
                pos = end + 2;
            } else if (text.startsWith("<!--", pos)) {
                int end = text.indexOf("-->", pos + 4);
                if (end < 0) {
                    throw error("an unclosed comment");
                }
                pos = end + 3;
            } else if (text.startsWith("<![CDATA[", pos)) {
                int end = text.indexOf("]]>", pos);
                if (end < 0) {
                    throw error("an unclosed CDATA section");
                }
                if (!stack.isEmpty()) {
                    stack.peek().children.add(text.substring(pos + 9, end));
                }
                pos = end + 3;
            } else if (text.startsWith("<!", pos)) { // a DOCTYPE: its internal subset is skipped, not read
                int end = text.indexOf('>', pos);
                int bracket = pos;
                while (bracket < end && text.charAt(bracket) != '[') {
                    bracket++;
                }
                if (bracket < end) {
                    int close = text.indexOf(']', bracket);
                    end = close >= 0 ? text.indexOf('>', close) : -1;
                }
                if (end < 0) {
                    throw error("an unclosed declaration");
                }
                pos = end + 1;
            } else if (text.startsWith("</", pos)) {
                int end = text.indexOf('>', pos);
                if (end < 0) {
                    throw error("an unclosed end tag");
                }
                String name = strip(text.substring(pos + 2, end));
                if (stack.isEmpty() || !stack.peek().name.equals(localName(name))) {
                    throw error("</" + name + "> does not close the open element");
                }
                stack.pop();
                pos = end + 1;
            } else {
                if (root != null && stack.isEmpty()) {
                    throw error("more than one document element");
                }
                int[] end = new int[1];
                boolean[] empty = new boolean[1];
                Node node = startTag(text, pos + 1, end, empty);
                pos = end[0];
                node.index = all.size();
                all.add(node);
                if (!stack.isEmpty()) {
                    stack.peek().children.add(node);
                    stack.peek().kids.add(node);
                    node.parent = stack.peek();
                } else {
                    root = node;
                }
                if (!empty[0]) {
                    if (stack.size() >= MAX_DEPTH) {
                        throw new IllegalArgumentException("the SVG nests elements more than " + MAX_DEPTH + " deep");
                    }
                    stack.push(node);
                }
            }
        }
        if (root == null) {
            throw error("no document element");
        }
        if (!stack.isEmpty()) {
            throw error("the document ends inside an element");
        }
        if (!root.name.equals("svg")) {
            throw new IllegalArgumentException("the document element is <" + root.name + ">, not <svg>");
        }
        return root;
    }

    private static Node startTag(String text, int pos, int[] endOut, boolean[] emptyOut) {
        int n = text.length();
        int start = pos;
        while (pos < n && WS.indexOf(text.charAt(pos)) < 0 && text.charAt(pos) != '/' && text.charAt(pos) != '>') {
            pos++;
        }
        String name = text.substring(start, pos);
        if (name.isEmpty()) {
            throw error("a tag without a name");
        }
        Map<String, String> attrs = new LinkedHashMap<>();
        while (true) {
            while (pos < n && WS.indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            if (pos >= n) {
                throw error("an unclosed <" + name + "> tag");
            }
            if (text.charAt(pos) == '>') {
                endOut[0] = pos + 1;
                return new Node(localName(name), attrs);
            }
            if (text.startsWith("/>", pos)) {
                endOut[0] = pos + 2;
                emptyOut[0] = true;
                return new Node(localName(name), attrs);
            }
            start = pos;
            while (pos < n && WS.indexOf(text.charAt(pos)) < 0 && "=/>".indexOf(text.charAt(pos)) < 0) {
                pos++;
            }
            String key = text.substring(start, pos);
            while (pos < n && WS.indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            if (key.isEmpty() || pos >= n || text.charAt(pos) != '=') {
                throw error("an attribute without a value in <" + name + ">");
            }
            pos++;
            while (pos < n && WS.indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            if (pos >= n || (text.charAt(pos) != '"' && text.charAt(pos) != '\'')) {
                throw error("an unquoted attribute in <" + name + ">");
            }
            int end = text.indexOf(text.charAt(pos), pos + 1);
            if (end < 0) {
                throw error("an unclosed attribute in <" + name + ">");
            }
            String value = entities(text.substring(pos + 1, end).replace('\t', ' ').replace('\n', ' ')
                    .replace('\r', ' '));
            pos = end + 1;
            int colon = key.indexOf(':');
            if (colon < 0) {
                attrs.putIfAbsent(key, value);
            } else if (key.substring(colon + 1).equals("href") && !attrs.containsKey("href")) { // xlink:href
                attrs.put("href", value);
            }
        }
    }

    // -- numbers, lengths and colors ----------------------------------------------------

    /** A number at {@code pos} and where it ends, as {value, end}; null if there is none. */
    static double[] scanNumber(String s, int pos) {
        int n = s.length();
        int i = pos;
        if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
            i++;
        }
        int start = i;
        while (i < n && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            i++;
        }
        int digits = i - start;
        if (i < n && s.charAt(i) == '.') {
            int j = i + 1;
            while (j < n && s.charAt(j) >= '0' && s.charAt(j) <= '9') {
                j++;
            }
            if (digits == 0 && j == i + 1) {
                return null;
            }
            i = j;
        } else if (digits == 0) {
            return null;
        }
        if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            int j = i + 1;
            if (j < n && (s.charAt(j) == '+' || s.charAt(j) == '-')) {
                j++;
            }
            int k = j;
            while (k < n && s.charAt(k) >= '0' && s.charAt(k) <= '9') {
                k++;
            }
            if (k > j) {
                i = k;
            }
        }
        double value = Double.parseDouble(s.substring(pos, i));
        if (!Double.isFinite(value)) {
            return null;
        }
        return new double[] {value, i};
    }

    /** Skips white space and at most one comma. */
    private static int skip(String s, int pos) {
        int n = s.length();
        while (pos < n && WS.indexOf(s.charAt(pos)) >= 0) {
            pos++;
        }
        if (pos < n && s.charAt(pos) == ',') {
            pos++;
            while (pos < n && WS.indexOf(s.charAt(pos)) >= 0) {
                pos++;
            }
        }
        return pos;
    }

    /** A list of numbers separated by white space or commas; null if malformed. */
    static List<Double> numbers(String s) {
        List<Double> out = new ArrayList<>();
        int pos = skip(s, 0);
        while (pos < s.length()) {
            double[] scanned = scanNumber(s, pos);
            if (scanned == null) {
                return null;
            }
            out.add(scanned[0]);
            pos = skip(s, (int) scanned[1]);
        }
        return out;
    }

    private record Length(double number, String unit) {
    }

    private static Length lengthUnit(String value) {
        String v = strip(value);
        double[] scanned = scanNumber(v, 0);
        if (scanned == null) {
            return null;
        }
        String unit = lower(v.substring((int) scanned[1]));
        if (!UNITS.containsKey(unit) && !unit.equals("em") && !unit.equals("ex") && !unit.equals("%")) {
            return null;
        }
        return new Length(scanned[0], unit);
    }

    private static double opacity(String value) {
        if (value == null) {
            return 1.0;
        }
        String v = strip(value);
        double[] scanned = scanNumber(v, 0);
        if (scanned == null || (int) scanned[1] != v.length() && !v.substring((int) scanned[1]).equals("%")) {
            return 1.0;
        }
        double number = v.endsWith("%") ? scanned[0] / 100 : scanned[0];
        return Math.min(1.0, Math.max(0.0, number));
    }

    private static double hue(double h, double m1, double m2) {
        h = h - Math.floor(h);
        if (h * 6 < 1) {
            return m1 + (m2 - m1) * h * 6;
        }
        if (h * 2 < 1) {
            return m2;
        }
        if (h * 3 < 2) {
            return m1 + (m2 - m1) * (2.0 / 3 - h) * 6;
        }
        return m1;
    }

    /** A CSS color as {red, green, blue, alpha}, each from 0 to 1; null if it is not one. */
    static double[] color(String value) {
        String v = lower(strip(value));
        if (v.equals("transparent")) {
            return new double[] {0, 0, 0, 0};
        }
        if (NAMED.containsKey(v)) {
            v = "#" + NAMED.get(v);
        }
        if (v.startsWith("#")) {
            String h = v.substring(1);
            if (h.isEmpty()) {
                return null;
            }
            for (int i = 0; i < h.length(); i++) {
                if (HEX.indexOf(h.charAt(i)) < 0) {
                    return null;
                }
            }
            int[] parts;
            if (h.length() == 3 || h.length() == 4) {
                parts = new int[h.length()];
                for (int i = 0; i < h.length(); i++) {
                    parts[i] = Character.digit(h.charAt(i), 16) * 17;
                }
            } else if (h.length() == 6 || h.length() == 8) {
                parts = new int[h.length() / 2];
                for (int i = 0; i < parts.length; i++) {
                    parts[i] = Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
                }
            } else {
                return null;
            }
            double alpha = parts.length == 4 ? parts[3] / 255.0 : 1.0;
            return new double[] {parts[0] / 255.0, parts[1] / 255.0, parts[2] / 255.0, alpha};
        }
        for (String function : new String[] {"rgba(", "rgb(", "hsla(", "hsl("}) {
            if (v.startsWith(function) && v.endsWith(")")) {
                String inner = v.substring(function.length(), v.length() - 1).replace(',', ' ').replace('/', ' ');
                List<String> parts = words(inner);
                if (parts.size() != 3 && parts.size() != 4) {
                    return null;
                }
                double[] numbers = new double[parts.size()];
                boolean[] percents = new boolean[parts.size()];
                for (int i = 0; i < parts.size(); i++) {
                    String part = parts.get(i);
                    boolean percent = part.endsWith("%");
                    String text = percent ? part.substring(0, part.length() - 1) : part;
                    if (function.startsWith("hsl") && i == 0 && text.endsWith("deg")) {
                        text = text.substring(0, text.length() - 3);
                    }
                    double[] scanned = scanNumber(text, 0);
                    if (scanned == null || (int) scanned[1] != text.length()) {
                        return null;
                    }
                    numbers[i] = scanned[0];
                    percents[i] = percent;
                }
                double alpha = 1.0;
                if (numbers.length == 4) {
                    alpha = Math.min(1.0, Math.max(0.0, percents[3] ? numbers[3] / 100 : numbers[3]));
                }
                if (function.startsWith("rgb")) {
                    double[] rgb = new double[4];
                    for (int i = 0; i < 3; i++) {
                        rgb[i] = Math.min(255.0, Math.max(0.0, percents[i] ? numbers[i] * 255 / 100 : numbers[i]))
                                / 255;
                    }
                    rgb[3] = alpha;
                    return rgb;
                }
                double hueValue = numbers[0] / 360;
                double s = Math.min(1.0, Math.max(0.0, numbers[1] / 100));
                double lightness = Math.min(1.0, Math.max(0.0, numbers[2] / 100));
                double m2 = lightness <= 0.5 ? lightness * (s + 1) : lightness + s - lightness * s;
                double m1 = lightness * 2 - m2;
                return new double[] {hue(hueValue + 1.0 / 3, m1, m2), hue(hueValue, m1, m2),
                    hue(hueValue - 1.0 / 3, m1, m2), alpha};
            }
        }
        return null;
    }

    // Sine, cosine and arc tangent from + - * / and square roots alone, which every language
    // rounds the same way, so that arcs and rotations are the same bytes everywhere
    // (library trigonometry may differ in its last bit). Taylor series, after reduction.
    private static final double PIO2_HI = 1.5707963267948966; // pi/2 as a double, and what it leaves out
    private static final double PIO2_LO = 6.123233995736766e-17;
    private static final double[] SIN = {-0.16666666666666666, 0.008333333333333333, -0.0001984126984126984,
        2.7557319223985893e-06, -2.505210838544172e-08, 1.6059043836821613e-10, -7.647163731819816e-13,
        2.8114572543455206e-15, -8.22063524662433e-18}; // (-1)^n / (2n+1)!
    private static final double[] COS = {-0.5, 0.041666666666666664, -0.001388888888888889, 2.48015873015873e-05,
        -2.755731922398589e-07, 2.08767569878681e-09, -1.1470745597729725e-11, 4.779477332387385e-14,
        -1.5619206968586225e-16}; // (-1)^n / (2n)!
    private static final double[] ATAN = new double[12];
    private static final double TAN_PI_8 = 0.41421356237309503;

    static {
        for (int n = 1; n <= 12; n++) {
            ATAN[n - 1] = (n % 2 == 0 ? 1.0 : -1.0) / (2 * n + 1);
        }
    }

    /** {sin, cos} of a finite angle in radians. */
    static double[] sinCos(double x) {
        double k = Math.floor(x / PIO2_HI + 0.5);
        double r = (x - k * PIO2_HI) - k * PIO2_LO;
        double z = r * r;
        double ps = SIN[8];
        double pc = COS[8];
        for (int i = 7; i >= 0; i--) {
            ps = ps * z + SIN[i];
            pc = pc * z + COS[i];
        }
        double sin = r + r * z * ps;
        double cos = 1.0 + z * pc;
        return switch ((int) Math.floorMod((long) k, 4L)) {
            case 0 -> new double[] {sin, cos};
            case 1 -> new double[] {cos, -sin};
            case 2 -> new double[] {-sin, -cos};
            default -> new double[] {-cos, sin};
        };
    }

    /** atan of t, from 0 to 1. */
    private static double atan(double t) {
        double base = 0.0;
        if (t > TAN_PI_8) {
            base = Math.PI / 4;
            t = (t - 1) / (t + 1);
        }
        double u = t / (1 + Math.sqrt(1 + t * t)); // half the angle
        double z = u * u;
        double p = ATAN[11];
        for (int i = 10; i >= 0; i--) {
            p = p * z + ATAN[i];
        }
        return base + 2 * (u + u * z * p);
    }

    static double atan2(double y, double x) {
        if (x == 0 && y == 0) {
            return 0.0;
        }
        double ax = Math.abs(x);
        double ay = Math.abs(y);
        double a = ay <= ax ? atan(ay / ax) : Math.PI / 2 - atan(ax / ay);
        if (x < 0) {
            a = Math.PI - a;
        }
        return y < 0 ? -a : a;
    }

    /** cos and sin of an angle in degrees, exact at multiples of 90. */
    private static double[] angle(double degrees) {
        double d = degrees % 360; // exact
        if (d < 0) {
            d += 360;
        }
        if (d >= 360) {
            d -= 360;
        }
        if (d % 90 == 0) {
            return new double[][] {{1.0, 0.0}, {0.0, 1.0}, {-1.0, 0.0}, {0.0, -1.0}}[(int) d / 90];
        }
        double[] sc = sinCos(d * (Math.PI / 180));
        return new double[] {sc[1], sc[0]};
    }

    /** The matrix m × n: transforming by m, then by n. */
    static double[] multiply(double[] m, double[] n) {
        return new double[] {
            m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
            m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
            m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5],
        };
    }

    /** A {@code transform} attribute's matrix (SVG 1.1, 7.6); null if it is malformed. */
    static double[] transform(String s) {
        double[] result = IDENTITY;
        int pos = skip(s, 0);
        int n = s.length();
        while (pos < n) {
            int start = pos;
            while (pos < n && ((s.charAt(pos) >= 'a' && s.charAt(pos) <= 'z')
                    || (s.charAt(pos) >= 'A' && s.charAt(pos) <= 'Z'))) {
                pos++;
            }
            String name = s.substring(start, pos);
            while (pos < n && WS.indexOf(s.charAt(pos)) >= 0) {
                pos++;
            }
            if (pos >= n || s.charAt(pos) != '(') {
                return null;
            }
            int close = s.indexOf(')', pos);
            if (close < 0) {
                return null;
            }
            List<Double> args = numbers(s.substring(pos + 1, close));
            if (args == null) {
                return null;
            }
            pos = skip(s, close + 1);
            int count = args.size();
            double[] m;
            if (name.equals("matrix") && count == 6) {
                m = new double[] {args.get(0), args.get(1), args.get(2), args.get(3), args.get(4), args.get(5)};
            } else if (name.equals("translate") && (count == 1 || count == 2)) {
                m = new double[] {1, 0, 0, 1, args.get(0), count == 2 ? args.get(1) : 0.0};
            } else if (name.equals("scale") && (count == 1 || count == 2)) {
                m = new double[] {args.get(0), 0, 0, count == 2 ? args.get(1) : args.get(0), 0, 0};
            } else if (name.equals("rotate") && (count == 1 || count == 3)) {
                double[] cs = angle(args.get(0));
                double cos = cs[0];
                double sin = cs[1];
                double cx = count == 3 ? args.get(1) : 0.0;
                double cy = count == 3 ? args.get(2) : 0.0;
                m = new double[] {cos, sin, -sin, cos, cx - cos * cx + sin * cy, cy - sin * cx - cos * cy};
            } else if ((name.equals("skewX") || name.equals("skewY")) && count == 1) {
                double[] cs = angle(args.get(0));
                if (cs[0] == 0) {
                    return null;
                }
                double t = cs[1] / cs[0];
                m = name.equals("skewX") ? new double[] {1, 0, t, 1, 0, 0} : new double[] {1, t, 0, 1, 0, 0};
            } else {
                return null;
            }
            result = multiply(m, result);
        }
        return result;
    }

    static double[] invert(double[] m) {
        double det = m[0] * m[3] - m[1] * m[2];
        if (det == 0 || !Double.isFinite(det)) {
            return null;
        }
        return new double[] {m[3] / det, -m[1] / det, -m[2] / det, m[0] / det,
            (m[2] * m[5] - m[3] * m[4]) / det, (m[1] * m[4] - m[0] * m[5]) / det};
    }

    private static boolean isIdentity(double[] m) {
        for (int i = 0; i < 6; i++) {
            if (m[i] != IDENTITY[i]) {
                return false;
            }
        }
        return true;
    }

    // -- paths ---------------------------------------------------------------------

    /** A path segment in absolute coordinates: 'M', 'L', 'C' or 'Z' with its points. */
    record Seg(char kind, double... pts) {
    }

    private static void arc(List<Seg> path, double x1, double y1, double rx, double ry, double angleDegrees,
            boolean large, boolean sweep, double x2, double y2) {
        if (x1 == x2 && y1 == y2) {
            return;
        }
        rx = Math.abs(rx);
        ry = Math.abs(ry);
        if (rx == 0 || ry == 0) {
            path.add(new Seg('L', x2, y2));
            return;
        }
        double[] cs = angle(angleDegrees);
        double cos = cs[0];
        double sin = cs[1];
        double dx = (x1 - x2) / 2;
        double dy = (y1 - y2) / 2;
        double x1p = cos * dx + sin * dy;
        double y1p = -sin * dx + cos * dy;
        double lam = (x1p / rx) * (x1p / rx) + (y1p / ry) * (y1p / ry);
        if (lam > 1) {
            double root = Math.sqrt(lam);
            rx = rx * root;
            ry = ry * root;
        }
        double numerator = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p;
        double denominator = rx * rx * y1p * y1p + ry * ry * x1p * x1p;
        double ratio = denominator > 0 ? numerator / denominator : 0.0;
        double coef = ratio > 0 ? Math.sqrt(ratio) : 0.0; // NaN too gives 0
        if (large == sweep) {
            coef = -coef;
        }
        double cxp = coef * rx * y1p / ry;
        double cyp = -coef * ry * x1p / rx;
        double cx = cos * cxp - sin * cyp + (x1 + x2) / 2;
        double cy = sin * cxp + cos * cyp + (y1 + y2) / 2;
        double ux = (x1p - cxp) / rx;
        double uy = (y1p - cyp) / ry;
        double vx = (-x1p - cxp) / rx;
        double vy = (-y1p - cyp) / ry;
        if (!finite(rx, ry, cx, cy, ux, uy, vx, vy)) {
            path.add(new Seg('L', x2, y2)); // too large or too small to draw as an arc
            return;
        }
        double theta = atan2(uy, ux);
        double delta = atan2(ux * vy - uy * vx, ux * vx + uy * vy);
        if (!finite(theta, delta)) {
            path.add(new Seg('L', x2, y2));
            return;
        }
        if (!sweep && delta > 0) {
            delta -= 2 * Math.PI;
        } else if (sweep && delta < 0) {
            delta += 2 * Math.PI;
        }
        int count = (int) Math.max(1, Math.ceil(Math.abs(delta) / (Math.PI / 2) - 1e-9));
        double step = delta / count;
        double[] quarter = sinCos(step / 4);
        double t = 4.0 / 3 * (quarter[0] / quarter[1]);
        double a = theta;
        for (int i = 0; i < count; i++) {
            double b = theta + step * (i + 1);
            double[] scA = sinCos(a);
            double[] scB = sinCos(b);
            double sinA = scA[0];
            double cosA = scA[1];
            double sinB = scB[0];
            double cosB = scB[1];
            double e1x = cosA - t * sinA;
            double e1y = sinA + t * cosA;
            double e2x = cosB + t * sinB;
            double e2y = sinB - t * cosB;
            double p3x = i == count - 1 ? x2 : cx + rx * cos * cosB - ry * sin * sinB;
            double p3y = i == count - 1 ? y2 : cy + rx * sin * cosB + ry * cos * sinB;
            path.add(new Seg('C', cx + rx * cos * e1x - ry * sin * e1y, cy + rx * sin * e1x + ry * cos * e1y,
                    cx + rx * cos * e2x - ry * sin * e2y, cy + rx * sin * e2x + ry * cos * e2y, p3x, p3y));
            a = b;
        }
    }

    private static boolean isLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /** The segments of path data (SVG 1.1, 8.3), up to the first error. */
    static List<Seg> pathData(String d) {
        List<Seg> path = new ArrayList<>();
        int n = d.length();
        int pos = skip(d, 0);
        char command = 0;
        double x = 0;
        double y = 0;
        double startX = 0;
        double startY = 0;
        double[] lastControl = null;
        char lastKind = 0;
        while (pos < n) {
            char ch = d.charAt(pos);
            if (isLetter(ch)) {
                char upperCh = Character.toUpperCase(ch);
                if (!PATH_ARGS.containsKey(upperCh) && upperCh != 'Z') {
                    break;
                }
                command = ch;
                pos = skip(d, pos + 1);
                if (upperCh == 'Z') {
                    if (!path.isEmpty() && path.get(path.size() - 1).kind() != 'Z') { // closing again does nothing
                        path.add(new Seg('Z'));
                    }
                    x = startX;
                    y = startY;
                    lastKind = 0;
                    continue;
                }
            } else if (command == 0 || command == 'Z' || command == 'z') {
                break;
            }
            char upper = Character.toUpperCase(command);
            if (path.isEmpty() && upper != 'M') {
                break;
            }
            int needed = PATH_ARGS.get(upper);
            double[] args = new double[needed];
            int got = 0;
            for (int i = 0; i < needed; i++) {
                if (upper == 'A' && (i == 3 || i == 4)) {
                    if (pos < n && (d.charAt(pos) == '0' || d.charAt(pos) == '1')) {
                        args[got++] = d.charAt(pos) - '0';
                        pos = skip(d, pos + 1);
                        continue;
                    }
                    break;
                }
                double[] scanned = scanNumber(d, pos);
                if (scanned == null) {
                    break;
                }
                args[got++] = scanned[0];
                pos = skip(d, (int) scanned[1]);
            }
            if (got < needed) {
                break;
            }
            boolean relative = Character.isLowerCase(command);
            double ox = relative ? x : 0.0;
            double oy = relative ? y : 0.0;
            if (!path.isEmpty() && path.get(path.size() - 1).kind() == 'Z' && upper != 'M') {
                path.add(new Seg('M', x, y));
            }
            char kind = upper;
            switch (upper) {
                case 'M' -> {
                    x = ox + args[0];
                    y = oy + args[1];
                    startX = x;
                    startY = y;
                    path.add(new Seg('M', x, y));
                    command = relative ? 'l' : 'L';
                }
                case 'L' -> {
                    x = ox + args[0];
                    y = oy + args[1];
                    path.add(new Seg('L', x, y));
                }
                case 'H' -> {
                    x = (relative ? x : 0.0) + args[0];
                    path.add(new Seg('L', x, y));
                }
                case 'V' -> {
                    y = (relative ? y : 0.0) + args[0];
                    path.add(new Seg('L', x, y));
                }
                case 'C', 'S' -> {
                    double c1x;
                    double c1y;
                    int rest;
                    if (upper == 'C') {
                        c1x = ox + args[0];
                        c1y = oy + args[1];
                        rest = 2;
                    } else {
                        if (lastKind == 'C' && lastControl != null) {
                            c1x = 2 * x - lastControl[0];
                            c1y = 2 * y - lastControl[1];
                        } else {
                            c1x = x;
                            c1y = y;
                        }
                        rest = 0;
                    }
                    double c2x = ox + args[rest];
                    double c2y = oy + args[rest + 1];
                    x = ox + args[rest + 2];
                    y = oy + args[rest + 3];
                    path.add(new Seg('C', c1x, c1y, c2x, c2y, x, y));
                    lastControl = new double[] {c2x, c2y};
                    kind = 'C';
                }
                case 'Q', 'T' -> {
                    double qx;
                    double qy;
                    double ex;
                    double ey;
                    if (upper == 'Q') {
                        qx = ox + args[0];
                        qy = oy + args[1];
                        ex = ox + args[2];
                        ey = oy + args[3];
                    } else {
                        if (lastKind == 'Q' && lastControl != null) {
                            qx = 2 * x - lastControl[0];
                            qy = 2 * y - lastControl[1];
                        } else {
                            qx = x;
                            qy = y;
                        }
                        ex = ox + args[0];
                        ey = oy + args[1];
                    }
                    path.add(new Seg('C', x + 2.0 / 3 * (qx - x), y + 2.0 / 3 * (qy - y),
                            ex + 2.0 / 3 * (qx - ex), ey + 2.0 / 3 * (qy - ey), ex, ey));
                    x = ex;
                    y = ey;
                    lastControl = new double[] {qx, qy};
                    kind = 'Q';
                }
                default -> { // A
                    double ex = ox + args[5];
                    double ey = oy + args[6];
                    arc(path, x, y, args[0], args[1], args[2], args[3] != 0, args[4] != 0, ex, ey);
                    x = ex;
                    y = ey;
                }
            }
            lastKind = kind;
        }
        return path;
    }

    private static List<Seg> ellipsePath(double cx, double cy, double rx, double ry) {
        double kx = rx * KAPPA;
        double ky = ry * KAPPA;
        return new ArrayList<>(List.of(new Seg('M', cx + rx, cy),
                new Seg('C', cx + rx, cy + ky, cx + kx, cy + ry, cx, cy + ry),
                new Seg('C', cx - kx, cy + ry, cx - rx, cy + ky, cx - rx, cy),
                new Seg('C', cx - rx, cy - ky, cx - kx, cy - ry, cx, cy - ry),
                new Seg('C', cx + kx, cy - ry, cx + rx, cy - ky, cx + rx, cy), new Seg('Z')));
    }

    private static List<Seg> rectPath(double x, double y, double w, double h, double rx, double ry) {
        if (rx <= 0 || ry <= 0) {
            return new ArrayList<>(List.of(new Seg('M', x, y), new Seg('L', x + w, y), new Seg('L', x + w, y + h),
                    new Seg('L', x, y + h), new Seg('Z')));
        }
        double kx = rx * KAPPA;
        double ky = ry * KAPPA;
        return new ArrayList<>(List.of(new Seg('M', x + rx, y), new Seg('L', x + w - rx, y),
                new Seg('C', x + w - rx + kx, y, x + w, y + ry - ky, x + w, y + ry), new Seg('L', x + w, y + h - ry),
                new Seg('C', x + w, y + h - ry + ky, x + w - rx + kx, y + h, x + w - rx, y + h),
                new Seg('L', x + rx, y + h),
                new Seg('C', x + rx - kx, y + h, x, y + h - ry + ky, x, y + h - ry), new Seg('L', x, y + ry),
                new Seg('C', x, y + ry - ky, x + rx - kx, y, x + rx, y), new Seg('Z')));
    }

    /** The path as a {@link Shape}, its points transformed by {@code m}. */
    private static Shape toShape(List<Seg> path, double[] m, Shape shape) {
        for (Seg seg : path) {
            if (seg.kind() == 'Z') {
                shape.close();
                continue;
            }
            double[] pts = seg.pts().clone();
            if (m != null) {
                for (int i = 0; i < pts.length; i += 2) {
                    double px = pts[i];
                    double py = pts[i + 1];
                    pts[i] = m[0] * px + m[2] * py + m[4];
                    pts[i + 1] = m[1] * px + m[3] * py + m[5];
                }
            }
            if (seg.kind() == 'M') {
                shape.moveTo(pts[0], pts[1]);
            } else if (seg.kind() == 'L') {
                shape.lineTo(pts[0], pts[1]);
            } else {
                shape.curveTo(pts[0], pts[1], pts[2], pts[3], pts[4], pts[5]);
            }
        }
        return shape;
    }

    /** The path as a {@link Shape}; null if a point is too far away to write. */
    private static Shape shapeOf(List<Seg> path, double[] m) {
        try {
            return toShape(path, m, new Shape());
        } catch (IllegalArgumentException | IllegalStateException e) {
            return null;
        }
    }

    private static boolean draws(List<Seg> path) {
        for (Seg seg : path) {
            if (seg.kind() == 'L' || seg.kind() == 'C') {
                return true;
            }
        }
        return false;
    }

    /** The tight bounding box {x0, y0, x1, y1} of a path, curves' extremes included. */
    static double[] bbox(List<Seg> path) {
        List<Double> xs = new ArrayList<>();
        List<Double> ys = new ArrayList<>();
        double x = 0;
        double y = 0;
        for (Seg seg : path) {
            double[] p = seg.pts();
            if (seg.kind() == 'M' || seg.kind() == 'L') {
                x = p[0];
                y = p[1];
                xs.add(x);
                ys.add(y);
            } else if (seg.kind() == 'C') {
                extremes(x, p[0], p[2], p[4], xs);
                extremes(y, p[1], p[3], p[5], ys);
                x = p[4];
                y = p[5];
            }
        }
        if (xs.isEmpty()) {
            return null;
        }
        return new double[] {least(xs), least(ys), most(xs), most(ys)};
    }

    // Python's min and max: the first value, replaced only by one that compares less (or more).
    private static double least(List<Double> values) {
        double m = values.get(0);
        for (double v : values) {
            if (v < m) {
                m = v;
            }
        }
        return m;
    }

    private static double most(List<Double> values) {
        double m = values.get(0);
        for (double v : values) {
            if (v > m) {
                m = v;
            }
        }
        return m;
    }

    private static void extremes(double p0, double p1, double p2, double p3, List<Double> out) {
        out.add(p3);
        double a = -p0 + 3 * p1 - 3 * p2 + p3;
        double b = 2 * (p0 - 2 * p1 + p2);
        double c = p1 - p0;
        List<Double> roots = new ArrayList<>();
        if (Math.abs(a) < 1e-12) {
            if (b != 0) {
                roots.add(-c / b);
            }
        } else {
            double disc = b * b - 4 * a * c;
            if (disc >= 0) {
                double root = Math.sqrt(disc);
                roots.add((-b + root) / (2 * a));
                roots.add((-b - root) / (2 * a));
            }
        }
        for (double t : roots) {
            if (0 < t && t < 1) {
                double u = 1 - t;
                out.add(u * u * u * p0 + 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t * p3);
            }
        }
    }

    // -- styles ------------------------------------------------------------------------

    private record Declaration(String name, String value) {
    }

    private static final class Rule {
        final String element;
        final String id;
        final List<String> classes;
        final List<Declaration> declarations;
        final int order;
        final int specificity;

        Rule(String element, String id, List<String> classes, List<Declaration> declarations, int order) {
            this.element = element;
            this.id = id;
            this.classes = classes;
            this.declarations = declarations;
            this.order = order;
            this.specificity = (id != null ? 100 : 0) + 10 * classes.size() + (element != null ? 1 : 0);
        }

        String bucket() {
            if (id != null) {
                return "#" + id;
            }
            if (!classes.isEmpty()) {
                return "." + classes.get(0);
            }
            return element != null ? element : "*";
        }

        boolean matches(Node node) {
            if (element != null && !element.equals(node.name)) {
                return false;
            }
            if (id != null && !id.equals(node.attrs.get("id"))) {
                return false;
            }
            if (!classes.isEmpty()) {
                return node.classes().containsAll(classes);
            }
            return true;
        }
    }

    private static final Comparator<Rule> RULE_ORDER = Comparator.<Rule>comparingInt(r -> r.specificity)
            .thenComparingInt(r -> r.order);

    private static List<Declaration> declarations(String text) {
        List<Declaration> out = new ArrayList<>();
        for (String part : text.split(";", -1)) {
            int colon = part.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String name = lower(strip(part.substring(0, colon)));
            String value = strip(part.substring(colon + 1));
            if (value.endsWith("!important")) {
                value = strip(value.substring(0, value.length() - 10));
            }
            if (PROPERTIES.contains(name) && !value.isEmpty()) {
                out.add(new Declaration(name, value));
            }
        }
        return out;
    }

    private static String stripComments(String text) {
        StringBuilder out = new StringBuilder();
        int pos = 0;
        while (true) {
            int at = text.indexOf("/*", pos);
            if (at < 0) {
                out.append(text, pos, text.length());
                return out.toString();
            }
            out.append(text, pos, at);
            int end = text.indexOf("*/", at + 2);
            if (end < 0) {
                return out.toString();
            }
            pos = end + 2;
        }
    }

    private static int ident(String s, int at) {
        while (at < s.length()) {
            char c = s.charAt(at);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_')) {
                break;
            }
            at++;
        }
        return at;
    }

    /** A compound selector of a type, an id and classes, as a rule without declarations; null otherwise. */
    private static Object[] selector(String text) {
        String s = strip(text);
        if (s.isEmpty()) {
            return null;
        }
        String element = null;
        String id = null;
        List<String> classes = new ArrayList<>();
        int pos = 0;
        int n = s.length();
        if (s.charAt(0) == '*') {
            pos = 1;
        } else if (s.charAt(0) != '.' && s.charAt(0) != '#') {
            pos = ident(s, 0);
            if (pos == 0) {
                return null;
            }
            element = s.substring(0, pos);
        }
        while (pos < n) {
            if (s.charAt(pos) != '.' && s.charAt(pos) != '#') {
                return null;
            }
            int end = ident(s, pos + 1);
            if (end == pos + 1) {
                return null;
            }
            if (s.charAt(pos) == '.') {
                classes.add(s.substring(pos + 1, end));
            } else {
                id = s.substring(pos + 1, end);
            }
            pos = end;
        }
        return new Object[] {element, id, classes};
    }

    @SuppressWarnings("unchecked")
    private static void stylesheet(String text, List<Rule> rules) {
        String s = stripComments(text);
        int pos = 0;
        int n = s.length();
        while (pos < n) {
            int brace = s.indexOf('{', pos);
            if (brace < 0) {
                return;
            }
            String prelude = strip(s.substring(pos, brace));
            int depth = 1;
            int end = brace + 1;
            while (end < n && depth > 0) {
                if (s.charAt(end) == '{') {
                    depth++;
                } else if (s.charAt(end) == '}') {
                    depth--;
                }
                end++;
            }
            String body = s.substring(brace + 1, Math.max(brace + 1, end - 1));
            pos = end;
            int semicolon = prelude.lastIndexOf(';'); // an at-rule without a block, such as @import, before it
            if (semicolon >= 0) {
                prelude = strip(prelude.substring(semicolon + 1));
            }
            if (prelude.startsWith("@")) {
                continue;
            }
            List<Declaration> decls = declarations(body);
            for (String part : prelude.split(",", -1)) {
                Object[] sel = selector(part);
                if (sel != null) {
                    rules.add(new Rule((String) sel[0], (String) sel[1], (List<String>) sel[2], decls, rules.size()));
                }
            }
        }
    }

    /** The computed style of an element: keywords and colors as text, lengths as numbers. */
    private static final class Style {
        Map<String, String> props = new HashMap<>();
        double fontSize = 16.0;
        double strokeWidth = 1.0;
        double[] dash;
        double dashOffset;

        String get(String name, String fallback) {
            String value = props.get(name);
            return value != null ? value : fallback;
        }
    }

    // -- the document ------------------------------------------------------------------

    private final Node root;
    private final Map<String, Node> ids = new HashMap<>();
    private final List<Rule> rules = new ArrayList<>();
    private final Map<String, List<Rule>> buckets = new HashMap<>();
    private final double width;
    private final double height;

    /** Reads an SVG document from its bytes (UTF-8, UTF-16 with a byte order mark, or ISO-8859-1 if declared). */
    public Svg(byte[] data) {
        this(decodeBytes(data), true);
    }

    /** Reads an SVG document from text. */
    public static Svg fromString(String text) {
        return new Svg(text, true);
    }

    /** Reads an SVG file. */
    public static Svg open(Path path) throws IOException {
        return new Svg(Files.readAllBytes(path));
    }

    private Svg(String text, boolean unused) {
        List<Node> all = new ArrayList<>();
        root = parseXml(text, all);
        Deque<Node> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) { // document order, for the first of each id
            Node node = stack.pop();
            String id = node.attrs.get("id");
            if (id != null && !ids.containsKey(id)) {
                ids.put(id, node);
            }
            if (node.name.equals("style") && lower(node.attr("type", "text/css")).equals("text/css")) {
                stylesheet(node.text(), rules);
            }
            for (int i = node.kids.size() - 1; i >= 0; i--) {
                stack.push(node.kids.get(i));
            }
        }
        rules.sort(RULE_ORDER);
        for (Rule rule : rules) {
            buckets.computeIfAbsent(rule.bucket(), k -> new ArrayList<>()).add(rule);
        }
        checkWork(all.size());
        double[] viewBox = viewBox(root);
        Double w = rootLength(root.attrs.get("width"));
        Double h = rootLength(root.attrs.get("height"));
        double widthPx;
        double heightPx;
        if (w == null) {
            widthPx = viewBox != null ? viewBox[2] : 300.0;
            if (h != null && viewBox != null) {
                widthPx = h * viewBox[2] / viewBox[3];
            }
        } else {
            widthPx = w;
        }
        if (h == null) {
            heightPx = viewBox != null ? widthPx * viewBox[3] / viewBox[2] : 150.0;
        } else {
            heightPx = h;
        }
        width = widthPx * 0.75;
        height = heightPx * 0.75;
        if (!(0 < width && width < Double.POSITIVE_INFINITY && 0 < height && height < Double.POSITIVE_INFINITY)) {
            throw new IllegalArgumentException("the SVG's width and height must be positive and finite");
        }
    }

    /** The width in points, from the {@code width} attribute or the {@code viewBox}; a CSS pixel is 0.75 point. */
    public double getWidth() {
        return width;
    }

    /** The height in points. */
    public double getHeight() {
        return height;
    }

    private static Double rootLength(String value) {
        if (value == null) {
            return null;
        }
        Length parsed = lengthUnit(value);
        if (parsed == null || parsed.unit().equals("%") || parsed.unit().equals("em") || parsed.unit().equals("ex")) {
            return null;
        }
        double number = parsed.number() * UNITS.get(parsed.unit());
        return number > 0 ? number : null;
    }

    private static double[] viewBox(Node node) {
        String value = node.attrs.get("viewBox");
        List<Double> nums = value != null ? numbers(value) : null;
        if (nums == null || nums.size() != 4 || nums.get(2) <= 0 || nums.get(3) <= 0) {
            return null;
        }
        return new double[] {nums.get(0), nums.get(1), nums.get(2), nums.get(3)};
    }

    private static List<String> keys(Node node) {
        List<String> keys = new ArrayList<>();
        keys.add("*");
        keys.add(node.name);
        if (node.attrs.containsKey("id")) {
            keys.add("#" + node.attrs.get("id"));
        }
        node.classes().forEach(name -> keys.add("." + name));
        return keys;
    }

    private List<Rule> candidates(Node node) {
        if (rules.isEmpty()) {
            return List.of();
        }
        List<Rule> found = new ArrayList<>();
        for (String key : keys(node)) {
            List<Rule> bucket = buckets.get(key);
            if (bucket != null) {
                found.addAll(bucket);
            }
        }
        found.sort(RULE_ORDER);
        return found;
    }

    private Node target(Node node) {
        String href = strip(node.attr("href", ""));
        return href.startsWith("#") ? ids.get(href.substring(1)) : null;
    }

    private record Edge(Node node, int depth) {
    }

    private List<Edge> edges(Node node, int depth) {
        List<Edge> out = new ArrayList<>(node.kids.size() + 1);
        for (Node kid : node.kids) {
            out.add(new Edge(kid, depth));
        }
        if (node.name.equals("use") && !node.badUse && depth < MAX_USE_DEPTH) {
            Node t = target(node);
            if (t != null) {
                out.add(new Edge(t, depth + 1));
            }
        }
        return out;
    }

    /**
     * Finds the {@code use} elements of themselves or of an element they are in, and checks that
     * drawing takes at most {@link #MAX_WORK}, without recursion.
     */
    private void checkWork(int count) {
        Deque<Node> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            Node node = stack.pop();
            if (node.name.equals("use")) {
                Node t = target(node);
                for (Node ancestor = node; ancestor != null && t != null; ancestor = ancestor.parent) {
                    if (ancestor == t) {
                        node.badUse = true;
                        break;
                    }
                }
            }
            node.kids.forEach(stack::push);
        }
        Map<String, Long> bucketWork = new HashMap<>();
        for (Map.Entry<String, List<Rule>> entry : buckets.entrySet()) {
            long total = 0;
            for (Rule rule : entry.getValue()) {
                total += rule.declarations.size() + rule.classes.size() + 1;
            }
            bucketWork.put(entry.getKey(), total);
        }
        Map<Long, Long> work = new HashMap<>();
        record Pending(Node node, int depth, List<Edge> following, int[] index) {
        }
        Deque<Pending> pending = new ArrayDeque<>();
        pending.push(new Pending(root, 0, edges(root, 0), new int[1]));
        while (!pending.isEmpty()) {
            Pending top = pending.peek();
            if (top.index()[0] < top.following().size()) {
                Edge edge = top.following().get(top.index()[0]++);
                if (!work.containsKey(key(edge.node(), edge.depth()))) {
                    pending.push(new Pending(edge.node(), edge.depth(), edges(edge.node(), edge.depth()), new int[1]));
                }
                continue;
            }
            pending.pop();
            Node node = top.node();
            long total = 1;
            for (String value : node.attrs.values()) {
                total += codePoints(value);
            }
            if (!bucketWork.isEmpty()) {
                for (String k : keys(node)) {
                    total += bucketWork.getOrDefault(k, 0L);
                }
            }
            if (node.name.equals("text") || node.name.equals("tspan")) {
                total += codePoints(node.text());
            }
            for (Edge edge : top.following()) {
                total += work.get(key(edge.node(), edge.depth()));
            }
            if (total > MAX_WORK) { // the document as a whole takes at least as much
                throw new IllegalArgumentException("the SVG would take more than " + MAX_WORK + " steps to draw");
            }
            work.put(key(node, top.depth()), total);
        }
    }

    private static long key(Node node, int depth) {
        return (long) node.index * 64 + depth;
    }

    /** Draws the document on {@code page}: see {@link Page#drawSvg(Svg, double, double, Double, Double)}. */
    void draw(Page page, double x, double y, Double drawWidth, Double drawHeight) {
        double w;
        double h;
        if (drawWidth == null && drawHeight == null) {
            w = width;
            h = height;
        } else if (drawWidth == null) {
            h = drawHeight;
            w = h * width / height;
        } else if (drawHeight == null) {
            w = drawWidth;
            h = w * height / width;
        } else {
            w = drawWidth;
            h = drawHeight;
        }
        if (!finite(x, y, w, h) || w <= 0 || h <= 0) {
            throw new IllegalArgumentException("an SVG is drawn at a finite position with a positive width and height");
        }
        new Renderer(page).root(x, y, w, h);
    }

    // -- drawing ---------------------------------------------------------------------

    /**
     * What drawing an element depends on besides its style: the viewport's size (for
     * percentages), the opacity of the groups it is in, and how deep it is.
     */
    private record Context(double width, double height, double alpha, int uses, int depth) {
        Context withSize(double w, double h) {
            return new Context(w, h, alpha, uses, depth);
        }
    }

    private record Run(String text, Style style, Double x, Double y, double dx, double dy) {
    }

    private final class Renderer {
        private final Page page;

        Renderer(Page page) {
            this.page = page;
        }

        // -- style

        Style style(Node node, Style parent, Context ctx) {
            List<Declaration> declared = new ArrayList<>();
            for (Map.Entry<String, String> entry : node.attrs.entrySet()) {
                if (PROPERTIES.contains(entry.getKey())) {
                    declared.add(new Declaration(entry.getKey(), strip(entry.getValue())));
                }
            }
            for (Rule rule : candidates(node)) {
                if (rule.matches(node)) {
                    declared.addAll(rule.declarations);
                }
            }
            if (node.attrs.containsKey("style")) {
                declared.addAll(declarations(node.attrs.get("style")));
            }
            Style s = new Style();
            for (Map.Entry<String, String> entry : parent.props.entrySet()) {
                if (INHERITED.contains(entry.getKey())) {
                    s.props.put(entry.getKey(), entry.getValue());
                }
            }
            s.fontSize = parent.fontSize;
            s.strokeWidth = parent.strokeWidth;
            s.dash = parent.dash;
            s.dashOffset = parent.dashOffset;
            Map<String, String> values = new LinkedHashMap<>();
            for (Declaration d : declared) {
                values.put(d.name(), d.value());
            }
            if (values.containsKey("font-size")) {
                String v = lower(values.get("font-size"));
                if (FONT_SIZES.containsKey(v)) {
                    s.fontSize = FONT_SIZES.get(v);
                } else if (v.equals("larger")) {
                    s.fontSize = Math.min(parent.fontSize * 1.2, 1e9);
                } else if (v.equals("smaller")) {
                    s.fontSize = parent.fontSize / 1.2;
                } else if (!v.equals("inherit")) {
                    Length parsed = lengthUnit(v);
                    if (parsed != null && parsed.number() >= 0) {
                        double number = parsed.number();
                        String unit = parsed.unit();
                        double size;
                        if (unit.equals("%")) {
                            size = parent.fontSize * number / 100;
                        } else if (unit.equals("em") || unit.equals("ex")) {
                            size = parent.fontSize * number * (unit.equals("ex") ? 0.5 : 1);
                        } else {
                            size = number * UNITS.get(unit);
                        }
                        if (Double.isFinite(size)) {
                            s.fontSize = size;
                        }
                    }
                }
            }
            for (Map.Entry<String, String> entry : values.entrySet()) {
                String name = entry.getKey();
                String value = entry.getValue();
                if (name.equals("font-size")) {
                    continue;
                }
                if (lower(value).equals("inherit")) {
                    if (parent.props.containsKey(name)) {
                        s.props.put(name, parent.props.get(name));
                    } else {
                        s.props.remove(name);
                    }
                    continue;
                }
                switch (name) {
                    case "stroke-width" -> {
                        Double w = length(value, "", s, ctx);
                        if (w != null && w >= 0) {
                            s.strokeWidth = w;
                        }
                    }
                    case "stroke-dashoffset" -> {
                        Double offset = length(value, "", s, ctx);
                        if (offset != null) {
                            s.dashOffset = offset;
                        }
                    }
                    case "stroke-dasharray" -> s.dash = dashes(value, s, ctx);
                    default -> s.props.put(name, value);
                }
            }
            return s;
        }

        double[] dashes(String value, Style s, Context ctx) {
            if (lower(strip(value)).equals("none")) {
                return null;
            }
            List<String> parts = words(value.replace(',', ' '));
            List<Double> lengths = new ArrayList<>();
            double sum = 0;
            for (String part : parts) {
                Double length = length(part, "", s, ctx);
                if (length == null || length < 0) {
                    return null;
                }
                lengths.add(length);
                sum += length;
            }
            if (lengths.isEmpty() || sum <= 0) {
                return null;
            }
            int copies = lengths.size() % 2 == 1 ? 2 : 1;
            double[] out = new double[lengths.size() * copies];
            for (int i = 0; i < out.length; i++) {
                out[i] = lengths.get(i % lengths.size());
            }
            return out;
        }

        /** A length in user units; {@code axis} ("x", "y" or "") says what a percentage is of. */
        Double length(String value, String axis, Style s, Context ctx) {
            if (value == null) {
                return null;
            }
            Length parsed = lengthUnit(value);
            if (parsed == null) {
                return null;
            }
            double number = parsed.number();
            double result;
            switch (parsed.unit()) {
                case "%" -> {
                    if (axis.equals("x")) {
                        result = number * ctx.width() / 100;
                    } else if (axis.equals("y")) {
                        result = number * ctx.height() / 100;
                    } else {
                        result = number * Math.sqrt((ctx.width() * ctx.width() + ctx.height() * ctx.height()) / 2) / 100;
                    }
                }
                case "em" -> result = number * s.fontSize;
                case "ex" -> result = number * s.fontSize / 2;
                default -> result = number * UNITS.get(parsed.unit());
            }
            return Double.isFinite(result) ? result : null;
        }

        double attr(Node node, String name, String axis, Style s, Context ctx) {
            Double value = length(node.attrs.get(name), axis, s, ctx);
            return value == null ? 0.0 : value;
        }

        // -- drawing

        void root(double x, double y, double w, double h) {
            double[] vb = viewBox(root);
            if (vb == null) {
                vb = new double[] {0.0, 0.0, width / 0.75, height / 0.75};
            }
            Context ctx = new Context(vb[2], vb[3], 1.0, 0, 0);
            Style style = style(root, new Style(), ctx);
            if (lower(style.get("display", "")).equals("none")) {
                return;
            }
            try (GraphicsScope flip = page.transform(1, 0, 0, -1, x, y + h);
                    GraphicsScope clip = page.clip(new Shape().rect(0, 0, w, h))) {
                GraphicsScope scope = viewport(vb, new double[] {0.0, 0.0, w, h}, root.attr("preserveAspectRatio", ""));
                if (scope != null) {
                    try (scope) {
                        children(root, style, ctx);
                    }
                }
            }
        }

        /** A scope mapping a view box onto a viewport (SVG 1.1, 7.8); null if it cannot be. */
        GraphicsScope viewport(double[] vb, double[] port, String aspect) {
            double vx = vb[0];
            double vy = vb[1];
            double vw = vb[2];
            double vh = vb[3];
            double x = port[0];
            double y = port[1];
            double w = port[2];
            double h = port[3];
            List<String> parts = words(strip(aspect));
            if (!parts.isEmpty() && parts.get(0).equals("defer")) {
                parts = parts.subList(1, parts.size());
            }
            String align = parts.isEmpty() ? "xMidYMid" : parts.get(0);
            boolean slice = parts.size() > 1 && parts.get(1).equals("slice");
            double sx = w / vw;
            double sy = h / vh;
            double tx = x - vx * sx;
            double ty = y - vy * sy;
            if (!align.equals("none")) {
                boolean valid = align.length() == 8 && Set.of("xMin", "xMid", "xMax").contains(align.substring(0, 4))
                        && Set.of("YMin", "YMid", "YMax").contains(align.substring(4));
                if (!valid) {
                    align = "xMidYMid";
                }
                double scale = slice ? Math.max(sx, sy) : Math.min(sx, sy);
                sx = scale;
                sy = scale;
                double freeX = w - vw * scale;
                double freeY = h - vh * scale;
                tx = x - vx * scale + switch (align.substring(0, 4)) {
                    case "xMin" -> 0.0;
                    case "xMid" -> freeX / 2;
                    default -> freeX;
                };
                ty = y - vy * scale + switch (align.substring(4)) {
                    case "YMin" -> 0.0;
                    case "YMid" -> freeY / 2;
                    default -> freeY;
                };
            }
            if (!finite(sx, sy, tx, ty) || sx * sy == 0) { // the page's own test
                return null;
            }
            return page.transform(sx, 0, 0, sy, tx, ty);
        }

        void children(Node node, Style style, Context ctx) {
            if (node.name.equals("switch")) { // the first child drawn; conditions are not tested
                for (Node child : node.kids) {
                    if (DRAWN.contains(child.name)) {
                        element(child, style, ctx);
                        return;
                    }
                }
                return;
            }
            for (Node child : node.kids) {
                element(child, style, ctx);
            }
        }

        void element(Node node, Style parent, Context ctx) {
            if (!DRAWN.contains(node.name) || ctx.depth() >= MAX_DEPTH) {
                return;
            }
            Style s = style(node, parent, ctx);
            if (lower(s.get("display", "")).equals("none")) {
                return;
            }
            double[] matrix = IDENTITY;
            if (node.attrs.containsKey("transform")) {
                double[] parsed = transform(node.attrs.get("transform"));
                if (parsed != null) {
                    matrix = parsed;
                }
            }
            if (!isIdentity(matrix) && invert(matrix) == null) {
                return;
            }
            double alpha = ctx.alpha() * opacity(s.props.get("opacity"));
            if (alpha <= 0) {
                return;
            }
            Context inner = new Context(ctx.width(), ctx.height(), alpha, ctx.uses(), ctx.depth() + 1);
            List<GraphicsScope> scopes = new ArrayList<>();
            try {
                if (!isIdentity(matrix)) {
                    scopes.add(page.transform(matrix[0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5]));
                }
                String clip = s.props.get("clip-path");
                if (clip != null && !lower(clip).equals("none")) {
                    Object scope = clip(node, clip, s, inner);
                    if (scope == Boolean.FALSE) {
                        return;
                    }
                    if (scope != null) {
                        scopes.add((GraphicsScope) scope);
                    }
                }
                draw(node, s, inner);
            } finally {
                close(scopes);
            }
        }

        private void close(List<GraphicsScope> scopes) {
            for (int i = scopes.size() - 1; i >= 0; i--) {
                scopes.get(i).close();
            }
        }

        void draw(Node node, Style s, Context ctx) {
            switch (node.name) {
                case "g", "a", "switch" -> children(node, s, ctx);
                case "svg" -> nested(node, s, ctx, null, null, false);
                case "use" -> use(node, s, ctx);
                case "text" -> text(node, s, ctx);
                case "image" -> image(node, s, ctx);
                default -> {
                    List<Seg> path = shape(node, s, ctx);
                    if (path != null && draws(path)) {
                        paint(path, s, ctx);
                    }
                }
            }
        }

        /** A nested {@code svg}, or the {@code symbol} or {@code svg} a {@code use} draws, with its own viewport. */
        void nested(Node node, Style s, Context ctx, Double sizeW, Double sizeH, boolean sized) {
            double x = attr(node, "x", "x", s, ctx);
            double y = attr(node, "y", "y", s, ctx);
            Double w = length(node.attrs.get("width"), "x", s, ctx);
            Double h = length(node.attrs.get("height"), "y", s, ctx);
            if (sized) {
                w = sizeW != null ? sizeW : w;
                h = sizeH != null ? sizeH : h;
            }
            double width = w == null ? ctx.width() : w;
            double height = h == null ? ctx.height() : h;
            if (width <= 0 || height <= 0) {
                return;
            }
            if (node.name.equals("symbol")) {
                x = 0.0;
                y = 0.0;
            }
            double[] vb = viewBox(node);
            Context inner = ctx.withSize(vb != null ? vb[2] : width, vb != null ? vb[3] : height);
            try (GraphicsScope clip = page.clip(new Shape().rect(x, y, width, height))) {
                if (vb == null) {
                    if (x != 0 || y != 0) {
                        try (GraphicsScope moved = page.transform(1, 0, 0, 1, x, y)) {
                            children(node, s, inner);
                        }
                    } else {
                        children(node, s, inner);
                    }
                } else {
                    GraphicsScope scope = viewport(vb, new double[] {x, y, width, height},
                            node.attr("preserveAspectRatio", ""));
                    if (scope != null) {
                        try (scope) {
                            children(node, s, inner);
                        }
                    }
                }
            }
        }

        void use(Node node, Style s, Context ctx) {
            Node t = target(node);
            if (t == null || node.badUse || ctx.uses() >= MAX_USE_DEPTH) {
                return;
            }
            Context inner = new Context(ctx.width(), ctx.height(), ctx.alpha(), ctx.uses() + 1, ctx.depth() + 1);
            double x = attr(node, "x", "x", s, ctx);
            double y = attr(node, "y", "y", s, ctx);
            GraphicsScope scope = x != 0 || y != 0 ? page.transform(1, 0, 0, 1, x, y) : null;
            try {
                if (t.name.equals("symbol") || t.name.equals("svg")) {
                    Style ts = style(t, s, inner);
                    if (lower(ts.get("display", "")).equals("none")) {
                        return;
                    }
                    nested(t, ts, inner, length(node.attrs.get("width"), "x", s, ctx),
                            length(node.attrs.get("height"), "y", s, ctx), true);
                } else {
                    element(t, s, inner);
                }
            } finally {
                if (scope != null) {
                    scope.close();
                }
            }
        }

        /** A clipping scope for {@code clip-path}; null for no clipping, {@code Boolean.FALSE} to draw nothing. */
        Object clip(Node node, String value, Style s, Context ctx) {
            String v = strip(value);
            if (!(v.startsWith("url(") && v.endsWith(")"))) {
                return null;
            }
            String ref = strip(strip(v.substring(4, v.length() - 1)), "\"'");
            Node clipNode = ref.startsWith("#") ? ids.get(ref.substring(1)) : null;
            if (clipNode == null || !clipNode.name.equals("clipPath")) {
                return null;
            }
            Shape shape = new Shape();
            double[] base = IDENTITY;
            if (clipNode.attrs.containsKey("transform")) {
                double[] parsed = transform(clipNode.attrs.get("transform"));
                if (parsed != null) {
                    base = parsed;
                }
            }
            if (lower(clipNode.attr("clipPathUnits", "")).equals("objectboundingbox")) {
                double[] box = bounds(node, s, ctx);
                if (box == null || box[2] <= box[0] || box[3] <= box[1]) {
                    return Boolean.FALSE;
                }
                base = multiply(base, new double[] {box[2] - box[0], 0.0, 0.0, box[3] - box[1], box[0], box[1]});
            }
            Style clipStyle = style(clipNode, s, ctx);
            Boolean evenOdd = null;
            for (Node child : clipNode.kids) {
                double[] m;
                Node shapeNode;
                Style ss;
                if (child.name.equals("use")) {
                    Node t = target(child);
                    if (t == null || !SHAPES.contains(t.name)) {
                        continue;
                    }
                    Style cs = style(child, clipStyle, ctx);
                    Style ts = style(t, cs, ctx);
                    m = matrixOf(t);
                    double[] outer = matrixOf(child);
                    double[] offset = {1.0, 0.0, 0.0, 1.0, attr(child, "x", "x", cs, ctx), attr(child, "y", "y", cs, ctx)};
                    m = m != null && outer != null ? multiply(multiply(m, offset), outer) : null;
                    shapeNode = t;
                    ss = ts;
                } else if (SHAPES.contains(child.name)) {
                    ss = style(child, clipStyle, ctx);
                    m = matrixOf(child);
                    shapeNode = child;
                } else {
                    continue;
                }
                if (m == null || lower(ss.get("display", "")).equals("none")
                        || Set.of("hidden", "collapse").contains(lower(ss.get("visibility", "")))) {
                    continue;
                }
                List<Seg> path = shape(shapeNode, ss, ctx);
                if (path == null || !draws(path)) {
                    continue;
                }
                if (shapeOf(path, multiply(m, base)) == null) {
                    continue;
                }
                if (evenOdd == null) {
                    evenOdd = lower(ss.get("clip-rule", "")).equals("evenodd");
                }
                toShape(path, multiply(m, base), shape);
            }
            if (shape.isEmpty()) {
                return Boolean.FALSE;
            }
            return page.clip(shape, evenOdd != null && evenOdd);
        }

        /** An element's own transform; null if it cannot be inverted. */
        double[] matrixOf(Node node) {
            double[] m = IDENTITY;
            if (node.attrs.containsKey("transform")) {
                double[] parsed = transform(node.attrs.get("transform"));
                if (parsed != null) {
                    m = parsed;
                }
            }
            return invert(m) != null ? m : null;
        }

        double[] bounds(Node node, Style s, Context ctx) {
            List<Seg> path = SHAPES.contains(node.name) ? shape(node, s, ctx) : null;
            return path != null && !path.isEmpty() ? bbox(path) : null;
        }

        List<Seg> shape(Node node, Style s, Context ctx) {
            Map<String, String> a = node.attrs;
            switch (node.name) {
                case "rect" -> {
                    double w = attr(node, "width", "x", s, ctx);
                    double h = attr(node, "height", "y", s, ctx);
                    if (w <= 0 || h <= 0) {
                        return null;
                    }
                    Double rx = length(a.get("rx"), "x", s, ctx);
                    Double ry = length(a.get("ry"), "y", s, ctx);
                    rx = rx != null && rx < 0 ? null : rx;
                    ry = ry != null && ry < 0 ? null : ry;
                    if (rx == null) {
                        rx = ry != null ? ry : 0.0;
                    }
                    if (ry == null) {
                        ry = rx;
                    }
                    return rectPath(attr(node, "x", "x", s, ctx), attr(node, "y", "y", s, ctx), w, h,
                            Math.min(rx, w / 2), Math.min(ry, h / 2));
                }
                case "circle" -> {
                    double r = attr(node, "r", "", s, ctx);
                    if (r <= 0) {
                        return null;
                    }
                    return ellipsePath(attr(node, "cx", "x", s, ctx), attr(node, "cy", "y", s, ctx), r, r);
                }
                case "ellipse" -> {
                    Double rx = length(a.get("rx"), "x", s, ctx);
                    Double ry = length(a.get("ry"), "y", s, ctx);
                    if (rx == null) {
                        rx = ry;
                    }
                    if (ry == null) {
                        ry = rx;
                    }
                    if (rx == null || ry == null || rx <= 0 || ry <= 0) {
                        return null;
                    }
                    return ellipsePath(attr(node, "cx", "x", s, ctx), attr(node, "cy", "y", s, ctx), rx, ry);
                }
                case "line" -> {
                    return new ArrayList<>(List.of(
                            new Seg('M', attr(node, "x1", "x", s, ctx), attr(node, "y1", "y", s, ctx)),
                            new Seg('L', attr(node, "x2", "x", s, ctx), attr(node, "y2", "y", s, ctx))));
                }
                case "polyline", "polygon" -> {
                    List<Double> nums = points(node.attr("points", ""));
                    if (nums.size() < 4) {
                        return null;
                    }
                    List<Seg> path = new ArrayList<>();
                    path.add(new Seg('M', nums.get(0), nums.get(1)));
                    for (int i = 2; i < nums.size() - 1; i += 2) {
                        path.add(new Seg('L', nums.get(i), nums.get(i + 1)));
                    }
                    if (node.name.equals("polygon")) {
                        path.add(new Seg('Z'));
                    }
                    return path;
                }
                case "path" -> {
                    return pathData(node.attr("d", ""));
                }
                default -> {
                    return null;
                }
            }
        }

        // -- painting

        /** A paint: null, {"color", rgb, alpha} or {"gradient", node}. */
        Object[] paintOf(String value, Style s) {
            if (value == null) {
                return null;
            }
            String v = strip(value);
            if (v.startsWith("url(")) {
                int close = v.indexOf(')');
                if (close < 0) {
                    return null;
                }
                String ref = strip(strip(v.substring(4, close)), "\"'");
                Node t = ref.startsWith("#") ? ids.get(ref.substring(1)) : null;
                if (t != null && (t.name.equals("linearGradient") || t.name.equals("radialGradient"))) {
                    return new Object[] {"gradient", t};
                }
                String fallback = strip(v.substring(close + 1));
                return !fallback.isEmpty() && !fallback.startsWith("url(") ? paintOf(fallback, s) : null;
            }
            String lowered = lower(v);
            if (lowered.equals("none")) {
                return null;
            }
            if (lowered.equals("currentcolor")) {
                v = s.get("color", "black");
                if (lower(strip(v)).equals("currentcolor")) {
                    v = "black";
                }
            }
            double[] c = color(v);
            if (c == null) {
                return null;
            }
            return new Object[] {"color", new double[] {c[0], c[1], c[2]}, c[3]};
        }

        void paint(List<Seg> path, Style s, Context ctx) {
            if (Set.of("hidden", "collapse").contains(lower(s.get("visibility", "")))) {
                return;
            }
            Object[] fill = paintOf(s.get("fill", "black"), s);
            if (fill != null) {
                double alpha = ctx.alpha() * opacity(s.props.get("fill-opacity"));
                boolean evenOdd = lower(s.get("fill-rule", "")).equals("evenodd");
                fillOrStroke(path, fill, alpha, s, ctx, false, evenOdd);
            }
            Object[] stroke = paintOf(s.props.get("stroke"), s);
            if (stroke != null && s.strokeWidth > 0) {
                double alpha = ctx.alpha() * opacity(s.props.get("stroke-opacity"));
                fillOrStroke(path, stroke, alpha, s, ctx, true, false);
            }
        }

        void fillOrStroke(List<Seg> path, Object[] paint, double alpha, Style s, Context ctx, boolean stroke,
                boolean evenOdd) {
            double[] matrix = null;
            Gradient gradient = null;
            double[] rgb;
            if (paint[0].equals("color")) {
                alpha *= (Double) paint[2];
                rgb = (double[]) paint[1];
            } else {
                Object[] made = gradient((Node) paint[1], path, ctx);
                if (made == null) {
                    return;
                }
                if (made[0].equals("color")) {
                    rgb = (double[]) made[1];
                } else {
                    gradient = (Gradient) made[1];
                    matrix = (double[]) made[2];
                    rgb = null;
                }
            }
            if (alpha <= 0) {
                return;
            }
            ShapeStyle style = new ShapeStyle();
            double width = s.strokeWidth;
            double[] dash = null;
            double dashPhase = 0;
            if (stroke) {
                String cap = lower(s.get("stroke-linecap", "butt"));
                String join = lower(s.get("stroke-linejoin", "miter"));
                style.cap(switch (cap) {
                    case "round" -> ShapeStyle.LineCap.ROUND;
                    case "square" -> ShapeStyle.LineCap.SQUARE;
                    default -> ShapeStyle.LineCap.BUTT;
                });
                style.join(switch (join) {
                    case "round" -> ShapeStyle.LineJoin.ROUND;
                    case "bevel" -> ShapeStyle.LineJoin.BEVEL;
                    default -> ShapeStyle.LineJoin.MITER;
                });
                if (s.dash != null) {
                    dash = s.dash;
                    dashPhase = s.dashOffset;
                }
            }
            Shape shape;
            if (gradient != null) {
                double[] inverse = invert(matrix);
                shape = inverse != null ? shapeOf(path, inverse) : null;
                if (stroke && shape != null) {
                    width = width / Math.sqrt(Math.abs(matrix[0] * matrix[3] - matrix[1] * matrix[2]));
                    if (s.dash != null) {
                        double factor = width / s.strokeWidth;
                        dash = new double[s.dash.length];
                        for (int i = 0; i < dash.length; i++) {
                            dash[i] = s.dash[i] * factor;
                        }
                        dashPhase = s.dashOffset * factor;
                    }
                }
            } else {
                shape = shapeOf(path, null);
            }
            if (shape == null || !Double.isFinite(width)) {
                return;
            }
            if (dash != null) {
                double sum = 0;
                boolean ok = Double.isFinite(dashPhase);
                for (double d : dash) {
                    ok &= Double.isFinite(d);
                    sum += d;
                }
                if (!(ok && sum > 0)) {
                    dash = null;
                }
            }
            List<GraphicsScope> scopes = new ArrayList<>();
            try {
                if (alpha < 1) {
                    scopes.add(page.opacity(alpha));
                }
                if (gradient != null) {
                    scopes.add(page.transform(matrix[0], matrix[1], matrix[2], matrix[3], matrix[4], matrix[5]));
                }
                if (stroke) {
                    style.lineWidth(width);
                    if (dash != null) {
                        style.dash(dash, dashPhase);
                    }
                    if (gradient != null) {
                        style.strokePattern(gradient);
                    } else {
                        style.stroke(Color.rgb(rgb[0], rgb[1], rgb[2]));
                    }
                    style.fill(null);
                } else {
                    style.stroke(null);
                    if (gradient != null) {
                        style.fillPattern(gradient);
                    } else {
                        style.fill(Color.rgb(rgb[0], rgb[1], rgb[2]));
                    }
                    style.evenOdd(evenOdd);
                }
                page.drawShape(shape, style);
            } finally {
                close(scopes);
            }
        }

        /** The gradient and those it takes attributes and stops from ({@code href}). */
        List<Node> gradientChain(Node node) {
            List<Node> chain = new ArrayList<>();
            chain.add(node);
            while (chain.size() < 16) {
                Node t = target(chain.get(chain.size() - 1));
                if (t == null || !(t.name.equals("linearGradient") || t.name.equals("radialGradient"))
                        || chain.contains(t)) {
                    break;
                }
                chain.add(t);
            }
            return chain;
        }

        /** {"gradient", gradient, matrix to user space}, {"color", rgb} for a solid color, or null to paint nothing. */
        Object[] gradient(Node node, List<Seg> path, Context ctx) {
            List<Node> chain = gradientChain(node);
            java.util.function.Function<String, String> attr = name -> {
                for (Node g : chain) {
                    if (g.attrs.containsKey(name) && (g.name.equals(node.name) || name.equals("gradientUnits")
                            || name.equals("gradientTransform") || name.equals("spreadMethod"))) {
                        return g.attrs.get(name);
                    }
                }
                return null;
            };
            Node stopsNode = null;
            for (Node g : chain) {
                if (g.kids.stream().anyMatch(c -> c.name.equals("stop"))) {
                    stopsNode = g;
                    break;
                }
            }
            List<double[]> stops = new ArrayList<>(); // offset, r, g, b
            Style s = new Style(); // gradients inherit from where they are, not from what they paint
            if (stopsNode != null) {
                Style gs = style(stopsNode, s, ctx);
                double last = 0.0;
                for (Node stop : stopsNode.kids) {
                    if (!stop.name.equals("stop")) {
                        continue;
                    }
                    Style ss = style(stop, gs, ctx);
                    String offsetText = strip(stop.attr("offset", "0"));
                    double[] scanned = scanNumber(offsetText, 0);
                    double offset = 0.0;
                    if (scanned != null) {
                        offset = offsetText.substring((int) scanned[1]).equals("%") ? scanned[0] / 100 : scanned[0];
                    }
                    offset = Math.min(1.0, Math.max(last, offset));
                    String stopColor = ss.get("stop-color", "black");
                    if (lower(strip(stopColor)).equals("currentcolor")) {
                        stopColor = ss.get("color", "black");
                    }
                    double[] c = color(stopColor);
                    stops.add(c != null ? new double[] {offset, c[0], c[1], c[2]} : new double[] {offset, 0, 0, 0});
                    last = offset;
                }
            }
            if (stops.isEmpty()) {
                return null;
            }
            if (stops.size() == 1) {
                return new Object[] {"color", rgbOf(stops.get(0))};
            }
            // Stops at the same offset (a hard edge): the later one moves just past the earlier.
            List<double[]> cleaned = new ArrayList<>();
            for (double[] stop : stops) {
                double offset = stop[0];
                if (!cleaned.isEmpty() && offset <= cleaned.get(cleaned.size() - 1)[0]) {
                    offset = cleaned.get(cleaned.size() - 1)[0] + 1e-5;
                    if (offset > 1) {
                        double[] lastStop = cleaned.get(cleaned.size() - 1);
                        cleaned.set(cleaned.size() - 1, new double[] {lastStop[0], stop[1], stop[2], stop[3]});
                        continue;
                    }
                }
                cleaned.add(new double[] {offset, stop[1], stop[2], stop[3]});
            }
            if (cleaned.size() == 1) {
                return new Object[] {"color", rgbOf(cleaned.get(0))};
            }
            String units = attr.apply("gradientUnits");
            boolean bboxUnits = !lower(units != null ? units : "").equals("userspaceonuse");
            double[] matrix = IDENTITY;
            String transformText = attr.apply("gradientTransform");
            if (transformText != null) {
                double[] parsed = transform(transformText);
                if (parsed != null) {
                    matrix = parsed;
                }
            }
            Context unitCtx = ctx;
            if (bboxUnits) {
                double[] box = bbox(path);
                if (box == null || box[2] <= box[0] || box[3] <= box[1]) {
                    return null;
                }
                matrix = multiply(matrix, new double[] {box[2] - box[0], 0.0, 0.0, box[3] - box[1], box[0], box[1]});
                unitCtx = ctx.withSize(1.0, 1.0);
            }
            Context coordCtx = unitCtx;
            java.util.function.BiFunction<String[], String, Double> coord = (spec, def) -> {
                String value = attr.apply(spec[0]);
                String text = value != null ? value : def;
                if (bboxUnits) {
                    Length parsed = lengthUnit(text);
                    if (parsed != null) {
                        return parsed.unit().equals("%") ? parsed.number() / 100 : parsed.number();
                    }
                    parsed = lengthUnit(def);
                    return parsed != null && parsed.unit().equals("%") ? parsed.number() / 100 : 0.0;
                }
                Double length = length(text, spec[1], s, coordCtx);
                if (length == null) {
                    length = length(def, spec[1], s, coordCtx);
                }
                return length == null ? 0.0 : length;
            };
            List<Gradient.Stop> gradientStops = new ArrayList<>();
            for (double[] stop : cleaned) {
                gradientStops.add(new Gradient.Stop(stop[0], Color.rgb(stop[1], stop[2], stop[3])));
            }
            Gradient made;
            if (node.name.equals("linearGradient")) {
                double x1 = coord.apply(new String[] {"x1", "x"}, "0%");
                double y1 = coord.apply(new String[] {"y1", "y"}, "0%");
                double x2 = coord.apply(new String[] {"x2", "x"}, "100%");
                double y2 = coord.apply(new String[] {"y2", "y"}, "0%");
                if (x1 == x2 && y1 == y2) {
                    return new Object[] {"color", rgbOf(cleaned.get(cleaned.size() - 1))};
                }
                made = new LinearGradient(x1, y1, x2, y2, gradientStops);
            } else {
                double cx = coord.apply(new String[] {"cx", "x"}, "50%");
                double cy = coord.apply(new String[] {"cy", "y"}, "50%");
                double r = coord.apply(new String[] {"r", ""}, "50%");
                double fx = attr.apply("fx") != null ? coord.apply(new String[] {"fx", "x"}, "50%") : cx;
                double fy = attr.apply("fy") != null ? coord.apply(new String[] {"fy", "y"}, "50%") : cy;
                double fr = Math.max(0.0, coord.apply(new String[] {"fr", ""}, "0%"));
                if (r <= 0) {
                    return new Object[] {"color", rgbOf(cleaned.get(cleaned.size() - 1))};
                }
                made = new RadialGradient(fx, fy, Math.min(fr, r), cx, cy, r, gradientStops);
            }
            if (invert(matrix) == null) {
                return null;
            }
            return new Object[] {"gradient", made, matrix};
        }

        private double[] rgbOf(double[] stop) {
            return new double[] {stop[1], stop[2], stop[3]};
        }

        // -- text and images

        private Double first(String value, String axis, Style style, Context ctx) {
            if (value == null) {
                return null;
            }
            List<String> parts = words(value.replace(',', ' '));
            return parts.isEmpty() ? null : length(parts.get(0), axis, style, ctx);
        }

        private void collect(Node element, Style style, int depth, List<Run> runs, Context ctx) {
            Double x = first(element.attrs.get("x"), "x", style, ctx);
            Double y = first(element.attrs.get("y"), "y", style, ctx);
            Double dxValue = first(element.attrs.get("dx"), "x", style, ctx);
            Double dyValue = first(element.attrs.get("dy"), "y", style, ctx);
            Double[] pendingXY = {x, y};
            double[] pendingD = {dxValue == null ? 0.0 : dxValue, dyValue == null ? 0.0 : dyValue};
            for (Object child : element.children) {
                if (child instanceof String text) {
                    String t = text.replace("\n", "").replace("\r", "").replace('\t', ' ');
                    if (!t.isEmpty()) {
                        runs.add(new Run(t, style, pendingXY[0], pendingXY[1], pendingD[0], pendingD[1]));
                        pendingXY = new Double[] {null, null};
                        pendingD = new double[] {0.0, 0.0};
                    }
                } else if (child instanceof Node node && (node.name.equals("tspan") || node.name.equals("a"))
                        && depth < 32) {
                    Style cs = style(node, style, ctx);
                    if (!lower(cs.get("display", "")).equals("none")) {
                        int before = runs.size();
                        collect(node, cs, depth + 1, runs, ctx);
                        boolean pendingSet = pendingXY[0] != null || pendingXY[1] != null || pendingD[0] != 0.0
                                || pendingD[1] != 0.0;
                        if (runs.size() > before && pendingSet) {
                            Run run = runs.get(before);
                            runs.set(before, new Run(run.text(), run.style(),
                                    run.x() != null ? run.x() : pendingXY[0], run.y() != null ? run.y() : pendingXY[1],
                                    run.dx() + pendingD[0], run.dy() + pendingD[1]));
                            pendingXY = new Double[] {null, null};
                            pendingD = new double[] {0.0, 0.0};
                        }
                    }
                }
            }
        }

        /** A {@code text} element and its {@code tspan} children, as runs in the standard fonts. */
        void text(Node node, Style s, Context ctx) {
            List<Run> runs = new ArrayList<>();
            collect(node, s, 0, runs, ctx);
            // White space (xml:space default): spaces collapsed, and trimmed at the ends.
            boolean previousSpace = true;
            for (int r = 0; r < runs.size(); r++) {
                Run run = runs.get(r);
                StringBuilder out = new StringBuilder();
                String text = run.text();
                for (int i = 0; i < text.length(); i++) {
                    char ch = text.charAt(i);
                    if (ch == ' ') {
                        if (previousSpace) {
                            continue;
                        }
                        previousSpace = true;
                    } else {
                        previousSpace = false;
                    }
                    out.append(ch);
                }
                runs.set(r, new Run(out.toString(), run.style(), run.x(), run.y(), run.dx(), run.dy()));
            }
            while (!runs.isEmpty() && runs.get(runs.size() - 1).text().endsWith(" ")) {
                Run last = runs.get(runs.size() - 1);
                String text = last.text().substring(0, last.text().length() - 1);
                if (text.isEmpty()) {
                    runs.remove(runs.size() - 1);
                } else {
                    runs.set(runs.size() - 1, new Run(text, last.style(), last.x(), last.y(), last.dx(), last.dy()));
                }
            }
            // Chunks start at runs with an absolute position; each is anchored on its own.
            double cx = 0.0;
            double cy = 0.0;
            List<List<Run>> chunks = new ArrayList<>();
            for (Run run : runs) {
                if (run.x() != null || chunks.isEmpty()) {
                    chunks.add(new ArrayList<>());
                }
                chunks.get(chunks.size() - 1).add(run);
            }
            record Placed(String shown, Style style, StandardFont font, double x, double y) {
            }
            for (List<Run> chunk : chunks) {
                List<Placed> placed = new ArrayList<>();
                for (Run run : chunk) {
                    if (run.x() != null) {
                        cx = run.x();
                    }
                    if (run.y() != null) {
                        cy = run.y();
                    }
                    cx += run.dx();
                    cy += run.dy();
                    StandardFont font = font(run.style());
                    String shown = showable(font, run.text());
                    double w = run.style().fontSize > 0 ? font.width(shown, run.style().fontSize) : 0.0;
                    placed.add(new Placed(shown, run.style(), font, cx, cy));
                    cx += w;
                }
                String anchor = lower(chunk.get(0).style().get("text-anchor", "start"));
                double shift = 0.0;
                if ((anchor.equals("middle") || anchor.equals("end")) && !placed.isEmpty()) {
                    double total = cx - placed.get(0).x();
                    shift = anchor.equals("middle") ? -total / 2 : -total;
                }
                for (Placed p : placed) {
                    drawRun(p.shown(), p.style(), p.font(), p.x() + shift, p.y(), ctx);
                }
            }
        }

        StandardFont font(Style s) {
            String families = lower(s.get("font-family", "sans-serif"));
            String base = "Helvetica";
            for (String family : families.split(",", -1)) {
                String name = strip(strip(strip(family), "\"'"));
                if (Set.of("serif", "times", "times new roman", "times-roman", "georgia", "cambria", "garamond")
                        .contains(name)) {
                    base = "Times";
                    break;
                }
                if (Set.of("monospace", "courier", "courier new", "consolas", "menlo", "monaco", "lucida console")
                        .contains(name)) {
                    base = "Courier";
                    break;
                }
                if (Set.of("sans-serif", "helvetica", "arial", "verdana", "tahoma", "segoe ui", "system-ui",
                        "liberation sans", "dejavu sans").contains(name)) {
                    break;
                }
            }
            String weight = lower(strip(s.get("font-weight", "normal")));
            boolean numeric = !weight.isEmpty() && weight.length() <= 4 && weight.chars().allMatch(c -> c >= '0' && c <= '9');
            boolean bold = weight.equals("bold") || weight.equals("bolder") || (numeric && Integer.parseInt(weight) >= 600);
            String style = lower(strip(s.get("font-style", "normal")));
            boolean italic = style.equals("italic") || style.equals("oblique");
            String name;
            if (base.equals("Times")) {
                name = bold ? (italic ? "Times-BoldItalic" : "Times-Bold") : (italic ? "Times-Italic" : "Times-Roman");
            } else {
                name = base + (bold ? (italic ? "-BoldOblique" : "-Bold") : (italic ? "-Oblique" : ""));
            }
            return StandardFont.of(name);
        }

        void drawRun(String text, Style s, StandardFont font, double x, double y, Context ctx) {
            if (strip(text, " ").isEmpty() || !(s.fontSize > 0) || !finite(x, y)) {
                return;
            }
            if (Set.of("hidden", "collapse").contains(lower(s.get("visibility", "")))) {
                return;
            }
            Object[] paint = paintOf(s.get("fill", "black"), s);
            if (paint == null) {
                return;
            }
            double alpha = ctx.alpha() * opacity(s.props.get("fill-opacity"));
            double[] rgb;
            if (paint[0].equals("color")) {
                rgb = (double[]) paint[1];
                alpha *= (Double) paint[2];
            } else { // text is filled with the gradient's first color
                Node stop = null;
                for (Node g : gradientChain((Node) paint[1])) {
                    for (Node c : g.kids) {
                        if (c.name.equals("stop")) {
                            stop = c;
                            break;
                        }
                    }
                    if (stop != null) {
                        break;
                    }
                }
                if (stop == null) {
                    return;
                }
                double[] parsed = color(style(stop, new Style(), ctx).get("stop-color", "black"));
                rgb = parsed != null ? new double[] {parsed[0], parsed[1], parsed[2]} : new double[] {0, 0, 0};
            }
            if (alpha <= 0) {
                return;
            }
            List<GraphicsScope> scopes = new ArrayList<>();
            try {
                if (alpha < 1) {
                    scopes.add(page.opacity(alpha));
                }
                scopes.add(page.transform(1, 0, 0, -1, x, y));
                page.drawText(text, 0, 0, font.getName(), s.fontSize, Color.rgb(rgb[0], rgb[1], rgb[2]));
            } finally {
                close(scopes);
            }
        }

        void image(Node node, Style s, Context ctx) {
            if (Set.of("hidden", "collapse").contains(lower(s.get("visibility", "")))) {
                return;
            }
            if (!node.imageRead) {
                node.image = dataImage(node.attr("href", ""));
                node.imageRead = true;
            }
            Image image = node.image;
            if (image == null) {
                return;
            }
            double x = attr(node, "x", "x", s, ctx);
            double y = attr(node, "y", "y", s, ctx);
            Double w = length(node.attrs.get("width"), "x", s, ctx);
            Double h = length(node.attrs.get("height"), "y", s, ctx);
            double iw = image.getWidth();
            double ih = image.getHeight();
            double width;
            double height;
            if (w == null && h == null) {
                width = iw;
                height = ih;
            } else if (w == null) {
                height = h;
                width = h * iw / ih;
            } else if (h == null) {
                width = w;
                height = w * ih / iw;
            } else {
                width = w;
                height = h;
            }
            if (!(0 < width && width < Double.POSITIVE_INFINITY && 0 < height && height < Double.POSITIVE_INFINITY)) {
                return;
            }
            List<GraphicsScope> scopes = new ArrayList<>();
            try {
                if (ctx.alpha() < 1) {
                    scopes.add(page.opacity(ctx.alpha()));
                }
                scopes.add(page.clip(new Shape().rect(x, y, width, height)));
                GraphicsScope scope = viewport(new double[] {0.0, 0.0, iw, ih}, new double[] {x, y, width, height},
                        node.attr("preserveAspectRatio", ""));
                if (scope == null) {
                    return;
                }
                scopes.add(scope);
                scopes.add(page.transform(1, 0, 0, -1, 0, ih));
                page.drawImage(image, 0, 0, iw, ih);
            } finally {
                close(scopes);
            }
        }
    }

    /** The numbers of a {@code points} attribute, up to the first error, in pairs. */
    private static List<Double> points(String value) {
        List<Double> out = new ArrayList<>();
        int pos = skip(value, 0);
        while (pos < value.length()) {
            double[] scanned = scanNumber(value, pos);
            if (scanned == null) {
                break;
            }
            out.add(scanned[0]);
            pos = skip(value, (int) scanned[1]);
        }
        if (out.size() % 2 == 1) {
            out.remove(out.size() - 1);
        }
        return out;
    }

    /** The text with characters the font cannot show as {@code ?}. */
    private static String showable(StandardFont font, String text) {
        if (font.canEncode(text)) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        text.codePoints().forEach(cp -> {
            String ch = new String(Character.toChars(cp));
            out.append(font.canEncode(ch) ? ch : "?");
        });
        return out.toString();
    }

    /** The image of a {@code data:} URI with base64 data; null for anything else. */
    private static Image dataImage(String href) {
        href = strip(href);
        if (href.length() < 5 || !lower(href.substring(0, 5)).equals("data:")) {
            return null;
        }
        int comma = href.indexOf(',');
        if (comma < 0 || !lower(href.substring(5, comma)).endsWith(";base64")) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        for (int i = comma + 1; i < href.length(); i++) {
            char c = href.charAt(i);
            if (WS.indexOf(c) < 0) {
                text.append(c);
            }
        }
        String body = text.toString();
        int end = body.length();
        while (end > 0 && body.charAt(end - 1) == '=') {
            end--;
        }
        if (body.length() % 4 != 0 || body.length() - end > 2) {
            return null;
        }
        for (int i = 0; i < end; i++) {
            char c = body.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '+' || c == '/')) {
                return null;
            }
        }
        try {
            return Image.fromBytes(Base64.getDecoder().decode(body));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
