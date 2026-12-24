package io.github.robertncl.pdflib;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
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
            hr { margin-top: 0.5em; margin-bottom: 0.5em }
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
                return new double[] {Character.digit(h.charAt(0), 16) * 17 / 255.0,
                    Character.digit(h.charAt(1), 16) * 17 / 255.0, Character.digit(h.charAt(2), 16) * 17 / 255.0};
            }
            if (h.length() == 6 || h.length() == 8) {
                return new double[] {Integer.parseInt(h.substring(0, 2), 16) / 255.0,
                    Integer.parseInt(h.substring(2, 4), 16) / 255.0, Integer.parseInt(h.substring(4, 6), 16) / 255.0};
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
            return out;
        }
        return null;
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
                    case "none", "block", "inline", "list-item", "table" -> s.display = v;
                    case "inline-block", "inline-flex", "inline-grid" -> s.display = "inline";
                    case "flex", "grid", "flow-root" -> s.display = "block";
                    default -> {
                    }
                }
            }
            case "color" -> {
                double[] c = color(value);
                if (c != null && c != TRANSPARENT) {
                    s.color = toColor(c);
                }
            }
            case "background-color", "background" -> {
                for (String word : name.equals("background") ? split(value) : List.of(value)) {
                    double[] c = color(word);
                    if (c != null) {
                        s.background = c == TRANSPARENT ? null : toColor(c);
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
                    (name.charAt(0) == 'm' ? s.margin : s.padding)[s.rtl == name.endsWith("start") ? 1 : 3] = sides[0];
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
                    if (length != null && length > 0) {
                        if (name.equals("width")) {
                            s.width = length;
                            s.widthPct = null;
                        } else {
                            s.height = length;
                        }
                    }
                }
            }
            case "border" -> {
                List<String> words = split(v);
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
                        (name.charAt(0) == 'm' ? s.margin : s.padding)[SIDES.get(name.substring(dash + 1))] = sides[0];
                    }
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

    /** What lines break between: a word (perhaps in several styles, with images). */
    record Atom(Part space, List<Part> parts, List<String> anchors, double width) {
    }

    static final class Line {
        List<Part> parts = new ArrayList<>();
        final List<String> anchors = new ArrayList<>();
        double width;
        boolean full; // the text goes on on the next line, and not because of a line break
    }

    /** Inline content: text, a line break, an image, an anchor, or the controls around an element. */
    record Item(int kind, String text, Style style, String link, Part part) {
        static final int TEXT = 0;
        static final int BREAK = 1;
        static final int IMAGE = 2;
        static final int ANCHOR = 3;
        static final int OPEN = 4;
        static final int CLOSE = 5;
    }

    static final class ListState {
        final boolean ordered;
        int counter;

        ListState(boolean ordered, int counter) {
            this.ordered = ordered;
            this.counter = counter;
        }
    }

    record Background(Color color, double left, double right) {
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
        final double bottom;
        double left;
        double right;
        final double base;
        final Map<String, TrueTypeFont[]> fonts = new LinkedHashMap<>();
        final String defaultFamily;
        final Path baseDir;
        final boolean bookmarks;
        final Rules rules;
        final Map<String, Font> fontCache = new HashMap<>();
        final Map<String, Image> images = new HashMap<>();
        Page page;
        double y;
        double pending; // a vertical margin not yet applied: margins collapse
        boolean pageUsed;
        boolean forceBreak;
        final List<Background> backgrounds = new ArrayList<>();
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

        Layout(Document doc, HtmlOptions o, Rules rules) {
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
        }

        // -- styles and fonts

        Style style(Node node, Style parent, String parentTag) {
            Style s = parent.child();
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
            if (node.tag.equals("img") || node.tag.equals("table")) {
                for (String key : new String[] {"width", "height"}) {
                    if (a.containsKey(key)) {
                        declarations.add(new Declaration(key, a.get(key)));
                    }
                }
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

        void newPage() {
            page = doc.addPage(pageWidth, pageHeight);
            y = top;
            pending = 0.0;
            pageUsed = false;
        }

        /** Move down {@code dy}, painting the backgrounds of the blocks we are in. */
        void advance(double dy) {
            if (dy <= 0) {
                return;
            }
            for (Background b : backgrounds) {
                page.drawRect(b.left(), y - dy, b.right() - b.left(), dy, null, b.color(), 1);
            }
            y -= dy;
        }

        /** Make room for {@code height} points, on a new page if this one is full, and apply the pending margin. */
        void ensure(double height) {
            if (pageUsed && (forceBreak || y - pending - height < bottom)) {
                newPage();
            }
            forceBreak = false;
            advance(pending);
            pending = 0.0;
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
                    items.add(new Item(Item.TEXT, text, s, null, null));
                    continue;
                }
                Node k = (Node) kid;
                Style ks = style(k, s, node.tag);
                if (ks.display.equals("none")) {
                    continue;
                }
                if (ks.display.equals("block") || ks.display.equals("list-item") || ks.display.equals("table")) {
                    paragraph(items, s, tag);
                    items = new ArrayList<>();
                    block(k, ks);
                } else {
                    inline(k, ks, null, items);
                }
            }
            paragraph(items, s, tag);
        }

        void block(Node node, Style s) {
            if (s.breakBefore) {
                forceBreak = true;
            }
            pending = Math.max(pending, s.margin[0] + s.padding[0]);
            double savedLeft = left;
            double savedRight = right;
            left += s.margin[3];
            right -= s.margin[1];
            Color background = s.background;
            if (background != null) {
                ensure(0);
                backgrounds.add(new Background(background, left, right));
            }
            left += s.padding[3];
            right -= s.padding[1];
            if (right - left < 1) {
                right = left + 1;
            }
            if (node.attrs.containsKey("id")) {
                pendingAnchors.add(node.attrs.get("id"));
            }
            String tag = node.tag;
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
            if (tag.equals("ul") || tag.equals("ol")) {
                boolean ordered = tag.equals("ol");
                int start = ordered ? integer(node.attrs.getOrDefault("start", ""), 1) : 1;
                lists.add(new ListState(ordered, start));
                flow(node, s, "P");
                lists.remove(lists.size() - 1);
            } else if (s.display.equals("list-item")) {
                listItem(node, s);
            } else if (s.display.equals("table") || tag.equals("table")) {
                table(node, s);
            } else if (tag.equals("hr")) {
                ensure(1);
                double lineTop = y;
                placed(lineTop);
                advance(1);
                page.drawLine(left, lineTop - 0.5, right, lineTop - 0.5, 1, GRAY);
            } else if (tag.equals("img")) {
                List<Item> items = new ArrayList<>();
                inline(node, s, null, items);
                paragraph(items, s, "P");
            } else {
                flow(node, s, HEADINGS.contains(tag) ? "H" + tag.charAt(1) : "P");
            }
            if (group != null) {
                group.close();
            }
            left = savedLeft;
            right = savedRight;
            pending = Math.max(pending, s.margin[2] + s.padding[2]);
            if (background != null) {
                if (y - pending >= bottom) {
                    advance(pending);
                }
                pending = 0.0;
                backgrounds.remove(backgrounds.size() - 1);
            }
            if (s.breakAfter) {
                forceBreak = true;
            }
        }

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

        void table(Node node, Style s) {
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
                int free = 0;
                for (int end : covers) {
                    free += end <= r ? 1 : 0;
                }
                built.add(new BuiltRow(cells, entry.style().background, r < header.size(), covers.size(), free));
            }
            int columns = covers.size();
            if (tableCaption != null) {
                paragraph(new ArrayList<>(List.of(new Item(Item.TEXT, cellText(tableCaption), tableCaptionStyle, null,
                        null))), tableCaptionStyle, "Caption");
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
            Double padding = node.attrs.containsKey("cellpadding")
                    ? length(node.attrs.get("cellpadding"), s.size, base) : null;
            Table table = Table.columns(columns).font(font(s)).size(s.size).color(s.color != null ? s.color : BLACK)
                    .padding(padding == null || padding < 0 ? 3.0 : padding)
                    .border(s.border ? 0.75 : 0.0, BLACK).headerBackground(null).rtl(s.rtl);
            for (BuiltRow row : built) {
                List<Object> cells = new ArrayList<>(row.cells());
                for (int i = row.free() + columns - row.known(); i > 0; i--) {
                    cells.add(new Cell(""));
                }
                if (row.header()) {
                    table.addHeaderRow(cells, row.background());
                } else {
                    table.addRow(cells, row.background());
                }
            }
            ensure(0);
            placed(y);
            TableResult result = doc.addTable(table, s.rtl ? right - width : left, y, width, bottom, page, top);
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
                    if (!ks.display.equals("none")) {
                        inline(k, ks, link, items);
                    }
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
            double available = right - left;
            Double width = s.width != null ? s.width
                    : s.widthPct != null && s.widthPct > 0 ? Double.valueOf(available * s.widthPct / 100) : null;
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
            double tallest = top - bottom;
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
            List<Line> lines = lines(atoms, right - left);
            element = null;
            linkElement = null;
            for (Line line : lines) {
                place(line, s, tag);
            }
            element = null;
            linkElement = null;
            pendingAnchors.addAll(leftover);
        }

        private List<Object> atomList;
        private List<Part> parts;
        private Part space;
        private List<String> atomAnchors;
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
                atomList.add(new Atom(space, parts, atomAnchors, 0));
                parts = new ArrayList<>();
                space = null;
                atomAnchors = new ArrayList<>();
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
                atomList.set(i, new Atom(atom.space(), atom.parts(), atom.anchors(), total));
            }
        }

        private void lineBreak(Style s, Style block) {
            flush();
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
                    default -> atomAnchors.add(item.text());
                }
            }
            flush();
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
                    List<Integer> cuts = new ArrayList<>();
                    for (int i = part.start + 1; i < part.end; i++) {
                        if (paragraph.canBreak(i)) {
                            cuts.add(i);
                        }
                    }
                    cuts.add(part.end);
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

        void place(Line line, Style s, String tag) {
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
                if (run.image == null && run.style.background != null && run.width > 0) {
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
                        link.page().link(rect, uri, null, null, contents, link.element());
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
        return out.toString(StandardCharsets.UTF_8);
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
