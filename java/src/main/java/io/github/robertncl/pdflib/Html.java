package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTML and CSS to PDF, for {@link Document#addHtml}: a small layout engine for documents, not a
 * web browser. The same as the Python package's {@code pdflib.html}; see the README for the HTML
 * and CSS it understands.
 */
final class Html {
    private Html() {
    }

    private static final int MAX_DEPTH = 200; // deeper elements are folded into their parent

    static boolean ws(int c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
    }

    /** ASCII lower case: tag, attribute and property names. */
    static String lower(String text) {
        char[] chars = text.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] >= 'A' && chars[i] <= 'Z') {
                chars[i] += 32;
            }
        }
        return new String(chars);
    }

    private static boolean letter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean digit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean hex(char c) {
        return digit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    /** {@code text} without HTML whitespace at either end. */
    static String strip(String text) {
        return strip(text, "");
    }

    private static boolean in(char c, String extra) {
        return ws(c) || extra.indexOf(c) >= 0;
    }

    private static String strip(String text, String extra) {
        int start = 0;
        int end = text.length();
        while (start < end && in(text.charAt(start), extra)) {
            start++;
        }
        while (end > start && in(text.charAt(end - 1), extra)) {
            end--;
        }
        return text.substring(start, end);
    }

    private static String rstrip(String text) {
        int end = text.length();
        while (end > 0 && ws(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    /** Split at HTML whitespace. */
    static List<String> split(String text) {
        List<String> out = new ArrayList<>();
        int start = -1;
        for (int i = 0; i <= text.length(); i++) {
            boolean space = i == text.length() || ws(text.charAt(i));
            if (space) {
                if (start >= 0) {
                    out.add(text.substring(start, i));
                }
                start = -1;
            } else if (start < 0) {
                start = i;
            }
        }
        return out;
    }

    /** Split a CSS value at whitespace, but not inside parentheses. */
    private static List<String> values(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder value = new StringBuilder();
        int depth = 0;
        for (String word : split(text)) {
            value.append(value.length() == 0 ? "" : " ").append(word);
            for (int i = 0; i < word.length(); i++) {
                char c = word.charAt(i);
                depth += c == '(' ? 1 : c == ')' ? -1 : 0;
            }
            depth = Math.max(0, depth);
            if (depth == 0) {
                out.add(value.toString());
                value.setLength(0);
            }
        }
        if (value.length() > 0) {
            out.add(value.toString());
        }
        return out;
    }

    private static String chars(int codePoint) {
        return new String(Character.toChars(codePoint));
    }

    // -- entities

    private static final String LATIN1 = "nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy "
            + "reg macr deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest "
            + "Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH "
            + "Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig agrave "
            + "aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml eth ntilde "
            + "ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml";
    private static final String OTHER = "amp 38 lt 60 gt 62 quot 34 apos 39 OElig 338 oelig 339 Scaron 352 "
            + "scaron 353 Yuml 376 fnof 402 circ 710 tilde 732 ensp 8194 emsp 8195 thinsp 8201 zwnj 8204 zwj 8205 "
            + "lrm 8206 rlm 8207 ndash 8211 mdash 8212 lsquo 8216 rsquo 8217 sbquo 8218 ldquo 8220 rdquo 8221 "
            + "bdquo 8222 dagger 8224 Dagger 8225 bull 8226 hellip 8230 permil 8240 prime 8242 Prime 8243 "
            + "lsaquo 8249 rsaquo 8250 euro 8364 trade 8482 larr 8592 uarr 8593 rarr 8594 darr 8595 harr 8596 "
            + "minus 8722 le 8804 ge 8805 ne 8800 infin 8734";
    private static final Map<String, String> ENTITIES = new HashMap<>();

    static {
        String[] names = LATIN1.split(" ");
        for (int i = 0; i < names.length; i++) {
            ENTITIES.put(names[i], chars(0xA0 + i));
        }
        String[] other = OTHER.split(" ");
        for (int i = 0; i < other.length; i += 2) {
            ENTITIES.put(other[i], chars(Integer.parseInt(other[i + 1])));
        }
    }

    /** Character references replaced; unknown ones kept as written. */
    static String decode(String text) {
        if (text.indexOf('&') < 0) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        int n = text.length();
        while (i < n) {
            int j = text.indexOf('&', i);
            if (j < 0) {
                out.append(text, i, n);
                break;
            }
            out.append(text, i, j);
            int k = j + 1;
            if (k < n && text.charAt(k) == '#') {
                k++;
                boolean hexadecimal = k < n && (text.charAt(k) == 'x' || text.charAt(k) == 'X');
                if (hexadecimal) {
                    k++;
                }
                int start = k;
                while (k < n && (digit(text.charAt(k)) || (hexadecimal && hex(text.charAt(k))))) {
                    k++;
                }
                if (k > start) {
                    long value = k - start <= 8 ? Long.parseLong(text.substring(start, k), hexadecimal ? 16 : 10) : 0;
                    if (value == 0 || value > 0x10FFFF || (value >= 0xD800 && value <= 0xDFFF)) {
                        value = 0xFFFD;
                    }
                    out.append(chars((int) value));
                    i = k < n && text.charAt(k) == ';' ? k + 1 : k;
                    continue;
                }
            } else {
                while (k < n && k - j <= 10 && (letter(text.charAt(k)) || digit(text.charAt(k)))) {
                    k++;
                }
                if (k < n && text.charAt(k) == ';' && ENTITIES.containsKey(text.substring(j + 1, k))) {
                    out.append(ENTITIES.get(text.substring(j + 1, k)));
                    i = k + 1;
                    continue;
                }
            }
            out.append('&');
            i = j + 1;
        }
        return out.toString();
    }

    // -- parsing

    static final class Node {
        final String tag;
        final Map<String, String> attrs;
        final List<Object> kids = new ArrayList<>(); // Node or String

        Node(String tag, Map<String, String> attrs) {
            this.tag = tag;
            this.attrs = attrs;
        }
    }

    private static final Set<String> VOID = Set.of("area", "base", "br", "col", "embed", "hr", "img", "input",
            "link", "meta", "param", "source", "track", "wbr");
    private static final Set<String> RAW = Set.of("script", "style", "title", "textarea");
    private static final Set<String> CLOSES_P = Set.of("address", "article", "aside", "blockquote", "div", "dl",
            "fieldset", "figcaption", "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr",
            "main", "nav", "ol", "p", "pre", "section", "table", "ul", "li", "dd", "dt", "center", "details",
            "summary");
    private static final Set<String> SCOPE = Set.of("#root", "html", "table", "td", "th", "caption", "button",
            "template");
    private static final Set<String> HEADINGS = Set.of("h1", "h2", "h3", "h4", "h5", "h6");
    private static final Set<String> TABLE_PARTS = Set.of("table", "td", "th", "tr", "thead", "tbody", "tfoot",
            "caption");

    private static Set<String> union(Set<String> a, String... more) {
        Set<String> out = new java.util.HashSet<>(a);
        out.addAll(List.of(more));
        return out;
    }

    private static final Set<String> LI_SCOPE = union(SCOPE, "ul", "ol");
    private static final Set<String> DL_SCOPE = union(SCOPE, "dl");

    static final class Parser {
        final Node root = new Node("#root", new LinkedHashMap<>());
        final List<Node> stack = new ArrayList<>(List.of(root));
        final List<String> styles = new ArrayList<>();
        String title;
        private final StringBuilder pending = new StringBuilder(); // text not yet added to the open element

        void text(String text) {
            pending.append(text);
        }

        /** Adds the text read since the last tag to the open element. */
        void flush() {
            if (pending.length() > 0) {
                stack.get(stack.size() - 1).kids.add(pending.toString());
                pending.setLength(0);
            }
        }

        /** Close the innermost open element among targets, unless a boundaries element is met first. */
        void close(Set<String> targets, Set<String> boundaries) {
            for (int i = stack.size() - 1; i > 0; i--) {
                String tag = stack.get(i).tag;
                if (targets.contains(tag)) {
                    stack.subList(i, stack.size()).clear();
                    return;
                }
                if (boundaries.contains(tag)) {
                    return;
                }
            }
        }

        Node start(String tag, Map<String, String> attrs, boolean selfClosing) {
            flush();
            if (CLOSES_P.contains(tag)) {
                close(Set.of("p"), SCOPE);
            }
            switch (tag) {
                case "li" -> close(Set.of("li"), LI_SCOPE);
                case "dd", "dt" -> close(Set.of("dd", "dt"), DL_SCOPE);
                case "tr" -> close(Set.of("tr"), Set.of("table"));
                case "td", "th" -> close(Set.of("td", "th"), Set.of("tr", "table"));
                case "thead", "tbody", "tfoot" -> close(Set.of("thead", "tbody", "tfoot"), Set.of("table"));
                default -> {
                }
            }
            if (HEADINGS.contains(tag) && HEADINGS.contains(stack.get(stack.size() - 1).tag)) {
                stack.remove(stack.size() - 1);
            }
            Node node = new Node(tag, attrs);
            stack.get(stack.size() - 1).kids.add(node);
            if (!VOID.contains(tag) && !selfClosing && stack.size() < MAX_DEPTH) {
                stack.add(node);
            }
            return node;
        }

        void end(String tag) {
            flush();
            if (tag.equals("br")) {
                start("br", new LinkedHashMap<>(), true);
                return;
            }
            close(Set.of(tag), TABLE_PARTS.contains(tag) ? Set.of() : Set.of("td", "th", "table", "caption"));
        }
    }

    private static boolean nameEnd(char c) {
        return ws(c) || c == '/' || c == '>';
    }

    static Parser parse(String source) {
        source = source.replace("\r\n", "\n").replace('\r', '\n');
        String lowered = lower(source);
        Parser p = new Parser();
        int n = source.length();
        int i = 0;
        while (i < n) {
            int j = source.indexOf('<', i);
            if (j < 0) {
                p.text(decode(source.substring(i)));
                break;
            }
            if (j > i) {
                p.text(decode(source.substring(i, j)));
            }
            i = j;
            if (source.startsWith("<!--", i)) {
                int k = source.indexOf("-->", i + 4);
                i = k < 0 ? n : k + 3;
            } else if (i + 1 < n && (source.charAt(i + 1) == '!' || source.charAt(i + 1) == '?')) {
                int k = source.indexOf('>', i);
                i = k < 0 ? n : k + 1;
            } else if (i + 2 < n && source.charAt(i + 1) == '/' && letter(source.charAt(i + 2))) {
                int k = i + 2;
                while (k < n && !nameEnd(source.charAt(k))) {
                    k++;
                }
                String name = lowered.substring(i + 2, k);
                k = source.indexOf('>', k);
                i = k < 0 ? n : k + 1;
                p.end(name);
            } else if (i + 1 < n && letter(source.charAt(i + 1))) {
                int k = i + 1;
                while (k < n && !nameEnd(source.charAt(k))) {
                    k++;
                }
                String name = lowered.substring(i + 1, k);
                Map<String, String> attrs = new LinkedHashMap<>();
                boolean selfClosing = false;
                while (k < n) {
                    while (k < n && ws(source.charAt(k))) {
                        k++;
                    }
                    if (k >= n) {
                        break;
                    }
                    if (source.charAt(k) == '>') {
                        k++;
                        break;
                    }
                    if (source.startsWith("/>", k)) {
                        selfClosing = true;
                        k += 2;
                        break;
                    }
                    if (source.charAt(k) == '/') {
                        k++;
                        continue;
                    }
                    int start = k;
                    k++;
                    while (k < n && !ws(source.charAt(k)) && "=/>".indexOf(source.charAt(k)) < 0) {
                        k++;
                    }
                    String key = lowered.substring(start, k);
                    while (k < n && ws(source.charAt(k))) {
                        k++;
                    }
                    String value = "";
                    if (k < n && source.charAt(k) == '=') {
                        k++;
                        while (k < n && ws(source.charAt(k))) {
                            k++;
                        }
                        if (k < n && (source.charAt(k) == '"' || source.charAt(k) == '\'')) {
                            int close = source.indexOf(source.charAt(k), k + 1);
                            if (close < 0) {
                                close = n;
                            }
                            value = source.substring(k + 1, close);
                            k = close + 1;
                        } else {
                            start = k;
                            while (k < n && !ws(source.charAt(k)) && source.charAt(k) != '>') {
                                k++;
                            }
                            value = source.substring(start, k);
                        }
                    }
                    attrs.putIfAbsent(key, decode(value));
                }
                i = Math.min(k, n);
                Node node = p.start(name, attrs, selfClosing);
                if (RAW.contains(name) && !selfClosing) {
                    int end = lowered.indexOf("</" + name, i);
                    if (end < 0) {
                        end = n;
                    }
                    String raw = source.substring(i, end);
                    if (p.stack.get(p.stack.size() - 1) == node) {
                        p.stack.remove(p.stack.size() - 1);
                    }
                    switch (name) {
                        case "style" -> p.styles.add(raw);
                        case "title" -> {
                            if (p.title == null) {
                                p.title = String.join(" ", split(decode(raw)));
                            }
                        }
                        case "textarea" -> node.kids.add(decode(raw));
                        default -> {
                        }
                    }
                    end = source.indexOf('>', end);
                    i = end < 0 ? n : end + 1;
                } else if (name.equals("pre") && source.startsWith("\n", i)) {
                    i++; // a newline just after <pre> is not part of its text
                }
            } else {
                p.text("<");
                i++;
            }
        }
        p.flush();
        return p;
    }

    // -- CSS

    /** The most work the style sheets may take: for each element, the rules that may apply to it and their declarations. */
    static final long MAX_STYLE_WORK = 50_000_000;
    private static final int MAX_BOXES = 16; // floats and flex containers deeper in each other are ordinary blocks
    private static final int MAX_BESIDE = 200; // floats next to each other; more go below them
    private static final double SLACK = 0.001; // added to the width of text, for it not to wrap
    private static final double NEAR = 1e-6; // lengths closer than this are the same

    private static final Pattern SELECTOR = Pattern.compile("(\\*|[a-zA-Z][a-zA-Z0-9-]*)?((?:[.#][a-zA-Z0-9_-]+)*)");
    private static final Pattern PART = Pattern.compile("[.#][a-zA-Z0-9_-]+");
    static final Pattern NUMBER = Pattern.compile("([+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+))([a-z%]*)");

    record Declaration(String name, String value) {
    }

    static final class Rule {
        final String tag;
        final List<String> ids;
        final List<String> classes;
        final int specificity;
        final int order;
        final List<Declaration> declarations;

        Rule(String tag, List<String> ids, List<String> classes, int order, List<Declaration> declarations) {
            this.tag = tag;
            this.ids = ids;
            this.classes = classes;
            this.specificity = ids.size() * 10000 + classes.size() * 100 + (tag != null ? 1 : 0);
            this.order = order;
            this.declarations = declarations;
        }

        /** The key the rule is found by: every element it matches has this key among its own. */
        String bucket() {
            if (!ids.isEmpty()) {
                return "#" + ids.get(0);
            }
            if (!classes.isEmpty()) {
                return "." + classes.get(0);
            }
            return tag != null ? tag : "*";
        }

        /** Whether the rule applies to {@code node}, whose class names are {@code have}. */
        boolean matches(Node node, Set<String> have) {
            if (tag != null && !tag.equals(node.tag)) {
                return false;
            }
            for (String id : ids) {
                if (!id.equals(node.attrs.get("id"))) {
                    return false;
                }
            }
            return have.containsAll(classes);
        }
    }

    /**
     * The rules of a document's style sheets, by what they select, so that each element is tried
     * only against those that may apply to it.
     */
    static final class Rules {
        private final Map<String, List<Rule>> buckets = new HashMap<>();

        Rules(List<Rule> rules) {
            for (Rule rule : rules) {
                buckets.computeIfAbsent(rule.bucket(), k -> new ArrayList<>()).add(rule);
            }
        }

        private static Set<String> classes(Node node) {
            return new java.util.HashSet<>(split(node.attrs.getOrDefault("class", "")));
        }

        private static List<String> keys(Node node, Set<String> classes) {
            List<String> keys = new ArrayList<>(List.of("*", node.tag));
            if (node.attrs.containsKey("id")) {
                keys.add("#" + node.attrs.get("id"));
            }
            for (String name : classes) {
                keys.add("." + name);
            }
            return keys;
        }

        /** The rules that apply to {@code node}, in the order they apply. */
        List<Rule> matching(Node node) {
            List<Rule> found = new ArrayList<>();
            if (buckets.isEmpty()) {
                return found;
            }
            Set<String> classes = classes(node);
            for (String key : keys(node, classes)) {
                for (Rule rule : buckets.getOrDefault(key, List.of())) {
                    if (rule.matches(node, classes)) {
                        found.add(rule);
                    }
                }
            }
            found.sort(Comparator.comparingInt((Rule r) -> r.specificity).thenComparingInt(r -> r.order));
            return found;
        }

        /** Refuses style sheets that would take more than {@link #MAX_STYLE_WORK} to apply to {@code root} and what is in it. */
        void checkWork(Node root) {
            if (buckets.isEmpty()) {
                return;
            }
            Map<String, Long> work = new HashMap<>();
            buckets.forEach((key, rules) ->
                    work.put(key, rules.stream().mapToLong(rule -> rule.declarations.size() + 1L).sum()));
            long total = 0;
            java.util.ArrayDeque<Node> stack = new java.util.ArrayDeque<>(List.of(root));
            while (!stack.isEmpty()) {
                Node node = stack.pop();
                for (String key : keys(node, classes(node))) {
                    total += work.getOrDefault(key, 0L);
                }
                if (total > MAX_STYLE_WORK) {
                    throw new IllegalArgumentException(
                            "the HTML's style sheets would take more than " + MAX_STYLE_WORK + " steps to apply");
                }
                for (Object kid : node.kids) {
                    if (kid instanceof Node n) {
                        stack.push(n);
                    }
                }
            }
        }
    }

    static List<Declaration> declarations(String text) {
        List<Declaration> out = new ArrayList<>();
        for (String item : text.split(";", -1)) {
            int colon = item.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String name = lower(strip(item.substring(0, colon)));
            String value = strip(item.substring(colon + 1));
            if (lower(value).endsWith("important")) { // "!important", or "! important": no priority here
                String head = rstrip(value.substring(0, value.length() - 9));
                if (head.endsWith("!")) {
                    value = strip(head.substring(0, head.length() - 1));
                }
            }
            if (!name.isEmpty() && !value.isEmpty()) {
                out.add(new Declaration(name, value));
            }
        }
        return out;
    }

    /** Adds the rules of a style sheet, after those in {@code rules}. */
    static void stylesheet(String text, List<Rule> rules) {
        StringBuilder uncommented = new StringBuilder(); // comments become spaces
        int from = 0;
        while (true) {
            int start = text.indexOf("/*", from);
            if (start < 0) {
                uncommented.append(text, from, text.length());
                break;
            }
            uncommented.append(text, from, start).append(' ');
            int close = text.indexOf("*/", start + 2);
            if (close < 0) {
                break;
            }
            from = close + 2;
        }
        text = uncommented.toString();
        int n = text.length();
        int i = 0;
        int semicolon = -1; // the next of each, n for none: found once, not again for every at-rule
        int nextBrace = -1;
        while (i < n) {
            while (i < n && ws(text.charAt(i))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            if (text.charAt(i) == '@') { // @media, @page, @import ...: skipped, with their blocks
                if (semicolon < i) {
                    semicolon = text.indexOf(';', i);
                    semicolon = semicolon < 0 ? n : semicolon;
                }
                if (nextBrace < i) {
                    nextBrace = text.indexOf('{', i);
                    nextBrace = nextBrace < 0 ? n : nextBrace;
                }
                if (nextBrace == n || semicolon < nextBrace) {
                    i = semicolon + 1;
                    continue;
                }
                int depth = 0;
                int k = nextBrace;
                while (k < n) {
                    if (text.charAt(k) == '{') {
                        depth++;
                    } else if (text.charAt(k) == '}') {
                        depth--;
                        if (depth == 0) {
                            break;
                        }
                    }
                    k++;
                }
                i = k + 1;
                continue;
            }
            int brace = text.indexOf('{', i);
            if (brace < 0) {
                break;
            }
            int close = text.indexOf('}', brace);
            if (close < 0) {
                close = n;
            }
            List<Declaration> declarations = declarations(text.substring(brace + 1, close));
            for (String selector : text.substring(i, brace).split(",", -1)) {
                selector = strip(selector);
                Matcher m = SELECTOR.matcher(selector);
                if (selector.isEmpty() || !m.matches()) {
                    continue;
                }
                String tag = m.group(1) != null && !m.group(1).equals("*") ? lower(m.group(1)) : null;
                List<String> ids = new ArrayList<>();
                List<String> classes = new ArrayList<>();
                Matcher parts = PART.matcher(m.group(2));
                while (parts.find()) {
                    String part = parts.group();
                    (part.charAt(0) == '#' ? ids : classes).add(part.substring(1));
                }
                rules.add(new Rule(tag, ids, classes, rules.size(), declarations));
            }
            i = close + 1;
        }
    }

    private static final String UA = """
            html, body, div, p, h1, h2, h3, h4, h5, h6, ul, ol, dl, dt, dd, blockquote, pre, hr, address, article, aside,
            footer, header, main, nav, section, figure, figcaption, center, form, fieldset, details, summary, caption
            { display: block }
            li { display: list-item }
            table { display: table; margin-top: 0.5em; margin-bottom: 0.5em }
            head, script, style, title, meta, link, template, base, area, map, col, colgroup { display: none }
            p, ul, ol, dl, blockquote, figure, pre { margin-top: 1em; margin-bottom: 1em }
            h1 { font-size: 2em; margin-top: 0.67em; margin-bottom: 0.67em }
            h2 { font-size: 1.5em; margin-top: 0.83em; margin-bottom: 0.83em }
            h3 { font-size: 1.17em; margin-top: 1em; margin-bottom: 1em }
            h4 { margin-top: 1.33em; margin-bottom: 1.33em }
            h5 { font-size: 0.83em; margin-top: 1.67em; margin-bottom: 1.67em }
            h6 { font-size: 0.67em; margin-top: 2.33em; margin-bottom: 2.33em }
            h1, h2, h3, h4, h5, h6, b, strong, th { font-weight: bold }
            ul, ol { padding-inline-start: 30pt }
            blockquote, figure { margin-left: 30pt; margin-right: 30pt }
            dd { margin-inline-start: 30pt }
            pre, code, kbd, samp, tt { font-family: monospace }
            pre { white-space: pre }
            hr { margin: 0.5em auto }
            i, em, cite, var, dfn, address { font-style: italic }
            u, ins { text-decoration: underline }
            s, strike, del { text-decoration: line-through }
            small { font-size: smaller }
            big { font-size: larger }
            sub { vertical-align: sub; font-size: smaller }
            sup { vertical-align: super; font-size: smaller }
            mark { background-color: yellow }
            center, th, caption { text-align: center }
            """;
    private static final Map<String, List<Declaration>> UA_RULES = new HashMap<>();

    static {
        List<Rule> rules = new ArrayList<>();
        stylesheet(UA, rules);
        for (Rule rule : rules) {
            UA_RULES.computeIfAbsent(rule.tag != null ? rule.tag : "", k -> new ArrayList<>())
                    .addAll(rule.declarations);
        }
    }

    private static final Map<String, int[]> NAMED = new HashMap<>();

    static {
        Object[] named = {"black", 0, 0, 0, "silver", 192, 192, 192, "gray", 128, 128, 128, "grey", 128, 128, 128,
            "white", 255, 255, 255, "maroon", 128, 0, 0, "red", 255, 0, 0, "purple", 128, 0, 128,
            "fuchsia", 255, 0, 255, "magenta", 255, 0, 255, "green", 0, 128, 0, "lime", 0, 255, 0,
            "olive", 128, 128, 0, "yellow", 255, 255, 0, "navy", 0, 0, 128, "blue", 0, 0, 255,
            "teal", 0, 128, 128, "aqua", 0, 255, 255, "cyan", 0, 255, 255, "orange", 255, 165, 0,
            "darkgray", 169, 169, 169, "darkgrey", 169, 169, 169, "lightgray", 211, 211, 211,
            "lightgrey", 211, 211, 211, "brown", 165, 42, 42, "pink", 255, 192, 203, "gold", 255, 215, 0,
            "darkblue", 0, 0, 139, "darkred", 139, 0, 0, "darkgreen", 0, 100, 0};
        for (int i = 0; i < named.length; i += 4) {
            NAMED.put((String) named[i], new int[] {(Integer) named[i + 1], (Integer) named[i + 2],
                (Integer) named[i + 3]});
        }
    }

    static final double[] TRANSPARENT = {-1, -1, -1}; // "no color"

    /** A CSS color as RGB from 0 to 1, {@link #TRANSPARENT}, or null if not one. */
    static double[] color(String value) {
        String v = lower(strip(value));
        if (v.equals("transparent")) {
            return TRANSPARENT;
        }
        int[] named = NAMED.get(v);
        if (named != null) {
            return new double[] {named[0] / 255.0, named[1] / 255.0, named[2] / 255.0};
        }
        if (v.startsWith("#")) {
            String h = v.substring(1);
            for (int i = 0; i < h.length(); i++) {
                if ("0123456789abcdef".indexOf(h.charAt(i)) < 0) {
                    return null;
                }
            }
            if (h.length() == 3 || h.length() == 4) {
                StringBuilder twice = new StringBuilder();
                for (char c : h.toCharArray()) {
                    twice.append(c).append(c);
                }
                h = twice.toString();
            }
            if (h.length() == 6 || h.length() == 8) {
                return onWhite(Integer.parseInt(h.substring(0, 2), 16) / 255.0,
                        Integer.parseInt(h.substring(2, 4), 16) / 255.0,
                        Integer.parseInt(h.substring(4, 6), 16) / 255.0,
                        h.length() == 8 ? Integer.parseInt(h.substring(6, 8), 16) / 255.0 : 1.0);
            }
            return null;
        }
        if ((v.startsWith("rgb(") || v.startsWith("rgba(")) && v.endsWith(")")) {
            String inner = v.substring(v.indexOf('(') + 1, v.length() - 1).replace(',', ' ').replace('/', ' ');
            List<String> parts = split(inner);
            if (parts.size() < 3) {
                return null;
            }
            double[] out = new double[3];
            for (int i = 0; i < 3; i++) {
                Matcher m = NUMBER.matcher(parts.get(i));
                if (!m.matches() || !(m.group(2).isEmpty() || m.group(2).equals("%"))) {
                    return null;
                }
                double number = Double.parseDouble(m.group(1));
                if (m.group(2).equals("%")) {
                    number = number * 255 / 100;
                }
                out[i] = Math.min(255.0, Math.max(0.0, number)) / 255;
            }
            double alpha = 1.0;
            if (parts.size() > 3) {
                Matcher m = NUMBER.matcher(parts.get(3));
                if (!m.matches() || !(m.group(2).isEmpty() || m.group(2).equals("%"))) {
                    return null;
                }
                alpha = Math.min(1.0, Math.max(0.0, Double.parseDouble(m.group(1)) / (m.group(2).isEmpty() ? 1 : 100)));
            }
            return onWhite(out[0], out[1], out[2], alpha);
        }
        return null;
    }

    /** A color that lets some of what is behind it through, as it looks on white paper. */
    private static double[] onWhite(double r, double g, double b, double alpha) {
        if (alpha == 0) {
            return TRANSPARENT;
        }
        if (alpha == 1) {
            return new double[] {r, g, b};
        }
        double rest = 1 - alpha;
        return new double[] {r * alpha + rest, g * alpha + rest, b * alpha + rest};
    }

    /** A CSS length in points; null if not one. Numbers without a unit are pixels. */
    static Double length(String value, double em, double base) {
        Matcher m = NUMBER.matcher(lower(strip(value)));
        if (!m.matches()) {
            return null;
        }
        double n = Double.parseDouble(m.group(1));
        return switch (m.group(2)) {
            case "", "px" -> n * 0.75;
            case "pt" -> n;
            case "pc" -> n * 12;
            case "in" -> n * 72;
            case "cm" -> n * 72 / 2.54;
            case "mm" -> n * 72 / 25.4;
            case "em" -> n * em;
            case "rem" -> n * base;
            case "ex" -> n * em / 2;
            default -> null;
        };
    }

    private static final Map<String, Double> SIZES = Map.of("xx-small", 0.5625, "x-small", 0.625, "small", 0.8125,
            "medium", 1.0, "large", 1.125, "x-large", 1.5, "xx-large", 2.0, "xxx-large", 3.0);
    private static final String[] FONT_TAG_SIZES = {"x-small", "small", "medium", "large", "x-large", "xx-large",
        "xxx-large"};
    private static final Set<String> LIST_TYPES = Set.of("disc", "circle", "square", "decimal", "lower-alpha",
            "lower-latin", "upper-alpha", "upper-latin", "lower-roman", "upper-roman", "none");
    private static final Map<String, String> TYPE_ATTR = Map.of("1", "decimal", "a", "lower-alpha", "A",
            "upper-alpha", "i", "lower-roman", "I", "upper-roman", "disc", "disc", "circle", "circle", "square",
            "square");

    /** How far a round corner reaches across and down; these can be percentages. */
    record Radius(double across, boolean ofWidth, double down, boolean ofHeight) {
        static final Radius NONE = new Radius(0, false, 0, false);
    }

    static final class Style {
        List<String> family = List.of();
        boolean bold;
        boolean italic;
        double size = 12;
        Color color;
        boolean underline;
        boolean strike;
        String align = "start"; // left, center, right, start or end
        double lineHeight = 1.2;
        Double lhAbs;
        boolean pre;
        String listStyle;
        double rise;
        String display = "inline";
        Color background;
        double[] margin = {0, 0, 0, 0}; // top, right, bottom, left
        double[] padding = {0, 0, 0, 0};
        boolean breakBefore;
        boolean breakAfter;
        Double width;
        Double widthPct;
        Double height;
        boolean border;
        boolean rtl;
        String bidi = "normal"; // the unicode-bidi property
        String floats = "none"; // left, right or none
        String clear = "none"; // left, right, both or none
        boolean contain; // floats inside do not reach out of the block, nor do those outside reach in
        boolean borderBox; // the width includes the padding
        boolean flex; // a flex container; the next ones are for it
        String direction = "row"; // or column, row-reverse, column-reverse
        String wrap = "nowrap"; // or wrap, wrap-reverse
        String justify = "normal";
        String alignItems = "stretch"; // or start, end, center
        double rowGap;
        double columnGap;
        String alignSelf = "auto"; // for what is in a flex container, as the next ones
        double grow;
        double shrink = 1.0;
        Double basis; // both null: the width
        Double basisPct;
        int order;
        Double minWidth;
        Double maxWidth;
        boolean autoLeft; // whether the margins are auto
        boolean autoRight;
        double[] borderWidths = {0, 0, 0, 0}; // as for margins
        String[] borderStyles = {"none", "none", "none", "none"};
        double[][] borderColors = new double[4][]; // null is the color of the text
        Radius[] radii = {Radius.NONE, Radius.NONE, Radius.NONE, Radius.NONE}; // from the top left corner on, clockwise
        double[] edges = {0, 0, 0, 0}; // the padding and the border of each side, when all is known
        boolean rule; // something says how an hr looks
        Double minHeight;
        boolean inRtl; // what it is in goes from right to left

        /** A new style with this one's inherited properties. */
        Style child() {
            Style s = new Style();
            s.family = family;
            s.bold = bold;
            s.italic = italic;
            s.size = size;
            s.color = color;
            s.underline = underline;
            s.strike = strike;
            s.align = align;
            s.lineHeight = lineHeight;
            s.lhAbs = lhAbs;
            s.pre = pre;
            s.listStyle = listStyle;
            s.rise = rise;
            s.rtl = rtl;
            s.inRtl = rtl;
            return s;
        }

        /** A style with all the same properties. */
        Style copy() {
            Style s = child();
            s.display = display;
            s.background = background;
            s.margin = margin;
            s.padding = padding;
            s.breakBefore = breakBefore;
            s.breakAfter = breakAfter;
            s.width = width;
            s.widthPct = widthPct;
            s.height = height;
            s.border = border;
            s.bidi = bidi;
            s.floats = floats;
            s.clear = clear;
            s.contain = contain;
            s.borderBox = borderBox;
            s.flex = flex;
            s.direction = direction;
            s.wrap = wrap;
            s.justify = justify;
            s.alignItems = alignItems;
            s.rowGap = rowGap;
            s.columnGap = columnGap;
            s.alignSelf = alignSelf;
            s.grow = grow;
            s.shrink = shrink;
            s.basis = basis;
            s.basisPct = basisPct;
            s.order = order;
            s.minWidth = minWidth;
            s.maxWidth = maxWidth;
            s.autoLeft = autoLeft;
            s.autoRight = autoRight;
            s.borderWidths = borderWidths;
            s.borderStyles = borderStyles;
            s.borderColors = borderColors;
            s.radii = radii;
            s.edges = edges;
            s.rule = rule;
            s.minHeight = minHeight;
            s.inRtl = inRtl;
            return s;
        }

        /** Where lines are aligned to: left, center or right; for {@code justify}, where its last line is. */
        String side() {
            if (align.equals("start") || align.equals("end")) {
                return rtl == align.equals("start") ? "right" : "left";
            }
            if (align.equals("justify")) {
                return rtl ? "right" : "left";
            }
            return align;
        }

        /** The characters that open and close what {@code unicode-bidi} asks for (UAX #9). */
        String[] controls() {
            return switch (bidi) {
                case "embed" -> new String[] {rtl ? "\u202b" : "\u202a", "\u202c"};
                case "bidi-override" -> new String[] {rtl ? "\u202e" : "\u202d", "\u202c"};
                case "isolate" -> new String[] {rtl ? "\u2067" : "\u2066", "\u2069"};
                case "isolate-override" -> new String[] {rtl ? "\u2067\u202e" : "\u2066\u202d", "\u202c\u2069"};
                case "plaintext" -> new String[] {"\u2068", "\u2069"};
                default -> new String[] {"", ""};
            };
        }
    }

    private static void setFontSize(Style s, String value, Style parent, double base) {
        String v = lower(strip(value));
        Double size;
        if (SIZES.containsKey(v)) {
            size = base * SIZES.get(v);
        } else if (v.equals("smaller")) {
            size = parent.size / 1.2;
        } else if (v.equals("larger")) {
            size = parent.size * 1.2;
        } else if (v.endsWith("%")) {
            Matcher m = NUMBER.matcher(v);
            size = m.matches() && m.group(2).equals("%") ? parent.size * Double.parseDouble(m.group(1)) / 100 : null;
        } else {
            size = length(v, parent.size, base);
        }
        if (size != null && size > 0) {
            s.size = Math.min(size, 1000.0);
        }
    }

    /** The four sides of a {@code margin} or {@code padding} shorthand. */
    private static double[] box(List<String> values, double em, double base) {
        List<Double> sides = new ArrayList<>();
        for (String v : values.subList(0, Math.min(4, values.size()))) {
            Double length = lower(v).equals("auto") ? Double.valueOf(0.0) : length(v, em, base);
            if (length == null) {
                return null;
            }
            sides.add(Math.max(0.0, length));
        }
        return switch (sides.size()) {
            case 0 -> null;
            case 1 -> new double[] {sides.get(0), sides.get(0), sides.get(0), sides.get(0)};
            case 2 -> new double[] {sides.get(0), sides.get(1), sides.get(0), sides.get(1)};
            case 3 -> new double[] {sides.get(0), sides.get(1), sides.get(2), sides.get(1)};
            default -> new double[] {sides.get(0), sides.get(1), sides.get(2), sides.get(3)};
        };
    }

    private static final Set<String> BORDER_STYLES = Set.of("none", "hidden", "solid", "dashed", "dotted", "double",
            "groove", "ridge", "inset", "outset");
    private static final Map<String, Double> BORDER_WIDTHS = Map.of("thin", 0.75, "medium", 2.25, "thick", 3.75);
    private static final Map<String, Integer> CORNERS = Map.of("border-top-left-radius", 0,
            "border-top-right-radius", 1, "border-bottom-right-radius", 2, "border-bottom-left-radius", 3);

    private static Double borderWidth(String word, double em, double base) {
        Double width = BORDER_WIDTHS.containsKey(word) ? BORDER_WIDTHS.get(word) : length(word, em, base);
        return width == null || width < 0 ? null : width;
    }

    /** One value is for all sides, two are for top and bottom and for left and right, and the left is as the right. */
    private static int which(int side, int count) {
        return side < count ? side : side >= 2 && side - 2 < count ? side - 2 : 0;
    }

    /** {@code border} and its relatives, for all sides or one: {@code name} is without {@code border-}. */
    private static void border(Style s, String name, String value, double base) {
        int only = -1;
        int dash = name.indexOf('-');
        String first = dash < 0 ? name : name.substring(0, dash);
        if (SIDES.containsKey(first)) {
            only = SIDES.get(first);
            name = dash < 0 ? "" : name.substring(dash + 1);
        } else if (name.startsWith("inline-start") || name.startsWith("inline-end")) {
            boolean start = name.startsWith("inline-start");
            only = s.rtl == start ? 1 : 3;
            name = name.substring(Math.min(name.length(), start ? 13 : 11));
        }
        List<String> words = values(value);
        int count = words.size();
        if (count == 0 || count > 4) {
            return;
        }
        if (name.equals("width") || name.equals("style") || name.equals("color")) {
            Object[] found = new Object[count];
            for (int i = 0; i < count; i++) {
                String low = lower(words.get(i));
                if (name.equals("width")) {
                    found[i] = borderWidth(low, s.size, base);
                } else if (name.equals("style")) {
                    found[i] = BORDER_STYLES.contains(low) ? low : null;
                } else {
                    found[i] = color(words.get(i));
                    if (found[i] == null && low.equals("currentcolor")) {
                        continue;
                    }
                }
                if (found[i] == null) {
                    return;
                }
            }
            for (int side = 0; side < 4; side++) {
                if (only >= 0 && side != only) {
                    continue;
                }
                Object one = found[only >= 0 ? 0 : which(side, count)];
                if (name.equals("width")) {
                    s.borderWidths[side] = (Double) one;
                } else if (name.equals("style")) {
                    s.borderStyles[side] = (String) one;
                } else {
                    s.borderColors[side] = (double[]) one;
                }
            }
            s.rule = true;
        } else if (name.isEmpty()) {
            double width = 2.25;
            String style = "none";
            double[] color = null;
            for (String word : words) {
                String low = lower(word);
                Double length = borderWidth(low, s.size, base);
                if (BORDER_STYLES.contains(low)) {
                    style = low;
                } else if (length != null) {
                    width = length;
                } else if (!low.equals("currentcolor")) {
                    color = color(word);
                    if (color == null) {
                        return;
                    }
                }
            }
            for (int side = 0; side < 4; side++) {
                if (only < 0 || side == only) {
                    s.borderWidths[side] = width;
                    s.borderStyles[side] = style;
                    s.borderColors[side] = color;
                }
            }
            s.rule = true;
        }
    }

    private record Reach(double length, boolean percent) {
    }

    /** {@code border-radius}, or that of a corner. */
    private static void radii(Style s, String name, String value, double base) {
        List<List<Reach>> halves = new ArrayList<>();
        for (String half : value.split("/", -1)) {
            List<Reach> found = new ArrayList<>();
            for (String word : split(lower(half))) {
                Matcher m = NUMBER.matcher(word);
                boolean percent = m.matches() && m.group(2).equals("%");
                Double length = percent ? Double.valueOf(Double.parseDouble(m.group(1))) : length(word, s.size, base);
                if (length == null || length < 0) {
                    return;
                }
                found.add(new Reach(length, percent));
            }
            if (found.isEmpty() || found.size() > 4) {
                return;
            }
            halves.add(found);
        }
        if (halves.size() > 2) {
            return;
        }
        Integer corner = CORNERS.get(name);
        List<Reach> across = halves.get(0);
        List<Reach> down = halves.get(halves.size() - 1);
        for (int i = 0; i < 4; i++) {
            if (corner == null) {
                Reach x = across.get(which(i, across.size()));
                Reach y = down.get(which(i, down.size()));
                s.radii[i] = new Radius(x.length, x.percent, y.length, y.percent);
            } else if (i == corner) {
                Reach x = across.get(0);
                Reach y = across.get(across.size() - 1);
                s.radii[i] = new Radius(x.length, x.percent, y.length, y.percent);
            }
        }
    }

    /** Sets {@code flex-basis}; returns whether {@code v} is one. */
    private static boolean basis(Style s, String v, double base) {
        Matcher m = NUMBER.matcher(v);
        if (v.equals("auto") || v.equals("content")) {
            s.basis = null;
            s.basisPct = null;
        } else if (m.matches() && m.group(2).equals("%") && Double.parseDouble(m.group(1)) >= 0) {
            s.basis = null;
            s.basisPct = Double.parseDouble(m.group(1));
        } else {
            Double length = length(v, s.size, base);
            if (length == null || length < 0) {
                return false;
            }
            s.basis = length;
            s.basisPct = null;
        }
        return true;
    }

    /** A number of at least 0, or null. */
    private static Double factor(String v) {
        Matcher m = NUMBER.matcher(v);
        if (!m.matches() || !m.group(2).isEmpty()) {
            return null;
        }
        double number = Double.parseDouble(m.group(1));
        return number >= 0 && number <= 1e6 ? number : null;
    }

    /** The {@code flex} shorthand. */
    private static void flex(Style s, String v, double base) {
        if (v.equals("none") || v.equals("auto") || v.equals("initial")) {
            s.grow = v.equals("auto") ? 1.0 : 0.0;
            s.shrink = v.equals("none") ? 0.0 : 1.0;
            s.basis = null;
            s.basisPct = null;
            return;
        }
        List<Double> factors = new ArrayList<>();
        String basis = null;
        for (String word : split(v)) {
            Double factor = factor(word);
            if (factor != null && factors.size() < 2) {
                factors.add(factor);
            } else if (basis == null) {
                basis = word;
            } else {
                return;
            }
        }
        if ((!factors.isEmpty() || basis != null) && basis(s, basis == null ? "0" : basis, base)) {
            s.grow = factors.isEmpty() ? 1.0 : factors.get(0);
            s.shrink = factors.size() > 1 ? factors.get(1) : 1.0;
        }
    }

    private static final Map<String, String> ALIGN = Map.ofEntries(Map.entry("stretch", "stretch"),
            Map.entry("normal", "stretch"), Map.entry("flex-start", "start"), Map.entry("start", "start"),
            Map.entry("self-start", "start"), Map.entry("baseline", "start"), Map.entry("flex-end", "end"),
            Map.entry("end", "end"), Map.entry("self-end", "end"), Map.entry("center", "center"));
    private static final Set<String> JUSTIFY = Set.of("normal", "stretch", "flex-start", "start", "left", "center",
            "flex-end", "end", "right", "space-between", "space-around", "space-evenly");

    private static void setAuto(Style s, String name, int side, String v) {
        if (name.charAt(0) == 'm' && side == 3) {
            s.autoLeft = v.equals("auto");
        } else if (name.charAt(0) == 'm' && side == 1) {
            s.autoRight = v.equals("auto");
        }
    }

    private static final Map<String, Integer> SIDES = Map.of("top", 0, "right", 1, "bottom", 2, "left", 3);

    private static Color toColor(double[] c) {
        return new Color(c[0], c[1], c[2]);
    }

    private static boolean digits(String v) {
        if (v.isEmpty()) {
            return false;
        }
        for (int i = 0; i < v.length(); i++) {
            if (!digit(v.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static void apply(Style s, String name, String value, Style parent, double base) {
        String v = lower(value);
        switch (name) {
            case "display" -> {
                switch (v) {
                    case "none", "block", "inline", "list-item", "table" -> {
                        s.display = v;
                        s.flex = false;
                    }
                    case "inline-block", "inline-flex", "inline-grid" -> {
                        s.display = "inline";
                        s.flex = false;
                    }
                    case "flex", "grid", "flow-root" -> {
                        s.display = "block";
                        s.contain = true;
                        s.flex = v.equals("flex");
                    }
                    default -> {
                    }
                }
            }
            case "flex-direction", "flex-wrap", "flex-flow" -> {
                for (String word : split(v)) {
                    switch (word) {
                        case "row", "row-reverse", "column", "column-reverse" ->
                            s.direction = name.equals("flex-wrap") ? s.direction : word;
                        case "nowrap", "wrap", "wrap-reverse" ->
                            s.wrap = name.equals("flex-direction") ? s.wrap : word;
                        default -> {
                        }
                    }
                }
            }
            case "justify-content" -> s.justify = JUSTIFY.contains(v) ? v : s.justify;
            case "align-items" -> s.alignItems = ALIGN.getOrDefault(v, s.alignItems);
            case "align-self" -> s.alignSelf = v.equals("auto") ? v : ALIGN.getOrDefault(v, s.alignSelf);
            case "gap", "grid-gap", "row-gap", "column-gap" -> {
                List<Double> gaps = new ArrayList<>();
                for (String word : split(v)) {
                    if (gaps.size() < 2) {
                        gaps.add(word.equals("normal") ? Double.valueOf(0.0) : length(word, s.size, base));
                    }
                }
                if (!gaps.isEmpty() && gaps.stream().allMatch(gap -> gap != null && gap >= 0)) {
                    if (!name.equals("column-gap")) {
                        s.rowGap = gaps.get(0);
                    }
                    if (!name.equals("row-gap")) {
                        s.columnGap = gaps.get(gaps.size() - 1);
                    }
                }
            }
            case "flex" -> flex(s, v, base);
            case "flex-basis" -> basis(s, v, base);
            case "flex-grow", "flex-shrink" -> {
                Double factor = factor(v);
                if (factor != null) {
                    if (name.equals("flex-grow")) {
                        s.grow = factor;
                    } else {
                        s.shrink = factor;
                    }
                }
            }
            case "order" -> s.order = integer(v, s.order);
            case "min-width", "max-width", "min-height" -> {
                Double length = length(v, s.size, base);
                if (v.equals("auto") || v.equals("none") || (length != null && length >= 0)) {
                    if (name.equals("min-height")) {
                        s.minHeight = length;
                    } else if (name.equals("min-width")) {
                        s.minWidth = length;
                    } else {
                        s.maxWidth = length;
                    }
                }
            }
            case "float", "clear" -> {
                if (v.equals("inline-start") || v.equals("inline-end")) {
                    v = parent.rtl == v.equals("inline-start") ? "right" : "left";
                }
                if (Set.of("left", "right", "none").contains(v) || (v.equals("both") && name.equals("clear"))) {
                    if (name.equals("float")) {
                        s.floats = v;
                    } else {
                        s.clear = v;
                    }
                }
            }
            case "overflow", "overflow-x", "overflow-y" -> {
                switch (v) {
                    case "hidden", "auto", "scroll" -> s.contain = true;
                    case "visible", "clip" -> s.contain = false;
                    default -> {
                    }
                }
            }
            case "box-sizing" -> {
                if (v.equals("border-box") || v.equals("content-box")) {
                    s.borderBox = v.equals("border-box");
                }
            }
            case "color" -> {
                double[] c = color(value);
                if (c != null && c != TRANSPARENT) {
                    s.color = toColor(c);
                }
            }
            case "background-color", "background" -> {
                for (String word : name.equals("background") ? values(value) : List.of(value)) {
                    double[] c = color(word);
                    if (c != null) {
                        s.background = c == TRANSPARENT ? null : toColor(c);
                        s.rule = true;
                        break;
                    }
                }
            }
            case "font-family" -> {
                List<String> names = new ArrayList<>();
                for (String f : value.split(",", -1)) {
                    String family = lower(strip(f, "\"'"));
                    if (!family.isEmpty()) {
                        names.add(family);
                    }
                }
                s.family = names;
            }
            case "font-weight" -> {
                if (v.equals("bold") || v.equals("bolder")) {
                    s.bold = true;
                } else if (v.equals("normal") || v.equals("lighter")) {
                    s.bold = false;
                } else if (digits(v)) {
                    s.bold = v.length() > 9 || Integer.parseInt(v) >= 600;
                }
            }
            case "font-style" -> {
                if (v.equals("italic") || v.equals("oblique")) {
                    s.italic = true;
                } else if (v.equals("normal")) {
                    s.italic = false;
                }
            }
            case "text-align" -> {
                switch (v) {
                    case "left", "right", "center", "start", "end", "justify" -> s.align = v;
                    default -> {
                    }
                }
            }
            case "text-decoration", "text-decoration-line" -> {
                List<String> words = split(v);
                if (words.contains("none")) {
                    s.underline = false;
                    s.strike = false;
                }
                if (words.contains("underline")) {
                    s.underline = true;
                }
                if (words.contains("line-through")) {
                    s.strike = true;
                }
            }
            case "line-height" -> {
                Matcher m = NUMBER.matcher(v);
                boolean number = m.matches();
                if (v.equals("normal")) {
                    s.lineHeight = 1.2;
                    s.lhAbs = null;
                } else if (number && m.group(2).isEmpty()) {
                    s.lineHeight = Math.max(0.0, Double.parseDouble(m.group(1)));
                    s.lhAbs = null;
                } else if (number && m.group(2).equals("%")) {
                    s.lhAbs = Math.max(0.0, s.size * Double.parseDouble(m.group(1)) / 100);
                } else {
                    Double length = length(v, s.size, base);
                    if (length != null) {
                        s.lhAbs = Math.max(0.0, length);
                    }
                }
            }
            case "white-space" -> {
                if (v.equals("pre") || v.equals("pre-wrap") || v.equals("break-spaces")) {
                    s.pre = true;
                } else if (v.equals("normal") || v.equals("nowrap") || v.equals("pre-line")) {
                    s.pre = false;
                }
            }
            case "margin", "padding" -> {
                double[] sides = box(split(value), s.size, base);
                if (sides != null) {
                    if (name.equals("margin")) {
                        s.margin = sides;
                        List<String> words = split(v);
                        int count = Math.min(words.size(), 4); // the left one is the last, the second, or the only one
                        s.autoLeft = words.get(count == 4 ? 3 : count == 1 ? 0 : 1).equals("auto");
                        s.autoRight = words.get(count == 1 ? 0 : 1).equals("auto");
                    } else {
                        s.padding = sides;
                    }
                }
            }
            case "unicode-bidi" -> {
                if (Set.of("normal", "embed", "isolate", "bidi-override", "isolate-override", "plaintext").contains(v)) {
                    s.bidi = v;
                }
            }
            case "margin-inline-start", "margin-inline-end", "padding-inline-start", "padding-inline-end" -> {
                double[] sides = box(List.of(value), s.size, base);
                if (sides != null) {
                    int side = s.rtl == name.endsWith("start") ? 1 : 3;
                    (name.charAt(0) == 'm' ? s.margin : s.padding)[side] = sides[0];
                    setAuto(s, name, side, v);
                }
            }
            case "page-break-before", "break-before" ->
                s.breakBefore = v.equals("always") || v.equals("page") || v.equals("left") || v.equals("right");
            case "page-break-after", "break-after" ->
                s.breakAfter = v.equals("always") || v.equals("page") || v.equals("left") || v.equals("right");
            case "vertical-align" -> {
                if (v.equals("sub")) {
                    s.rise = parent.rise - parent.size * 0.2;
                } else if (v.equals("super")) {
                    s.rise = parent.rise + parent.size * 0.35;
                } else if (v.equals("baseline")) {
                    s.rise = parent.rise;
                }
            }
            case "list-style-type", "list-style" -> {
                for (String word : split(v)) {
                    if (LIST_TYPES.contains(word)) {
                        s.listStyle = word;
                        break;
                    }
                }
            }
            case "width", "height" -> {
                Matcher m = NUMBER.matcher(v);
                if (name.equals("width") && m.matches() && m.group(2).equals("%")) {
                    s.widthPct = Math.max(0.0, Double.parseDouble(m.group(1)));
                    s.width = null;
                } else {
                    Double length = length(v, s.size, base);
                    if (length != null && length >= 0) {
                        if (name.equals("width")) {
                            s.width = length;
                            s.widthPct = null;
                        } else {
                            s.height = length;
                            s.rule = true;
                        }
                    }
                }
            }
            case "border" -> {
                border(s, "", value, base);
                List<String> words = values(v);
                boolean zero = false;
                for (String w : words) {
                    Double length = length(w, s.size, base);
                    zero |= length != null && length == 0;
                }
                s.border = !words.isEmpty() && !words.contains("none") && !words.contains("hidden") && !zero;
            }
            default -> {
                int dash = name.indexOf('-');
                if ((name.startsWith("margin-") || name.startsWith("padding-"))
                        && SIDES.containsKey(name.substring(dash + 1))) {
                    double[] sides = box(List.of(value), s.size, base);
                    if (sides != null) {
                        int side = SIDES.get(name.substring(dash + 1));
                        (name.charAt(0) == 'm' ? s.margin : s.padding)[side] = sides[0];
                        setAuto(s, name, side, v);
                    }
                } else if (name.equals("border-radius") || CORNERS.containsKey(name)) {
                    radii(s, name, value, base);
                } else if (name.startsWith("border-")) {
                    border(s, name.substring(7), value, base);
                }
            }
        }
    }

    // -- layout

    private static final Map<String, String[]> STANDARD = Map.of(
            "helvetica", new String[] {"Helvetica", "Helvetica-Bold", "Helvetica-Oblique", "Helvetica-BoldOblique"},
            "times", new String[] {"Times-Roman", "Times-Bold", "Times-Italic", "Times-BoldItalic"},
            "courier", new String[] {"Courier", "Courier-Bold", "Courier-Oblique", "Courier-BoldOblique"});
    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("sans-serif", "helvetica"), Map.entry("arial", "helvetica"),
            Map.entry("helvetica neue", "helvetica"), Map.entry("verdana", "helvetica"),
            Map.entry("system-ui", "helvetica"), Map.entry("tahoma", "helvetica"), Map.entry("segoe ui", "helvetica"),
            Map.entry("serif", "times"), Map.entry("times new roman", "times"), Map.entry("times-roman", "times"),
            Map.entry("georgia", "times"), Map.entry("cambria", "times"),
            Map.entry("monospace", "courier"), Map.entry("courier new", "courier"), Map.entry("consolas", "courier"),
            Map.entry("menlo", "courier"), Map.entry("monaco", "courier"), Map.entry("ui-monospace", "courier"));
    private static final Color BLACK = new Color(0, 0, 0);
    private static final Color GRAY = new Color(0.5, 0.5, 0.5);

    /** Text in one style (a word, part of one, or a space), or an image. */
    static final class Part {
        final Style style;
        final String link;
        String text;
        double width;
        final Image image;
        final double height;
        final String alt;
        StringBuilder buffer; // while the text is being collected
        boolean decorative; // an image with alt="": not read out
        Segment segment; // where it is in complex text
        int start;
        int end;

        Part(Style style, String link, String text, double width, Image image, double height, String alt) {
            this.style = style;
            this.link = link;
            this.text = text;
            this.width = width;
            this.image = image;
            this.height = height;
            this.alt = alt;
        }

        Part(Style style, String link, String text, double width) {
            this(style, link, text, width, null, 0, "");
        }

        /** The characters from {@code start} to {@code end} of its segment, in its style. */
        Part slice(int start, int end) {
            Part part = image != null ? new Part(style, link, text, width, image, height, alt)
                    : new Part(style, link, segment.text(start, end), 0);
            part.decorative = decorative;
            part.segment = segment;
            part.start = start;
            part.end = end;
            return part;
        }
    }

    /**
     * The text of a paragraph up to a line break: what the bidirectional algorithm works on. An image
     * is one character in it. The controls that elements ask for are only here.
     */
    static final class Segment {
        final List<Integer> chars = new ArrayList<>();
        final List<Part> parts = new ArrayList<>();
        final boolean rtl;
        final boolean plain; // the direction is that of the first letter
        private Paragraph paragraph;
        private final Map<Font, Paragraph> inFonts = new java.util.IdentityHashMap<>();

        Segment(boolean rtl, boolean plain) {
            this.rtl = rtl;
            this.plain = plain;
        }

        void add(String text) {
            text.codePoints().forEach(chars::add);
        }

        String text(int start, int end) {
            StringBuilder out = new StringBuilder();
            for (int c : chars.subList(start, end)) {
                out.appendCodePoint(c);
            }
            return out.toString();
        }

        boolean isComplex() {
            if (rtl) {
                return true;
            }
            for (int c : chars) {
                if (UnicodeText.isIgnorable(c) && !(0x202A <= c && c <= 0x2069)) {
                    return true;
                }
            }
            return UnicodeText.isComplex(text(0, chars.size()));
        }

        Paragraph paragraph(Font font) {
            if (paragraph == null) {
                paragraph = new Paragraph(font, text(0, chars.size()), false, plain ? -1 : rtl ? 1 : 0);
            }
            return inFonts.computeIfAbsent(font, paragraph::inFont);
        }
    }

    /**
     * What lines break between: a word (perhaps in several styles, with images). The floats are those
     * that come before it, or in it; there may be no parts then.
     */
    record Atom(Part space, List<Part> parts, List<String> anchors, double width, List<Box> floats) {
    }

    /**
     * An element laid out on its own, at a place that others leave to it: a float. The link is the
     * address of the one it is in; the width and height are with its margins.
     */
    record Box(Node node, Style style, String link, double width, double height, String clear) {
    }

    /** An element in a flex container, or text, with its style. */
    record Child(Node node, Style style) {
    }

    /** A style for a box, and the width the element says it has, with its margins, or null. */
    record Sized(Style style, Double width) {
    }

    /** What is in a flex container, with its widths; they include its margins. */
    static final class FlexItem {
        final Node node;
        Style style;
        final boolean autoLeft;
        final boolean autoRight;
        final String align;
        final double grow;
        final double shrink;
        double inner; // its padding and margins
        double base; // its width before it grows or shrinks
        double least;
        double most = Double.POSITIVE_INFINITY;
        double width;
        double wanted;
        boolean frozen;

        FlexItem(Child child) {
            this.node = child.node();
            this.style = child.style();
            this.autoLeft = style.autoLeft;
            this.autoRight = style.autoRight;
            this.align = style.alignSelf;
            this.grow = style.grow;
            this.shrink = style.shrink;
        }

        double weight(boolean growing) {
            return growing ? grow : shrink * Math.max(0.0, base - inner);
        }
    }

    /** A float drawn on this page, at the left or not, with the side of it that faces the text. */
    record Beside(boolean left, double edge, double top, double bottom) {
    }

    /** The narrowest and the widest that content makes an element. */
    record Widths(double low, double high) {
    }

    static final class Line {
        List<Part> parts = new ArrayList<>();
        final List<String> anchors = new ArrayList<>();
        double width;
        boolean full; // the text goes on on the next line, and not because of a line break
    }

    /** Inline content: text, a line break, an image, an anchor, the controls around an element, or a float. */
    record Item(int kind, String text, Style style, String link, Part part, Box box) {
        static final int TEXT = 0;
        static final int BREAK = 1;
        static final int IMAGE = 2;
        static final int ANCHOR = 3;
        static final int OPEN = 4;
        static final int CLOSE = 5;
        static final int FLOAT = 6;

        Item(int kind, String text, Style style, String link, Part part) {
            this(kind, text, style, link, part, null);
        }

        Item(int kind, Box box) {
            this(kind, null, null, null, null, box);
        }
    }

    static final class ListState {
        final boolean ordered;
        int counter;

        ListState(boolean ordered, int counter) {
            this.ordered = ordered;
            this.counter = counter;
        }
    }

    record Anchor(Page page, double top) {
    }

    /** A link drawn: its page, rectangle and address, and in a tagged document its element and text. */
    record PendingLink(Page page, double x, double y, double width, double height, String href,
            Structure.Element element, String text) {
    }

    /** The marker of a list item, and its edge next to the item. */
    record Marker(String text, Style style, double edge) {
    }

    record Heading(int level, String title) {
    }

    record Outline(int level, Bookmark bookmark) {
    }

    static final class Layout {
        final Document doc;
        final double pageWidth;
        final double pageHeight;
        final double top;
        double bottom;
        double left;
        double right;
        final double base;
        final Map<String, TrueTypeFont[]> fonts;
        final String defaultFamily;
        final Path baseDir;
        final boolean bookmarks;
        final Rules rules;
        final Map<String, Font> fontCache;
        final Map<String, Image> images;
        Page page;
        double y;
        double pending; // a vertical margin not yet applied: margins collapse
        boolean pageUsed;
        boolean forceBreak;
        List<HtmlFrame> frames = new ArrayList<>(); // the boxes that what comes now is in, each in the one before it
        // Those that have no place yet: they get it with what is first in them, for no page to end between the
        // two. lead is the space they take before it: their margins and upper edges.
        List<HtmlFrame> waiting = new ArrayList<>();
        double lead;
        List<String> pendingAnchors = new ArrayList<>();
        List<Heading> pendingHeadings = new ArrayList<>();
        Marker marker;
        final Map<String, Anchor> anchors = new HashMap<>();
        final List<PendingLink> links = new ArrayList<>();
        final List<Outline> outline = new ArrayList<>();
        final List<ListState> lists = new ArrayList<>();
        Structure.Element element; // the structure element of the paragraph being drawn
        String linkHref; // the address and element of the link text drawn last, or null
        Structure.Element linkElement;
        List<Beside> floats = new ArrayList<>();
        // What floats draw, and the lowest edge of theirs. It waits until no background can be painted over it.
        List<byte[]> over = new ArrayList<>();
        double overBottom;
        final double tallest;
        int depth; // how many boxes the layout is in
        int nested; // these, and the floats that are too high to be one
        boolean fixed; // in a box, where pages do not end
        String within; // the address of the link that the box is in
        boolean sizing; // only looking for widths
        // What is known of the elements in the box being laid out, and whether it is still needed after the box.
        int hold;
        final Map<Node, Style> styles;
        final Map<Node, Widths> widths;
        final Map<Node, Map<Double, Double>> heights;
        final Map<Node, List<Child>> items;
        // The pages, and which one this is. Columns next to each other go on on the same ones.
        final List<Page> pages = new ArrayList<>();
        int at;
        // For each row of columns, what was drawn before on the pages that it is on.
        final List<Map<Integer, ContentBuilder>> captures = new ArrayList<>();
        double fill; // how high the next box is at least
        final Table.Work work; // what its tables take, with those that are only measured

        /** A layout that draws in a document of its own, to see how high something in {@code of} is. */
        Layout(Layout of) {
            this.rules = of.rules;
            this.doc = new Document();
            this.pageWidth = of.pageWidth;
            this.pageHeight = of.pageHeight;
            this.top = of.top;
            this.bottom = of.bottom;
            this.left = of.left;
            this.right = of.right;
            this.base = of.base;
            this.fonts = of.fonts;
            this.fontCache = of.fontCache;
            this.images = of.images;
            this.defaultFamily = of.defaultFamily;
            this.baseDir = of.baseDir;
            this.bookmarks = false;
            this.page = doc.addPage(pageWidth, pageHeight);
            this.y = of.y;
            this.tallest = of.tallest;
            this.depth = of.depth;
            this.nested = of.nested;
            this.hold = 1;
            this.styles = of.styles;
            this.widths = of.widths;
            this.heights = of.heights;
            this.items = of.items;
            this.work = of.work;
            this.pages.add(page);
            for (ListState list : of.lists) {
                lists.add(new ListState(list.ordered, list.counter));
            }
        }

        Layout(Document doc, HtmlOptions o, Rules rules) {
            this.fonts = new LinkedHashMap<>();
            this.fontCache = new HashMap<>();
            this.images = new HashMap<>();
            this.styles = new java.util.IdentityHashMap<>();
            this.widths = new java.util.IdentityHashMap<>();
            this.heights = new java.util.IdentityHashMap<>();
            this.items = new java.util.IdentityHashMap<>();
            this.work = new Table.Work();
            this.rules = rules;
            this.doc = doc;
            this.pageWidth = o.width;
            this.pageHeight = o.height;
            this.top = o.height - o.margins[0];
            this.bottom = o.margins[2];
            this.left = o.margins[3];
            this.right = o.width - o.margins[1];
            this.base = o.size;
            for (Map.Entry<String, TrueTypeFont[]> e : o.fonts.entrySet()) {
                fonts.put(lower(e.getKey()), e.getValue());
            }
            this.defaultFamily = lower(o.font);
            this.baseDir = o.baseDirectory;
            this.bookmarks = o.bookmarks;
            this.page = doc.addPage(pageWidth, pageHeight);
            this.y = top;
            this.tallest = top - bottom;
            this.pages.add(page);
        }

        // -- styles and fonts

        Style style(Node node, Style parent, String parentTag) {
            if (depth == 0 && !sizing) {
                return findStyle(node, parent, parentTag);
            }
            Style found = styles.get(node);
            if (found == null) {
                found = findStyle(node, parent, parentTag);
                styles.put(node, found);
            }
            return found;
        }

        private Style findStyle(Node node, Style parent, String parentTag) {
            Style s = parent.child();
            Arrays.fill(s.borderWidths, BORDER_WIDTHS.get("medium")); // if they have a style
            List<Declaration> declarations = new ArrayList<>(UA_RULES.getOrDefault(node.tag, List.of()));
            if ((node.tag.equals("ul") || node.tag.equals("ol"))
                    && (parentTag.equals("li") || parentTag.equals("ul") || parentTag.equals("ol"))) {
                declarations.add(new Declaration("margin-top", "0"));
                declarations.add(new Declaration("margin-bottom", "0"));
            }
            Map<String, String> a = node.attrs;
            if (node.tag.equals("a") && a.containsKey("href")) {
                declarations.add(new Declaration("color", "#0000ee"));
                declarations.add(new Declaration("text-decoration", "underline"));
            }
            String direction = lower(strip(a.getOrDefault("dir", "")));
            Set<String> directions = Set.of("ltr", "rtl", "auto");
            if (!directions.contains(direction) && node.tag.equals("bdi")) {
                direction = "auto";
            }
            if (directions.contains(direction)) {
                boolean rtl = direction.equals("auto") ? firstDirection(node) == 1 : direction.equals("rtl");
                declarations.add(new Declaration("direction", rtl ? "rtl" : "ltr"));
                declarations.add(new Declaration("unicode-bidi", node.tag.equals("bdo") ? "isolate-override"
                        : "isolate"));
            }
            if (a.containsKey("hidden")) {
                declarations.add(new Declaration("display", "none"));
            }
            if (a.containsKey("align") && Set.of("p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "td", "th", "tr",
                    "caption").contains(node.tag)) {
                declarations.add(new Declaration("text-align", a.get("align")));
            }
            if (a.containsKey("bgcolor")) {
                declarations.add(new Declaration("background-color", a.get("bgcolor")));
            }
            if (node.tag.equals("font")) {
                if (a.containsKey("color")) {
                    declarations.add(new Declaration("color", a.get("color")));
                }
                if (a.containsKey("face")) {
                    declarations.add(new Declaration("font-family", a.get("face")));
                }
                String size = a.getOrDefault("size", "");
                if (size.length() == 1 && size.charAt(0) >= '1' && size.charAt(0) <= '7') {
                    declarations.add(new Declaration("font-size", FONT_TAG_SIZES[size.charAt(0) - '1']));
                }
            }
            if (node.tag.equals("img") || node.tag.equals("table") || node.tag.equals("hr")) {
                for (String key : new String[] {"width", "height"}) {
                    if (a.containsKey(key) && (key.equals("width") || !node.tag.equals("hr"))) {
                        declarations.add(new Declaration(key, a.get(key)));
                    }
                }
            }
            if (node.tag.equals("img") || node.tag.equals("table")) {
                String align = strip(a.getOrDefault("align", ""));
                if (lower(align).equals("left") || lower(align).equals("right")) {
                    declarations.add(new Declaration("float", align));
                }
            }
            if (node.tag.equals("br") && a.containsKey("clear")) {
                String clear = lower(strip(a.get("clear")));
                declarations.add(new Declaration("clear", clear.equals("all") ? "both" : clear));
            }
            if (node.tag.equals("table") && a.containsKey("border")) {
                String border = strip(a.get("border"));
                declarations.add(new Declaration("border", border.isEmpty() || border.equals("0") ? "none" : "1px"));
            }
            if ((node.tag.equals("ol") || node.tag.equals("ul") || node.tag.equals("li"))
                    && TYPE_ATTR.containsKey(a.getOrDefault("type", ""))) {
                declarations.add(new Declaration("list-style-type", TYPE_ATTR.get(a.get("type"))));
            }
            for (Rule rule : rules.matching(node)) {
                declarations.addAll(rule.declarations);
            }
            if (a.containsKey("style")) {
                declarations.addAll(declarations(a.get("style")));
            }
            for (Declaration d : declarations) { // first what other declarations depend on
                if (d.name().equals("font-size")) {
                    setFontSize(s, d.value(), parent, base);
                } else if (d.name().equals("direction")
                        && (lower(d.value()).equals("ltr") || lower(d.value()).equals("rtl"))) {
                    s.rtl = lower(d.value()).equals("rtl");
                }
            }
            for (Declaration d : declarations) {
                if (!d.name().equals("font-size")) {
                    apply(s, d.name(), d.value(), parent, base);
                }
            }
            if (s.display.equals("table") || node.tag.equals("table")) {
                Arrays.fill(s.borderStyles, "none"); // those are its cells'
            }
            if (node.tag.equals("img") || node.tag.equals("table")) { // these do not vanish
                s.width = s.width != null && s.width == 0 ? null : s.width;
                s.height = s.height != null && s.height == 0 ? null : s.height;
            }
            for (int i = 0; i < 4; i++) {
                if (s.borderStyles[i].equals("none") || s.borderStyles[i].equals("hidden")) {
                    s.borderWidths[i] = 0.0;
                }
                s.edges[i] = s.padding[i] + s.borderWidths[i];
            }
            return s;
        }

        Font font(Style s) {
            String key = String.join("\u0000", s.family) + "\u0001" + s.bold + s.italic;
            Font font = fontCache.get(key);
            if (font == null) {
                font = findFont(s);
                fontCache.put(key, font);
            }
            return font;
        }

        private Font findFont(Style s) {
            int variant = (s.bold ? 1 : 0) + (s.italic ? 2 : 0); // regular, bold, italic, bold italic
            List<String> names = new ArrayList<>(s.family);
            names.add(defaultFamily);
            names.add("helvetica");
            for (String name : names) {
                TrueTypeFont[] family = fonts.get(name);
                if (family != null) {
                    for (int v : new int[] {variant, variant & 1, variant & 2, 0}) {
                        if (v < family.length && family[v] != null) {
                            return family[v];
                        }
                    }
                }
                name = ALIASES.getOrDefault(name, name);
                if (STANDARD.containsKey(name)) {
                    return StandardFont.of(STANDARD.get(name)[variant]);
                }
            }
            throw new AssertionError("helvetica is always found");
        }

        /** {@code text} with the characters {@code font} cannot show replaced by {@code ?}. */
        static String clean(Font font, String text) {
            if (font.canEncode(text)) {
                return text;
            }
            String question = font.canEncode("?") ? "?" : "";
            StringBuilder out = new StringBuilder();
            text.codePoints().forEach(cp -> {
                String ch = chars(cp);
                out.append(cp == '\n' || font.canEncode(ch) ? ch : question);
            });
            return out.toString();
        }

        double width(Style s, String text) {
            Font font = font(s);
            return font.line(clean(font, text)).width * s.size / 1000;
        }

        /** Height above and below the baseline of a line box for {@code s}, half-leading included. */
        double[] metrics(Style s) {
            Font font = font(s);
            double ascent = font.getAscent() * s.size / 1000;
            double descent = -font.getDescent() * s.size / 1000;
            double leading = s.lhAbs != null ? s.lhAbs : s.lineHeight * s.size;
            double half = (leading - (ascent + descent)) / 2;
            return new double[] {ascent + half + s.rise, descent + half - s.rise};
        }

        // -- pages

        /** The page after this one: a new one, or one that a column before this one has made. */
        Page nextPage() {
            at++;
            if (at == pages.size()) {
                pages.add(doc.addPage(pageWidth, pageHeight));
            }
            Page next = pages.get(at);
            capture(next);
            return next;
        }

        /** Keep what is drawn on a page from now on apart, for the rows of columns it is in. */
        void capture(Page on) {
            for (Map<Integer, ContentBuilder> captured : captures) {
                if (!captured.containsKey(at)) {
                    captured.put(at, on.replaceContent(new ContentBuilder()));
                }
            }
        }

        void newPage() {
            flush(page);
            breakFrames();
            floats = new ArrayList<>();
            page = nextPage();
            resumeFrames(page);
            y = top;
            pending = 0.0;
            for (HtmlFrame frame : waiting) {
                lead -= frame.gap;
                frame.gap = 0.0;
            }
            pageUsed = false;
        }

        /** Draw the parts of the boxes that are on this page: they go on on the next one. */
        void breakFrames() {
            for (int i = frames.size() - 1; i >= 0; i--) {
                HtmlFrame frame = frames.get(i);
                frame.paint(bottom, false);
                frame.done += Math.max(0.0, frame.top - bottom);
            }
        }

        void resumeFrames(Page on) {
            for (HtmlFrame frame : frames) {
                frame.begin(on, top);
                frame.first = false;
            }
        }

        /** As {@link #nextPage}, in a table. */
        Page nextTablePage() {
            breakFrames();
            Page next = nextPage();
            resumeFrames(next);
            return next;
        }

        /** Where what comes next goes, if this page has room for it. */
        double nextTop() {
            return y - lead - pending;
        }

        /** Move down {@code dy}. */
        void advance(double dy) {
            if (dy <= 0) {
                return;
            }
            if (!over.isEmpty() && y <= overBottom + NEAR) {
                flush(page);
            }
            y -= dy;
        }

        /** As {@link #advance}, but not past the end of the page. */
        void down(double dy) {
            if (y - dy >= bottom) {
                advance(dy);
            }
        }

        /** Take up the pending space if there is room; if not, what comes next starts a page. */
        void settle() {
            if (nextTop() >= bottom) {
                leave(0.0);
            }
        }

        /** What comes next is in {@code frame}. */
        void await(HtmlFrame frame) {
            if (!frame.collapses) {
                fixMargin();
                frame.gap += pending;
                lead += pending + frame.style.edges[0];
                pending = 0.0;
            }
            waiting.add(frame);
        }

        /** The pending margin does not grow any more: put it before the boxes that it goes through. */
        void fixMargin() {
            int i = waiting.size();
            while (i > 0 && waiting.get(i - 1).collapses) {
                i--;
                waiting.get(i).collapses = false;
            }
            if (i < waiting.size()) {
                waiting.get(i).gap += pending;
                lead += pending;
                pending = 0.0;
            }
        }

        /**
         * Take up the pending space, and give the boxes that wait their place: margins that follow come
         * after it. If there are {@code height} points for what is next on the page, they stay.
         */
        void leave(double height) {
            double room = fixed ? Double.POSITIVE_INFINITY : Math.max(0.0, y - bottom - height);
            fixMargin();
            for (HtmlFrame frame : waiting) {
                double gap = Math.min(frame.gap, room);
                advance(gap);
                room -= gap;
                frame.begin(page, y);
                frames.add(frame);
                double edge = Math.min(frame.style.edges[0], room);
                advance(edge);
                room -= edge;
                if (edge > 0) {
                    pageUsed = true;
                }
            }
            waiting = new ArrayList<>();
            lead = 0.0;
            advance(Math.min(pending, room));
            pending = 0.0;
        }

        /** The room that margins leave at least, before what can go on on the next page. */
        double someLines(Style s) {
            return Math.min(tallest / 2, 4 * s.size);
        }

        /**
         * The end of a box: its lower edge, and then it is drawn. {@code closed} if margins do not go through
         * its lower edge; it reaches down to {@code low} at least.
         */
        void finishFrame(HtmlFrame frame, boolean closed, double low) {
            Style s = frame.style;
            double edge = s.edges[2];
            double height = Math.max(s.height != null ? s.height : 0.0, s.minHeight != null ? s.minHeight : 0.0);
            if (s.borderBox) {
                height -= s.edges[0] + edge;
            }
            closed = closed || edge > 0 || height > 0;
            if (!waiting.isEmpty()) { // there is nothing in it
                if (frame.collapses && !closed) {
                    waiting.remove(waiting.size() - 1);
                    return;
                }
                double needed = Math.max(height, 0.0) + edge;
                fit(needed <= tallest - lead ? needed : 0.0);
                leave(edge);
            }
            if (closed) {
                down(pending);
                pending = 0.0;
                double rest = height - (frame.done + frame.top - y - s.edges[0]);
                if (rest > 0) {
                    advance(fixed ? rest : Math.min(rest, Math.max(0.0, y - edge - bottom)));
                }
                if (y - edge > low) {
                    advance(y - edge - low);
                }
                if (!fixed && y - edge < bottom) { // the padding gives way, but not the border
                    if (y - s.borderWidths[2] < bottom - NEAR) {
                        newPage();
                        edge = s.borderWidths[2];
                    } else {
                        edge = y - bottom;
                    }
                }
                advance(edge);
            }
            frame.paint(y, true);
            if (frame.top - y > NEAR) {
                pageUsed = true;
            }
            frames.remove(frames.size() - 1);
        }

        /** Draw what floats have left for later. */
        void flush(Page on) {
            for (byte[] data : over) {
                on.getContent().raw(data);
            }
            over = new ArrayList<>();
        }

        /** Go on to a new page if this one does not have room for {@code height} points. */
        void fit(double height) {
            if (pageUsed && !fixed && (forceBreak || nextTop() - height < bottom)) {
                newPage();
            }
            forceBreak = false;
        }

        /** Make room for {@code height} points, on a new page if this one is full, and apply the pending margin. */
        void ensure(double height) {
            fit(height);
            leave(height);
        }

        /** Something is drawn from {@code top} down: anchors and headings waiting for a place get it. */
        void placed(double top) {
            pageUsed = true;
            for (String name : pendingAnchors) {
                anchors.putIfAbsent(name, new Anchor(page, top));
            }
            pendingAnchors = new ArrayList<>();
            for (Heading heading : pendingHeadings) {
                while (!outline.isEmpty() && outline.get(outline.size() - 1).level() >= heading.level()) {
                    outline.remove(outline.size() - 1);
                }
                Bookmark bookmark = outline.isEmpty()
                        ? doc.addBookmark(heading.title(), page, top, true)
                        : outline.get(outline.size() - 1).bookmark().add(heading.title(), page, top, true);
                outline.add(new Outline(heading.level(), bookmark));
            }
            pendingHeadings = new ArrayList<>();
        }

        // -- blocks

        /** Lay out the children of a block: runs of inline content as paragraphs, and blocks. */
        void flow(Node node, Style s, String tag) {
            List<Item> items = new ArrayList<>();
            for (Object kid : node.kids) {
                if (kid instanceof String text) {
                    items.add(new Item(Item.TEXT, text, s, within, null));
                    continue;
                }
                Node k = (Node) kid;
                Style ks = style(k, s, node.tag);
                if (ks.display.equals("none")) {
                    continue;
                }
                if (isFloat(k, ks)) {
                    Box box = box(k, ks, within);
                    if (box.height() <= tallest) {
                        items.add(new Item(Item.FLOAT, box));
                        continue;
                    }
                    paragraph(items, s, tag); // it needs pages of its own
                    items = new ArrayList<>();
                    tall(box);
                    continue;
                }
                if (ks.display.equals("block") || ks.display.equals("list-item") || ks.display.equals("table")) {
                    paragraph(items, s, tag);
                    items = new ArrayList<>();
                    block(k, ks, false);
                } else {
                    inline(k, ks, within, items);
                }
            }
            paragraph(items, s, tag);
        }

        void block(Node node, Style s, boolean boxed) {
            double least = fill;
            fill = 0.0;
            double beginY = y;
            if (s.breakBefore) {
                forceBreak = true;
            }
            String tag = node.tag;
            boolean table = s.display.equals("table") || tag.equals("table");
            pending = Math.max(pending, s.margin[0] + (table ? s.padding[0] : 0.0));
            double savedLeft = left;
            double savedRight = right;
            left += Math.min(s.margin[3], Math.max(0.0, right - left - 1)); // what is in it stays on the page
            right = Math.max(right - s.margin[1], left + 1);
            boolean cleared = clear(s.clear);
            Page firstPage = page;
            double startY = y;
            double startLead = lead;
            double startPending = pending;
            if ((s.contain || table || tag.equals("hr")) && beside()) {
                makeWay(node, s);
            }
            double edge = 0.0;
            for (double e : s.edges) {
                edge = Math.max(edge, e);
            }
            if (tag.equals("img") && !boxed && (s.background != null || edge > 0)) {
                Sized sized = sized(node, s, within, right - left);
                s = sized.style();
                narrow(s, (sized.width() == null ? 0.0 : sized.width()) - s.margin[1] - s.margin[3]);
            } else if (!boxed && !table && !tag.equals("img")) {
                narrow(s, widthOf(s, savedRight - savedLeft));
            }
            List<Beside> outside = floats;
            if (s.contain) {
                floats = new ArrayList<>();
            }
            HtmlFrame frame = null;
            boolean closed = boxed || s.contain;
            if (!table && (closed || s.background != null || s.edges[0] > 0 || s.edges[2] > 0
                    || s.borderWidths[1] > 0 || s.borderWidths[3] > 0 || s.height != null || s.minHeight != null)) {
                frame = new HtmlFrame(s, left, right, !closed && s.edges[0] == 0);
                await(frame);
            }
            left += Math.min(s.edges[3], Math.max(0.0, right - left - 1));
            right = Math.max(right - s.edges[1], left + 1);
            if (node.attrs.containsKey("id")) {
                pendingAnchors.add(node.attrs.get("id"));
            }
            if (HEADINGS.contains(tag) && bookmarks) {
                String title = String.join(" ", split(plain(node)));
                if (!title.isEmpty()) {
                    pendingHeadings.add(new Heading(tag.charAt(1) - '0', title));
                }
            }
            String structure = switch (tag) {
                case "ul", "ol" -> "L";
                case "li" -> "LI";
                case "blockquote" -> "BlockQuote";
                default -> null;
            };
            StructureGroup group = structure != null && doc.isTagged() ? doc.group(structure) : null;
            boolean flex = s.flex && nested < MAX_BOXES;
            if (tag.equals("ul") || tag.equals("ol")) {
                boolean ordered = tag.equals("ol");
                int start = ordered ? integer(node.attrs.getOrDefault("start", ""), 1) : 1;
                lists.add(new ListState(ordered, start));
                if (flex) {
                    flex(node, s);
                } else {
                    flow(node, s, "P");
                }
                lists.remove(lists.size() - 1);
            } else if (s.display.equals("list-item")) {
                listItem(node, s);
            } else if (s.display.equals("table") || tag.equals("table")) {
                table(node, s);
            } else if (tag.equals("hr") && s.rule) {
                // it is its box
            } else if (tag.equals("hr")) {
                ensure(1);
                double lineTop = y;
                placed(lineTop);
                advance(1);
                page.drawLine(left, lineTop - 0.5, right, lineTop - 0.5, 1, GRAY);
            } else if (tag.equals("img")) {
                List<Item> items = new ArrayList<>();
                inline(node, s, within, items);
                paragraph(items, s, "P");
            } else if (flex) {
                flex(node, s);
            } else { // "#" is for text in it
                boolean heading = HEADINGS.contains(tag.startsWith("#") ? tag.substring(1) : tag);
                flow(node, s, heading ? "H" + tag.charAt(tag.length() - 1) : "P");
            }
            if (group != null) {
                group.close();
            }
            left = savedLeft;
            right = savedRight;
            if (s.contain && clear("both")) {
                leave(0.0);
            }
            if (frame != null) {
                finishFrame(frame, closed, least > 0 ? beginY - least + s.margin[2] : Double.POSITIVE_INFINITY);
            }
            if (cleared && page == firstPage && y == startY && lead == startLead && pending == startPending) {
                leave(0.0); // an empty block, there to clear floats
            }
            if (s.contain) {
                floats = page == firstPage ? outside : new ArrayList<>();
            }
            pending = Math.max(pending, s.margin[2] + (table ? s.padding[2] : 0.0));
            if (s.breakAfter) {
                forceBreak = true;
            }
        }

        /** How wide the box of a block in {@code room} is, as it says; no limit if it says nothing. */
        static double widthOf(Style s, double room) {
            double width = Double.POSITIVE_INFINITY;
            if (s.width != null) {
                width = across(s, s.width);
            } else if (s.widthPct != null && s.widthPct > 0) {
                width = across(s, room * s.widthPct / 100);
            }
            if (s.maxWidth != null) {
                width = Math.min(width, across(s, s.maxWidth));
            }
            return s.minWidth == null ? width : Math.max(width, across(s, s.minWidth));
        }

        /** Make the block that comes now {@code width} wide, or as wide as there is room, and put it in its place. */
        void narrow(Style s, double width) {
            double free = right - left - Math.max(1.0, width);
            if (free <= NEAR) {
                return;
            }
            if (s.autoLeft || (s.inRtl && !s.autoRight)) {
                left += s.autoLeft && s.autoRight ? free / 2 : free;
            }
            right = left + width;
        }

        // -- floats

        boolean isFloat(Node node, Style s) {
            return !s.floats.equals("none") && !node.tag.equals("br") && nested < MAX_BOXES;
        }

        /** Whether there are floats next to what comes now; forgets those that end above. */
        boolean beside() {
            double at = nextTop();
            floats.removeIf(f -> !(f.bottom() < at - NEAR));
            return !floats.isEmpty();
        }

        /** The left and right edges of what floats leave free from {@code from} down. */
        double[] band(double from, double height) {
            double l = left;
            double r = right;
            double low = from - height;
            for (Beside f : floats) {
                if (f.bottom() < from - NEAR && (f.top() > low + NEAR || f.top() >= from - NEAR)) {
                    if (f.left()) {
                        l = Math.max(l, f.edge());
                    } else {
                        r = Math.min(r, f.edge());
                    }
                }
            }
            return new double[] {l, r};
        }

        /** The first bottom edge of a float below {@code from}. */
        double belowNext(double from) {
            double found = Double.NEGATIVE_INFINITY;
            for (Beside f : floats) {
                if (f.bottom() < from - NEAR) {
                    found = Math.max(found, f.bottom());
                }
            }
            return found == Double.NEGATIVE_INFINITY ? from : found;
        }

        /** {@code from}, or below the floats at {@code sides} if that is lower. */
        double below(String sides, double from) {
            for (Beside f : floats) {
                if (sides.equals("both") || sides.equals(f.left() ? "left" : "right")) {
                    from = Math.min(from, f.bottom());
                }
            }
            return from;
        }

        /** What comes now goes below the floats at {@code sides}; whether that moves it. */
        boolean clear(String sides) {
            if (!sides.equals("none") && !floats.isEmpty()) {
                double from = nextTop();
                double low = below(sides, from);
                if (low < from) {
                    pending = y - lead - low;
                    return true;
                }
            }
            return false;
        }

        /** Put a block that floats do not reach into beside them, or below if it is too wide. */
        void makeWay(Node node, Style s) {
            double inner = s.edges[1] + s.edges[3];
            double need;
            if (s.width != null) {
                need = s.width + inner;
            } else if (s.widthPct != null) {
                need = (right - left - inner) * s.widthPct / 100 + inner;
            } else {
                need = natural(node, s).low() - s.margin[1] - s.margin[3];
            }
            need = Math.min(need, right - left);
            double start = nextTop();
            double from = start;
            double[] free;
            while (true) {
                free = band(from, Double.POSITIVE_INFINITY);
                if (need <= free[1] - free[0] + NEAR || (free[0] == left && free[1] == right)) {
                    break;
                }
                double low = belowNext(from);
                if (low >= from) {
                    break;
                }
                from = low;
            }
            if (from < start) {
                pending = y - lead - from;
            }
            left = free[0];
            right = free[1];
        }

        /** The narrowest and the widest that an element's content makes it, with its margins. */
        Widths natural(Node node, Style s) {
            Widths found = widths.get(node);
            if (found != null) {
                return found;
            }
            boolean before = sizing;
            sizing = true;
            double low = 0.0;
            double high = 0.0;
            List<Item> items = new ArrayList<>();
            if (s.display.equals("table") || node.tag.equals("table")) {
                Widths w = naturalTable(node, s);
                low = w.low();
                high = w.high();
            } else if (s.flex && !node.tag.equals("img") && !node.tag.equals("hr")) {
                Widths w = naturalFlex(node, s);
                low = w.low();
                high = w.high();
            } else if (node.tag.equals("img")) {
                inline(node, s, null, items);
                Widths w = naturalRun(items, s);
                low = w.low();
                high = w.high();
            } else {
                for (Object kid : node.kids) {
                    if (kid instanceof String text) {
                        items.add(new Item(Item.TEXT, text, s, null, null));
                        continue;
                    }
                    Node k = (Node) kid;
                    Style ks = style(k, s, node.tag);
                    if (ks.display.equals("none")) {
                        continue;
                    }
                    if (!ks.floats.equals("none") && !k.tag.equals("br")) {
                        items.add(new Item(Item.FLOAT, new Box(k, ks, null, 0, 0, ks.clear)));
                    } else if (ks.display.equals("block") || ks.display.equals("list-item")
                            || ks.display.equals("table")) {
                        Widths a = naturalRun(items, s);
                        items = new ArrayList<>();
                        Widths b = natural(k, ks);
                        if (ks.width != null && !k.tag.equals("img") && !k.tag.equals("table")) {
                            b = new Widths(outer(ks, ks.width), outer(ks, ks.width));
                        }
                        low = Math.max(low, Math.max(a.low(), b.low()));
                        high = Math.max(high, Math.max(a.high(), b.high()));
                    } else {
                        inline(k, ks, null, items);
                    }
                }
                Widths a = naturalRun(items, s);
                low = Math.max(low, a.low());
                high = Math.max(high, a.high());
            }
            sizing = before;
            double inner = s.edges[1] + s.edges[3];
            if (s.width != null && (!s.floats.equals("none") || node.tag.equals("table")) && !node.tag.equals("img")) {
                low = s.borderBox ? Math.max(0.0, s.width - inner) : s.width;
                high = low;
            }
            double outer = inner + s.margin[1] + s.margin[3];
            found = new Widths(low + outer, high + outer);
            widths.put(node, found);
            return found;
        }

        /** As {@link #natural}, for a run of inline content. */
        Widths naturalRun(List<Item> items, Style s) {
            double low = 0.0;
            double high = 0.0;
            if (items.isEmpty()) {
                return new Widths(low, high);
            }
            double line = 0.0;
            double beside = 0.0;
            for (Object object : atoms(items, s, new ArrayList<>())) {
                if (object instanceof Style) {
                    line = 0.0;
                    continue;
                }
                Atom atom = (Atom) object;
                for (Box box : atom.floats()) {
                    Widths w = natural(box.node(), box.style());
                    low = Math.max(low, w.low());
                    beside += w.high() + SLACK;
                }
                if (atom.space() != null && line > 0) {
                    line += partWidth(atom.space());
                }
                line += atom.width();
                low = Math.max(low, atom.width());
                high = Math.max(high, line);
            }
            return new Widths(low, high + beside);
        }

        /** A float with its width, and the height it will take. */
        Box box(Node node, Style s, String link) {
            if (sizing) {
                return new Box(node, s, link, 0, 0, s.clear);
            }
            double room = right - left;
            Sized sized = sized(node, s, link, room);
            double w;
            if (sized.width() == null) {
                Widths natural = natural(node, sized.style());
                w = Math.min(Math.max(natural.low(), room), natural.high() + SLACK);
            } else {
                w = sized.width();
            }
            w = Math.max(1.0, Math.min(w, room));
            return new Box(node, sized.style(), link, w, heightOf(node, sized.style(), link, w), s.clear);
        }

        /** A style for a box in {@code room}, and the width the element says it has. */
        Sized sized(Node node, Style of, String link, double room) {
            double inner = of.edges[1] + of.edges[3];
            double margins = of.margin[1] + of.margin[3];
            Double width = of.width;
            if (width == null && of.widthPct != null && of.widthPct > 0) {
                width = room * of.widthPct / 100;
            }
            Style s = of.copy();
            s.breakBefore = false;
            s.breakAfter = false;
            s.clear = "none";
            if (width != null && s.borderBox) {
                width = Math.max(1.0, width - inner);
            }
            s.borderBox = false; // from now on
            s.width = width;
            s.widthPct = null;
            if (node.tag.equals("img")) {
                List<Item> image = new ArrayList<>();
                double before = right;
                right = left + Math.max(1.0, room - inner - margins);
                image(node, s, link, image);
                right = before;
                if (!image.isEmpty() && image.get(0).kind() == Item.IMAGE) {
                    width = image.get(0).part().width;
                    s.lhAbs = 0.0; // nothing but the image
                } else {
                    width = null;
                }
            }
            return new Sized(s, width == null ? null : Double.valueOf(width + (inner + margins)));
        }

        /** How high an element is as a box of a width. */
        double heightOf(Node node, Style s, String link, double width) {
            Map<Double, Double> known = heights.computeIfAbsent(node, n -> new HashMap<>());
            Double height = known.get(width);
            if (height == null) {
                Layout trial = new Layout(this);
                height = trial.top
                        - trial.drawBox(new Box(node, s, link, width, 0, "none"), left, trial.top, 0.0, false);
                known.put(width, height);
            }
            return height;
        }

        /** The address that the content of {@code node} links to, if the element itself is in {@code link}. */
        static String linkOf(Node node, String link) {
            return node.tag.equals("a") && node.attrs.containsKey("href") ? strip(node.attrs.get("href")) : link;
        }

        /**
         * Draw a box with its top left corner at (x, from), margins included; returns its bottom. It is at
         * least {@code height} high. With {@code marked}, the marker of the list item it is in goes with its
         * first line.
         */
        double drawBox(Box box, double x, double from, double height, boolean marked) {
            double savedLeft = left;
            double savedRight = right;
            double savedBottom = bottom;
            double savedY = y;
            double savedPending = pending;
            boolean savedBreak = forceBreak;
            List<HtmlFrame> savedFrames = frames;
            List<HtmlFrame> savedWaiting = waiting;
            double savedLead = lead;
            Marker savedMarker = marker;
            Structure.Element savedElement = element;
            String savedHref = linkHref;
            Structure.Element savedLink = linkElement;
            List<Beside> savedFloats = floats;
            List<byte[]> savedOver = over;
            double savedOverBottom = overBottom;
            String savedWithin = within;
            boolean savedFixed = fixed;
            ContentBuilder content = page.replaceContent(new ContentBuilder());
            left = x;
            right = x + box.width();
            bottom = -1e9;
            y = from;
            pending = 0.0;
            forceBreak = false;
            frames = new ArrayList<>();
            waiting = new ArrayList<>();
            lead = 0.0;
            marker = marked ? marker : null;
            element = null;
            linkHref = null;
            linkElement = null;
            floats = new ArrayList<>();
            over = new ArrayList<>();
            overBottom = from;
            Node node = box.node();
            within = linkOf(node, box.link());
            fill = height;
            fixed = true;
            depth++;
            nested++;
            Style s = box.style();
            boolean contain = s.contain;
            s.contain = true;
            block(node, s, true);
            s.contain = contain;
            advance(pending);
            flush(page);
            depth--;
            nested--;
            double end = y;
            byte[] data = page.replaceContent(content).getData();
            left = savedLeft;
            right = savedRight;
            bottom = savedBottom;
            y = savedY;
            pending = savedPending;
            forceBreak = savedBreak;
            frames = savedFrames;
            waiting = savedWaiting;
            lead = savedLead;
            marker = marked ? null : savedMarker;
            element = savedElement;
            linkHref = savedHref;
            linkElement = savedLink;
            floats = savedFloats;
            over = savedOver;
            overBottom = over.isEmpty() ? end : Math.min(savedOverBottom, end);
            within = savedWithin;
            fixed = savedFixed;
            over.add(data);
            pageUsed = true;
            forget();
            return end;
        }

        void forget() {
            if (depth == 0 && hold == 0) {
                styles.clear();
                widths.clear();
                heights.clear();
                items.clear();
            }
        }

        /** Lay out a float that is higher than a page: as a block of its width. */
        void tall(Box box) {
            clear(box.clear());
            double savedLeft = left;
            double savedRight = right;
            if (box.style().floats.equals("left")) {
                right = left + box.width();
            } else {
                left = right - box.width();
            }
            nested++;
            hold++; // the floats in it have been measured with it
            block(box.node(), box.style(), false);
            hold--;
            nested--;
            forget();
            left = savedLeft;
            right = savedRight;
        }

        /** Draw a float at the first place that has room for it. */
        void putFloat(Box box) {
            beside();
            if (forceBreak) {
                fit(0);
            }
            double from = nextTop();
            for (Beside f : floats) { // not above an earlier one
                from = Math.min(from, f.top());
            }
            from = below(box.clear(), from);
            if (floats.size() >= MAX_BESIDE) {
                from = below("both", from);
            }
            double l;
            double r;
            while (true) {
                double[] free = band(from, 0.0);
                l = free[0];
                r = free[1];
                if (box.width() <= r - l + NEAR || (l == left && r == right)) {
                    break;
                }
                from = belowNext(from);
            }
            if (!fixed && from - box.height() < bottom - NEAR) {
                if (pageUsed) {
                    newPage();
                }
                leave(box.height());
                from = y;
                l = left;
                r = right;
            }
            boolean atLeft = box.style().floats.equals("left");
            double end = drawBox(box, atLeft ? l : r - box.width(), from, 0.0, false);
            if (from - end > NEAR) {
                floats.add(new Beside(atLeft, atLeft ? l + box.width() : r - box.width(), from, end));
            }
        }

        /** Lay out inline content line by line, beside floats and with floats in it. */
        void wrapped(List<Object> atoms, Style s, String tag) {
            int last = -1;
            for (int i = 0; i < atoms.size(); i++) {
                if (atoms.get(i) instanceof Atom atom && !atom.floats().isEmpty()) {
                    last = i;
                }
            }
            double[] metrics = metrics(s);
            double least = metrics[0] + metrics[1];
            double height = least;
            int tries = 0;
            int i = 0;
            List<Box> later = new ArrayList<>(); // floats that go below the line
            while (i < atoms.size()) {
                if (i > last && !beside()) {
                    for (Line line : lines(atoms.subList(i, atoms.size()), right - left)) {
                        place(line, s, tag);
                    }
                    return;
                }
                fit(height);
                double from = nextTop();
                double[] free = band(from, height);
                Line line = new Line();
                Atom rest = null; // what is left of a word that is too long for the line
                Style ended = null;
                boolean stuck = false;
                int j = i;
                while (j < atoms.size()) {
                    if (atoms.get(j) instanceof Style style) {
                        ended = style;
                        j++;
                        break;
                    }
                    Atom atom = (Atom) atoms.get(j);
                    List<Box> own = new ArrayList<>(atom.floats());
                    atom.floats().clear();
                    for (Box box : own) {
                        if (!later.isEmpty()
                                || (!line.parts.isEmpty() && line.width + box.width() > free[1] - free[0])) {
                            later.add(box);
                        } else {
                            putFloat(box);
                            from = nextTop();
                            free = band(from, height);
                        }
                    }
                    double room = free[1] - free[0];
                    Part sp = null;
                    if (atom.space() != null && !line.parts.isEmpty()) {
                        sp = atom.space();
                        sp.width = partWidth(sp);
                    }
                    if (!line.parts.isEmpty() && line.width + (sp != null ? sp.width : 0.0) + atom.width() > room) {
                        line.full = true;
                        break;
                    }
                    if (line.parts.isEmpty() && atom.width() > room) {
                        if (free[0] > left || free[1] < right) {
                            stuck = true;
                            break;
                        }
                        line.parts = new ArrayList<>();
                        List<Part> others = splitFirst(atom.parts(), room, line.parts);
                        line.width = sum(line.parts);
                        line.anchors.addAll(atom.anchors());
                        if (!others.isEmpty()) {
                            line.full = true;
                            rest = new Atom(null, others, List.of(), sum(others), new ArrayList<>());
                            break;
                        }
                        j++;
                        continue;
                    }
                    line.anchors.addAll(atom.anchors());
                    if (sp != null) {
                        line.parts.add(sp);
                        line.width += sp.width;
                    }
                    line.parts.addAll(atom.parts());
                    line.width += atom.width();
                    j++;
                }
                if (stuck) { // no room for the first word beside the floats
                    pending = y - lead - belowNext(from);
                    height = least;
                    continue;
                }
                if (!line.parts.isEmpty() || ended != null) {
                    double[] extent = extent(line, s);
                    double real = extent[0] + extent[1];
                    if (real > height + NEAR && tries < 8) {
                        boolean crowded = pageUsed && !fixed && from - real < bottom;
                        double[] now = band(from, real);
                        if (crowded || now[0] != free[0] || now[1] != free[1]) {
                            height = real;
                            tries++;
                            continue;
                        }
                    }
                    double savedLeft = left;
                    double savedRight = right;
                    if (marker != null) {
                        marker = new Marker(marker.text(), marker.style(),
                                marker.edge() + (marker.style().rtl ? free[1] - right : free[0] - left));
                    }
                    left = free[0];
                    right = free[1];
                    place(line, s, tag);
                    left = savedLeft;
                    right = savedRight;
                } else {
                    pendingAnchors.addAll(line.anchors);
                }
                i = j;
                if (rest != null) {
                    atoms.set(i, rest);
                    if (i == last) { // its floats have been drawn
                        last--;
                    }
                }
                height = least;
                tries = 0;
                for (Box box : later) {
                    putFloat(box);
                }
                later = new ArrayList<>();
                if (ended != null && clear(ended.clear)) {
                    leave(0.0);
                }
            }
        }

        /** Adds the first piece of {@link #splitWord} to {@code piece}, and returns what is left. */
        List<Part> splitFirst(List<Part> parts, double available, List<Part> piece) {
            double used = 0.0;
            for (int n = 0; n < parts.size(); n++) {
                Part part = parts.get(n);
                if (part.image != null) {
                    if (!piece.isEmpty() && used + part.width > available) {
                        return parts.subList(n, parts.size());
                    }
                    piece.add(part);
                    used += part.width;
                    continue;
                }
                Part first;
                Part second;
                if (part.segment != null) {
                    double size = part.style.size;
                    Paragraph paragraph = part.segment.paragraph(font(part.style));
                    double limit = (available - used) * 1000 / size;
                    List<Integer> cuts = cuts(part, paragraph);
                    Paragraph.Reach reached = paragraph.longest(part.start, cuts, 0, limit);
                    if (reached.line().width > limit && !piece.isEmpty()) {
                        return parts.subList(n, parts.size());
                    }
                    double width = reached.line().width * size / 1000;
                    int cut = cuts.get(reached.index());
                    if (cut == part.end) {
                        piece.add(part);
                        part.width = width;
                        used += width;
                        continue;
                    }
                    first = part.slice(part.start, cut);
                    second = part.slice(cut, part.end);
                    first.width = width;
                    second.width = Math.max(0.0, part.width - width); // near enough: the line it starts measures it
                } else {
                    double taken = 0.0;
                    int i = 0;
                    while (i < part.text.length()) {
                        String ch = chars(part.text.codePointAt(i));
                        double w = width(part.style, ch);
                        if ((!piece.isEmpty() || i > 0) && used + taken + w > available) {
                            break;
                        }
                        taken += w;
                        i += ch.length();
                    }
                    if (i == part.text.length()) {
                        piece.add(part);
                        used += taken;
                        continue;
                    }
                    if (i == 0) {
                        return parts.subList(n, parts.size());
                    }
                    first = new Part(part.style, part.link, part.text.substring(0, i), taken);
                    second = new Part(part.style, part.link, part.text.substring(i), Math.max(0.0, part.width - taken));
                }
                piece.add(first);
                List<Part> others = new ArrayList<>();
                others.add(second);
                others.addAll(parts.subList(n + 1, parts.size()));
                return others;
            }
            return List.of();
        }

        // -- flex containers

        /** What a flex container lays out: its elements, and the text between them, in their order. */
        List<Child> flexItems(Node node, Style s) {
            List<Child> found = items.get(node);
            if (found != null) {
                return found;
            }
            found = new ArrayList<>();
            List<String> text = new ArrayList<>();
            for (Object kid : node.kids) {
                if (kid instanceof String words) {
                    text.add(words);
                    continue;
                }
                Node k = (Node) kid;
                Style ks = style(k, s, node.tag);
                if (ks.display.equals("none") || k.tag.equals("br")) {
                    continue;
                }
                endText(node, s, text, found);
                if (!ks.floats.equals("none") || !ks.clear.equals("none")) {
                    ks = ks.copy();
                    ks.floats = "none";
                    ks.clear = "none";
                }
                found.add(new Child(k, ks));
            }
            endText(node, s, text, found);
            found.sort(java.util.Comparator.comparingInt(c -> c.style().order));
            items.put(node, found);
            return found;
        }

        /** Makes an item of the text collected, if there is any. */
        private void endText(Node node, Style s, List<String> text, List<Child> found) {
            if (!strip(String.join("", text)).isEmpty()) {
                Node made = new Node(node.tag.startsWith("#") ? node.tag : "#" + node.tag, Map.of());
                made.kids.addAll(text);
                Style style = s.child();
                style.display = "block";
                found.add(new Child(made, style));
            }
            text.clear();
        }

        Widths naturalFlex(Node node, Style s) {
            double low = 0.0;
            double high = 0.0;
            boolean row = s.direction.startsWith("row");
            boolean first = true;
            for (Child child : flexItems(node, s)) {
                Widths w = natural(child.node(), child.style());
                double a = w.low();
                double b = w.high();
                if (child.style().width != null && !child.node().tag.equals("img") && !child.node().tag.equals("table")) {
                    b = outer(child.style(), child.style().width);
                    a = Math.min(a, b);
                }
                a += SLACK;
                b += SLACK;
                if (!row) {
                    low = Math.max(low, a);
                    high = Math.max(high, b);
                    continue;
                }
                double gap = first ? 0.0 : s.columnGap;
                first = false;
                high += b + gap;
                low = s.wrap.equals("nowrap") ? low + a + gap : Math.max(low, a);
            }
            return new Widths(low, high);
        }

        /** The width with its margins of an element that has {@code width} in its style. */
        static double outer(Style s, double width) {
            return across(s, width) + (s.margin[1] + s.margin[3]);
        }

        /** As {@link #outer}, without the margins. */
        static double across(Style s, double width) {
            double inner = s.edges[1] + s.edges[3];
            return s.borderBox ? Math.max(width, inner) : width + inner;
        }

        /** Lay out the children of a flex container. */
        void flex(Node node, Style s) {
            hold++;
            List<Child> found = flexItems(node, s);
            double room = right - left;
            if (s.direction.startsWith("column")) {
                boolean backwards = s.direction.equals("column-reverse");
                for (int i = 0; i < found.size(); i++) {
                    if (i > 0) {
                        settle();
                        pending = Math.max(pending, s.rowGap);
                    }
                    flexBlock(found.get(backwards ? found.size() - 1 - i : i), s, room);
                }
            } else {
                List<List<FlexItem>> rows = new ArrayList<>();
                double used = 0.0;
                for (Child child : found) {
                    FlexItem item = flexItem(child, room);
                    // What cannot shrink enough goes to the next line, even if the container does not wrap: it
                    // would be off the page.
                    double size = s.wrap.equals("nowrap") && item.shrink > 0 ? item.least : item.width;
                    if (rows.isEmpty() || used + s.columnGap + size > room + NEAR) {
                        rows.add(new ArrayList<>());
                        used = size;
                    } else {
                        used += s.columnGap + size;
                    }
                    rows.get(rows.size() - 1).add(item);
                }
                boolean backwards = s.wrap.equals("wrap-reverse");
                for (int i = 0; i < rows.size(); i++) {
                    if (i > 0) {
                        settle();
                        pending = Math.max(pending, s.rowGap);
                    }
                    flexLine(rows.get(backwards ? rows.size() - 1 - i : i), s, room);
                }
            }
            hold--;
            forget();
        }

        FlexItem flexItem(Child child, double room) {
            Style ks = child.style();
            FlexItem item = new FlexItem(child);
            Sized sized = sized(child.node(), ks, within, room);
            item.style = sized.style();
            Double given = sized.width();
            Widths natural = natural(child.node(), ks);
            double low = child.node().tag.equals("img") && given != null ? given : natural.low();
            item.inner = ks.edges[1] + ks.edges[3] + ks.margin[1] + ks.margin[3];
            item.base = given == null ? natural.high() + SLACK : given;
            if (ks.basis != null) {
                item.base = outer(ks, ks.basis);
            } else if (ks.basisPct != null) {
                item.base = outer(ks, room * ks.basisPct / 100);
            }
            item.least = given == null ? low + SLACK : Math.min(low + SLACK, given);
            limit(item, ks, room);
            item.width = Math.min(Math.max(item.base, item.least), item.most);
            return item;
        }

        /** Apply {@code min-width} and {@code max-width}. Nothing is wider than the container. */
        void limit(FlexItem item, Style ks, double room) {
            if (ks.minWidth != null) {
                item.least = outer(ks, ks.minWidth);
            }
            item.least = Math.max(1.0, Math.min(item.least, room));
            item.most = ks.maxWidth == null ? room : Math.max(item.least, Math.min(outer(ks, ks.maxWidth), room));
            if (!item.node.tag.equals("img")) {
                item.style.width = null; // it is as wide as its box
            }
        }

        /** Let the items of a line grow or shrink into {@code space} (9.7 of CSS Flexible Box Layout). */
        static void share(List<FlexItem> line, double space) {
            double total = 0.0;
            for (FlexItem item : line) {
                total += item.width;
            }
            boolean growing = total < space;
            for (FlexItem item : line) {
                double factor = growing ? item.grow : item.shrink;
                item.frozen = factor == 0 || (growing ? item.base > item.width : item.base < item.width);
            }
            double first = 0.0;
            for (int round = 0; round < 50; round++) {
                double free = space;
                double factors = 0.0;
                double weights = 0.0;
                for (FlexItem item : line) {
                    free -= item.frozen ? item.width : item.base;
                    if (!item.frozen) {
                        factors += growing ? item.grow : item.shrink;
                        weights += item.weight(growing);
                    }
                }
                if (round == 0) {
                    first = free;
                }
                if (factors == 0) {
                    break;
                }
                if (growing && factors < 1 && first * factors < free) {
                    free = first * factors;
                }
                double change = 0.0;
                for (FlexItem item : line) {
                    item.wanted = item.width;
                    if (!item.frozen) {
                        item.wanted = item.base + (weights > 0 ? free * item.weight(growing) / weights : 0.0);
                        item.width = Math.min(Math.max(item.wanted, item.least), item.most);
                        change += item.width - item.wanted;
                    }
                }
                if (change == 0) {
                    break;
                }
                for (FlexItem item : line) {
                    if (change > 0 ? item.width > item.wanted : item.width < item.wanted) {
                        item.frozen = true;
                    }
                }
            }
        }

        /** Lay out a row of a flex container. */
        void flexLine(List<FlexItem> line, Style s, double room) {
            int count = line.size();
            double gaps = s.columnGap * (count - 1);
            share(line, room - gaps);
            double free = room - gaps;
            int autos = 0;
            for (FlexItem item : line) {
                free -= item.width;
                autos += (item.autoLeft ? 1 : 0) + (item.autoRight ? 1 : 0);
            }
            free = Math.max(0.0, free);
            boolean backwards = s.direction.equals("row-reverse");
            boolean flipped = s.rtl != backwards; // the first one is at the right
            double start = 0.0;
            double between = 0.0;
            if (autos == 0) { // if not, they take what is left
                switch (s.justify) {
                    case "center" -> start = free / 2;
                    case "space-between" -> between = count > 1 ? free / (count - 1) : 0.0;
                    case "space-around" -> {
                        between = free / count;
                        start = between / 2;
                    }
                    case "space-evenly" -> {
                        between = free / (count + 1);
                        start = between;
                    }
                    case "flex-end" -> start = free;
                    case "start" -> start = backwards ? free : 0.0;
                    case "end" -> start = backwards ? 0.0 : free;
                    case "left" -> start = flipped ? free : 0.0;
                    case "right" -> start = flipped ? 0.0 : free;
                    default -> {
                    }
                }
            }
            double height = 0.0;
            List<Box> boxes = new ArrayList<>();
            double[] xs = new double[count];
            for (int i = 0; i < count; i++) {
                FlexItem item = line.get(i);
                double itemHeight = heightOf(item.node, item.style, within, item.width);
                height = Math.max(height, itemHeight);
                boxes.add(new Box(item.node, item.style, within, item.width, itemHeight, "none"));
                if (flipped ? item.autoRight : item.autoLeft) {
                    start += free / autos;
                }
                xs[i] = flipped ? right - start - item.width : left + start;
                start += item.width + s.columnGap + between;
                if (flipped ? item.autoLeft : item.autoRight) {
                    start += free / autos;
                }
            }
            if (height <= tallest) {
                fit(height);
                if (!pageUsed && !fixed) {
                    leave(height); // margins that are too high give way
                }
            }
            if (!fixed && (height > tallest || nextTop() - height < bottom - NEAR)) {
                columns(boxes, xs);
                return;
            }
            ensure(height);
            double from = y;
            List<byte[]> savedOver = over;
            double savedOverBottom = overBottom;
            over = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                FlexItem item = line.get(i);
                Box box = boxes.get(i);
                String align = item.align.equals("auto") ? s.alignItems : item.align;
                double low = align.equals("end") ? height - box.height()
                        : align.equals("center") ? (height - box.height()) / 2 : 0.0;
                boolean stretched = align.equals("stretch") && !item.node.tag.equals("img");
                drawBox(box, xs[i], from - low, stretched ? height : 0.0, i == 0);
            }
            List<byte[]> drawn = over;
            over = new ArrayList<>();
            advance(height);
            over = drawn;
            flush(page);
            over = savedOver;
            overBottom = savedOverBottom;
        }

        /** Lay out boxes next to each other that are too high for a page: each goes on on the next pages. */
        void columns(List<Box> boxes, double[] xs) {
            fit(0);
            leave(someLines(boxes.get(0).style()));
            Page firstPage = page;
            int first = at;
            double from = y;
            boolean used = pageUsed;
            Map<Integer, ContentBuilder> captured = new HashMap<>();
            captures.add(captured);
            capture(page);
            double savedLeft = left;
            double savedRight = right;
            List<HtmlFrame> savedFrames = frames;
            Structure.Element savedElement = element;
            String savedHref = linkHref;
            Structure.Element savedLink = linkElement;
            List<Beside> savedFloats = floats;
            List<byte[]> savedOver = over;
            double savedOverBottom = overBottom;
            String savedWithin = within;
            int last = at;
            double low = from;
            for (int i = 0; i < boxes.size(); i++) {
                Box box = boxes.get(i);
                page = firstPage;
                at = first;
                y = from;
                pageUsed = used;
                pending = 0.0;
                forceBreak = false;
                left = xs[i];
                right = xs[i] + box.width();
                frames = new ArrayList<>();
                element = null;
                linkHref = null;
                linkElement = null;
                floats = new ArrayList<>();
                over = new ArrayList<>();
                within = linkOf(box.node(), box.link());
                if (i > 0) {
                    marker = null;
                }
                boolean contain = box.style().contain;
                box.style().contain = true;
                nested++;
                block(box.node(), box.style(), true);
                nested--;
                box.style().contain = contain;
                down(pending);
                flush(page);
                if (at > last || (at == last && y < low)) {
                    last = at;
                    low = y;
                }
            }
            left = savedLeft;
            right = savedRight;
            frames = savedFrames;
            element = savedElement;
            linkHref = savedHref;
            linkElement = savedLink;
            floats = savedFloats;
            over = savedOver;
            overBottom = savedOverBottom;
            within = savedWithin;
            marker = null;
            captures.remove(captures.size() - 1);
            for (int i = first; i <= last; i++) {
                Page on = pages.get(i);
                byte[] drawn = on.replaceContent(captured.get(i)).getData();
                if (i > first) {
                    resumeFrames(on);
                }
                if (drawn.length > 0) {
                    on.getContent().raw(drawn);
                }
                if (i < last) {
                    breakFrames();
                }
            }
            if (last != first) {
                flush(firstPage);
                floats = new ArrayList<>();
            }
            page = pages.get(last);
            at = last;
            y = low;
            pending = 0.0;
            forceBreak = false;
            pageUsed = true;
        }

        /** Lay out what is in a flex container that is a column. */
        void flexBlock(Child child, Style s, double room) {
            Style ks = child.style();
            Node node = child.node();
            FlexItem item = new FlexItem(child);
            Sized sized = sized(node, ks, within, room);
            item.style = sized.style();
            item.style.breakBefore = ks.breakBefore;
            item.style.breakAfter = ks.breakAfter;
            String align = item.align.equals("auto") ? s.alignItems : item.align;
            limit(item, ks, room);
            boolean autos = item.autoLeft || item.autoRight;
            double width = room;
            if (sized.width() != null) {
                width = sized.width();
            } else if (!align.equals("stretch") || autos) {
                Widths natural = natural(node, ks);
                width = Math.min(Math.max(natural.low(), room), natural.high() + SLACK);
            }
            width = Math.max(1.0, Math.min(Math.min(width, item.most), room));
            if (ks.minWidth != null) {
                width = Math.max(width, item.least);
            }
            double free = room - width;
            double start = align.equals("end") ? free : align.equals("center") ? free / 2 : 0.0;
            if (s.rtl) {
                start = free - start;
            }
            if (autos) {
                start = !item.autoLeft ? 0.0 : !item.autoRight ? free : free / 2;
            }
            double savedLeft = left;
            double savedRight = right;
            String savedWithin = within;
            left += start;
            right = left + width;
            within = linkOf(node, within);
            item.style.contain = true;
            nested++;
            block(node, item.style, true);
            nested--;
            left = savedLeft;
            right = savedRight;
            within = savedWithin;
        }

        // -- lists and tables

        void listItem(Node node, Style s) {
            String text = "";
            if (!lists.isEmpty()) {
                ListState entry = lists.get(lists.size() - 1);
                if (node.attrs.containsKey("value") && entry.ordered) {
                    entry.counter = integer(node.attrs.get("value"), entry.counter);
                }
                int unordered = 0;
                for (ListState l : lists) {
                    unordered += l.ordered ? 0 : 1;
                }
                String kind = s.listStyle != null ? s.listStyle
                        : entry.ordered ? "decimal" : new String[] {"disc", "circle", "square"}[(unordered - 1) % 3];
                text = marker(kind, entry.counter, font(s));
                entry.counter++;
            } else if (s.listStyle != null && !s.listStyle.equals("none")) {
                text = marker(s.listStyle, 1, font(s));
            }
            marker = text.isEmpty() ? null : new Marker(text, s,
                    s.rtl ? right + s.size / 2 : left - s.size / 2);
            flow(node, s, "LBody");
            marker = null;
        }

        /** A row, and those of its part of the table: {@code thead}, {@code tbody} or {@code tfoot}. */
        record RowEntry(Node row, Style style, List<Integer> group, int index) {

            /** How many rows a cell of the row spans: as it says, but not past the group; 0 is up to its end. */
            int span(Node cell) {
                int left = group.get(0) - index;
                int span = integer(cell.attrs.getOrDefault("rowspan", ""), 1);
                return span == 0 ? left : Math.min(Math.max(span, 1), left);
            }
        }

        private Node caption;
        private Style captionStyle;

        private void rows(Node parent, Style ps, List<RowEntry> into, List<RowEntry> header, List<RowEntry> body,
                List<RowEntry> foot) {
            // The number of rows of this part of the table, which cells do not reach out of.
            List<Integer> group = new ArrayList<>(List.of(0));
            for (Object kid : parent.kids) {
                if (!(kid instanceof Node k)) {
                    continue;
                }
                Style ks = style(k, ps, parent.tag);
                if (ks.display.equals("none")) {
                    continue;
                }
                switch (k.tag) {
                    case "tr" -> {
                        (into != null ? into : body).add(new RowEntry(k, ks, group, group.get(0)));
                        group.set(0, group.get(0) + 1);
                    }
                    case "thead" -> rows(k, ks, header, header, body, foot);
                    case "tfoot" -> rows(k, ks, foot, header, body, foot);
                    case "tbody" -> rows(k, ks, body, header, body, foot);
                    case "caption" -> {
                        if (caption == null) {
                            caption = k;
                            captionStyle = ks;
                        }
                    }
                    default -> {
                    }
                }
                if (k.tag.equals("thead") || k.tag.equals("tbody") || k.tag.equals("tfoot")) {
                    group = new ArrayList<>(List.of(0));
                }
            }
        }

        /** The cells of a row, with the columns known then and how many of them are free. */
        record BuiltRow(List<Cell> cells, Color background, boolean header, int known, int free) {
        }

        /** The rows of a table, laid out in {@code columns} columns, and its caption. */
        record TableCells(Node caption, Style captionStyle, int columns, List<BuiltRow> built) {
        }

        private TableCells tableCells(Node node, Style s) {
            List<RowEntry> header = new ArrayList<>();
            List<RowEntry> body = new ArrayList<>();
            List<RowEntry> foot = new ArrayList<>();
            caption = null;
            captionStyle = null;
            rows(node, s, null, header, body, foot);
            Node tableCaption = caption;
            Style tableCaptionStyle = captionStyle;
            if (header.isEmpty()) { // leading rows of th cells only are header rows, with all their cells reach into
                int count = 0;
                int reach = 0;
                for (int i = 0; i < body.size() && allTh(body.get(i).row()); i++) {
                    for (Object kid : body.get(i).row().kids) {
                        if (kid instanceof Node k) {
                            reach = Math.max(reach, i + body.get(i).span(k));
                        }
                    }
                    if (reach <= i + 1) {
                        count = i + 1;
                    }
                }
                header = new ArrayList<>(body.subList(0, count));
                body = new ArrayList<>(body.subList(count, body.size()));
            }
            if (body.isEmpty() && foot.isEmpty()) { // nothing to repeat headers above
                body = header;
                header = new ArrayList<>();
            }
            List<RowEntry> all = new ArrayList<>(header);
            all.addAll(body);
            all.addAll(foot);
            List<BuiltRow> built = new ArrayList<>();
            List<Integer> covers = new ArrayList<>(); // for each column, the row after the last a cell covers it in
            for (int r = 0; r < all.size(); r++) {
                RowEntry entry = all.get(r);
                List<Cell> cells = new ArrayList<>();
                int column = 0;
                for (Object kid : entry.row().kids) {
                    if (!(kid instanceof Node k) || !(k.tag.equals("td") || k.tag.equals("th"))) {
                        continue;
                    }
                    Style cs = style(k, entry.style(), "tr");
                    if (cs.display.equals("none")) {
                        continue;
                    }
                    Font font = font(cs);
                    int span = Math.min(Math.max(integer(k.attrs.getOrDefault("colspan", ""), 1), 1), 1000);
                    while (column < covers.size() && covers.get(column) > r) {
                        column++;
                    }
                    for (int i = 1; i < span; i++) { // it ends where a cell of a row above begins
                        if (column + i < covers.size() && covers.get(column + i) > r) {
                            span = i;
                        }
                    }
                    int height = entry.span(k);
                    int grown = column + span - covers.size();
                    if (grown > 1) { // more columns than cells
                        work.add(50L * (grown - 1));
                    }
                    for (int i = column; i < column + span; i++) {
                        if (i < covers.size()) {
                            covers.set(i, r + height);
                        } else {
                            covers.add(r + height);
                        }
                    }
                    column += span;
                    cells.add(new Cell(clean(font, cellText(k))).colspan(span).rowspan(height).font(font).size(cs.size)
                            .color(cs.color != null ? cs.color : BLACK).background(cs.background)
                            .align(align(cs.side())));
                    cells.get(cells.size() - 1).base = cs.bidi.equals("plaintext") ? -1 : cs.rtl ? 1 : 0;
                }
                work.add(2L * covers.size() - 200L * cells.size());
                int free = 0;
                for (int end : covers) {
                    free += end <= r ? 1 : 0;
                }
                built.add(new BuiltRow(cells, entry.style().background, r < header.size(), covers.size(), free));
            }
            return new TableCells(tableCaption, tableCaptionStyle, covers.size(), built);
        }

        private double tablePadding(Node node, Style s) {
            Double padding = node.attrs.containsKey("cellpadding")
                    ? length(node.attrs.get("cellpadding"), s.size, base) : null;
            return padding == null || padding < 0 ? 3.0 : padding;
        }

        /** The narrowest and the widest that the text of its cells makes a table; its columns are equal. */
        private Widths naturalTable(Node node, Style s) {
            TableCells found = tableCells(node, s);
            double low = 0.0;
            double high = 0.0;
            for (BuiltRow row : found.built()) {
                for (Cell cell : row.cells()) {
                    double a = 0.0;
                    double b = 0.0;
                    for (String text : cell.text.split("\n", -1)) {
                        b = Math.max(b, cell.font.line(text).width * cell.size / 1000);
                        for (String word : text.split(" ", -1)) {
                            a = Math.max(a, cell.font.line(word).width * cell.size / 1000);
                        }
                    }
                    low = Math.max(low, a / cell.colspan);
                    high = Math.max(high, b / cell.colspan);
                }
            }
            double extra = 2 * tablePadding(node, s) + SLACK;
            return new Widths((low + extra) * found.columns(), (high + extra) * found.columns());
        }

        void table(Node node, Style s) {
            TableCells found = tableCells(node, s);
            int columns = found.columns();
            if (found.caption() != null) {
                paragraph(new ArrayList<>(List.of(new Item(Item.TEXT, cellText(found.caption()), found.captionStyle(),
                        null, null))), found.captionStyle(), "Caption");
            }
            if (columns == 0) {
                return;
            }
            double available = right - left;
            double width = available;
            if (s.width != null) {
                width = Math.min(s.width, available);
            } else if (s.widthPct != null && s.widthPct > 0) {
                width = Math.min(available * s.widthPct / 100, available);
            }
            Table table = Table.columns(columns).font(font(s)).size(s.size).color(s.color != null ? s.color : BLACK)
                    .padding(Math.min(tablePadding(node, s), width / columns / 4)) // in the narrowest columns
                    .border(s.border ? 0.75 : 0.0, BLACK).headerBackground(null).rtl(s.rtl);
            table.work = work;
            for (BuiltRow row : found.built()) {
                int missing = row.free() + columns - row.known();
                work.add(100L * missing);
                List<Object> cells = new ArrayList<>(row.cells());
                cells.addAll(Collections.nCopies(missing, new Cell("")));
                if (row.header()) {
                    table.addHeaderRow(cells, row.background());
                } else {
                    table.addRow(cells, row.background());
                }
            }
            fit(0);
            leave(someLines(s));
            placed(y);
            TableResult result = doc.addTable(table, s.rtl ? right - width : left, y, width, bottom, page, top,
                    false, this::nextTablePage);
            if (result.page() != page) {
                flush(page);
                floats = new ArrayList<>();
            }
            page = result.page();
            y = result.bottom();
            pageUsed = true;
        }

        // -- inline content

        /** Adds an inline element's content to {@code items}. */
        void inline(Node node, Style s, String link, List<Item> items) {
            if (node.attrs.containsKey("id")) {
                items.add(new Item(Item.ANCHOR, node.attrs.get("id"), null, null, null));
            }
            if (node.tag.equals("a") && node.attrs.containsKey("name")) {
                items.add(new Item(Item.ANCHOR, node.attrs.get("name"), null, null, null));
            }
            if (node.tag.equals("br")) {
                items.add(new Item(Item.BREAK, null, s, null, null));
                return;
            }
            if (node.tag.equals("img")) {
                image(node, s, link, items);
                return;
            }
            if (node.tag.equals("a") && node.attrs.containsKey("href")) {
                link = strip(node.attrs.get("href"));
            }
            String[] controls = s.controls();
            if (!controls[0].isEmpty()) {
                items.add(new Item(Item.OPEN, controls[0], null, null, null));
            }
            for (Object kid : node.kids) {
                if (kid instanceof String text) {
                    items.add(new Item(Item.TEXT, text, s, link, null));
                } else {
                    Node k = (Node) kid;
                    Style ks = style(k, s, node.tag);
                    if (ks.display.equals("none")) {
                        continue;
                    }
                    if (isFloat(k, ks)) {
                        Box box = box(k, ks, link);
                        if (box.height() <= tallest) {
                            items.add(new Item(Item.FLOAT, box));
                            continue;
                        }
                    }
                    inline(k, ks, link, items);
                }
            }
            if (!controls[0].isEmpty()) {
                items.add(new Item(Item.CLOSE, controls[1], null, null, null));
            }
        }

        void image(Node node, Style s, String link, List<Item> items) {
            Image image = load(strip(node.attrs.getOrDefault("src", "")));
            String alt = node.attrs.getOrDefault("alt", "");
            if (image == null) {
                if (!alt.isEmpty()) {
                    items.add(new Item(Item.TEXT, alt, s, link, null));
                }
                return;
            }
            double available = sizing ? Double.POSITIVE_INFINITY : right - left;
            Double width = s.width != null ? s.width
                    : s.widthPct != null && s.widthPct > 0 && !sizing ? Double.valueOf(available * s.widthPct / 100) : null;
            Double height = s.height;
            double w;
            double h;
            if (width == null && height == null) {
                w = image.getWidth() * 0.75;
                h = image.getHeight() * 0.75;
            } else if (width == null) {
                h = height;
                w = h * image.getWidth() / image.getHeight();
            } else if (height == null) {
                w = width;
                h = w * image.getHeight() / image.getWidth();
            } else {
                w = width;
                h = height;
            }
            if (w > available) {
                h = h * available / w;
                w = available;
            }
            if (h > tallest) {
                w = w * tallest / h;
                h = tallest;
            }
            if (w > 0 && h > 0) {
                Part part = new Part(s, link, "", w, image, h, alt);
                part.decorative = node.attrs.containsKey("alt") && strip(alt).isEmpty() && link == null;
                items.add(new Item(Item.IMAGE, null, null, null, part));
            }
        }

        /** The image at {@code src}; one image for each data URI or file, however often it is used. */
        Image load(String src) {
            String key = src;
            Path path = null;
            boolean data = src.length() >= 5 && lower(src.substring(0, 5)).equals("data:");
            if (!data && baseDir != null && !src.isEmpty() && !src.contains("://") && !src.startsWith("/")
                    && !src.startsWith("\\")) {
                try {
                    Path root = baseDir.toRealPath();
                    path = root.resolve(unquote(src)).normalize();
                    try {
                        path = path.toRealPath();
                    } catch (IOException e) {
                        // a file that does not exist: it is not read
                    }
                    key = path.startsWith(root) && !path.equals(root) ? path.toString() : "";
                } catch (IOException | InvalidPathException e) {
                    path = null;
                    key = "";
                }
            }
            if (images.containsKey(key)) {
                return images.get(key);
            }
            byte[] bytes = null;
            if (data) {
                int comma = src.indexOf(',');
                if (comma > 0 && lower(src.substring(5, comma)).endsWith(";base64")) {
                    StringBuilder payload = new StringBuilder(String.join("", split(src.substring(comma + 1))));
                    while (payload.length() % 4 != 0) {
                        payload.append('=');
                    }
                    try {
                        bytes = Base64.getDecoder().decode(payload.toString());
                    } catch (IllegalArgumentException e) {
                        bytes = null;
                    }
                }
            } else if (path != null && !key.isEmpty()) {
                try {
                    bytes = Files.readAllBytes(path);
                } catch (IOException e) {
                    bytes = null;
                }
            }
            Image image = null;
            if (bytes != null) {
                try {
                    image = Image.fromBytes(bytes);
                } catch (IllegalArgumentException | PdfException e) {
                    // not an image, or a kind not supported: the alt text shows
                    image = null;
                }
            }
            images.put(key, image);
            return image;
        }

        /** Lay out a run of inline content as lines. */
        void paragraph(List<Item> items, Style s, String tag) {
            if (items.isEmpty()) {
                return;
            }
            List<String> leftover = new ArrayList<>();
            List<Object> atoms = atoms(items, s, leftover);
            element = null;
            linkElement = null;
            if (beside() || atoms.stream().anyMatch(a -> a instanceof Atom atom && !atom.floats().isEmpty())) {
                wrapped(atoms, s, tag);
            } else {
                for (Line line : lines(atoms, right - left)) {
                    place(line, s, tag);
                }
            }
            element = null;
            linkElement = null;
            pendingAnchors.addAll(leftover);
        }

        private List<Object> atomList;
        private List<Part> parts;
        private Part space;
        private List<String> atomAnchors;
        private List<Box> atomFloats;
        private Segment segment;
        private int segmentStart; // the first atom of the segment
        private List<String> opened; // the controls open now

        private void flush() {
            if (!parts.isEmpty()) {
                for (Part part : parts) {
                    if (part.image == null) {
                        part.text = part.buffer.toString();
                        part.buffer = null;
                    }
                }
                atomList.add(new Atom(space, parts, atomAnchors, 0, atomFloats));
                parts = new ArrayList<>();
                space = null;
                atomAnchors = new ArrayList<>();
                atomFloats = new ArrayList<>();
            }
        }

        /** Floats with no word after them on the line. */
        private void leaveFloats() {
            if (!atomFloats.isEmpty()) {
                atomList.add(new Atom(null, List.of(), List.of(), 0, atomFloats));
                atomFloats = new ArrayList<>();
            }
        }

        private void newSegment(Style block) {
            segment = new Segment(block.rtl, block.bidi.equals("plaintext"));
            for (String controls : opened) {
                segment.add(controls);
            }
            segmentStart = atomList.size();
        }

        /** Measures the words of the segment, now that it is whole. */
        private void endSegment() {
            if (segment.isComplex()) {
                for (Part part : segment.parts) {
                    part.segment = segment;
                    if (part.image == null) {
                        cleanPart(part);
                    }
                }
            }
            for (int i = segmentStart; i < atomList.size(); i++) {
                Atom atom = (Atom) atomList.get(i);
                double total = 0;
                for (Part part : atom.parts()) {
                    if (part.image == null) {
                        part.width = partWidth(part);
                    }
                    total += part.width;
                }
                atomList.set(i, new Atom(atom.space(), atom.parts(), atom.anchors(), total, atom.floats()));
            }
        }

        private void lineBreak(Style s, Style block) {
            flush();
            leaveFloats();
            endSegment();
            atomList.add(s);
            newSegment(block);
            space = null;
        }

        /** As {@link #clean}, for a part of a segment. */
        private void cleanPart(Part part) {
            Font font = font(part.style);
            int question = font.canEncode("?") ? '?' : 0x200B; // which is not drawn
            List<Integer> chars = part.segment.chars;
            for (int i = part.start; i < part.end; i++) {
                if (!Paragraph.has(font, chars.get(i))) {
                    chars.set(i, question);
                }
            }
            part.text = part.segment.text(part.start, part.end);
        }

        private double partWidth(Part part) {
            if (part.segment == null) {
                return width(part.style, part.text);
            }
            TextLine line = part.segment.paragraph(font(part.style)).line(part.start, part.end);
            return line.width * part.style.size / 1000;
        }

        /** Puts a part, which starts with {@code c}, in the segment. */
        private void begin(Part part, int c) {
            part.start = segment.chars.size();
            part.end = part.start + 1;
            segment.chars.add(c);
            segment.parts.add(part);
        }

        private void add(String ch, Style s, String link) {
            Part last = parts.isEmpty() ? null : parts.get(parts.size() - 1);
            if (last != null && last.image == null && last.style == s && java.util.Objects.equals(last.link, link)
                    && last.end == segment.chars.size()) {
                last.buffer.append(ch);
                segment.chars.add(ch.codePointAt(0));
                last.end++;
            } else {
                Part part = new Part(s, link, "", 0);
                part.buffer = new StringBuilder(ch);
                begin(part, ch.codePointAt(0));
                parts.add(part);
            }
        }

        /** Break inline content into words; a style stands for a line break in that style. */
        List<Object> atoms(List<Item> items, Style block, List<String> leftover) {
            atomList = new ArrayList<>();
            parts = new ArrayList<>();
            space = null;
            atomAnchors = new ArrayList<>();
            atomFloats = new ArrayList<>();
            opened = new ArrayList<>();
            if (block.bidi.equals("bidi-override") || block.bidi.equals("isolate-override")) {
                opened.add(block.controls()[0]);
            }
            newSegment(block);
            int column = 0;
            for (Item item : items) {
                switch (item.kind()) {
                    case Item.TEXT -> {
                        Style s = item.style();
                        String link = item.link();
                        String text = item.text();
                        for (int i = 0; i < text.length(); ) {
                            int cp = text.codePointAt(i);
                            i += Character.charCount(cp);
                            if (cp == 0xAD || cp == 0x200B || cp == 0xFEFF) {
                                continue;
                            }
                            if (s.pre) {
                                if (cp == '\n') {
                                    lineBreak(s, block);
                                    column = 0;
                                } else if (cp == '\t') {
                                    int count = 8 - column % 8;
                                    for (int c = 0; c < count; c++) {
                                        add(" ", s, link);
                                    }
                                    column += count;
                                } else {
                                    add(cp == 0xA0 ? " " : chars(cp), s, link);
                                    column++;
                                }
                            } else if (ws(cp)) {
                                flush();
                                if (space == null) {
                                    space = new Part(s, link, " ", 0);
                                    begin(space, ' ');
                                }
                            } else {
                                add(cp == 0xA0 ? " " : chars(cp), s, link);
                            }
                        }
                    }
                    case Item.BREAK -> {
                        lineBreak(item.style(), block);
                        column = 0;
                    }
                    case Item.IMAGE -> {
                        parts.add(item.part());
                        begin(item.part(), 0xFFFC);
                    }
                    case Item.OPEN -> {
                        opened.add(item.text());
                        segment.add(item.text());
                    }
                    case Item.CLOSE -> {
                        opened.remove(opened.size() - 1);
                        segment.add(item.text());
                    }
                    case Item.FLOAT -> atomFloats.add(item.box());
                    default -> atomAnchors.add(item.text());
                }
            }
            flush();
            leaveFloats();
            endSegment();
            leftover.addAll(atomAnchors);
            List<Object> out = atomList;
            atomList = null;
            return out;
        }

        List<Line> lines(List<Object> atoms, double available) {
            List<Line> lines = new ArrayList<>();
            Line line = new Line();
            for (Object object : atoms) {
                if (object instanceof Style) {
                    lines.add(line);
                    line = new Line();
                    continue;
                }
                Atom atom = (Atom) object;
                Part sp = null;
                if (atom.space() != null && !line.parts.isEmpty()) {
                    sp = atom.space();
                    sp.width = partWidth(sp);
                }
                if (!line.parts.isEmpty() && line.width + (sp != null ? sp.width : 0.0) + atom.width() > available) {
                    line.full = true;
                    lines.add(line);
                    line = new Line();
                    sp = null;
                }
                line.anchors.addAll(atom.anchors());
                if (line.parts.isEmpty() && atom.width() > available) {
                    List<List<Part>> pieces = splitWord(atom.parts(), available);
                    for (int i = 0; i < pieces.size() - 1; i++) {
                        line.parts = pieces.get(i);
                        line.width = sum(line.parts);
                        line.full = true;
                        lines.add(line);
                        line = new Line();
                    }
                    line.parts = new ArrayList<>(pieces.get(pieces.size() - 1));
                    line.width = sum(line.parts);
                    continue;
                }
                if (sp != null) {
                    line.parts.add(sp);
                    line.width += sp.width;
                }
                line.parts.addAll(atom.parts());
                line.width += atom.width();
            }
            if (!line.parts.isEmpty()) {
                lines.add(line);
            } else {
                pendingAnchors.addAll(line.anchors);
            }
            return lines;
        }

        private static double sum(List<Part> parts) {
            double total = 0;
            for (Part p : parts) {
                total += p.width;
            }
            return total;
        }

        /** Where a part of a word may be cut, and its end. */
        private static List<Integer> cuts(Part part, Paragraph paragraph) {
            List<Integer> cuts = new ArrayList<>();
            for (int i = part.start + 1; i < part.end; i++) {
                if (paragraph.canBreak(i)) {
                    cuts.add(i);
                }
            }
            cuts.add(part.end);
            return cuts;
        }

        /** A word too wide for a line, broken between characters. */
        List<List<Part>> splitWord(List<Part> parts, double available) {
            List<List<Part>> pieces = new ArrayList<>();
            List<Part> piece = new ArrayList<>();
            double used = 0.0;
            for (Part part : parts) {
                if (part.image != null) {
                    if (!piece.isEmpty() && used + part.width > available) {
                        pieces.add(piece);
                        piece = new ArrayList<>();
                        used = 0.0;
                    }
                    piece.add(part);
                    used += part.width;
                    continue;
                }
                if (part.segment != null) {
                    double size = part.style.size;
                    Paragraph paragraph = part.segment.paragraph(font(part.style));
                    List<Integer> cuts = cuts(part, paragraph);
                    int start = part.start;
                    int low = 0;
                    while (low < cuts.size()) {
                        double limit = (available - used) * 1000 / size;
                        Paragraph.Reach reached = paragraph.longest(start, cuts, low, limit);
                        if (reached.line().width > limit && !piece.isEmpty()) {
                            pieces.add(piece);
                            piece = new ArrayList<>();
                            used = 0.0;
                            continue;
                        }
                        Part some = part.slice(start, cuts.get(reached.index()));
                        some.width = reached.line().width * size / 1000;
                        piece.add(some);
                        used += some.width;
                        start = cuts.get(reached.index());
                        low = reached.index() + 1;
                    }
                    continue;
                }
                StringBuilder chunk = new StringBuilder();
                double chunkWidth = 0.0;
                String text = part.text;
                for (int i = 0; i < text.length(); ) {
                    int cp = text.codePointAt(i);
                    i += Character.charCount(cp);
                    String ch = chars(cp);
                    double w = width(part.style, ch);
                    if ((!piece.isEmpty() || chunk.length() > 0) && used + chunkWidth + w > available) {
                        if (chunk.length() > 0) {
                            piece.add(new Part(part.style, part.link, chunk.toString(), chunkWidth));
                        }
                        pieces.add(piece);
                        piece = new ArrayList<>();
                        used = 0.0;
                        chunk = new StringBuilder();
                        chunkWidth = 0.0;
                    }
                    chunk.append(ch);
                    chunkWidth += w;
                }
                if (chunk.length() > 0) {
                    piece.add(new Part(part.style, part.link, chunk.toString(), chunkWidth));
                    used += chunkWidth;
                }
            }
            pieces.add(piece);
            return pieces;
        }

        /** The height of a line above and below its baseline. */
        double[] extent(Line line, Style s) {
            double[] m = metrics(s); // every line holds the block's own text height
            double above = m[0];
            double below = m[1];
            for (Part part : line.parts) {
                double a;
                double b;
                if (part.image == null) {
                    double[] pm = metrics(part.style);
                    a = pm[0];
                    b = pm[1];
                } else {
                    a = part.height + part.style.rise;
                    b = -part.style.rise;
                }
                above = Math.max(above, a);
                below = Math.max(below, b);
            }
            return new double[] {above, below};
        }

        void place(Line line, Style s, String tag) {
            double[] extent = extent(line, s);
            double above = extent[0];
            double below = extent[1];
            ensure(above + below);
            double lineTop = y;
            for (String name : line.anchors) {
                anchors.putIfAbsent(name, new Anchor(page, lineTop));
            }
            placed(lineTop);
            advance(above + below);
            double baseline = lineTop - above;
            Page pg = page;
            ContentBuilder c = pg.getContent();

            boolean justified = s.align.equals("justify") && line.full;
            List<Part> runs = new ArrayList<>();
            for (Part part : justified ? cutAtSpaces(line.parts) : line.parts) {
                Part last = runs.isEmpty() || justified ? null : runs.get(runs.size() - 1);
                if (part.image == null && last != null && last.image == null && last.style == part.style
                        && java.util.Objects.equals(last.link, part.link)
                        && (part.segment == null || last.end == part.start)) {
                    last.text += part.text;
                    last.end = part.end;
                } else if (part.segment != null) {
                    runs.add(part.slice(part.start, part.end));
                } else {
                    runs.add(new Part(part.style, part.link, part.text, part.width, part.image, part.height,
                            part.alt));
                    runs.get(runs.size() - 1).decorative = part.decorative;
                }
            }
            LevelRuns turned = null; // for complex text
            if (!runs.isEmpty() && runs.get(0).segment != null) {
                turned = levelRuns(runs);
                runs = turned.runs();
            }
            List<TextLine> shaped = new ArrayList<>();
            double total = 0;
            for (Part run : runs) {
                if (run.image == null) {
                    Font font = font(run.style);
                    TextLine text;
                    if (turned != null) {
                        text = run.segment.paragraph(font).run(run.start, run.end, turned.levels().get(shaped.size()));
                    } else {
                        run.text = clean(font, run.text);
                        text = font.line(run.text);
                    }
                    shaped.add(text);
                    run.width = text.width * run.style.size / 1000;
                } else {
                    shaped.add(null);
                }
            }
            for (Part run : runs) {
                total += run.width;
            }
            double available = right - left;
            if (justified && total < available) { // the spaces take what is left
                List<Part> spaces = runs.stream().filter(r -> r.image == null && r.text.equals(" ")).toList();
                if (!spaces.isEmpty()) {
                    double extra = (available - total) / spaces.size();
                    for (Part run : spaces) {
                        run.width += extra;
                    }
                    total = available;
                }
            }
            double x = left;
            if (total < available) {
                if (s.side().equals("center")) {
                    x += (available - total) / 2;
                } else if (s.side().equals("right")) {
                    x += available - total;
                }
            } else if (s.rtl) {
                x += available - total;
            }
            double[] xs = new double[runs.size()];
            for (int k = 0; k < runs.size(); k++) {
                int i = turned != null ? turned.order().get(k) : k;
                xs[i] = x;
                x += runs.get(i).width;
            }

            for (int i = 0; i < runs.size(); i++) { // backgrounds of inline elements
                Part run = runs.get(i);
                if (run.image == null && run.style != s && run.style.background != null && run.width > 0) {
                    double[] rm = metrics(run.style);
                    pg.drawRect(xs[i], baseline - rm[1], run.width, rm[0] + rm[1], null, run.style.background, 1);
                }
            }

            if (marker != null) {
                Marker mk = marker;
                marker = null;
                Font font = font(mk.style());
                String text = clean(font, mk.text());
                TextLine label = mk.style().rtl ? new Paragraph(font, text, true, 1).line() : font.line(text);
                double mx = mk.style().rtl ? mk.edge() : mk.edge() - label.width * mk.style().size / 1000;
                boolean opened = Structure.begin(pg, "Lbl");
                String resource = pg.fontResource(font, text, List.of(label));
                c.saveState();
                if (mk.style().color != null) {
                    Color mc = mk.style().color;
                    c.setFillRgb(mc.red(), mc.green(), mc.blue());
                }
                c.beginText().setFont(resource, mk.style().size).setTextMatrix(1, 0, 0, 1, mx, baseline);
                label.show(c, mk.style().size);
                c.endText().restoreState();
                Structure.end(pg, opened);
            }

            Structure.Element[] elements = new Structure.Element[runs.size()]; // each link's, in a tagged document
            // The text is drawn together, but in a tagged document each link's is a part of its own.
            List<List<Integer>> parts = new ArrayList<>();
            for (int i = 0; i < runs.size(); i++) {
                if (runs.get(i).image == null) {
                    if (parts.isEmpty() || (Structure.tagging(pg) && !java.util.Objects.equals(
                            runs.get(parts.get(parts.size() - 1).get(0)).link, runs.get(i).link))) {
                        parts.add(new ArrayList<>());
                    }
                    parts.get(parts.size() - 1).add(i);
                }
            }
            for (List<Integer> part : parts) {
                boolean opened = false;
                if (Structure.tagging(pg)) {
                    if (element == null) {
                        element = new Structure.Element(tag, doc.currentGroup(), null, null);
                    }
                    Structure.Element link = linkElement(runs.get(part.get(0)).link);
                    for (int i : part) {
                        elements[i] = link;
                    }
                    opened = Structure.beginPart(pg, link != null ? link : element);
                }
                c.saveState().beginText();
                String currentResource = null;
                double currentSize = 0;
                Color color = BLACK;
                for (int i : part) {
                    Part run = runs.get(i);
                    Font font = font(run.style);
                    String resource = pg.fontResource(font, run.text, List.of(shaped.get(i)));
                    if (!resource.equals(currentResource) || currentSize != run.style.size) {
                        c.setFont(resource, run.style.size);
                        currentResource = resource;
                        currentSize = run.style.size;
                    }
                    Color runColor = run.style.color != null ? run.style.color : BLACK;
                    if (!runColor.equals(color)) {
                        c.setFillRgb(runColor.red(), runColor.green(), runColor.blue());
                        color = runColor;
                    }
                    c.setTextMatrix(1, 0, 0, 1, xs[i], baseline + run.style.rise);
                    shaped.get(i).show(c, run.style.size);
                }
                c.endText().restoreState();
                Structure.end(pg, opened);
            }

            for (int i = 0; i < runs.size(); i++) {
                Part run = runs.get(i);
                if (run.image != null) {
                    if (Structure.tagging(pg) && run.link != null) {
                        elements[i] = linkElement(run.link);
                    }
                    String resource = pg.useImage(run.image);
                    boolean opened = Structure.begin(pg, run.decorative ? "Artifact" : "Figure",
                            run.alt.isEmpty() ? null : run.alt, null, elements[i]);
                    c.saveState().transform(run.width, 0, 0, run.height, xs[i], baseline + run.style.rise);
                    c.drawXObject(resource).restoreState();
                    Structure.end(pg, opened);
                }
            }

            for (int i = 0; i < runs.size(); i++) { // underline and line-through
                Part run = runs.get(i);
                Style st = run.style;
                if (run.image == null && run.width > 0 && (st.underline || st.strike)) {
                    Color color = st.color != null ? st.color : BLACK;
                    if (st.underline) {
                        double ly = baseline + st.rise - st.size / 10;
                        pg.drawLine(xs[i], ly, xs[i] + run.width, ly, st.size / 20, color);
                    }
                    if (st.strike) {
                        double ly = baseline + st.rise + st.size * 3 / 10;
                        pg.drawLine(xs[i], ly, xs[i] + run.width, ly, st.size / 20, color);
                    }
                }
            }

            for (int i = 0; i < runs.size(); i++) {
                Part run = runs.get(i);
                if (run.link == null || run.width <= 0) {
                    continue;
                }
                double y0;
                double h;
                if (run.image == null) {
                    double[] rm = metrics(run.style);
                    y0 = baseline - rm[1];
                    h = rm[0] + rm[1];
                } else {
                    y0 = baseline + run.style.rise;
                    h = run.height;
                }
                String text = run.image == null ? run.text : run.alt;
                if (!links.isEmpty()) {
                    PendingLink last = links.get(links.size() - 1);
                    if (last.page() == pg && last.href().equals(run.link) && last.element() == elements[i] && last.y() == y0 && last.height() == h
                            && Math.abs(last.x() + last.width() - xs[i]) < 1e-6) {
                        links.set(links.size() - 1, new PendingLink(pg, last.x(), last.y(),
                                last.width() + run.width, last.height(), last.href(), last.element(), last.text() + text));
                        continue;
                    }
                    if (turned != null && last.page() == pg && last.href().equals(run.link)
                            && last.element() == elements[i] && last.y() == y0 && last.height() == h
                            && Math.abs(xs[i] + run.width - last.x()) < 1e-6) { // it goes on to the left
                        links.set(links.size() - 1, new PendingLink(pg, xs[i], last.y(),
                                last.width() + run.width, last.height(), last.href(), last.element(), last.text() + text));
                        continue;
                    }
                }
                links.add(new PendingLink(pg, xs[i], y0, run.width, h, run.link, elements[i], text));
            }
        }

        /** The runs of a line, the level of each, and their indexes from left to right. */
        private record LevelRuns(List<Part> runs, List<Integer> levels, List<Integer> order) {
        }

        /** The runs of a line of complex text, cut where the direction changes. */
        private LevelRuns levelRuns(List<Part> runs) {
            Paragraph paragraph = runs.get(0).segment.paragraph(font(runs.get(0).style));
            int start = runs.get(0).start;
            int[] found = paragraph.lineLevels(start, runs.get(runs.size() - 1).end);
            List<Part> out = new ArrayList<>();
            List<Integer> levels = new ArrayList<>();
            // Index, or -1 for a control, which keeps what is around it apart; not used; level.
            List<int[]> order = new ArrayList<>();
            int at = start;
            for (Part run : runs) {
                for (int i = at; i < run.start; i++) {
                    order.add(new int[] {-1, 0, found[i - start]});
                }
                int first = run.start;
                for (int i = first + 1; i <= run.end; i++) {
                    if (i == run.end || found[i - start] != found[first - start]) {
                        order.add(new int[] {out.size(), 0, found[first - start]});
                        levels.add(found[first - start]);
                        out.add(run.slice(first, i));
                        first = i;
                    }
                }
                at = run.end;
            }
            UnicodeText.reorder(order);
            List<Integer> indexes = new ArrayList<>();
            for (int[] o : order) {
                if (o[0] >= 0) {
                    indexes.add(o[0]);
                }
            }
            return new LevelRuns(out, levels, indexes);
        }

        /**
         * The structure element of the link to {@code href} in the paragraph being drawn: the last
         * one, if it goes on, or a new one. Null if not in a link.
         */
        private Structure.Element linkElement(String href) {
            if (href == null) {
                linkElement = null;
            } else if (linkElement == null || !href.equals(linkHref)) {
                linkElement = new Structure.Element("Link", element != null ? element : doc.currentGroup(), null, null);
            }
            linkHref = href;
            return linkElement;
        }

        void finish() {
            flush(page);
            for (PendingLink link : links) {
                double[] rect = Page.linkRect(link.x(), link.y(), link.width(), link.height());
                String contents = link.element() != null ? strip(link.text()) : null;
                if (link.href().startsWith("#")) {
                    Anchor target = anchors.get(link.href().substring(1));
                    if (target != null) {
                        link.page().link(rect, null, target.page(), target.top(), contents, link.element());
                    }
                } else {
                    String uri = uri(link.href());
                    if (uri != null) {
                        link.page().link(rect, Action.uri(uri), null, null, contents, link.element());
                    }
                }
            }
        }
    }

    private static Page.Align align(String align) {
        return switch (align) {
            case "center" -> Page.Align.CENTER;
            case "right" -> Page.Align.RIGHT;
            default -> Page.Align.LEFT;
        };
    }

    /** The parts of a line with every space a part of its own. */
    static List<Part> cutAtSpaces(List<Part> parts) {
        List<Part> out = new ArrayList<>();
        for (Part part : parts) {
            if (part.image != null || part.text.indexOf(' ') < 0 || part.text.equals(" ")) {
                out.add(part);
                continue;
            }
            int[] chars = part.text.codePoints().toArray();
            int start = 0;
            for (int i = 0; i <= chars.length; i++) {
                if (i == chars.length || chars[i] == ' ') {
                    int[][] pieces = {{start, i}, {i, Math.min(i + 1, chars.length)}};
                    for (int[] piece : pieces) {
                        if (piece[0] < piece[1]) {
                            out.add(part.segment != null ? part.slice(part.start + piece[0], part.start + piece[1])
                                    : new Part(part.style, part.link, new String(chars, piece[0], piece[1] - piece[0]), 0));
                        }
                    }
                    start = i + 1;
                }
            }
        }
        return out;
    }

    static int integer(String text, int defaultValue) {
        text = strip(text);
        String digits = text.startsWith("-") || text.startsWith("+") ? text.substring(1) : text;
        if (!digits(digits) || digits.length() > 9) {
            return defaultValue;
        }
        return Integer.parseInt(text);
    }

    static String marker(String kind, int n, Font font) {
        if (kind.equals("none")) {
            return "";
        }
        String[] candidates = switch (kind) {
            case "disc" -> new String[] {"•", "*"};
            case "circle" -> new String[] {"◦", "–", "-"};
            case "square" -> new String[] {"▪", "■", "·", "-"};
            default -> null;
        };
        if (candidates != null) {
            for (String c : candidates) {
                if (font.canEncode(c)) {
                    return c;
                }
            }
            return "";
        }
        if ((kind.equals("lower-alpha") || kind.equals("lower-latin") || kind.equals("upper-alpha")
                || kind.equals("upper-latin")) && n > 0) {
            StringBuilder letters = new StringBuilder();
            while (n > 0) {
                n--;
                letters.insert(0, (char) ('a' + n % 26));
                n /= 26;
            }
            String out = letters.toString();
            return (kind.startsWith("upper") ? out.toUpperCase(java.util.Locale.ROOT) : out) + ".";
        }
        if ((kind.equals("lower-roman") || kind.equals("upper-roman")) && n > 0 && n < 4000) {
            int[] values = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
            String[] letters = {"m", "cm", "d", "cd", "c", "xc", "l", "xl", "x", "ix", "v", "iv", "i"};
            StringBuilder numerals = new StringBuilder();
            for (int i = 0; i < values.length; i++) {
                while (n >= values[i]) {
                    numerals.append(letters[i]);
                    n -= values[i];
                }
            }
            String out = numerals.toString();
            return (kind.equals("upper-roman") ? out.toUpperCase(java.util.Locale.ROOT) : out) + ".";
        }
        return n + ".";
    }

    static String plain(Node node) {
        StringBuilder out = new StringBuilder();
        for (Object kid : node.kids) {
            if (kid instanceof String text) {
                out.append(text);
            } else if (!((Node) kid).tag.equals("script") && !((Node) kid).tag.equals("style")) {
                out.append(plain((Node) kid));
            }
        }
        return out.toString();
    }

    /** The direction of the first letter in {@code node}, as for {@code dir="auto"}; see UnicodeText.direction. */
    private static int firstDirection(Node node) {
        for (Object kid : node.kids) {
            int found = -1;
            if (kid instanceof String text) {
                found = UnicodeText.direction(text);
            } else if (kid instanceof Node k && !Set.of("script", "style", "bdi").contains(k.tag)
                    && !k.attrs.containsKey("dir")) {
                found = firstDirection(k);
            }
            if (found >= 0) {
                return found;
            }
        }
        return -1;
    }

    private static final Set<String> CELL_BLOCKS = Set.of("p", "div", "li", "h1", "h2", "h3", "h4", "h5", "h6",
            "pre", "ul", "ol");

    private static void cellWalk(Node n, List<StringBuilder> lines) {
        for (Object kid : n.kids) {
            if (kid instanceof String text) {
                lines.get(lines.size() - 1).append(text);
                continue;
            }
            Node k = (Node) kid;
            if (k.tag.equals("br")) {
                lines.add(new StringBuilder());
            } else if (!k.tag.equals("script") && !k.tag.equals("style")) {
                boolean block = CELL_BLOCKS.contains(k.tag);
                if (block) {
                    lines.add(new StringBuilder());
                }
                cellWalk(k, lines);
                if (block) {
                    lines.add(new StringBuilder());
                }
            }
        }
    }

    /** A table cell's text: whitespace collapsed, lines at {@code br} and between blocks. */
    static String cellText(Node node) {
        List<StringBuilder> lines = new ArrayList<>(List.of(new StringBuilder()));
        cellWalk(node, lines);
        List<String> cleaned = new ArrayList<>();
        for (StringBuilder line : lines) {
            cleaned.add(String.join(" ", split(line.toString().replace(' ', ' '))));
        }
        while (!cleaned.isEmpty() && cleaned.get(0).isEmpty()) {
            cleaned.remove(0);
        }
        while (!cleaned.isEmpty() && cleaned.get(cleaned.size() - 1).isEmpty()) {
            cleaned.remove(cleaned.size() - 1);
        }
        return String.join("\n", cleaned);
    }

    static boolean allTh(Node row) {
        boolean any = false;
        for (Object kid : row.kids) {
            if (kid instanceof Node k && (k.tag.equals("td") || k.tag.equals("th"))) {
                if (!k.tag.equals("th")) {
                    return false;
                }
                any = true;
            }
        }
        return any;
    }

    /** Percent-decoding of a relative URL path. */
    static String unquote(String path) {
        byte[] raw = path.getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int i = 0;
        while (i < raw.length) {
            if (raw[i] == '%' && i + 2 < raw.length && hex((char) raw[i + 1]) && hex((char) raw[i + 2])) {
                out.write(Integer.parseInt(new String(raw, i + 1, 2, StandardCharsets.US_ASCII), 16));
                i += 3;
            } else {
                out.write(raw[i]);
                i++;
            }
        }
        return PdfString.utf8(out.toByteArray(), 0);
    }

    /** A link's address as printable ASCII, other characters percent-encoded; null for script links. */
    static String uri(String href) {
        if (href.isEmpty() || lower(href).startsWith("javascript:")) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        href.codePoints().forEach(cp -> {
            if (cp >= 0x21 && cp <= 0x7E) {
                out.append((char) cp);
            } else {
                for (byte b : chars(cp).getBytes(StandardCharsets.UTF_8)) {
                    out.append(String.format("%%%02X", b & 0xFF));
                }
            }
        });
        return out.toString();
    }

    static Page render(Document document, String html, HtmlOptions options) {
        java.util.Objects.requireNonNull(html, "html");
        HtmlOptions o = options != null ? options : new HtmlOptions();
        for (double m : o.margins) {
            if (!(m >= 0)) {
                throw new IllegalArgumentException("margins are four numbers of at least 0: top, right, bottom, left");
            }
        }
        if (o.margins[0] + o.margins[2] >= o.height || o.margins[1] + o.margins[3] >= o.width) {
            throw new IllegalArgumentException("the margins leave no room on the page");
        }
        if (!(o.size > 0 && o.size <= 1000)) {
            throw new IllegalArgumentException("size must be a positive number of points, up to 1000");
        }
        Parser parsed = parse(html);
        List<Rule> sheets = new ArrayList<>();
        for (String sheet : parsed.styles) {
            stylesheet(sheet, sheets);
        }
        Rules rules = new Rules(sheets);
        rules.checkWork(parsed.root); // before anything is drawn
        Layout layout = new Layout(document, o, rules);
        Style root = new Style();
        root.size = o.size;
        root.family = List.of(lower(o.font));
        root.display = "block";
        layout.flow(parsed.root, root, "P");
        layout.finish();
        if (parsed.title != null && !parsed.title.isEmpty() && document.getInfo().getTitle() == null) {
            document.getInfo().setTitle(parsed.title);
        }
        return layout.page;
    }
}
