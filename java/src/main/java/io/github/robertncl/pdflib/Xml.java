package io.github.robertncl.pdflib;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A small XML parser (XML 1.0), for the formats that are read: SVG and XFDF.
 *
 * <p>Written for untrusted input: no DTD is read, so none can define entities, and nothing outside
 * the document is; only the predefined entities and character references are replaced; elements
 * nest at most {@link #MAX_DEPTH} deep; and it takes time in step with the length of the text.
 * Names are read without their namespace prefix, and attributes with one are left out, except
 * {@code href}.
 */
final class Xml {

    /** The deepest that elements may nest. */
    static final int MAX_DEPTH = 128;
    static final String WS = " \t\n\r";
    static final String HEX = "0123456789abcdefABCDEF";

    private Xml() {
    }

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

    static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        for (String part : text.split(" ", -1)) {
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out;
    }

    private static IllegalArgumentException error(String what, String message) {
        return new IllegalArgumentException(what + " is not well-formed: " + message);
    }

    static final class Node {
        final String name;
        final Map<String, String> attrs;
        final List<Object> children = new ArrayList<>(); // elements and text, in order
        final List<Node> kids = new ArrayList<>(); // the elements alone
        Node parent;
        private Set<String> classes; // the names in its class attribute, each once
        int index; // in document order, from 0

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

    private static String decode(byte[] data, Charset charset, int offset, String what) {
        try {
            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, offset, data.length - offset)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(what + " is not valid UTF-8 or UTF-16");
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

    /** The text of a document; {@code what} is what error messages call it. */
    static String decode(byte[] data, String what) {
        if (startsWith(data, 0xEF, 0xBB, 0xBF)) {
            return decode(data, StandardCharsets.UTF_8, 3, what);
        }
        if (startsWith(data, 0xFE, 0xFF)) {
            return decode(data, StandardCharsets.UTF_16BE, 2, what);
        }
        if (startsWith(data, 0xFF, 0xFE)) {
            return decode(data, StandardCharsets.UTF_16LE, 2, what);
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
                        throw new IllegalArgumentException(what + "'s encoding '" + name
                                + "' is not supported: use UTF-8");
                    }
                }
            }
        }
        return decode(data, StandardCharsets.UTF_8, 0, what);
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

    /** The document element, read by a small XML parser; {@code what} is what error messages call the document. */
    static Node parse(String text, String what) {
        int count = 0;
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
                    throw error(what, "an unclosed processing instruction");
                }
                pos = end + 2;
            } else if (text.startsWith("<!--", pos)) {
                int end = text.indexOf("-->", pos + 4);
                if (end < 0) {
                    throw error(what, "an unclosed comment");
                }
                pos = end + 3;
            } else if (text.startsWith("<![CDATA[", pos)) {
                int end = text.indexOf("]]>", pos);
                if (end < 0) {
                    throw error(what, "an unclosed CDATA section");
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
                    throw error(what, "an unclosed declaration");
                }
                pos = end + 1;
            } else if (text.startsWith("</", pos)) {
                int end = text.indexOf('>', pos);
                if (end < 0) {
                    throw error(what, "an unclosed end tag");
                }
                String name = strip(text.substring(pos + 2, end));
                if (stack.isEmpty() || !stack.peek().name.equals(localName(name))) {
                    throw error(what, "</" + name + "> does not close the open element");
                }
                stack.pop();
                pos = end + 1;
            } else {
                if (root != null && stack.isEmpty()) {
                    throw error(what, "more than one document element");
                }
                int[] end = new int[1];
                boolean[] empty = new boolean[1];
                Node node = startTag(text, pos + 1, end, empty, what);
                pos = end[0];
                node.index = count++;
                if (!stack.isEmpty()) {
                    stack.peek().children.add(node);
                    stack.peek().kids.add(node);
                    node.parent = stack.peek();
                } else {
                    root = node;
                }
                if (!empty[0]) {
                    if (stack.size() >= MAX_DEPTH) {
                        throw new IllegalArgumentException(what + " nests elements more than " + MAX_DEPTH + " deep");
                    }
                    stack.push(node);
                }
            }
        }
        if (root == null) {
            throw error(what, "no document element");
        }
        if (!stack.isEmpty()) {
            throw error(what, "the document ends inside an element");
        }
        return root;
    }

    private static Node startTag(String text, int pos, int[] endOut, boolean[] emptyOut, String what) {
        int n = text.length();
        int start = pos;
        while (pos < n && WS.indexOf(text.charAt(pos)) < 0 && text.charAt(pos) != '/' && text.charAt(pos) != '>') {
            pos++;
        }
        String name = text.substring(start, pos);
        if (name.isEmpty()) {
            throw error(what, "a tag without a name");
        }
        Map<String, String> attrs = new LinkedHashMap<>();
        while (true) {
            while (pos < n && WS.indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            if (pos >= n) {
                throw error(what, "an unclosed <" + name + "> tag");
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
                throw error(what, "an attribute without a value in <" + name + ">");
            }
            pos++;
            while (pos < n && WS.indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            if (pos >= n || (text.charAt(pos) != '"' && text.charAt(pos) != '\'')) {
                throw error(what, "an unquoted attribute in <" + name + ">");
            }
            int end = text.indexOf(text.charAt(pos), pos + 1);
            if (end < 0) {
                throw error(what, "an unclosed attribute in <" + name + ">");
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
}
