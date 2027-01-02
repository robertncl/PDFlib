"""HTML and CSS to PDF: :meth:`Document.add_html <pdflib.Document.add_html>`.

A small layout engine for documents, not a web browser. It reads HTML with a
forgiving parser (unclosed ``p``, ``li`` and table elements close themselves)
and CSS from ``<style>`` elements and ``style`` attributes, and lays the
document out on pages:

- blocks: ``p``, ``div`` and the other sectioning elements, ``h1``–``h6``,
  ``blockquote``, ``pre``, ``hr``, lists (``ul``, ``ol``, ``li``, ``dl``) and
  tables, with vertical margins that collapse as in CSS, and with borders,
  rounded corners, padding and backgrounds;
- inline text: fonts, sizes, bold, italic, colors, underline, line-through,
  background colors, ``sub`` and ``sup``, ``br``, and links (``a href``) to
  web addresses or to ``#id`` anchors in the document;
- images (``img``) from ``data:`` URIs, or files under a base directory;
- headings become bookmarks; ``<title>`` becomes the document's title; in a
  tagged document, the text is tagged (P, H1–H6, L, LI, Lbl, LBody,
  BlockQuote, Figure, Table).

CSS selectors are simple: a type, classes and an id (``p``, ``.note``,
``#top``, ``td.total``), in comma-separated lists; rules with other selectors
are skipped. Supported properties: ``display`` (none, block, inline,
list-item, flex), ``color``, ``background-color``, ``font-family``, ``font-size``,
``font-weight``, ``font-style``, ``text-align`` (left, center, right; and
justify, but not in table cells), ``text-decoration``, ``line-height``, ``white-space`` (pre or not),
``margin``, ``padding``, ``border`` and its parts, ``border-radius``,
``page-break-before`` and
``-after`` (and ``break-before``, ``break-after``), ``vertical-align`` (sub,
super), ``list-style-type``, ``width``, ``height``, ``min-width``, ``max-width``,
``min-height``, ``direction``, ``unicode-bidi`` and the
``-inline-start`` and ``-inline-end`` margins and paddings,
``float``, ``clear``, ``overflow`` and ``box-sizing``, and for flex
containers ``flex-direction``, ``flex-wrap``, ``flex-flow``,
``justify-content``, ``align-items``, ``align-self``, ``gap``, ``row-gap``,
``column-gap``, ``flex``, ``flex-grow``, ``flex-shrink``, ``flex-basis`` and
``order``.

Text is ordered as in browsers: from left to right unless the ``dir``
attribute or ``direction`` says otherwise; ``bdi`` and ``bdo`` work too.

Not supported: positioning, grid layout, borders of inline elements, rich
text inside table cells (each cell is plain text in one style), and fetching anything over a network.
"""

from __future__ import annotations

import base64
import binascii
import copy
import math
import os
import re
from typing import TYPE_CHECKING, Any, Mapping, Sequence

from . import _unicode
from .content import ContentBuilder
from .errors import PdfError
from .fonts import StandardFont, standard_font
from ._shaping import Paragraph, TextLine, has
from .images import Image
from .structure import _Element, begin, begin_part, end, marked, tagging
from .tables import Cell, Table, _Work
from .truetype import TrueTypeFont

if TYPE_CHECKING:
    from .document import Bookmark, Document, Page

__all__ = ["render"]

_WS = " \t\n\r\f"
_LOWER = {c: c + 32 for c in range(65, 91)}
_MAX_DEPTH = 200  # deeper elements are folded into their parent
#: The most work the style sheets may take: for each element, the rules that may apply to it and their declarations.
MAX_STYLE_WORK = 50_000_000
_MAX_BOXES = 16  # floats and flex containers deeper in each other are laid out as ordinary blocks
_MAX_BESIDE = 200  # floats next to each other; more go below them
_SLACK = 0.001  # added to the width of text, for it not to wrap
_NEAR = 1e-6  # lengths closer than this are the same


def _lower(text: str) -> str:
    """ASCII lower case: tag, attribute and property names."""
    return text.translate(_LOWER)


def _letter(ch: str) -> bool:
    return "a" <= ch <= "z" or "A" <= ch <= "Z"


# -- entities --------------------------------------------------------------

_LATIN1 = ("nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn sup2 sup3 "
           "acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest Agrave Aacute Acirc Atilde Auml "
           "Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde Ograve Oacute Ocirc Otilde "
           "Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig agrave aacute acirc atilde auml aring aelig "
           "ccedil egrave eacute ecirc euml igrave iacute icirc iuml eth ntilde ograve oacute ocirc otilde ouml divide "
           "oslash ugrave uacute ucirc uuml yacute thorn yuml").split()
_OTHER = ("amp 38 lt 60 gt 62 quot 34 apos 39 OElig 338 oelig 339 Scaron 352 scaron 353 Yuml 376 fnof 402 circ 710 "
          "tilde 732 ensp 8194 emsp 8195 thinsp 8201 zwnj 8204 zwj 8205 lrm 8206 rlm 8207 ndash 8211 mdash 8212 "
          "lsquo 8216 rsquo 8217 sbquo 8218 ldquo 8220 rdquo 8221 bdquo 8222 dagger 8224 Dagger 8225 bull 8226 "
          "hellip 8230 permil 8240 prime 8242 Prime 8243 lsaquo 8249 rsaquo 8250 euro 8364 trade 8482 larr 8592 "
          "uarr 8593 rarr 8594 darr 8595 harr 8596 minus 8722 le 8804 ge 8805 ne 8800 infin 8734").split()
_ENTITIES: dict[str, str] = {name: chr(0xA0 + i) for i, name in enumerate(_LATIN1)}
_ENTITIES.update((_OTHER[i], chr(int(_OTHER[i + 1]))) for i in range(0, len(_OTHER), 2))


def _decode(text: str) -> str:
    """Character references (``&amp;``, ``&#233;``, ``&#xE9;``) replaced; unknown ones kept as written."""
    if "&" not in text:
        return text
    out: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        j = text.find("&", i)
        if j < 0:
            out.append(text[i:])
            break
        out.append(text[i:j])
        k = j + 1
        if k < n and text[k] == "#":
            k += 1
            hexadecimal = k < n and text[k] in "xX"
            if hexadecimal:
                k += 1
            start = k
            while k < n and (text[k] in "0123456789" or (hexadecimal and text[k] in "abcdefABCDEF")):
                k += 1
            if k > start:
                value = int(text[start:k], 16 if hexadecimal else 10) if k - start <= 8 else 0
                if value == 0 or value > 0x10FFFF or 0xD800 <= value <= 0xDFFF:
                    value = 0xFFFD
                out.append(chr(value))
                i = k + 1 if k < n and text[k] == ";" else k
                continue
        else:
            while k < n and k - j <= 10 and (_letter(text[k]) or text[k] in "0123456789"):
                k += 1
            if k < n and text[k] == ";" and text[j + 1:k] in _ENTITIES:
                out.append(_ENTITIES[text[j + 1:k]])
                i = k + 1
                continue
        out.append("&")
        i = j + 1
    return "".join(out)


# -- parsing ---------------------------------------------------------------

class _Node:
    __slots__ = ("tag", "attrs", "kids")

    def __init__(self, tag: str, attrs: dict[str, str]) -> None:
        self.tag = tag
        self.attrs = attrs
        self.kids: list[_Node | str] = []


_VOID = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"}
_RAW = {"script", "style", "title", "textarea"}
_CLOSES_P = {"address", "article", "aside", "blockquote", "div", "dl", "fieldset", "figcaption", "figure", "footer",
             "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "main", "nav", "ol", "p", "pre", "section",
             "table", "ul", "li", "dd", "dt", "center", "details", "summary"}
_SCOPE = {"#root", "html", "table", "td", "th", "caption", "button", "template"}
_HEADINGS = {"h1", "h2", "h3", "h4", "h5", "h6"}
_TABLE_PARTS = {"table", "td", "th", "tr", "thead", "tbody", "tfoot", "caption"}


class _Parser:
    def __init__(self) -> None:
        self.root = _Node("#root", {})
        self.stack = [self.root]
        self.styles: list[str] = []
        self.title: str | None = None
        self.pending: list[str] = []  # text not yet added to the open element

    def text(self, text: str) -> None:
        self.pending.append(text)

    def flush(self) -> None:
        """Add the text read since the last tag to the open element."""
        text = "".join(self.pending)
        self.pending = []
        if text:
            self.stack[-1].kids.append(text)

    def close(self, targets: set[str], boundaries: set[str]) -> None:
        """Close the innermost open element among ``targets`` (and those in it),
        unless a ``boundaries`` element is met first."""
        for i in range(len(self.stack) - 1, 0, -1):
            tag = self.stack[i].tag
            if tag in targets:
                del self.stack[i:]
                return
            if tag in boundaries:
                return

    def start(self, tag: str, attrs: dict[str, str], self_closing: bool) -> _Node:
        self.flush()
        if tag in _CLOSES_P:
            self.close({"p"}, _SCOPE)
        if tag == "li":
            self.close({"li"}, _SCOPE | {"ul", "ol"})
        elif tag in ("dd", "dt"):
            self.close({"dd", "dt"}, _SCOPE | {"dl"})
        elif tag == "tr":
            self.close({"tr"}, {"table"})
        elif tag in ("td", "th"):
            self.close({"td", "th"}, {"tr", "table"})
        elif tag in ("thead", "tbody", "tfoot"):
            self.close({"thead", "tbody", "tfoot"}, {"table"})
        if tag in _HEADINGS and self.stack[-1].tag in _HEADINGS:
            self.stack.pop()
        node = _Node(tag, attrs)
        self.stack[-1].kids.append(node)
        if tag not in _VOID and not self_closing and len(self.stack) < _MAX_DEPTH:
            self.stack.append(node)
        return node

    def end(self, tag: str) -> None:
        self.flush()
        if tag == "br":
            self.start("br", {}, True)
            return
        boundaries = set() if tag in _TABLE_PARTS else {"td", "th", "table", "caption"}
        self.close({tag}, boundaries)


def _parse(source: str) -> _Parser:
    source = source.replace("\r\n", "\n").replace("\r", "\n")
    lowered = _lower(source)
    p = _Parser()
    n = len(source)
    i = 0
    while i < n:
        j = source.find("<", i)
        if j < 0:
            p.text(_decode(source[i:]))
            break
        if j > i:
            p.text(_decode(source[i:j]))
        i = j
        if source.startswith("<!--", i):
            k = source.find("-->", i + 4)
            i = n if k < 0 else k + 3
        elif i + 1 < n and source[i + 1] in "!?":
            k = source.find(">", i)
            i = n if k < 0 else k + 1
        elif i + 2 < n and source[i + 1] == "/" and _letter(source[i + 2]):
            k = i + 2
            while k < n and source[k] not in _WS and source[k] not in "/>":
                k += 1
            name = lowered[i + 2:k]
            k = source.find(">", k)
            i = n if k < 0 else k + 1
            p.end(name)
        elif i + 1 < n and _letter(source[i + 1]):
            k = i + 1
            while k < n and source[k] not in _WS and source[k] not in "/>":
                k += 1
            name = lowered[i + 1:k]
            attrs: dict[str, str] = {}
            self_closing = False
            while k < n:
                while k < n and source[k] in _WS:
                    k += 1
                if k >= n:
                    break
                if source[k] == ">":
                    k += 1
                    break
                if source.startswith("/>", k):
                    self_closing = True
                    k += 2
                    break
                if source[k] == "/":
                    k += 1
                    continue
                start = k
                k += 1
                while k < n and source[k] not in _WS and source[k] not in "=/>":
                    k += 1
                key = lowered[start:k]
                while k < n and source[k] in _WS:
                    k += 1
                value = ""
                if k < n and source[k] == "=":
                    k += 1
                    while k < n and source[k] in _WS:
                        k += 1
                    if k < n and source[k] in "\"'":
                        close = source.find(source[k], k + 1)
                        if close < 0:
                            close = n
                        value = source[k + 1:close]
                        k = close + 1
                    else:
                        start = k
                        while k < n and source[k] not in _WS and source[k] != ">":
                            k += 1
                        value = source[start:k]
                if key not in attrs:
                    attrs[key] = _decode(value)
            i = k
            node = p.start(name, attrs, self_closing)
            if name in _RAW and not self_closing:
                k = lowered.find("</" + name, i)
                if k < 0:
                    k = n
                raw = source[i:k]
                if p.stack[-1] is node:
                    p.stack.pop()
                if name == "style":
                    p.styles.append(raw)
                elif name == "title":
                    if p.title is None:
                        p.title = " ".join(_split(_decode(raw)))
                elif name == "textarea":
                    node.kids.append(_decode(raw))
                k = source.find(">", k)
                i = n if k < 0 else k + 1
            elif name == "pre" and source.startswith("\n", i):
                i += 1  # a newline just after <pre> is not part of its text
        else:
            p.text("<")
            i += 1
    p.flush()
    return p


# -- CSS -------------------------------------------------------------------

_SELECTOR = re.compile(r"(\*|[a-zA-Z][a-zA-Z0-9-]*)?((?:[.#][a-zA-Z0-9_-]+)*)")
_PART = re.compile(r"[.#][a-zA-Z0-9_-]+")


class _Rule:
    __slots__ = ("tag", "ids", "classes", "specificity", "order", "declarations")

    def __init__(self, tag: str | None, ids: list[str], classes: list[str], order: int,
                 declarations: list[tuple[str, str]]) -> None:
        self.tag = tag
        self.ids = ids
        self.classes = classes
        self.specificity = len(ids) * 10000 + len(classes) * 100 + (1 if tag is not None else 0)
        self.order = order
        self.declarations = declarations

    def bucket(self) -> str:
        """The key the rule is found by: every element it matches has this key among its own."""
        if self.ids:
            return "#" + self.ids[0]
        if self.classes:
            return "." + self.classes[0]
        return self.tag or "*"

    def matches(self, node: _Node, classes: set[str]) -> bool:
        """Whether the rule applies to ``node``, whose class names are ``classes``."""
        if self.tag is not None and self.tag != node.tag:
            return False
        if self.ids and any(node.attrs.get("id") != i for i in self.ids):
            return False
        return all(c in classes for c in self.classes)


class _Rules:
    """The rules of a document's style sheets, by what they select, so that each
    element is tried only against those that may apply to it."""

    def __init__(self, rules: list[_Rule]) -> None:
        self._buckets: dict[str, list[_Rule]] = {}
        for rule in rules:
            self._buckets.setdefault(rule.bucket(), []).append(rule)

    @staticmethod
    def _keys(node: _Node, classes: set[str]) -> list[str]:
        keys = ["*", node.tag]
        if "id" in node.attrs:
            keys.append("#" + node.attrs["id"])
        keys.extend("." + name for name in classes)
        return keys

    def matching(self, node: _Node) -> list[_Rule]:
        """The rules that apply to ``node``, in the order they apply."""
        if not self._buckets:
            return []
        classes = set(_split(node.attrs.get("class", "")))
        found = [rule for key in self._keys(node, classes) for rule in self._buckets.get(key, ())
                 if rule.matches(node, classes)]
        found.sort(key=lambda r: (r.specificity, r.order))
        return found

    def check_work(self, root: _Node) -> None:
        """Raise ValueError if styling ``root`` and what is in it takes more than :data:`MAX_STYLE_WORK`."""
        if not self._buckets:
            return
        work = {key: sum(len(rule.declarations) + 1 for rule in rules) for key, rules in self._buckets.items()}
        total = 0
        stack = [root]
        while stack:
            node = stack.pop()
            for key in self._keys(node, set(_split(node.attrs.get("class", "")))):
                total += work.get(key, 0)
            if total > MAX_STYLE_WORK:
                raise ValueError(f"the HTML's style sheets would take more than {MAX_STYLE_WORK} steps to apply")
            stack.extend(kid for kid in node.kids if isinstance(kid, _Node))


def _split(text: str) -> list[str]:
    """Split at HTML whitespace."""
    out: list[str] = []
    word = ""
    for ch in text:
        if ch in _WS:
            if word:
                out.append(word)
            word = ""
        else:
            word += ch
    if word:
        out.append(word)
    return out


def _values(text: str) -> list[str]:
    """Split a CSS value at whitespace, but not inside parentheses."""
    out: list[list[str]] = []
    depth = 0
    for word in _split(text):
        if depth == 0:
            out.append([])
        out[-1].append(word)
        depth = max(0, depth + word.count("(") - word.count(")"))
    return [" ".join(words) for words in out]


def _declarations(text: str) -> list[tuple[str, str]]:
    out: list[tuple[str, str]] = []
    for item in text.split(";"):
        colon = item.find(":")
        if colon < 0:
            continue
        name = _lower(item[:colon].strip(_WS))
        value = item[colon + 1:].strip(_WS)
        if _lower(value).endswith("important"):  # "!important", or "! important": no priority here
            head = value[:-9].rstrip(_WS)
            if head.endswith("!"):
                value = head[:-1].strip(_WS)
        if name and value:
            out.append((name, value))
    return out


def _stylesheet(text: str, rules: list[_Rule]) -> None:
    """Add the rules of a style sheet, after those in ``rules``."""
    pieces: list[str] = []  # comments become spaces
    i = 0
    while True:
        start = text.find("/*", i)
        if start < 0:
            pieces.append(text[i:])
            break
        pieces += [text[i:start], " "]
        close = text.find("*/", start + 2)
        if close < 0:
            break
        i = close + 2
    text = "".join(pieces)
    n = len(text)
    i = 0
    semicolon = next_brace = -1  # the next of each, n for none: found once, not again for every at-rule
    while i < n:
        while i < n and text[i] in _WS:
            i += 1
        if i >= n:
            break
        if text[i] == "@":  # @media, @page, @import ...: skipped, with their blocks
            if semicolon < i:
                semicolon = text.find(";", i)
                semicolon = n if semicolon < 0 else semicolon
            if next_brace < i:
                next_brace = text.find("{", i)
                next_brace = n if next_brace < 0 else next_brace
            if next_brace == n or semicolon < next_brace:
                i = semicolon + 1
                continue
            depth = 0
            k = next_brace
            while k < n:
                if text[k] == "{":
                    depth += 1
                elif text[k] == "}":
                    depth -= 1
                    if depth == 0:
                        break
                k += 1
            i = k + 1
            continue
        brace = text.find("{", i)
        if brace < 0:
            break
        close = text.find("}", brace)
        if close < 0:
            close = n
        declarations = _declarations(text[brace + 1:close])
        for selector in text[i:brace].split(","):
            selector = selector.strip(_WS)
            m = _SELECTOR.fullmatch(selector)
            if not selector or m is None:
                continue
            tag = _lower(m.group(1)) if m.group(1) and m.group(1) != "*" else None
            parts = _PART.findall(m.group(2))
            rules.append(_Rule(tag, [x[1:] for x in parts if x[0] == "#"], [x[1:] for x in parts if x[0] == "."],
                               len(rules), declarations))
        i = close + 1


_UA = """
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
"""


def _ua_rules() -> dict[str, list[tuple[str, str]]]:
    rules: list[_Rule] = []
    _stylesheet(_UA, rules)
    out: dict[str, list[tuple[str, str]]] = {}
    for rule in rules:
        out.setdefault(rule.tag or "", []).extend(rule.declarations)
    return out


_UA_RULES = _ua_rules()

_NAMED = {
    "black": (0, 0, 0), "silver": (192, 192, 192), "gray": (128, 128, 128), "grey": (128, 128, 128),
    "white": (255, 255, 255), "maroon": (128, 0, 0), "red": (255, 0, 0), "purple": (128, 0, 128),
    "fuchsia": (255, 0, 255), "magenta": (255, 0, 255), "green": (0, 128, 0), "lime": (0, 255, 0),
    "olive": (128, 128, 0), "yellow": (255, 255, 0), "navy": (0, 0, 128), "blue": (0, 0, 255),
    "teal": (0, 128, 128), "aqua": (0, 255, 255), "cyan": (0, 255, 255), "orange": (255, 165, 0),
    "darkgray": (169, 169, 169), "darkgrey": (169, 169, 169), "lightgray": (211, 211, 211),
    "lightgrey": (211, 211, 211), "brown": (165, 42, 42), "pink": (255, 192, 203), "gold": (255, 215, 0),
    "darkblue": (0, 0, 139), "darkred": (139, 0, 0), "darkgreen": (0, 100, 0),
}
_NUMBER = re.compile(r"([+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+))([a-z%]*)")
_TRANSPARENT = (-1.0, -1.0, -1.0)  # "no color"


def _color(value: str) -> tuple[float, float, float] | None:
    """A CSS color as RGB from 0 to 1, :data:`_TRANSPARENT`, or None if not one."""
    v = _lower(value.strip(_WS))
    if v == "transparent":
        return _TRANSPARENT
    if v in _NAMED:
        r, g, b = _NAMED[v]
        return (r / 255, g / 255, b / 255)
    if v.startswith("#") and all(c in "0123456789abcdef" for c in v[1:]):
        h = v[1:]
        if len(h) in (3, 4):
            h = "".join(c + c for c in h)
        if len(h) in (6, 8):
            return _on_white(int(h[0:2], 16) / 255, int(h[2:4], 16) / 255, int(h[4:6], 16) / 255,
                             int(h[6:8], 16) / 255 if len(h) == 8 else 1.0)
        return None
    if (v.startswith("rgb(") or v.startswith("rgba(")) and v.endswith(")"):
        inner = v[v.index("(") + 1:-1].replace(",", " ").replace("/", " ")
        parts = _split(inner)
        if len(parts) < 3:
            return None
        out = []
        for part in parts[:3]:
            m = _NUMBER.fullmatch(part)
            if m is None or m.group(2) not in ("", "%"):
                return None
            number = float(m.group(1))
            if m.group(2) == "%":
                number = number * 255 / 100
            out.append(min(255.0, max(0.0, number)) / 255)
        alpha = 1.0
        if len(parts) > 3:
            m = _NUMBER.fullmatch(parts[3])
            if m is None or m.group(2) not in ("", "%"):
                return None
            alpha = min(1.0, max(0.0, float(m.group(1)) / (100 if m.group(2) else 1)))
        return _on_white(out[0], out[1], out[2], alpha)
    return None


def _on_white(r: float, g: float, b: float, alpha: float) -> tuple[float, float, float]:
    """A color that lets some of what is behind it through, as it looks on white paper."""
    if alpha == 0:
        return _TRANSPARENT
    if alpha == 1:
        return (r, g, b)
    rest = 1 - alpha
    return (r * alpha + rest, g * alpha + rest, b * alpha + rest)


def _length(value: str, em: float, base: float) -> float | None:
    """A CSS length in points; None if not one. Numbers without a unit are pixels."""
    m = _NUMBER.fullmatch(_lower(value.strip(_WS)))
    if m is None:
        return None
    n = float(m.group(1))
    unit = m.group(2)
    if unit in ("", "px"):
        return n * 0.75
    if unit == "pt":
        return n
    if unit == "pc":
        return n * 12
    if unit == "in":
        return n * 72
    if unit == "cm":
        return n * 72 / 2.54
    if unit == "mm":
        return n * 72 / 25.4
    if unit == "em":
        return n * em
    if unit == "rem":
        return n * base
    if unit == "ex":
        return n * em / 2
    return None


_SIZES = {"xx-small": 0.5625, "x-small": 0.625, "small": 0.8125, "medium": 1.0, "large": 1.125, "x-large": 1.5,
          "xx-large": 2.0, "xxx-large": 3.0}
_FONT_TAG_SIZES = ["x-small", "small", "medium", "large", "x-large", "xx-large", "xxx-large"]
_LIST_TYPES = {"disc", "circle", "square", "decimal", "lower-alpha", "lower-latin", "upper-alpha", "upper-latin",
               "lower-roman", "upper-roman", "none"}
_TYPE_ATTR = {"1": "decimal", "a": "lower-alpha", "A": "upper-alpha", "i": "lower-roman", "I": "upper-roman",
              "disc": "disc", "circle": "circle", "square": "square"}


class _Style:
    __slots__ = ("family", "bold", "italic", "size", "color", "underline", "strike", "align", "line_height",
                 "lh_abs", "pre", "list_style", "rise", "display", "background", "margin", "padding",
                 "break_before", "break_after", "width", "width_pct", "height", "border", "rtl", "bidi",
                 "float", "clear", "contain", "border_box", "flex", "direction", "wrap", "justify", "align_items",
                 "align_self", "row_gap", "column_gap", "grow", "shrink", "basis", "basis_pct", "order", "min_width",
                 "max_width", "auto", "border_widths", "border_styles", "border_colors", "radii", "edges", "rule",
                 "min_height", "in_rtl")

    def __init__(self) -> None:
        self.family: list[str] = []
        self.bold = False
        self.italic = False
        self.size = 12.0
        self.color: tuple[float, float, float] | None = None
        self.underline = False
        self.strike = False
        self.align = "start"  # left, center, right, start, end or justify
        self.line_height = 1.2
        self.lh_abs: float | None = None
        self.pre = False
        self.list_style: str | None = None
        self.rise = 0.0
        self.display = "inline"
        self.background: tuple[float, float, float] | None = None
        self.margin = [0.0, 0.0, 0.0, 0.0]  # top, right, bottom, left
        self.padding = [0.0, 0.0, 0.0, 0.0]
        self.break_before = False
        self.break_after = False
        self.width: float | None = None
        self.width_pct: float | None = None
        self.height: float | None = None
        self.border = False
        self.rtl = False
        self.bidi = "normal"  # the unicode-bidi property
        self.float = "none"  # left, right or none
        self.clear = "none"  # left, right, both or none
        self.contain = False  # floats inside do not reach out of the block, nor do those outside reach in
        self.border_box = False  # the width includes the padding
        self.flex = False  # a flex container; the next ones are for it
        self.direction = "row"  # or column, row-reverse, column-reverse
        self.wrap = "nowrap"  # or wrap, wrap-reverse
        self.justify = "normal"
        self.align_items = "stretch"  # or start, end, center
        self.row_gap = 0.0
        self.column_gap = 0.0
        self.align_self = "auto"  # for what is in a flex container, as the next ones
        self.grow = 0.0
        self.shrink = 1.0
        self.basis: float | None = None  # both None: the width
        self.basis_pct: float | None = None
        self.order = 0
        self.min_width: float | None = None
        self.max_width: float | None = None
        self.auto = (False, False)  # whether the left and right margins are auto
        self.border_widths = [0.0] * 4  # as for margins
        self.border_styles = ["none"] * 4
        self.border_colors: list[tuple[float, float, float] | None] = [None] * 4  # None is the color of the text
        # Of each corner from the top left one on, clockwise: how far it reaches across and down, and whether
        # these are percentages.
        self.radii = [(0.0, False, 0.0, False)] * 4
        self.edges = [0.0, 0.0, 0.0, 0.0]  # the padding and the border of each side, when all is known
        self.rule = False  # something says how an hr looks
        self.min_height: float | None = None
        self.in_rtl = False  # what it is in goes from right to left

    def child(self) -> "_Style":
        """A new style with this one's inherited properties."""
        s = _Style()
        s.family = self.family
        s.bold = self.bold
        s.italic = self.italic
        s.size = self.size
        s.color = self.color
        s.underline = self.underline
        s.strike = self.strike
        s.align = self.align
        s.line_height = self.line_height
        s.lh_abs = self.lh_abs
        s.pre = self.pre
        s.list_style = self.list_style
        s.rise = self.rise
        s.rtl = s.in_rtl = self.rtl
        return s

    def side(self) -> str:
        """Where lines are aligned to: left, center or right; for ``justify``, where its last line is."""
        if self.align in ("start", "end"):
            return "right" if self.rtl == (self.align == "start") else "left"
        if self.align == "justify":
            return "right" if self.rtl else "left"
        return self.align

    def controls(self) -> tuple[str, str]:
        """The characters that open and close what ``unicode-bidi`` asks for (UAX #9)."""
        rtl = self.rtl
        if self.bidi == "embed":
            return "\u202b" if rtl else "\u202a", "\u202c"
        if self.bidi == "bidi-override":
            return "\u202e" if rtl else "\u202d", "\u202c"
        if self.bidi == "isolate":
            return "\u2067" if rtl else "\u2066", "\u2069"
        if self.bidi == "isolate-override":
            return "\u2067\u202e" if rtl else "\u2066\u202d", "\u202c\u2069"
        if self.bidi == "plaintext":
            return "\u2068", "\u2069"
        return "", ""


def _set_font_size(s: _Style, value: str, parent: _Style, base: float) -> None:
    v = _lower(value.strip(_WS))
    size: float | None
    if v in _SIZES:
        size = base * _SIZES[v]
    elif v == "smaller":
        size = parent.size / 1.2
    elif v == "larger":
        size = parent.size * 1.2
    elif v.endswith("%"):
        m = _NUMBER.fullmatch(v)
        size = parent.size * float(m.group(1)) / 100 if m is not None and m.group(2) == "%" else None
    else:
        size = _length(v, parent.size, base)
    if size is not None and size > 0:
        s.size = min(size, 1000.0)


def _box(values: list[str], em: float, base: float) -> list[float] | None:
    """The four sides of a ``margin`` or ``padding`` shorthand."""
    sides = []
    for v in values[:4]:
        length = 0.0 if _lower(v) == "auto" else _length(v, em, base)
        if length is None:
            return None
        sides.append(max(0.0, length))
    if not sides:
        return None
    if len(sides) == 1:
        return [sides[0]] * 4
    if len(sides) == 2:
        return [sides[0], sides[1], sides[0], sides[1]]
    if len(sides) == 3:
        return [sides[0], sides[1], sides[2], sides[1]]
    return sides


_BORDER_STYLES = {"none", "hidden", "solid", "dashed", "dotted", "double", "groove", "ridge", "inset", "outset"}
_BORDER_WIDTHS = {"thin": 0.75, "medium": 2.25, "thick": 3.75}


def _border_width(word: str, em: float, base: float) -> float | None:
    width = _BORDER_WIDTHS[word] if word in _BORDER_WIDTHS else _length(word, em, base)
    return None if width is None or width < 0 else width


def _border(s: _Style, name: str, value: str, base: float) -> None:
    """``border`` and its relatives, for all sides or one: ``name`` is without ``border-``."""
    sides = [0, 1, 2, 3]
    first, _, rest = name.partition("-")
    if first in _SIDES:
        sides, name = [_SIDES[first]], rest
    elif name.startswith("inline-start") or name.startswith("inline-end"):
        start = name.startswith("inline-start")
        sides, name = [1 if s.rtl == start else 3], name[13 if start else 11:]
    words = _values(value)
    if not words or len(words) > 4:
        return
    if name in ("width", "style", "color"):
        found: list[Any] = []
        for word in words:
            one: Any
            if name == "width":
                one = _border_width(_lower(word), s.size, base)
            elif name == "style":
                one = _lower(word) if _lower(word) in _BORDER_STYLES else None
            else:
                one = None if _lower(word) == "currentcolor" else _color(word)
                if one is None and _lower(word) != "currentcolor":
                    return
                found.append(one)
                continue
            if one is None:
                return
            found.append(one)
        into: list[Any] = s.border_widths if name == "width" else s.border_styles if name == "style" \
            else s.border_colors
        for side in sides:
            # One is for all sides, two for top and bottom and for left and right, and the left is as the right.
            at = side if len(sides) == 4 else 0
            into[side] = found[at if at < len(found) else at - 2 if at - 2 in range(len(found)) else 0]
        s.rule = True
    elif name == "":
        width, style = 2.25, "none"
        color: tuple[float, float, float] | None = None
        for word in words:
            low = _lower(word)
            length = _border_width(low, s.size, base)
            if low in _BORDER_STYLES:
                style = low
            elif length is not None:
                width = length
            elif low != "currentcolor":
                color = _color(word)
                if color is None:
                    return
        for side in sides:
            s.border_widths[side], s.border_styles[side], s.border_colors[side] = width, style, color
        s.rule = True


def _radii(s: _Style, name: str, value: str, base: float) -> None:
    """``border-radius``, or that of a corner."""
    halves = []
    for half in value.split("/"):
        found: list[tuple[float, bool]] = []
        for word in _split(_lower(half)):
            m = _NUMBER.fullmatch(word)
            percent = m is not None and m.group(2) == "%"
            length = float(m.group(1)) if m is not None and percent else _length(word, s.size, base)
            if length is None or length < 0:
                return
            found.append((length, percent))
        if not 0 < len(found) <= 4:
            return
        halves.append(found)
    if len(halves) > 2:
        return
    corner = _CORNERS.get(name)
    if corner is not None:
        across, down = halves[0][0], halves[0][-1]
        s.radii = [(*across, *down) if i == corner else radius for i, radius in enumerate(s.radii)]
        return

    def of(half: list[tuple[float, bool]], i: int) -> tuple[float, bool]:
        return half[i if i < len(half) else i - 2 if i - 2 in range(len(half)) else 0]

    s.radii = [(*of(halves[0], i), *of(halves[-1], i)) for i in range(4)]


_CORNERS = {"border-top-left-radius": 0, "border-top-right-radius": 1, "border-bottom-right-radius": 2,
            "border-bottom-left-radius": 3}


def _basis(s: _Style, v: str, base: float) -> bool:
    """Set ``flex-basis``; returns whether ``v`` is one."""
    m = _NUMBER.fullmatch(v)
    if v in ("auto", "content"):
        s.basis = s.basis_pct = None
    elif m is not None and m.group(2) == "%" and float(m.group(1)) >= 0:
        s.basis, s.basis_pct = None, float(m.group(1))
    else:
        length = _length(v, s.size, base)
        if length is None or length < 0:
            return False
        s.basis, s.basis_pct = length, None
    return True


def _factor(v: str) -> float | None:
    """A number of at least 0, or None."""
    m = _NUMBER.fullmatch(v)
    if m is None or m.group(2) != "" or not 0 <= float(m.group(1)) <= 1e6:
        return None
    return float(m.group(1))


def _flex(s: _Style, v: str, base: float) -> None:
    """The ``flex`` shorthand."""
    if v in ("none", "auto", "initial"):
        s.grow, s.shrink = float(v == "auto"), float(v != "none")
        s.basis = s.basis_pct = None
        return
    factors: list[float] = []
    basis: str | None = None
    for word in _split(v):
        factor = _factor(word)
        if factor is not None and len(factors) < 2:
            factors.append(factor)
        elif basis is None:
            basis = word
        else:
            return
    if not factors and basis is None:
        return
    if _basis(s, "0" if basis is None else basis, base):
        s.grow = factors[0] if factors else 1.0
        s.shrink = factors[1] if len(factors) > 1 else 1.0


_ALIGN = {"stretch": "stretch", "normal": "stretch", "flex-start": "start", "start": "start", "self-start": "start",
          "baseline": "start", "flex-end": "end", "end": "end", "self-end": "end", "center": "center"}
_JUSTIFY = {"normal", "stretch", "flex-start", "start", "left", "center", "flex-end", "end", "right", "space-between",
            "space-around", "space-evenly"}

_SIDES = {"top": 0, "right": 1, "bottom": 2, "left": 3}


def _set_auto(s: _Style, name: str, side: int, v: str) -> None:
    if name[0] == "m":
        left, right = s.auto
        s.auto = (v == "auto" if side == 3 else left, v == "auto" if side == 1 else right)


def _apply(s: _Style, name: str, value: str, parent: _Style, base: float) -> None:
    v = _lower(value)
    if name == "display":
        if v in ("none", "block", "inline", "list-item", "table"):
            s.display = v
            s.flex = False
        elif v in ("inline-block", "inline-flex", "inline-grid"):
            s.display = "inline"
            s.flex = False
        elif v in ("flex", "grid", "flow-root"):
            s.display = "block"
            s.contain = True
            s.flex = v == "flex"
    elif name in ("flex-direction", "flex-wrap", "flex-flow"):
        for word in _split(v):
            if word in ("row", "row-reverse", "column", "column-reverse") and name != "flex-wrap":
                s.direction = word
            elif word in ("nowrap", "wrap", "wrap-reverse") and name != "flex-direction":
                s.wrap = word
    elif name == "justify-content":
        if v in _JUSTIFY:
            s.justify = v
    elif name == "align-items":
        s.align_items = _ALIGN.get(v, s.align_items)
    elif name == "align-self":
        s.align_self = "auto" if v == "auto" else _ALIGN.get(v, s.align_self)
    elif name in ("gap", "grid-gap", "row-gap", "column-gap"):
        gaps = [0.0 if word == "normal" else _length(word, s.size, base) for word in _split(v)[:2]]
        if gaps and all(gap is not None and gap >= 0 for gap in gaps):
            if name != "column-gap":
                s.row_gap = gaps[0]  # type: ignore[assignment]
            if name != "row-gap":
                s.column_gap = gaps[-1]  # type: ignore[assignment]
    elif name == "flex":
        _flex(s, v, base)
    elif name == "flex-basis":
        _basis(s, v, base)
    elif name in ("flex-grow", "flex-shrink"):
        factor = _factor(v)
        if factor is not None:
            if name == "flex-grow":
                s.grow = factor
            else:
                s.shrink = factor
    elif name == "order":
        s.order = _int(v, s.order)
    elif name in ("min-width", "max-width", "min-height"):
        length = _length(v, s.size, base)
        if v in ("auto", "none") or (length is not None and length >= 0):
            if name == "min-height":
                s.min_height = length
            elif name == "min-width":
                s.min_width = length
            else:
                s.max_width = length
    elif name in ("float", "clear"):
        if v in ("inline-start", "inline-end"):
            v = "right" if parent.rtl == (v == "inline-start") else "left"
        if v in ("left", "right", "none") or (v == "both" and name == "clear"):
            if name == "float":
                s.float = v
            else:
                s.clear = v
    elif name in ("overflow", "overflow-x", "overflow-y"):
        if v in ("hidden", "auto", "scroll"):
            s.contain = True
        elif v in ("visible", "clip"):
            s.contain = False
    elif name == "box-sizing":
        if v in ("border-box", "content-box"):
            s.border_box = v == "border-box"
    elif name == "color":
        color = _color(value)
        if color is not None and color is not _TRANSPARENT:
            s.color = color
    elif name in ("background-color", "background"):
        for word in _values(value) if name == "background" else [value]:
            color = _color(word)
            if color is not None:
                s.background = None if color is _TRANSPARENT else color
                s.rule = True
                break
    elif name == "font-family":
        names = [_lower(f.strip(_WS + "\"'")) for f in value.split(",")]
        s.family = [f for f in names if f]
    elif name == "font-weight":
        if v in ("bold", "bolder"):
            s.bold = True
        elif v in ("normal", "lighter"):
            s.bold = False
        elif v.isdigit() and v.isascii():
            s.bold = len(v) > 9 or int(v) >= 600  # as in Java and .NET; int() limits its digits
    elif name == "font-style":
        if v in ("italic", "oblique"):
            s.italic = True
        elif v == "normal":
            s.italic = False
    elif name == "text-align":
        if v in ("left", "right", "center", "start", "end", "justify"):
            s.align = v
    elif name == "unicode-bidi":
        if v in ("normal", "embed", "isolate", "bidi-override", "isolate-override", "plaintext"):
            s.bidi = v
    elif name in ("text-decoration", "text-decoration-line"):
        words = _split(v)
        if "none" in words:
            s.underline = s.strike = False
        if "underline" in words:
            s.underline = True
        if "line-through" in words:
            s.strike = True
    elif name == "line-height":
        m = _NUMBER.fullmatch(v)
        if v == "normal":
            s.line_height, s.lh_abs = 1.2, None
        elif m is not None and m.group(2) == "":
            s.line_height, s.lh_abs = max(0.0, float(m.group(1))), None
        elif m is not None and m.group(2) == "%":
            s.lh_abs = max(0.0, s.size * float(m.group(1)) / 100)
        else:
            length = _length(v, s.size, base)
            if length is not None:
                s.lh_abs = max(0.0, length)
    elif name == "white-space":
        if v in ("pre", "pre-wrap", "break-spaces"):
            s.pre = True
        elif v in ("normal", "nowrap", "pre-line"):
            s.pre = False
    elif name in ("margin", "padding"):
        sides = _box(_split(value), s.size, base)
        if sides is not None:
            if name == "margin":
                s.margin = sides
                words = (_split(v) * 4)[:4] if len(_split(v)) != 3 else [*_split(v), _split(v)[1]]
                s.auto = (words[3] == "auto", words[1] == "auto")
            else:
                s.padding = sides
    elif (name.startswith("margin-") or name.startswith("padding-")) and name[name.index("-") + 1:] in _SIDES:
        sides = _box([value], s.size, base)
        if sides is not None:
            side = _SIDES[name[name.index("-") + 1:]]
            (s.margin if name[0] == "m" else s.padding)[side] = sides[0]
            _set_auto(s, name, side, v)
    elif name in ("margin-inline-start", "margin-inline-end", "padding-inline-start", "padding-inline-end"):
        sides = _box([value], s.size, base)
        if sides is not None:
            side = 1 if s.rtl == name.endswith("start") else 3
            (s.margin if name[0] == "m" else s.padding)[side] = sides[0]
            _set_auto(s, name, side, v)
    elif name in ("page-break-before", "break-before"):
        s.break_before = v in ("always", "page", "left", "right")
    elif name in ("page-break-after", "break-after"):
        s.break_after = v in ("always", "page", "left", "right")
    elif name == "vertical-align":
        if v == "sub":
            s.rise = parent.rise - parent.size * 0.2
        elif v == "super":
            s.rise = parent.rise + parent.size * 0.35
        elif v == "baseline":
            s.rise = parent.rise
    elif name in ("list-style-type", "list-style"):
        for word in _split(v):
            if word in _LIST_TYPES:
                s.list_style = word
                break
    elif name in ("width", "height"):
        m = _NUMBER.fullmatch(v)
        if name == "width" and m is not None and m.group(2) == "%":
            s.width_pct = max(0.0, float(m.group(1)))
            s.width = None
        else:
            length = _length(v, s.size, base)
            if length is not None and length >= 0:
                if name == "width":
                    s.width, s.width_pct = length, None
                else:
                    s.height = length
                    s.rule = True
    elif name == "border-radius" or name in _CORNERS:
        _radii(s, name, value, base)
    elif name.startswith("border-"):
        _border(s, name[7:], value, base)
    elif name == "border":
        _border(s, "", value, base)
        words = _values(v)
        s.border = bool(words) and "none" not in words and "hidden" not in words \
            and not any(_length(w, s.size, base) == 0 for w in words)


# -- layout ----------------------------------------------------------------

_STANDARD = {
    "helvetica": ("Helvetica", "Helvetica-Bold", "Helvetica-Oblique", "Helvetica-BoldOblique"),
    "times": ("Times-Roman", "Times-Bold", "Times-Italic", "Times-BoldItalic"),
    "courier": ("Courier", "Courier-Bold", "Courier-Oblique", "Courier-BoldOblique"),
}
_ALIASES = {
    "sans-serif": "helvetica", "arial": "helvetica", "helvetica neue": "helvetica", "verdana": "helvetica",
    "system-ui": "helvetica", "tahoma": "helvetica", "segoe ui": "helvetica",
    "serif": "times", "times new roman": "times", "times-roman": "times", "georgia": "times", "cambria": "times",
    "monospace": "courier", "courier new": "courier", "consolas": "courier", "menlo": "courier",
    "monaco": "courier", "ui-monospace": "courier",
}
_SKIP = {"­", "​", "﻿"}  # soft hyphen, zero-width space, BOM: not drawn

Font = StandardFont | TrueTypeFont


class _Part:
    """Text in one style (a word, part of one, or a space), or an image."""

    __slots__ = ("style", "link", "text", "width", "image", "height", "alt", "decorative", "segment", "start", "end")

    def __init__(self, style: _Style, link: str | None, text: str = "", width: float = 0.0,
                 image: Image | None = None, height: float = 0.0, alt: str = "") -> None:
        self.style = style
        self.link = link
        self.text = text
        self.width = width
        self.image = image
        self.height = height
        self.alt = alt
        self.decorative = False  # an image with alt="": not read out
        self.segment: _Segment | None = None  # where it is in complex text
        self.start = self.end = 0

    def slice(self, start: int, end: int) -> "_Part":
        """The characters from ``start`` to ``end`` of its segment, in its style."""
        assert self.segment is not None
        part = _Part(self.style, self.link, self.text)
        if self.image is None:
            part.text = "".join(map(chr, self.segment.chars[start:end]))
        else:
            part.width, part.image, part.height, part.alt = self.width, self.image, self.height, self.alt
            part.decorative = self.decorative
        part.segment, part.start, part.end = self.segment, start, end
        return part


class _Segment:
    """The text of a paragraph up to a line break: what the bidirectional algorithm works on.
    An image is one character in it. The controls that elements ask for are only here."""

    def __init__(self, rtl: bool) -> None:
        self.chars: list[int] = []
        self.parts: list[_Part] = []
        self.rtl = rtl
        self.plain = False  # the direction is that of the first letter
        self._paragraph: Paragraph | None = None
        self._in_fonts: dict[int, Paragraph] = {}

    def is_complex(self) -> bool:
        return self.rtl or any(_unicode.is_ignorable(c) and not 0x202A <= c <= 0x2069 for c in self.chars) \
            or _unicode.is_complex("".join(map(chr, self.chars)))

    def paragraph(self, font: "Font") -> Paragraph:
        if self._paragraph is None:
            self._paragraph = Paragraph(font, "".join(map(chr, self.chars)), False,
                                        -1 if self.plain else int(self.rtl))
        found = self._in_fonts.get(id(font))
        if found is None:
            found = self._in_fonts[id(font)] = self._paragraph.in_font(font)
        return found


class _TableRow:
    """A row of a table, and those of its part of the table: ``thead``, ``tbody`` or ``tfoot``."""

    __slots__ = ("node", "style", "group", "index")

    def __init__(self, node: _Node, style: _Style, group: list["_TableRow"], index: int) -> None:
        self.node = node
        self.style = style
        self.group = group
        self.index = index  # in the group

    def span(self, cell: _Node) -> int:
        """How many rows a cell of the row spans: as it says, but not past the group; 0 is up to its end."""
        left = len(self.group) - self.index
        span = _int(cell.attrs.get("rowspan", ""), 1)
        return left if span == 0 else min(max(span, 1), left)


class _Atom:
    """What lines break between: a word (perhaps in several styles, with images)."""

    __slots__ = ("space", "parts", "anchors", "width", "floats")

    def __init__(self, space: _Part | None, parts: list[_Part], anchors: list[str], width: float,
                 floats: list["_Box"] | None = None) -> None:
        self.space = space  # the space before it, if any
        self.parts = parts
        self.anchors = anchors
        self.width = width
        self.floats = floats or []  # those that come before it, or in it; there may be no parts then


class _Box:
    """An element laid out on its own, at a place that others leave to it: a float."""

    __slots__ = ("node", "style", "link", "width", "height", "clear")

    def __init__(self, node: _Node, style: _Style, link: str | None, width: float, height: float) -> None:
        self.node = node
        self.style = style
        self.link = link  # the address of the link it is in
        self.width = width  # with its margins, as its height
        self.height = height
        self.clear = style.clear


class _Item:
    """What is in a flex container, with its widths; they include its margins."""

    __slots__ = ("node", "style", "auto", "align", "grow", "shrink", "inner", "base", "least", "most", "width", "frozen")

    def __init__(self, node: _Node, style: _Style) -> None:
        self.node = node
        self.style = style
        self.auto = style.auto
        self.align = style.align_self
        self.grow = style.grow
        self.shrink = style.shrink
        self.inner = 0.0  # its padding and margins
        self.base = 0.0  # its width before it grows or shrinks
        self.least = 0.0
        self.most = math.inf
        self.width = 0.0
        self.frozen = False


class _Beside:
    """A float drawn on this page: what comes after it keeps clear of it."""

    __slots__ = ("left", "edge", "top", "bottom")

    def __init__(self, left: bool, edge: float, top: float, bottom: float) -> None:
        self.left = left  # at the left side
        self.edge = edge  # the side of it that faces the text
        self.top = top
        self.bottom = bottom


class _Frame:
    """The box of a block that has an edge or a background: where it is on the page, and the style it has.
    One that begins on a page and ends on another has a part on each."""

    __slots__ = ("style", "left", "right", "gap", "collapses", "page", "at", "top", "first", "done")

    def __init__(self, style: _Style, left: float, right: float, collapses: bool) -> None:
        self.style = style
        self.left = left
        self.right = right
        self.gap = 0.0  # while it waits for its place: the margin before it
        self.collapses = collapses  # the margins of what is first in it come before it
        self.page: Page | None = None
        self.at = 0  # where in the content of the page it is painted: below what is in it
        self.top = 0.0
        self.first = True  # the part on this page is the first one
        self.done = 0.0  # how high its parts on other pages are

    def paint(self, low: float, last: bool) -> None:
        """Draw the part on this page, which ends at ``low``."""
        s = self.style
        page = self.page
        assert page is not None
        top, left, right = self.top, self.left, self.right
        if top - low <= _NEAR or right - left <= _NEAR:
            return
        widths = [s.border_widths[0] if self.first else 0.0, s.border_widths[1],
                  s.border_widths[2] if last else 0.0, s.border_widths[3]]
        if s.background is None and not any(w > 0 and c is not _TRANSPARENT for w, c in zip(widths, s.border_colors)):
            return
        for i, room in ((0, top - low), (1, right - left)):  # borders do not reach out of the box
            if widths[i] + widths[i + 2] > room:
                scale = room / (widths[i] + widths[i + 2])
                widths[i], widths[i + 2] = widths[i] * scale, widths[i + 2] * scale
        content = page.content
        page.content = ContentBuilder()
        with marked(page, "Artifact"):
            c = page.content.save_state()
            radii = _corners(s, right - left, top - low, self.first, last)
            if s.background is not None:
                c.set_fill_rgb(*s.background)
                _outline(c, left, low, right, top, radii)
                c.fill()
            _borders(c, s, left, low, right, top, widths, radii)
            c.restore_state()
        data = page.content.data
        page.content = content
        content._insert(self.at, data)


_Radii = list[tuple[float, float]]


def _corners(s: _Style, width: float, height: float, first: bool, last: bool) -> _Radii:
    """How far each corner reaches across and down. Where the box goes on on another page, corners are square."""
    radii = []
    for i, (across, of_width, down, of_height) in enumerate(s.radii):
        x = width * across / 100 if of_width else across
        y = height * down / 100 if of_height else down
        radii.append((x, y) if x > 0 and y > 0 and (first if i < 2 else last) else (0.0, 0.0))
    scale = 1.0
    for room, a, b in ((width, radii[0][0], radii[1][0]), (width, radii[3][0], radii[2][0]),
                       (height, radii[0][1], radii[3][1]), (height, radii[1][1], radii[2][1])):
        if a + b > room:
            scale = min(scale, room / (a + b))
    return [(x * scale, y * scale) for x, y in radii]


_ARC = 0.5522847498307936  # how far the control points of a quarter of a circle are


def _outline(c: ContentBuilder, x0: float, y0: float, x1: float, y1: float, radii: _Radii,
             away: Sequence[float] = (0.0, 0.0, 0.0, 0.0)) -> None:
    """Add a rectangle with rounded corners to the path. Its sides, between the corners, can be ``away``
    from where they belong."""
    top, right, bottom, left = away
    if all(radius == (0.0, 0.0) for radius in radii) and not any(away):
        c.rectangle(x0, y0, x1 - x0, y1 - y0)
        return
    (ax, ay), (bx, by), (cx, cy), (dx, dy) = radii
    k = 1 - _ARC
    c.move_to(x0 + ax, y1)
    if top > 0:
        c.line_to(x0 + ax, y1 + top).line_to(x1 - bx, y1 + top)
    c.line_to(x1 - bx, y1)
    if bx > 0:
        c.curve_to(x1 - bx * k, y1, x1, y1 - by * k, x1, y1 - by)
    if right > 0:
        c.line_to(x1 + right, y1 - by).line_to(x1 + right, y0 + cy)
    c.line_to(x1, y0 + cy)
    if cx > 0:
        c.curve_to(x1, y0 + cy * k, x1 - cx * k, y0, x1 - cx, y0)
    if bottom > 0:
        c.line_to(x1 - cx, y0 - bottom).line_to(x0 + dx, y0 - bottom)
    c.line_to(x0 + dx, y0)
    if dx > 0:
        c.curve_to(x0 + dx * k, y0, x0, y0 + dy * k, x0, y0 + dy)
    if left > 0:
        c.line_to(x0 - left, y0 + dy).line_to(x0 - left, y1 - ay)
    c.line_to(x0, y1 - ay)
    if ax > 0:
        c.curve_to(x0, y1 - ay * k, x0 + ax * k, y1, x0 + ax, y1)
    c.close_path()


def _inset(c: ContentBuilder, box: tuple[float, float, float, float], widths: list[float], part: float,
           radii: _Radii, away: Sequence[float] = (0.0, 0.0, 0.0, 0.0)) -> None:
    """Add the outline that is ``part`` of the way through the border to the path."""
    x0, y0, x1, y1 = box
    top, right, bottom, left = (w * part for w in widths)
    if x1 - right - (x0 + left) <= _NEAR or y1 - top - (y0 + bottom) <= _NEAR:
        return
    inner = []
    for (x, y), across, down in zip(radii, (left, right, right, left), (top, top, bottom, bottom)):
        inner.append((x - across, y - down) if x > across and y > down else (0.0, 0.0))
    _outline(c, x0 + left, y0 + bottom, x1 - right, y1 - top, inner, away)


def _borders(c: ContentBuilder, s: _Style, x0: float, y0: float, x1: float, y1: float, widths: list[float],
             radii: _Radii) -> None:
    """Draw the borders of a box, which are ``widths`` wide."""
    box = (x0, y0, x1, y1)
    text = s.color if s.color is not None else (0.0, 0.0, 0.0)
    colors = [text if color is None else color for color in s.border_colors]
    sides = [i for i in range(4) if widths[i] > 0]
    if not sides:
        return
    color, style = colors[sides[0]], s.border_styles[sides[0]]
    alike = all(colors[i] == color and s.border_styles[i] == style for i in sides)
    if alike and color is _TRANSPARENT:
        return
    broken = style in ("dashed", "dotted")
    rounded = any(radius != (0.0, 0.0) for radius in radii)
    if alike and not broken and len(sides) == 4:
        c.set_fill_rgb(*color)
        for outer, inner in ((0.0, 1 / 3), (2 / 3, 1.0)) if style == "double" else ((0.0, 1.0),):
            _inset(c, box, widths, outer, radii)
            _inset(c, box, widths, inner, radii)
            c.fill_even_odd()
        return
    if alike and rounded and len(sides) == 4 and widths.count(widths[0]) == 4:
        width = widths[0]
        c.set_stroke_rgb(*color).set_line_width(width)
        if style == "dotted":
            c.set_line_cap(1).set_dash([0.0, 2 * width])
        else:
            c.set_dash([2 * width, width])
        _inset(c, box, widths, 0.5, radii)
        c.stroke()
        return
    top, right, bottom, left = widths
    # How many times as wide the borders can be until they meet.
    reach = min((x1 - x0) / (left + right) if left + right > 0 else math.inf,
                (y1 - y0) / (top + bottom) if top + bottom > 0 else math.inf)
    for i in sides:
        color, style, width = colors[i], s.border_styles[i], widths[i]
        if color is _TRANSPARENT:
            continue
        if style in ("dashed", "dotted"):
            half = width / 2
            length = y1 - y0 if i % 2 else x1 - x0
            c.save_state().set_stroke_rgb(*color).set_line_width(width)
            start = 0.0
            if style == "dotted":  # round dots, from one corner to the other
                start = min(half, length / 2)
                count = max(2.0, math.floor(length / (2 * width) + 0.5))
                c.set_line_cap(1).set_dash([0.0, max((length - 2 * start) / (count - 1), 0.01)])
            else:  # a dash at each end
                dash = width * (2 if width >= 2.25 else 3)
                count = math.floor((length + dash / 2) / (1.5 * dash) + 0.5)
                if count >= 2:
                    c.set_dash([dash, max((length - count * dash) / (count - 1), 0.01)])
            if i % 2:
                x = x1 - half if i == 1 else x0 + half
                c.move_to(x, y1 - start).line_to(x, y0 + start)
            else:
                y = y0 + half if i == 2 else y1 - half
                c.move_to(x0 + start, y).line_to(x1 - start, y)
            c.stroke().restore_state()
            continue
        rings = ((0.0, 1 / 3), (2 / 3, 1.0)) if style == "double" else ((0.0, 1.0),)
        if rounded:  # all that is nearer to this side than to the others, where the border is
            # Two outlines at the same place would leave a thin line: where there is no border, they are outside.
            away = [3.0 if width == 0 else 0.0 for width in widths]
            corners = [(0.0, 0.0) if away[j] > 0 and away[(j + 3) % 4] > 0 else radii[j]
                       for j in range(4)]
            c.save_state()
            _outline(c, x0, y0, x1, y1, radii)
            c.clip().end_path()
            for ring in rings:
                _inset(c, box, widths, ring[0], corners, away)
                _inset(c, box, widths, ring[1], corners, away)
            c.clip(even_odd=True).end_path()
            rings = ((0.0, reach),)
        c.set_fill_rgb(*color)
        for ring in rings:
            ends = []
            for part in ring:
                ends.append(((x0 + left * part, y1 - top * part), (x1 - right * part, y1 - top * part),
                                (x1 - right * part, y0 + bottom * part), (x0 + left * part, y0 + bottom * part)))
            j = (i + 1) % 4
            c.move_to(*ends[0][i]).line_to(*ends[0][j]).line_to(*ends[1][j]).line_to(*ends[1][i])
            c.close_path().fill()
        if rounded:
            c.restore_state()


class _Line:
    __slots__ = ("parts", "anchors", "width", "full")

    def __init__(self) -> None:
        self.parts: list[_Part] = []
        self.anchors: list[str] = []
        self.width = 0.0
        self.full = False  # the text goes on on the next line, and not because of a line break


class _Layout:
    def __init__(self, document: "Document", width: float, height: float, margins: Sequence[float], font: str,
                 size: float, fonts: Mapping[str, Sequence[TrueTypeFont | None]], base_dir: str | None,
                 bookmarks: bool, rules: _Rules) -> None:
        self.doc = document
        self.page_width = width
        self.page_height = height
        self.top = height - margins[0]
        self.bottom = margins[2]
        self.left = margins[3]
        self.right = width - margins[1]
        self.base = size
        self.fonts = {_lower(k): v for k, v in fonts.items()}
        self.default_family = _lower(font)
        self.base_dir = base_dir
        self.bookmarks = bookmarks
        self.rules = rules
        self.font_cache: dict[tuple[tuple[str, ...], bool, bool], Font] = {}
        self.images: dict[str, Image | None] = {}
        self.page: Page = document.add_page(width, height)
        self.y = self.top
        self.pending = 0.0  # a vertical margin not yet applied: margins collapse
        self.page_used = False
        self.force_break = False
        self.frames: list[_Frame] = []  # the boxes that what comes now is in, each in the one before it
        # Those that have no place yet: they get it with what is first in them, for no page to end between the
        # two. ``lead`` is the space they take before it: their margins and upper edges.
        self.waiting: list[_Frame] = []
        self.lead = 0.0
        self.pending_anchors: list[str] = []
        self.pending_headings: list[tuple[int, str]] = []
        self.marker: tuple[str, _Style, float] | None = None  # its text and style, and its edge next to the item
        self.anchors: dict[str, tuple[Page, float]] = {}
        # The links drawn: their page, rectangle, address, and in a tagged document their element and text.
        self.links: list[tuple[Page, float, float, float, float, str, _Element | None, str]] = []
        self.link: tuple[str, _Element] | None = None  # the address and element of the link text drawn last
        self.outline: list[tuple[int, Bookmark]] = []
        self.lists: list[list[Any]] = []  # [ordered, type, counter]
        self.element: _Element | None = None  # the structure element of the paragraph being drawn
        self.floats: list[_Beside] = []
        # What floats draw, and the lowest edge of theirs. It waits until no background can be painted over it.
        self.over: list[bytes] = []
        self.over_bottom = 0.0
        self.tallest = self.top - self.bottom
        self.depth = 0  # how many boxes the layout is in
        self.nested = 0  # these, and the floats that are too high to be one
        self.fixed = False  # in a box, where pages do not end
        self.within: str | None = None  # the address of the link that the box is in
        self.sizing = False  # only looking for widths
        # What is known of the elements in the box being laid out, and whether it is still needed after the box.
        self.hold = 0
        self.styles: dict[int, _Style] = {}
        self.widths: dict[int, tuple[float, float]] = {}
        self.heights: dict[tuple[int, float], float] = {}
        self.items: dict[int, list[tuple[_Node, _Style]]] = {}
        # The pages, and which one this is. Columns next to each other go on on the same ones.
        self.pages = [self.page]
        self.at = 0
        # For each row of columns, what was drawn before on the pages that it is on.
        self.captures: list[dict[int, ContentBuilder]] = []
        self.fill = 0.0  # how high the next box is at least
        self.work = _Work()  # what its tables take, with those that are only measured

    # -- styles and fonts

    def style(self, node: _Node, parent: _Style, parent_tag: str) -> _Style:
        if self.depth == 0 and not self.sizing:
            return self.find_style(node, parent, parent_tag)
        found = self.styles.get(id(node))
        if found is None:
            found = self.styles[id(node)] = self.find_style(node, parent, parent_tag)
        return found

    def find_style(self, node: _Node, parent: _Style, parent_tag: str) -> _Style:
        s = parent.child()
        s.border_widths = [_BORDER_WIDTHS["medium"]] * 4  # if they have a style
        declarations: list[tuple[str, str]] = list(_UA_RULES.get(node.tag, ()))
        if node.tag in ("ul", "ol") and parent_tag in ("li", "ul", "ol"):
            declarations += [("margin-top", "0"), ("margin-bottom", "0")]
        if node.tag == "a" and "href" in node.attrs:
            declarations += [("color", "#0000ee"), ("text-decoration", "underline")]
        a = node.attrs
        direction = _lower(a.get("dir", "").strip(_WS))
        if direction not in ("ltr", "rtl", "auto") and node.tag == "bdi":
            direction = "auto"
        if direction in ("ltr", "rtl", "auto"):
            rtl = _first_direction(node) == 1 if direction == "auto" else direction == "rtl"
            declarations.append(("direction", "rtl" if rtl else "ltr"))
            declarations.append(("unicode-bidi", "isolate-override" if node.tag == "bdo" else "isolate"))
        if "hidden" in a:
            declarations.append(("display", "none"))
        if "align" in a and node.tag in ("p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "td", "th", "tr",
                                          "caption"):
            declarations.append(("text-align", a["align"]))
        if "bgcolor" in a:
            declarations.append(("background-color", a["bgcolor"]))
        if node.tag == "font":
            if "color" in a:
                declarations.append(("color", a["color"]))
            if "face" in a:
                declarations.append(("font-family", a["face"]))
            if a.get("size", "") in ("1", "2", "3", "4", "5", "6", "7"):
                declarations.append(("font-size", _FONT_TAG_SIZES[int(a["size"]) - 1]))
        if node.tag in ("img", "table", "hr"):
            for key in ("width", "height"):
                if key in a and (key == "width" or node.tag != "hr"):
                    declarations.append((key, a[key]))
            if node.tag != "hr" and _lower(a.get("align", "").strip(_WS)) in ("left", "right"):
                declarations.append(("float", a["align"].strip(_WS)))
        if node.tag == "br" and "clear" in a:
            clear = _lower(a["clear"].strip(_WS))
            declarations.append(("clear", "both" if clear == "all" else clear))
        if node.tag == "table" and "border" in a:
            declarations.append(("border", "none" if a["border"].strip(_WS) in ("", "0") else "1px"))
        if node.tag in ("ol", "ul", "li") and a.get("type", "") in _TYPE_ATTR:
            declarations.append(("list-style-type", _TYPE_ATTR[a["type"]]))
        for rule in self.rules.matching(node):
            declarations += rule.declarations
        if "style" in a:
            declarations += _declarations(a["style"])
        for name, value in declarations:  # first what other declarations depend on
            if name == "font-size":
                _set_font_size(s, value, parent, self.base)
            elif name == "direction" and _lower(value) in ("ltr", "rtl"):
                s.rtl = _lower(value) == "rtl"
        for name, value in declarations:
            if name != "font-size":
                _apply(s, name, value, parent, self.base)
        if s.display == "table" or node.tag == "table":
            s.border_styles = ["none"] * 4  # those are its cells'
        if node.tag in ("img", "table"):  # these do not vanish
            s.width, s.height = s.width or None, s.height or None
        for i in range(4):
            if s.border_styles[i] in ("none", "hidden"):
                s.border_widths[i] = 0.0
            s.edges[i] = s.padding[i] + s.border_widths[i]
        return s

    def font(self, s: _Style) -> Font:
        key = (tuple(s.family), s.bold, s.italic)
        font = self.font_cache.get(key)
        if font is None:
            font = self.font_cache[key] = self._find_font(s)
        return font

    def _find_font(self, s: _Style) -> Font:
        variant = (1 if s.bold else 0) + (2 if s.italic else 0)  # regular, bold, italic, bold italic
        for name in [*s.family, self.default_family, "helvetica"]:
            if name in self.fonts:
                family = self.fonts[name]
                for v in (variant, variant & 1, variant & 2, 0):
                    if v < len(family) and family[v] is not None:
                        return family[v]  # type: ignore[return-value]
            name = _ALIASES.get(name, name)
            if name in _STANDARD:
                return standard_font(_STANDARD[name][variant])
        raise AssertionError("helvetica is always found")

    @staticmethod
    def clean(font: Font, text: str) -> str:
        """``text`` with the characters ``font`` cannot show replaced by ``?``; line breaks stay."""
        if font.can_encode(text):
            return text
        question = "?" if font.can_encode("?") else ""
        return "".join(ch if ch == "\n" or font.can_encode(ch) else question for ch in text)

    def width(self, s: _Style, text: str) -> float:
        font = self.font(s)
        return font.line(self.clean(font, text)).width * s.size / 1000

    def metrics(self, s: _Style) -> tuple[float, float]:
        """Height above and below the baseline of a line box for ``s``, half-leading included."""
        font = self.font(s)
        ascent = font.ascent * s.size / 1000
        descent = -font.descent * s.size / 1000
        leading = s.lh_abs if s.lh_abs is not None else s.line_height * s.size
        half = (leading - (ascent + descent)) / 2
        return ascent + half + s.rise, descent + half - s.rise

    # -- pages

    def next_page(self) -> Page:
        """The page after this one: a new one, or one that a column before this one has made."""
        self.at += 1
        if self.at == len(self.pages):
            self.pages.append(self.doc.add_page(self.page_width, self.page_height))
        page = self.pages[self.at]
        self.capture(page)
        return page

    def capture(self, page: Page) -> None:
        """Keep what is drawn on ``page`` from now on apart, for the rows of columns it is in."""
        for captured in self.captures:
            if self.at not in captured:
                captured[self.at] = page.content
                page.content = ContentBuilder()

    def new_page(self) -> None:
        self.flush(self.page)
        self.break_frames()
        self.floats = []
        self.page = self.next_page()
        self.resume_frames(self.page)
        self.y = self.top
        self.pending = 0.0
        for frame in self.waiting:
            self.lead -= frame.gap
            frame.gap = 0.0
        self.page_used = False

    def break_frames(self) -> None:
        """Draw the parts of the boxes that are on this page: they go on on the next one."""
        for frame in reversed(self.frames):
            frame.paint(self.bottom, False)
            frame.done += max(0.0, frame.top - self.bottom)

    def resume_frames(self, page: Page) -> None:
        for frame in self.frames:
            frame.page, frame.at, frame.top, frame.first = page, page.content._size, self.top, False

    def next_table_page(self) -> Page:
        """As :meth:`next_page`, in a table."""
        self.break_frames()
        page = self.next_page()
        self.resume_frames(page)
        return page

    def next_top(self) -> float:
        """Where what comes next goes, if this page has room for it."""
        return self.y - self.lead - self.pending

    def advance(self, dy: float) -> None:
        """Move down ``dy``."""
        if dy <= 0:
            return
        if self.over and self.y <= self.over_bottom + _NEAR:
            self.flush(self.page)
        self.y -= dy

    def down(self, dy: float) -> None:
        """As :meth:`advance`, but not past the end of the page."""
        if self.y - dy >= self.bottom:
            self.advance(dy)

    def settle(self) -> None:
        """Take up the pending space if there is room; if not, what comes next starts a page."""
        if self.next_top() >= self.bottom:
            self.leave()

    def wait(self, frame: _Frame) -> None:
        """What comes next is in ``frame``."""
        if not frame.collapses:
            self.fix_margin()
            frame.gap += self.pending
            self.lead += self.pending + frame.style.edges[0]
            self.pending = 0.0
        self.waiting.append(frame)

    def fix_margin(self) -> None:
        """The pending margin does not grow any more: put it before the boxes that it goes through."""
        i = len(self.waiting)
        while i > 0 and self.waiting[i - 1].collapses:
            i -= 1
            self.waiting[i].collapses = False
        if i < len(self.waiting):
            self.waiting[i].gap += self.pending
            self.lead += self.pending
            self.pending = 0.0

    def leave(self, height: float = 0.0) -> None:
        """Take up the pending space, and give the boxes that wait their place: margins that follow come
        after it. If there are ``height`` points for what is next on the page, they stay."""
        room = math.inf if self.fixed else max(0.0, self.y - self.bottom - height)
        self.fix_margin()
        for frame in self.waiting:
            gap = min(frame.gap, room)
            self.advance(gap)
            room -= gap
            frame.page, frame.at, frame.top = self.page, self.page.content._size, self.y
            self.frames.append(frame)
            edge = min(frame.style.edges[0], room)
            self.advance(edge)
            room -= edge
            if edge > 0:
                self.page_used = True
        self.waiting = []
        self.lead = 0.0
        self.advance(min(self.pending, room))
        self.pending = 0.0

    def some_lines(self, s: _Style) -> float:
        """The room that margins leave at least, before what can go on on the next page."""
        return min(self.tallest / 2, 4 * s.size)

    def finish_frame(self, frame: _Frame, closed: bool, low: float | None) -> None:
        """The end of a box: its lower edge, and then it is drawn. ``closed`` if margins do not go through
        its lower edge; it reaches down to ``low`` at least."""
        s = frame.style
        edge = s.edges[2]
        height = s.height if s.height is not None and s.height >= (s.min_height or 0.0) else s.min_height or 0.0
        if s.border_box:
            height -= s.edges[0] + edge
        closed = closed or edge > 0 or height > 0
        if self.waiting:  # there is nothing in it
            if frame.collapses and not closed:
                self.waiting.pop()
                return
            needed = max(height, 0.0) + edge
            self.fit(needed if needed <= self.tallest - self.lead else 0.0)
            self.leave(edge)
        if closed:
            self.down(self.pending)
            self.pending = 0.0
            rest = height - (frame.done + frame.top - self.y - s.edges[0])
            if rest > 0:
                self.advance(rest if self.fixed else min(rest, max(0.0, self.y - edge - self.bottom)))
            if low is not None and self.y - edge > low:
                self.advance(self.y - edge - low)
            if not self.fixed and self.y - edge < self.bottom:  # the padding gives way, but not the border
                if self.y - s.border_widths[2] < self.bottom - _NEAR:
                    self.new_page()
                    edge = s.border_widths[2]
                else:
                    edge = self.y - self.bottom
            self.advance(edge)
        frame.paint(self.y, True)
        if frame.top - self.y > _NEAR:
            self.page_used = True
        self.frames.pop()

    def flush(self, page: Page) -> None:
        """Draw what floats have left for later."""
        for data in self.over:
            page.content.raw(data)
        self.over = []

    def fit(self, height: float) -> None:
        """Go on to a new page if this one does not have room for ``height`` points."""
        if self.page_used and not self.fixed \
                and (self.force_break or self.next_top() - height < self.bottom):
            self.new_page()
        self.force_break = False

    def ensure(self, height: float) -> None:
        """Make room for ``height`` points, on a new page if this one is full, and apply the pending margin."""
        self.fit(height)
        self.leave(height)

    def placed(self, top: float) -> None:
        """Something is drawn from ``top`` down: anchors and headings waiting for a place get it."""
        self.page_used = True
        for name in self.pending_anchors:
            self.anchors.setdefault(name, (self.page, top))
        self.pending_anchors = []
        for level, title in self.pending_headings:
            while self.outline and self.outline[-1][0] >= level:
                self.outline.pop()
            if self.outline:
                bookmark = self.outline[-1][1].add(title, self.page, top)
            else:
                bookmark = self.doc.add_bookmark(title, self.page, top)
            self.outline.append((level, bookmark))
        self.pending_headings = []

    # -- blocks

    def flow(self, node: _Node, s: _Style, tag: str) -> None:
        """Lay out the children of a block: runs of inline content as paragraphs, and blocks."""
        items: list[tuple[Any, ...]] = []
        for kid in node.kids:
            if isinstance(kid, str):
                items.append(("text", kid, s, self.within))
                continue
            ks = self.style(kid, s, node.tag)
            if ks.display == "none":
                continue
            if self.is_float(kid, ks):
                box = self.box(kid, ks, self.within)
                if box.height <= self.tallest:
                    items.append(("float", box))
                    continue
                self.paragraph(items, s, tag)  # it needs pages of its own
                items = []
                self.tall(box, node.tag)
                continue
            if ks.display in ("block", "list-item", "table"):
                self.paragraph(items, s, tag)
                items = []
                self.block(kid, ks, node.tag)
            else:
                self.inline(kid, ks, self.within, items)
        self.paragraph(items, s, tag)

    def block(self, node: _Node, s: _Style, parent_tag: str, boxed: bool = False) -> None:
        fill, self.fill = self.fill, 0.0
        begin_y = self.y
        tag = node.tag
        if s.break_before:
            self.force_break = True
        table = s.display == "table" or tag == "table"
        self.pending = max(self.pending, s.margin[0] + (s.padding[0] if table else 0.0))
        saved = (self.left, self.right)
        self.left += min(s.margin[3], max(0.0, self.right - self.left - 1))  # what is in it stays on the page
        self.right = max(self.right - s.margin[1], self.left + 1)
        cleared = self.clear(s.clear)
        start = (self.page, self.y, self.lead, self.pending)
        if (s.contain or table or tag == "hr") and self.beside():
            self.make_way(node, s)
        if tag == "img" and not boxed and (s.background is not None or max(s.edges) > 0):
            s, outer = self.sized(node, s, self.within, self.right - self.left)
            self.narrow(s, (outer or 0.0) - s.margin[1] - s.margin[3])
        elif not boxed and not table and tag != "img":
            self.narrow(s, self.width_of(s, saved[1] - saved[0]))
        outside = self.floats
        first_page = self.page
        if s.contain:
            self.floats = []
        frame: _Frame | None = None
        closed = boxed or s.contain
        if not table and (closed or s.background is not None or max(s.edges[0], s.edges[2]) > 0
                          or max(s.border_widths) > 0 or s.height is not None or s.min_height is not None):
            frame = _Frame(s, self.left, self.right, not closed and s.edges[0] == 0)
            self.wait(frame)
        self.left += min(s.edges[3], max(0.0, self.right - self.left - 1))
        self.right = max(self.right - s.edges[1], self.left + 1)
        if "id" in node.attrs:
            self.pending_anchors.append(node.attrs["id"])
        if tag in _HEADINGS and self.bookmarks:
            title = " ".join(_split(_plain(node)))
            if title:
                self.pending_headings.append((int(tag[1]), title))
        group = None
        structure = {"ul": "L", "ol": "L", "li": "LI", "blockquote": "BlockQuote"}.get(tag)
        if structure is not None and self.doc.tagged:
            group = self.doc.group(structure)
            group.__enter__()
        flex = s.flex and self.nested < _MAX_BOXES
        if tag in ("ul", "ol"):
            ordered = tag == "ol"
            start = _int(node.attrs.get("start", ""), 1) if ordered else 1
            self.lists.append([ordered, s.list_style, start])
            if flex:
                self.flex(node, s)
            else:
                self.flow(node, s, "P")
            self.lists.pop()
        elif s.display == "list-item":
            self.list_item(node, s)
        elif s.display == "table" or tag == "table":
            self.table(node, s)
        elif tag == "hr" and s.rule:
            pass  # it is its box
        elif tag == "hr":
            self.ensure(1)
            top = self.y
            self.placed(top)
            self.advance(1)
            self.page.draw_line(self.left, top - 0.5, self.right, top - 0.5, width=1, color=(0.5, 0.5, 0.5))
        elif tag == "img":
            items: list[tuple[Any, ...]] = []
            self.inline(node, s, self.within, items)
            self.paragraph(items, s, "P")
        elif flex:
            self.flex(node, s)
        else:
            paragraph = "H" + tag[-1] if tag.lstrip("#") in _HEADINGS else "P"  # "#" is for text in it
            self.flow(node, s, paragraph)
        if group is not None:
            group.__exit__(None, None, None)
        self.left, self.right = saved
        if s.contain and self.clear("both"):
            self.leave()
        if frame is not None:
            self.finish_frame(frame, closed, begin_y - fill + s.margin[2] if fill > 0 else None)
        if cleared and start == (self.page, self.y, self.lead, self.pending):  # an empty block, there to clear floats
            self.leave()
        if s.contain:
            self.floats = outside if self.page is first_page else []
        self.pending = max(self.pending, s.margin[2] + (s.padding[2] if table else 0.0))
        if s.break_after:
            self.force_break = True

    def width_of(self, s: _Style, room: float) -> float:
        """How wide the box of a block in ``room`` is, as it says; no limit if it says nothing."""
        inner = s.edges[1] + s.edges[3]

        def outer(width: float) -> float:
            return max(width, inner) if s.border_box else width + inner

        width = math.inf
        if s.width is not None:
            width = outer(s.width)
        elif s.width_pct is not None and s.width_pct > 0:
            width = outer(room * s.width_pct / 100)
        if s.max_width is not None:
            width = min(width, outer(s.max_width))
        return width if s.min_width is None else max(width, outer(s.min_width))

    def narrow(self, s: _Style, width: float) -> None:
        """Make the block that comes now ``width`` wide, or as wide as there is room, and put it in its place."""
        free = self.right - self.left - max(1.0, width)
        if free <= _NEAR:
            return
        before, after = s.auto
        if before or (s.in_rtl and not after):
            self.left += free / 2 if before and after else free
        self.right = self.left + width

    # -- floats

    def is_float(self, node: _Node, s: _Style) -> bool:
        return s.float != "none" and node.tag != "br" and self.nested < _MAX_BOXES

    def beside(self) -> bool:
        """Whether there are floats next to what comes now; forgets those that end above."""
        top = self.next_top()
        if self.floats:
            self.floats = [f for f in self.floats if f.bottom < top - _NEAR]
        return bool(self.floats)

    def band(self, top: float, height: float) -> tuple[float, float]:
        """The left and right edges of what floats leave free from ``top`` down."""
        left, right = self.left, self.right
        low = top - height
        for f in self.floats:
            if f.bottom < top - _NEAR and (f.top > low + _NEAR or f.top >= top - _NEAR):
                if f.left:
                    left = max(left, f.edge)
                else:
                    right = min(right, f.edge)
        return left, right

    def below_next(self, top: float) -> float:
        """The first bottom edge of a float below ``top``."""
        found = -math.inf
        for f in self.floats:
            if f.bottom < top - _NEAR:
                found = max(found, f.bottom)
        return top if found == -math.inf else found

    def below(self, sides: str, top: float) -> float:
        """``top``, or below the floats at ``sides`` if that is lower."""
        for f in self.floats:
            if sides == "both" or sides == ("left" if f.left else "right"):
                top = min(top, f.bottom)
        return top

    def clear(self, sides: str) -> bool:
        """What comes now goes below the floats at ``sides``; whether that moves it."""
        if sides != "none" and self.floats:
            top = self.next_top()
            low = self.below(sides, top)
            if low < top:
                self.pending = self.y - self.lead - low
                return True
        return False

    def make_way(self, node: _Node, s: _Style) -> None:
        """Put a block that floats do not reach into beside them, or below if it is too wide."""
        inner = s.edges[1] + s.edges[3]
        if s.width is not None:
            need = s.width + inner
        elif s.width_pct is not None:
            need = (self.right - self.left - inner) * s.width_pct / 100 + inner
        else:
            need = self.natural(node, s)[0] - s.margin[1] - s.margin[3]
        need = min(need, self.right - self.left)
        start = top = self.next_top()
        while True:
            left, right = self.band(top, math.inf)
            if need <= right - left + _NEAR or (left == self.left and right == self.right):
                break
            low = self.below_next(top)
            if low >= top:
                break
            top = low
        if top < start:
            self.pending = self.y - self.lead - top
        self.left, self.right = left, right

    def natural(self, node: _Node, s: _Style) -> tuple[float, float]:
        """The narrowest and the widest that an element's content makes it, with its margins."""
        found = self.widths.get(id(node))
        if found is not None:
            return found
        before = self.sizing
        self.sizing = True
        if s.display == "table" or node.tag == "table":
            low, high = self.natural_table(node, s)
        elif s.flex and node.tag not in ("img", "hr"):
            low, high = self.natural_flex(node, s)
        elif node.tag == "img":
            items: list[tuple[Any, ...]] = []
            self.inline(node, s, None, items)
            low, high = self.natural_run(items, s)
        else:
            low = high = 0.0
            items = []
            for kid in node.kids:
                if isinstance(kid, str):
                    items.append(("text", kid, s, None))
                    continue
                ks = self.style(kid, s, node.tag)
                if ks.display == "none":
                    continue
                if ks.float != "none" and kid.tag != "br":
                    items.append(("float", _Box(kid, ks, None, 0.0, 0.0)))
                elif ks.display in ("block", "list-item", "table"):
                    a, b = self.natural_run(items, s)
                    items = []
                    c, d = self.natural(kid, ks)
                    if kid.tag not in ("img", "table") and ks.width is not None:
                        c = d = self.outer(ks, ks.width)
                    low, high = max(low, a, c), max(high, b, d)
                else:
                    self.inline(kid, ks, None, items)
            a, b = self.natural_run(items, s)
            low, high = max(low, a), max(high, b)
        self.sizing = before
        inner = s.edges[1] + s.edges[3]
        if s.width is not None and (s.float != "none" or node.tag == "table") and node.tag != "img":
            low = high = max(0.0, s.width - inner) if s.border_box else s.width
        outer = inner + s.margin[1] + s.margin[3]
        found = (low + outer, high + outer)
        self.widths[id(node)] = found
        return found

    def natural_run(self, items: list[tuple[Any, ...]], s: _Style) -> tuple[float, float]:
        """As :meth:`natural`, for a run of inline content."""
        if not items:
            return 0.0, 0.0
        low = high = line = floats = 0.0
        for atom in self.atoms(items, s)[0]:
            if isinstance(atom, _Style):
                line = 0.0
                continue
            for box in atom.floats:
                a, b = self.natural(box.node, box.style)
                low = max(low, a)
                floats += b + _SLACK
            if atom.space is not None and line > 0:
                line += self.part_width(atom.space)
            line += atom.width
            low, high = max(low, atom.width), max(high, line)
        return low, high + floats

    def box(self, node: _Node, s: _Style, link: str | None) -> _Box:
        """A float with its width, and the height it will take."""
        if self.sizing:
            return _Box(node, s, link, 0.0, 0.0)
        room = self.right - self.left
        clear = s.clear
        s, given = self.sized(node, s, link, room)
        if given is None:
            low, high = self.natural(node, s)
            given = min(max(low, room), high + _SLACK)
        width = max(1.0, min(given, room))
        made = _Box(node, s, link, width, self.height_of(node, s, link, width))
        made.clear = clear
        return made

    def sized(self, node: _Node, s: _Style, link: str | None, room: float) -> tuple[_Style, float | None]:
        """A style for a box in ``room``, and the width the element says it has, with its margins."""
        inner = s.edges[1] + s.edges[3]
        margins = s.margin[1] + s.margin[3]
        width = s.width
        if width is None and s.width_pct is not None and s.width_pct > 0:
            width = room * s.width_pct / 100
        s = copy.copy(s)
        s.break_before = s.break_after = False
        s.clear = "none"
        if width is not None and s.border_box:
            width = max(1.0, width - inner)
        s.border_box = False  # from now on
        s.width, s.width_pct = width, None
        if node.tag == "img":
            items: list[tuple[Any, ...]] = []
            before = self.right
            self.right = self.left + max(1.0, room - inner - margins)
            self.image(node, s, link, items)
            self.right = before
            if items and items[0][0] == "img":
                width = items[0][1].width
                s.lh_abs = 0.0  # nothing but the image
            else:
                width = None
        return s, None if width is None else width + (inner + margins)

    def height_of(self, node: _Node, s: _Style, link: str | None, width: float) -> float:
        """How high an element is as a box of a width."""
        key = (id(node), width)
        height = self.heights.get(key)
        if height is None:
            trial = self.trial()
            height = trial.top - trial.draw_box(_Box(node, s, link, width, 0.0), self.left, trial.top)
            self.heights[key] = height
        return height

    def trial(self) -> "_Layout":
        """A layout that draws in a document of its own, to see how high something is."""
        from .document import Document

        made = copy.copy(self)
        made.doc = Document()
        made.page = made.doc.add_page(self.page_width, self.page_height)
        made.pages, made.at, made.captures = [made.page], 0, []
        made.bookmarks = False
        made.hold = 1
        made.lists = [list(entry) for entry in self.lists]
        made.over = []
        made.frames, made.waiting, made.lead = [], [], 0.0
        made.links = []
        made.anchors = {}
        made.outline = []
        made.pending_anchors = []
        made.pending_headings = []
        return made

    def link_of(self, node: _Node, link: str | None) -> str | None:
        """The address that the content of ``node`` links to, if the element itself is in ``link``."""
        return node.attrs["href"].strip(_WS) if node.tag == "a" and "href" in node.attrs else link

    def draw_box(self, box: _Box, x: float, top: float, fill: float = 0.0, marked: bool = False) -> float:
        """Draw a box with its top left corner at (x, top), margins included; returns its bottom. It is at
        least ``fill`` high. With ``marked``, the marker of the list item it is in goes with its first line."""
        saved = (self.left, self.right, self.bottom, self.y, self.pending, self.force_break, self.frames,
                 self.waiting, self.lead, self.marker, self.element, self.link, self.floats, self.over,
                 self.over_bottom, self.within, self.fixed)
        page = self.page
        content = page.content
        page.content = ContentBuilder()
        self.left, self.right, self.bottom = x, x + box.width, -1e9
        self.y, self.pending, self.force_break = top, 0.0, False
        self.frames, self.waiting, self.lead = [], [], 0.0
        self.element = self.link = None
        if not marked:
            self.marker = None
        self.floats, self.over, self.over_bottom = [], [], top
        node = box.node
        self.within = self.link_of(node, box.link)
        self.fill = fill
        self.fixed = True
        self.depth += 1
        self.nested += 1
        s = box.style
        contain, s.contain = s.contain, True
        self.block(node, s, "div", boxed=True)
        s.contain = contain
        self.advance(self.pending)
        self.flush(page)
        self.depth -= 1
        self.nested -= 1
        bottom = self.y
        data = page.content.data
        page.content = content
        (self.left, self.right, self.bottom, self.y, self.pending, self.force_break, self.frames,
         self.waiting, self.lead, self.marker, self.element, self.link, self.floats, self.over,
         self.over_bottom, self.within, self.fixed) = saved
        self.over_bottom = min(self.over_bottom, bottom) if self.over else bottom
        self.over.append(data)
        if marked:
            self.marker = None
        self.page_used = True
        self.forget()
        return bottom

    def forget(self) -> None:
        if self.depth == 0 and self.hold == 0:
            self.styles.clear()
            self.widths.clear()
            self.heights.clear()
            self.items.clear()

    def tall(self, box: _Box, parent_tag: str) -> None:
        """Lay out a float that is higher than a page: as a block of its width."""
        self.clear(box.clear)
        saved = (self.left, self.right)
        if box.style.float == "left":
            self.right = self.left + box.width
        else:
            self.left = self.right - box.width
        self.nested += 1
        self.hold += 1  # the floats in it have been measured with it
        self.block(box.node, box.style, parent_tag)
        self.hold -= 1
        self.nested -= 1
        self.forget()
        self.left, self.right = saved

    def put_float(self, box: _Box) -> None:
        """Draw a float at the first place that has room for it."""
        self.beside()
        if self.force_break:
            self.fit(0)
        top = self.next_top()
        for f in self.floats:  # not above an earlier one
            top = min(top, f.top)
        top = self.below(box.clear, top)
        if len(self.floats) >= _MAX_BESIDE:
            top = self.below("both", top)
        while True:
            left, right = self.band(top, 0.0)
            if box.width <= right - left + _NEAR or (left == self.left and right == self.right):
                break
            top = self.below_next(top)
        if not self.fixed and top - box.height < self.bottom - _NEAR:
            if self.page_used:
                self.new_page()
            self.leave(box.height)
            top, left, right = self.y, self.left, self.right
        at_left = box.style.float == "left"
        bottom = self.draw_box(box, left if at_left else right - box.width, top)
        if top - bottom > _NEAR:
            self.floats.append(_Beside(at_left, left + box.width if at_left else right - box.width, top, bottom))

    def wrapped(self, atoms: list[_Atom | _Style], s: _Style, tag: str) -> None:
        """Lay out inline content line by line, beside floats and with floats in it."""
        last = -1
        for i, atom in enumerate(atoms):
            if isinstance(atom, _Atom) and atom.floats:
                last = i
        least = _sum(self.metrics(s))
        height = least
        tries = 0
        i = 0
        later: list[_Box] = []  # floats that go below the line
        while i < len(atoms):
            if i > last and not self.beside():
                for line in self.lines(atoms[i:], self.right - self.left):
                    self.place(line, s, tag)
                return
            self.fit(height)
            top = self.next_top()
            left, right = self.band(top, height)
            line = _Line()
            rest: _Atom | None = None  # what is left of a word that is too long for the line
            ended: _Style | None = None
            stuck = False
            j = i
            while j < len(atoms):
                atom = atoms[j]
                if isinstance(atom, _Style):
                    ended = atom
                    j += 1
                    break
                floats, atom.floats = atom.floats, []
                for box in floats:
                    if later or (line.parts and line.width + box.width > right - left):
                        later.append(box)
                    else:
                        self.put_float(box)
                        top = self.next_top()
                        left, right = self.band(top, height)
                space = None
                if atom.space is not None and line.parts:
                    space = atom.space
                    space.width = self.part_width(space)
                if line.parts and line.width + (space.width if space else 0.0) + atom.width > right - left:
                    line.full = True
                    break
                if not line.parts and atom.width > right - left:
                    if left > self.left or right < self.right:
                        stuck = True
                        break
                    line.parts, others = self.split_first(atom.parts, right - left)
                    line.width = _width(line.parts)
                    line.anchors += atom.anchors
                    if others:
                        line.full = True
                        rest = _Atom(None, others, [], _width(others))
                        break
                    j += 1
                    continue
                line.anchors += atom.anchors
                if space is not None:
                    line.parts.append(space)
                    line.width += space.width
                line.parts += atom.parts
                line.width += atom.width
                j += 1
            if stuck:  # no room for the first word beside the floats
                self.pending = self.y - self.lead - self.below_next(top)
                height = least
                continue
            if line.parts or ended is not None:
                real = _sum(self.extent(line, s))
                if real > height + _NEAR and tries < 8:
                    crowded = self.page_used and not self.fixed and top - real < self.bottom
                    if crowded or self.band(top, real) != (left, right):
                        height = real
                        tries += 1
                        continue
                saved = (self.left, self.right)
                if self.marker is not None:
                    text, ms, edge = self.marker
                    self.marker = (text, ms, edge + (right - self.right if ms.rtl else left - self.left))
                self.left, self.right = left, right
                self.place(line, s, tag)
                self.left, self.right = saved
            else:
                self.pending_anchors += line.anchors
            i = j
            if rest is not None:
                atoms[i] = rest
                if i == last:  # its floats have been drawn
                    last -= 1
            height = least
            tries = 0
            for box in later:
                self.put_float(box)
            later = []
            if ended is not None and self.clear(ended.clear):
                self.leave()

    def split_first(self, parts: list[_Part], available: float) -> tuple[list[_Part], list[_Part]]:
        """The first piece of :meth:`split`, and what is left."""
        piece: list[_Part] = []
        used = 0.0
        for n, part in enumerate(parts):
            if part.image is not None:
                if piece and used + part.width > available:
                    return piece, parts[n:]
                piece.append(part)
                used += part.width
                continue
            if part.segment is not None:
                paragraph, size = part.segment.paragraph(self.font(part.style)), part.style.size
                cuts = [*(i for i in range(part.start + 1, part.end) if paragraph.can_break(i)), part.end]
                limit = (available - used) * 1000 / size
                reached, text = paragraph.longest(part.start, cuts, 0, limit)
                if text.width > limit and piece:
                    return piece, parts[n:]
                width = text.width * size / 1000
                if cuts[reached] == part.end:
                    piece.append(part)
                    part.width = width
                    used += width
                    continue
                first, second = part.slice(part.start, cuts[reached]), part.slice(cuts[reached], part.end)
                first.width = width
                second.width = max(0.0, part.width - width)  # near enough: the line it starts measures it
                return [*piece, first], [second, *parts[n + 1:]]
            taken = 0.0
            for i, ch in enumerate(part.text):
                w = self.width(part.style, ch)
                if (piece or i) and used + taken + w > available:
                    if i == 0:
                        return piece, parts[n:]
                    second = _Part(part.style, part.link, part.text[i:], max(0.0, part.width - taken))
                    return [*piece, _Part(part.style, part.link, part.text[:i], taken)], [second, *parts[n + 1:]]
                taken += w
            piece.append(part)
            used += taken
        return piece, []

    # -- flex containers

    def flex_items(self, node: _Node, s: _Style) -> list[tuple[_Node, _Style]]:
        """What a flex container lays out: its elements, and the text between them, in their order."""
        found = self.items.get(id(node))
        if found is not None:
            return found
        found = []
        text: list[str] = []

        def end_text() -> None:
            if "".join(text).strip(_WS):
                made = _Node("#" + node.tag.lstrip("#"), {})
                made.kids += text
                style = s.child()
                style.display = "block"
                found.append((made, style))
            text.clear()

        for kid in node.kids:
            if isinstance(kid, str):
                text.append(kid)
                continue
            ks = self.style(kid, s, node.tag)
            if ks.display == "none" or kid.tag == "br":
                continue
            end_text()
            if ks.float != "none" or ks.clear != "none":
                ks = copy.copy(ks)
                ks.float = ks.clear = "none"
            found.append((kid, ks))
        end_text()
        found.sort(key=lambda item: item[1].order)
        self.items[id(node)] = found
        return found

    def natural_flex(self, node: _Node, s: _Style) -> tuple[float, float]:
        low = high = 0.0
        row = s.direction.startswith("row")
        for i, (kid, ks) in enumerate(self.flex_items(node, s)):
            a, b = self.natural(kid, ks)
            if ks.width is not None and kid.tag not in ("img", "table"):
                b = self.outer(ks, ks.width)
                a = min(a, b)
            a, b = a + _SLACK, b + _SLACK
            if not row:
                low, high = max(low, a), max(high, b)
                continue
            gap = s.column_gap if i else 0.0
            high += b + gap
            low = low + a + gap if s.wrap == "nowrap" else max(low, a)
        return low, high

    @staticmethod
    def outer(s: _Style, width: float) -> float:
        """The width with its margins of an element that has ``width`` in its style."""
        inner = s.edges[1] + s.edges[3]
        return (max(width, inner) if s.border_box else width + inner) + (s.margin[1] + s.margin[3])

    def flex(self, node: _Node, s: _Style) -> None:
        """Lay out the children of a flex container."""
        self.hold += 1
        found = self.flex_items(node, s)
        room = self.right - self.left
        if s.direction.startswith("column"):
            for i, (kid, ks) in enumerate(reversed(found) if s.direction == "column-reverse" else found):
                if i:
                    self.settle()
                    self.pending = max(self.pending, s.row_gap)
                self.flex_block(kid, ks, s, room)
        else:
            lines: list[list[_Item]] = []
            used = 0.0
            for kid, ks in found:
                item = self.flex_item(kid, ks, room)
                # What cannot shrink enough goes to the next line, even if the container does not wrap: it
                # would be off the page.
                size = item.least if s.wrap == "nowrap" and item.shrink > 0 else item.width
                if not lines or used + s.column_gap + size > room + _NEAR:
                    lines.append([item])
                    used = size
                else:
                    lines[-1].append(item)
                    used += s.column_gap + size
            for i, line in enumerate(reversed(lines) if s.wrap == "wrap-reverse" else lines):
                if i:
                    self.settle()
                    self.pending = max(self.pending, s.row_gap)
                self.flex_line(line, s, room)
        self.hold -= 1
        self.forget()

    def flex_item(self, node: _Node, ks: _Style, room: float) -> _Item:
        item = _Item(node, ks)
        item.style, given = self.sized(node, ks, self.within, room)
        low, high = self.natural(node, ks)
        if node.tag == "img" and given is not None:
            low = given
        item.inner = ks.edges[1] + ks.edges[3] + ks.margin[1] + ks.margin[3]
        item.base = high + _SLACK if given is None else given
        if ks.basis is not None:
            item.base = self.outer(ks, ks.basis)
        elif ks.basis_pct is not None:
            item.base = self.outer(ks, room * ks.basis_pct / 100)
        item.least = low + _SLACK if given is None else min(low + _SLACK, given)
        self.limit(item, ks, room)
        item.width = min(max(item.base, item.least), item.most)
        return item

    def limit(self, item: _Item, ks: _Style, room: float) -> None:
        """Apply ``min-width`` and ``max-width``. Nothing is wider than the container."""
        if ks.min_width is not None:
            item.least = self.outer(ks, ks.min_width)
        item.least = max(1.0, min(item.least, room))
        item.most = room if ks.max_width is None else max(item.least, min(self.outer(ks, ks.max_width), room))
        if item.node.tag != "img":
            item.style.width = None  # it is as wide as its box

    @staticmethod
    def share(line: list[_Item], space: float) -> None:
        """Let the items of a line grow or shrink into ``space`` (9.7 of CSS Flexible Box Layout)."""
        total = 0.0
        for item in line:
            total += item.width
        growing = total < space
        for item in line:
            factor = item.grow if growing else item.shrink
            item.frozen = factor == 0 or (item.base > item.width if growing else item.base < item.width)
        first: float | None = None
        for _ in range(50):
            free = space
            factors = weights = 0.0
            for item in line:
                free -= item.width if item.frozen else item.base
                if not item.frozen:
                    factors += item.grow if growing else item.shrink
                    weights += item.grow if growing else item.shrink * max(0.0, item.base - item.inner)
            if first is None:
                first = free
            if factors == 0:
                break
            if growing and factors < 1 and first * factors < free:
                free = first * factors
            change = 0.0
            wanted: list[float] = []
            for item in line:
                width = item.width
                if not item.frozen:
                    weight = item.grow if growing else item.shrink * max(0.0, item.base - item.inner)
                    width = item.base + (free * weight / weights if weights > 0 else 0.0)
                    item.width = min(max(width, item.least), item.most)
                    change += item.width - width
                wanted.append(width)
            for item, width in zip(line, wanted):
                if change == 0 or (item.width > width if change > 0 else item.width < width):
                    item.frozen = True
            if change == 0:
                break

    def flex_line(self, line: list[_Item], s: _Style, room: float) -> None:
        """Lay out a row of a flex container."""
        gaps = s.column_gap * (len(line) - 1)
        self.share(line, room - gaps)
        free = room - gaps
        autos = 0
        for item in line:
            free -= item.width
            autos += item.auto[0] + item.auto[1]
        free = max(0.0, free)
        backwards = s.direction == "row-reverse"
        flipped = s.rtl != backwards  # the first one is at the right
        start = between = 0.0
        justify = s.justify
        if autos:
            pass  # they take what is left
        elif justify == "center":
            start = free / 2
        elif justify == "space-between":
            between = free / (len(line) - 1) if len(line) > 1 else 0.0
        elif justify == "space-around":
            between = free / len(line)
            start = between / 2
        elif justify == "space-evenly":
            between = free / (len(line) + 1)
            start = between
        elif justify == "flex-end" or (justify == "start" and backwards) or (justify == "end" and not backwards) \
                or (justify == "left" and flipped) or (justify == "right" and not flipped):
            start = free
        height = 0.0
        boxes: list[_Box] = []
        xs: list[float] = []
        for item in line:
            box = _Box(item.node, item.style, self.within, item.width, 0.0)
            box.height = self.height_of(item.node, item.style, self.within, item.width)
            height = max(height, box.height)
            before, after = item.auto[::-1] if flipped else item.auto
            if autos and before:
                start += free / autos
            xs.append(self.right - start - item.width if flipped else self.left + start)
            start += item.width + s.column_gap + between
            if autos and after:
                start += free / autos
            boxes.append(box)
        if height <= self.tallest:
            self.fit(height)
            if not self.page_used and not self.fixed:
                self.leave(height)  # margins that are too high give way
        if not self.fixed and (height > self.tallest or self.next_top() - height < self.bottom - _NEAR):
            self.columns(boxes, xs)
            return
        self.ensure(height)
        top = self.y
        over, over_bottom, self.over = self.over, self.over_bottom, []
        for i, (item, box) in enumerate(zip(line, boxes)):
            align = s.align_items if item.align == "auto" else item.align
            low = {"end": height - box.height, "center": (height - box.height) / 2}.get(align, 0.0)
            stretched = align == "stretch" and item.node.tag != "img"
            self.draw_box(box, xs[i], top - low, height if stretched else 0.0, i == 0)
        drawn, self.over = self.over, []
        self.advance(height)
        self.over = drawn
        self.flush(self.page)
        self.over, self.over_bottom = over, over_bottom

    def columns(self, boxes: list[_Box], xs: list[float]) -> None:
        """Lay out boxes next to each other that are too high for a page: each goes on on the next pages."""
        self.fit(0)
        self.leave(self.some_lines(boxes[0].style))
        page, at, top, used = self.page, self.at, self.y, self.page_used
        captured: dict[int, ContentBuilder] = {}
        self.captures.append(captured)
        self.capture(page)
        saved = (self.left, self.right, self.frames, self.element, self.link, self.floats, self.over,
                 self.over_bottom, self.within)
        last, low = at, top
        for i, (box, x) in enumerate(zip(boxes, xs)):
            self.page, self.at, self.y, self.page_used = page, at, top, used
            self.pending, self.force_break = 0.0, False
            self.left, self.right = x, x + box.width
            self.frames, self.element, self.link, self.floats, self.over = [], None, None, [], []
            self.within = self.link_of(box.node, box.link)
            if i:
                self.marker = None
            contain, box.style.contain = box.style.contain, True
            self.nested += 1
            self.block(box.node, box.style, "div", boxed=True)
            self.nested -= 1
            box.style.contain = contain
            self.down(self.pending)
            self.flush(self.page)
            if self.at > last or (self.at == last and self.y < low):
                last, low = self.at, self.y
        (self.left, self.right, self.frames, self.element, self.link, self.floats, self.over,
         self.over_bottom, self.within) = saved
        self.marker = None
        self.captures.pop()
        for i in range(at, last + 1):
            on = self.pages[i]
            drawn = on.content.data
            on.content = captured[i]
            if i > at:
                self.resume_frames(on)
            if drawn:
                on.content.raw(drawn)
            if i < last:
                self.break_frames()
        if last != at:
            self.flush(page)
            self.floats = []
        self.page, self.at, self.y = self.pages[last], last, low
        self.pending, self.force_break, self.page_used = 0.0, False, True

    def flex_block(self, node: _Node, ks: _Style, s: _Style, room: float) -> None:
        """Lay out what is in a flex container that is a column."""
        item = _Item(node, ks)
        item.style, given = self.sized(node, ks, self.within, room)
        item.style.break_before, item.style.break_after = ks.break_before, ks.break_after
        align = s.align_items if item.align == "auto" else item.align
        self.limit(item, ks, room)
        if given is None:
            given = room
            if align != "stretch" or item.auto != (False, False):
                low, high = self.natural(node, ks)
                given = min(max(low, room), high + _SLACK)
        width = max(1.0, min(given, item.most, room))
        if ks.min_width is not None:
            width = max(width, item.least)
        free = room - width
        start = {"end": free, "center": free / 2}.get(align, 0.0)
        if s.rtl:
            start = free - start
        if item.auto != (False, False):
            start = 0.0 if not item.auto[0] else free if not item.auto[1] else free / 2
        saved = (self.left, self.right, self.within)
        self.left += start
        self.right = self.left + width
        self.within = self.link_of(node, self.within)
        item.style.contain = True
        self.nested += 1
        self.block(node, item.style, "div", boxed=True)
        self.nested -= 1
        self.left, self.right, self.within = saved

    # -- lists and tables

    def list_item(self, node: _Node, s: _Style) -> None:
        marker = ""
        if self.lists:
            entry = self.lists[-1]
            ordered = entry[0]
            if "value" in node.attrs and ordered:
                entry[2] = _int(node.attrs["value"], entry[2])
            unordered = sum(1 for e in self.lists if not e[0])
            kind = s.list_style or ("decimal" if ordered else ("disc", "circle", "square")[(unordered - 1) % 3])
            marker = _marker(kind, entry[2], self.font(s))
            entry[2] += 1
        elif s.list_style not in (None, "none"):
            marker = _marker(s.list_style, 1, self.font(s))  # type: ignore[arg-type]
        edge = self.right + s.size / 2 if s.rtl else self.left - s.size / 2
        self.marker = (marker, s, edge) if marker else None
        self.flow(node, s, "LBody")
        self.marker = None

    def table_cells(self, node: _Node, s: _Style) -> tuple[
            tuple[_Node, _Style] | None, int, list[tuple[list[Cell], tuple[float, float, float] | None, bool]],
            list[tuple[int, int]]]:
        """The caption of a table, how many columns it has, its rows (their cells, background, and whether they
        are headers), and for each row the columns known then and how many of them it leaves free."""
        header: list[_TableRow] = []
        body: list[_TableRow] = []
        foot: list[_TableRow] = []
        caption: tuple[_Node, _Style] | None = None

        def rows(parent: _Node, ps: _Style, into: list[_TableRow] | None) -> None:
            nonlocal caption
            group: list[_TableRow] = []  # the rows of this part of the table, which cells do not reach out of
            for kid in parent.kids:
                if isinstance(kid, str):
                    continue
                ks = self.style(kid, ps, parent.tag)
                if ks.display == "none":
                    continue
                if kid.tag == "tr":
                    row = _TableRow(kid, ks, group, len(group))
                    group.append(row)
                    (into if into is not None else body).append(row)
                elif kid.tag in ("thead", "tbody", "tfoot"):
                    rows(kid, ks, header if kid.tag == "thead" else foot if kid.tag == "tfoot" else body)
                    group = []
                elif kid.tag == "caption" and caption is None:
                    caption = (kid, ks)

        rows(node, s, None)
        if not header:  # leading rows of th cells only are header rows, with all the rows their cells reach into
            count = reach = 0
            for i, row in enumerate(body):
                if not _all_th(row.node):
                    break
                for kid in row.node.kids:
                    if isinstance(kid, _Node):
                        reach = max(reach, i + row.span(kid))
                if reach <= i + 1:
                    count = i + 1
            header, body = body[:count], body[count:]
        if not body and not foot:  # nothing to repeat headers above
            body, header = header, []
        built: list[tuple[list[Cell], tuple[float, float, float] | None, bool]] = []
        free: list[tuple[int, int]] = []  # for each row, the columns known then, and how many of them are free
        columns = 0
        covers: list[int] = []  # for each column, the row after the last one that a cell covers it in
        for number, row in enumerate(header + body + foot):
            cells: list[Cell] = []
            column = 0
            for kid in row.node.kids:
                if isinstance(kid, str) or kid.tag not in ("td", "th"):
                    continue
                cs = self.style(kid, row.style, "tr")
                if cs.display == "none":
                    continue
                font = self.font(cs)
                while column < len(covers) and covers[column] > number:
                    column += 1
                span = min(max(_int(kid.attrs.get("colspan", ""), 1), 1), 1000)
                for k in range(1, span):  # it ends where a cell of a row above begins
                    if column + k < len(covers) and covers[column + k] > number:
                        span = k
                        break
                grown = column + span - len(covers)
                if grown > 1:  # more columns than cells
                    self.work.add(50 * (grown - 1))
                covers += [0] * grown
                height = row.span(kid)
                covers[column:column + span] = [number + height] * span
                column += span
                cells.append(Cell(self.clean(font, _cell_text(kid)), colspan=span, rowspan=height, font=font,
                                  size=cs.size, color=cs.color or (0, 0, 0), background=cs.background,
                                  align=cs.side()))
                cells[-1]._base = -1 if cs.bidi == "plaintext" else int(cs.rtl)
            self.work.add(2 * len(covers) - 200 * len(cells))
            free.append((len(covers), sum(1 for c in covers if c <= number)))
            columns = len(covers)
            built.append((cells, row.style.background, number < len(header)))
        return caption, columns, built, free

    def table_padding(self, node: _Node, s: _Style) -> float:
        padding = _length(node.attrs["cellpadding"], s.size, self.base) if "cellpadding" in node.attrs else None
        return 3.0 if padding is None or padding < 0 else padding

    def natural_table(self, node: _Node, s: _Style) -> tuple[float, float]:
        """The narrowest and the widest that the text of its cells makes a table; its columns are equal."""
        _, columns, built, _ = self.table_cells(node, s)
        low = high = 0.0
        for cells, _, _ in built:
            for cell in cells:
                a = b = 0.0
                for text in cell.text.split("\n"):
                    b = max(b, cell.font.line(text).width * cell.size / 1000)
                    for word in text.split(" "):
                        a = max(a, cell.font.line(word).width * cell.size / 1000)
                low, high = max(low, a / cell.colspan), max(high, b / cell.colspan)
        extra = 2 * self.table_padding(node, s) + _SLACK
        return (low + extra) * columns, (high + extra) * columns

    def table(self, node: _Node, s: _Style) -> None:
        caption, columns, built, free = self.table_cells(node, s)
        if caption is not None:
            self.paragraph([("text", _cell_text(caption[0]), caption[1], None)], caption[1], "Caption")
        if columns == 0:
            return
        available = self.right - self.left
        width = available
        if s.width is not None:
            width = min(s.width, available)
        elif s.width_pct is not None and s.width_pct > 0:
            width = min(available * s.width_pct / 100, available)
        table = Table(columns, font=self.font(s), size=s.size, color=s.color or (0, 0, 0),
                      padding=min(self.table_padding(node, s), width / columns / 4),  # in the narrowest columns
                      border_width=0.75 if s.border else 0.0, header_background=None, rtl=s.rtl)
        table._work = self.work
        for (cells, background, is_header), (known, missing) in zip(built, free):
            short = missing + columns - known
            self.work.add(100 * short)
            cells = cells + [Cell("")] * short
            if is_header:
                table.add_header_row(cells, background=background)
            else:
                table.add_row(cells, background=background)
        self.fit(0)
        self.leave(self.some_lines(s))
        self.placed(self.y)
        page = self.page
        result = self.doc._add_table(table, self.right - width if s.rtl else self.left, self.y, width,
                                     self.bottom, self.page, self.top, False, self.next_table_page)
        if result.page is not page:
            self.flush(page)
            self.floats = []
        self.page = result.page
        self.y = result.bottom
        self.page_used = True

    # -- inline content

    def inline(self, node: _Node, s: _Style, link: str | None, items: list[tuple[Any, ...]]) -> None:
        """Add an inline element's content to ``items``."""
        if "id" in node.attrs:
            items.append(("anchor", node.attrs["id"]))
        if node.tag == "a" and "name" in node.attrs:
            items.append(("anchor", node.attrs["name"]))
        if node.tag == "br":
            items.append(("br", s))
            return
        if node.tag == "img":
            self.image(node, s, link, items)
            return
        if node.tag == "a" and "href" in node.attrs:
            link = node.attrs["href"].strip(_WS)
        opening, closing = s.controls()
        if opening:
            items.append(("open", opening))
        for kid in node.kids:
            if isinstance(kid, str):
                items.append(("text", kid, s, link))
            else:
                ks = self.style(kid, s, node.tag)
                if ks.display == "none":
                    continue
                if self.is_float(kid, ks):
                    box = self.box(kid, ks, link)
                    if box.height <= self.tallest:
                        items.append(("float", box))
                        continue
                self.inline(kid, ks, link, items)
        if opening:
            items.append(("close", closing))

    def image(self, node: _Node, s: _Style, link: str | None, items: list[tuple[Any, ...]]) -> None:
        image = self.load(node.attrs.get("src", "").strip(_WS))
        alt = node.attrs.get("alt", "")
        if image is None:
            if alt:
                items.append(("text", alt, s, link))
            return
        available = math.inf if self.sizing else self.right - self.left
        width = s.width if s.width is not None else \
            available * s.width_pct / 100 if s.width_pct is not None and s.width_pct > 0 and not self.sizing else None
        height = s.height
        if width is None and height is None:
            width, height = image.width * 0.75, image.height * 0.75
        elif width is None:
            width = height * image.width / image.height  # type: ignore[operator]
        elif height is None:
            height = width * image.height / image.width
        assert width is not None and height is not None
        if width > available:
            height = height * available / width
            width = available
        if height > self.tallest:
            width = width * self.tallest / height
            height = self.tallest
        if width > 0 and height > 0:
            part = _Part(s, link, width=width, image=image, height=height, alt=alt)
            part.decorative = "alt" in node.attrs and not alt.strip(_WS) and link is None
            items.append(("img", part))

    def load(self, src: str) -> Image | None:
        """The image at ``src``; one image for each data URI or file, however often it is used."""
        key = src
        path: str | None = None
        if _lower(src[:5]) != "data:" and self.base_dir is not None and src and "://" not in src \
                and not src.startswith("/") and not src.startswith("\\"):
            try:
                root = os.path.realpath(self.base_dir)
                path = os.path.realpath(os.path.join(root, _unquote(src)))
                key = path if path.startswith(root + os.sep) else ""
            except (OSError, ValueError):  # a null byte (%00), say
                path, key = None, ""
        if key in self.images:
            return self.images[key]
        data: bytes | None = None
        if _lower(src[:5]) == "data:":
            comma = src.find(",")
            if comma > 0 and _lower(src[5:comma]).endswith(";base64"):
                payload = "".join(_split(src[comma + 1:]))
                payload += "=" * (-len(payload) % 4)
                try:
                    data = base64.b64decode(payload, validate=True)
                except (binascii.Error, ValueError):
                    data = None
        elif path is not None and key:
            try:
                with open(path, "rb") as f:
                    data = f.read()
            except (OSError, ValueError):
                data = None
        image = None
        if data is not None:
            try:
                image = Image.from_bytes(data)
            except (ValueError, PdfError):  # not an image, or a kind not supported: the alt text shows
                image = None
        self.images[key] = image
        return image

    def paragraph(self, items: list[tuple[Any, ...]], s: _Style, tag: str) -> None:
        """Lay out a run of inline content as lines."""
        if not items:
            return
        atoms, anchors = self.atoms(items, s)
        self.element = self.link = None
        if self.beside() or any(isinstance(atom, _Atom) and atom.floats for atom in atoms):
            self.wrapped(atoms, s, tag)
        else:
            for line in self.lines(atoms, self.right - self.left):
                self.place(line, s, tag)
        self.element = self.link = None
        self.pending_anchors += anchors

    def atoms(self, items: list[tuple[Any, ...]], block: _Style) -> tuple[list[_Atom | _Style], list[str]]:
        """Break inline content into words; a style stands for a line break in that style."""
        atoms: list[_Atom | _Style] = []
        parts: list[_Part] = []
        space: _Part | None = None
        anchors: list[str] = []
        floats: list[_Box] = []
        column = 0
        opened = [block.controls()[0]] if block.bidi in ("bidi-override", "isolate-override") else []

        def new_segment() -> _Segment:
            made = _Segment(block.rtl)
            made.plain = block.bidi == "plaintext"
            made.chars = [ord(c) for controls in opened for c in controls]
            return made

        segment = new_segment()
        first = 0  # the first atom of the segment

        def flush() -> None:
            nonlocal parts, space, anchors, floats
            if parts:
                for part in parts:
                    if part.image is None:
                        part.text = "".join(buffers.pop(id(part)))
                atoms.append(_Atom(space, parts, anchors, 0.0, floats))
                parts = []
                space = None
                anchors = []
                floats = []

        def leave_floats() -> None:
            """Those with no word after them on the line."""
            nonlocal floats
            if floats:
                atoms.append(_Atom(None, [], [], 0.0, floats))
                floats = []

        def end_segment() -> None:
            """Measure the words of the segment, now that it is whole."""
            nonlocal segment, first
            if segment.is_complex():
                for part in segment.parts:
                    part.segment = segment
                    if part.image is None:
                        self.clean_part(part)
            for atom in atoms[first:]:
                assert isinstance(atom, _Atom)
                for part in atom.parts:
                    if part.image is None:
                        part.width = self.part_width(part)
                atom.width = _width(atom.parts)
            segment = new_segment()

        buffers: dict[int, list[str]] = {}  # the characters of each text part, joined at the end

        def begin(part: _Part, c: int) -> None:
            part.start, part.end = len(segment.chars), len(segment.chars) + 1
            segment.chars.append(c)
            segment.parts.append(part)

        def add(ch: str, s: _Style, link: str | None) -> None:
            if parts and parts[-1].image is None and parts[-1].style is s and parts[-1].link == link \
                    and parts[-1].end == len(segment.chars):
                buffers[id(parts[-1])].append(ch)
                segment.chars.append(ord(ch))
                parts[-1].end += 1
            else:
                part = _Part(s, link)
                buffers[id(part)] = [ch]
                begin(part, ord(ch))
                parts.append(part)

        def line_break(s: _Style) -> None:
            nonlocal space, column, first
            flush()
            leave_floats()
            end_segment()
            atoms.append(s)
            first = len(atoms)
            space = None
            column = 0

        for item in items:
            kind = item[0]
            if kind == "text":
                text, s, link = item[1], item[2], item[3]
                for ch in text:
                    if ch in _SKIP:
                        continue
                    if s.pre:
                        if ch == "\n":
                            line_break(s)
                        elif ch == "\t":
                            count = 8 - column % 8
                            for _ in range(count):
                                add(" ", s, link)
                            column += count
                        else:
                            add(" " if ch == " " else ch, s, link)
                            column += 1
                    elif ch in _WS:
                        flush()
                        if space is None:
                            space = _Part(s, link, " ")
                            begin(space, 0x20)
                    else:
                        add(" " if ch == " " else ch, s, link)
            elif kind == "br":
                line_break(item[1])
            elif kind == "img":
                parts.append(item[1])
                begin(item[1], 0xFFFC)
            elif kind == "open":
                opened.append(item[1])
                segment.chars += map(ord, item[1])
            elif kind == "close":
                opened.pop()
                segment.chars += map(ord, item[1])
            elif kind == "float":
                floats.append(item[1])
            else:
                anchors.append(item[1])
        flush()
        leave_floats()
        end_segment()
        return atoms, anchors

    def clean_part(self, part: _Part) -> None:
        """As :meth:`clean`, for a part of a segment."""
        segment, font = part.segment, self.font(part.style)
        assert segment is not None
        question = ord("?") if font.can_encode("?") else 0x200B  # which is not drawn
        for i in range(part.start, part.end):
            if not has(font, segment.chars[i]):
                segment.chars[i] = question
        part.text = "".join(map(chr, segment.chars[part.start:part.end]))

    def part_width(self, part: _Part) -> float:
        if part.segment is None:
            return self.width(part.style, part.text)
        line = part.segment.paragraph(self.font(part.style)).line(part.start, part.end)
        return line.width * part.style.size / 1000

    def lines(self, atoms: list[_Atom | _Style], available: float) -> list[_Line]:
        lines: list[_Line] = []
        line = _Line()
        for atom in atoms:
            if isinstance(atom, _Style):
                lines.append(line)
                line = _Line()
                continue
            space = None
            if atom.space is not None and line.parts:
                space = atom.space
                space.width = self.part_width(space)
            if line.parts and line.width + (space.width if space else 0.0) + atom.width > available:
                line.full = True
                lines.append(line)
                line = _Line()
                space = None
            line.anchors += atom.anchors
            if not line.parts and atom.width > available:
                pieces = self.split(atom.parts, available)
                for piece in pieces[:-1]:
                    line.parts = piece
                    line.width = _width(piece)
                    line.full = True
                    lines.append(line)
                    line = _Line()
                line.parts = list(pieces[-1])
                line.width = _width(line.parts)
                continue
            if space is not None:
                line.parts.append(space)
                line.width += space.width
            line.parts += atom.parts
            line.width += atom.width
        if line.parts:
            lines.append(line)
        else:
            self.pending_anchors += line.anchors
        return lines

    def split(self, parts: list[_Part], available: float) -> list[list[_Part]]:
        """A word too wide for a line, broken between characters."""
        pieces: list[list[_Part]] = []
        piece: list[_Part] = []
        used = 0.0
        for part in parts:
            if part.image is not None:
                if piece and used + part.width > available:
                    pieces.append(piece)
                    piece = []
                    used = 0.0
                piece.append(part)
                used += part.width
                continue
            if part.segment is not None:
                paragraph, size = part.segment.paragraph(self.font(part.style)), part.style.size
                cuts = [*(i for i in range(part.start + 1, part.end) if paragraph.can_break(i)), part.end]
                start, low = part.start, 0
                while low < len(cuts):
                    limit = (available - used) * 1000 / size
                    reached, text = paragraph.longest(start, cuts, low, limit)
                    if text.width > limit and piece:
                        pieces.append(piece)
                        piece = []
                        used = 0.0
                        continue
                    piece.append(part.slice(start, cuts[reached]))
                    piece[-1].width = text.width * size / 1000
                    used += piece[-1].width
                    start = cuts[reached]
                    low = reached + 1
                continue
            chunk = ""
            chunk_width = 0.0
            for ch in part.text:
                w = self.width(part.style, ch)
                if (piece or chunk) and used + chunk_width + w > available:
                    if chunk:
                        piece.append(_Part(part.style, part.link, chunk, chunk_width))
                    pieces.append(piece)
                    piece = []
                    used = 0.0
                    chunk = ""
                    chunk_width = 0.0
                chunk += ch
                chunk_width += w
            if chunk:
                piece.append(_Part(part.style, part.link, chunk, chunk_width))
                used += chunk_width
        pieces.append(piece)
        return pieces

    def extent(self, line: _Line, s: _Style) -> tuple[float, float]:
        """The height of a line above and below its baseline."""
        above, below = self.metrics(s)  # every line holds the block's own text height
        for part in line.parts:
            if part.image is None:
                a, b = self.metrics(part.style)
            else:
                a, b = part.height + part.style.rise, -part.style.rise
            above = max(above, a)
            below = max(below, b)
        return above, below

    def place(self, line: _Line, s: _Style, tag: str) -> None:
        above, below = self.extent(line, s)
        self.ensure(above + below)
        top = self.y
        for name in line.anchors:
            self.anchors.setdefault(name, (self.page, top))
        self.placed(top)
        self.advance(above + below)
        baseline = top - above
        page = self.page
        c = page.content

        justified = s.align == "justify" and line.full
        runs: list[_Part] = []
        for part in _cut_at_spaces(line.parts) if justified else line.parts:
            last = runs[-1] if runs and not justified else None
            if part.image is None and last is not None and last.image is None and last.style is part.style \
                    and last.link == part.link and (part.segment is None or last.end == part.start):
                last.text += part.text
                last.end = part.end
            elif part.segment is not None:
                runs.append(part.slice(part.start, part.end))
            else:
                runs.append(_Part(part.style, part.link, part.text, part.width, part.image, part.height, part.alt))
                runs[-1].decorative = part.decorative
        levels: list[int] = []
        order = list(range(len(runs)))
        if runs and runs[0].segment is not None:
            runs, levels, order = self.level_runs(runs)
        shaped: list[TextLine | None] = []
        for i, run in enumerate(runs):
            if run.image is None:
                font = self.font(run.style)
                if run.segment is not None:
                    line = run.segment.paragraph(font).run(run.start, run.end, levels[i])
                else:
                    run.text = self.clean(font, run.text)
                    line = font.line(run.text)
                shaped.append(line)
                run.width = line.width * run.style.size / 1000
            else:
                shaped.append(None)
        total = _width(runs)
        available = self.right - self.left
        spaces = [r for r in runs if r.image is None and r.text == " "] if justified else []
        if spaces and total < available:  # the spaces take what is left
            extra = (available - total) / len(spaces)
            for run in spaces:
                run.width += extra
            total = available
        x = self.left
        side = s.side()
        if total < available:
            if side == "center":
                x += (available - total) / 2
            elif side == "right":
                x += available - total
        elif s.rtl:
            x += available - total
        xs = [0.0] * len(runs)
        for i in order:
            xs[i] = x
            x += runs[i].width

        for run, rx in zip(runs, xs):  # backgrounds of inline elements
            if run.image is None and run.style is not s and run.style.background is not None and run.width > 0:
                a, b = self.metrics(run.style)
                page.draw_rect(rx, baseline - b, run.width, a + b, stroke=None, fill=run.style.background)

        if self.marker is not None:
            text, ms, edge = self.marker
            self.marker = None
            font = self.font(ms)
            text = self.clean(font, text)
            line = Paragraph(font, text, base=1).line(0, len(text)) if ms.rtl else font.line(text)
            mx = edge if ms.rtl else edge - line.width * ms.size / 1000
            opened = begin(page, "Lbl")
            resource = page._use_font(font, text, [line])
            c.save_state()
            if ms.color is not None:
                c.set_fill_rgb(*ms.color)
            c.begin_text().set_font(resource, ms.size).set_text_matrix(1, 0, 0, 1, mx, baseline)
            line.show(c, ms.size)
            c.end_text().restore_state()
            end(page, opened)

        elements: list[_Element | None] = [None] * len(runs)  # each link's, in a tagged document
        # The text is drawn together, but in a tagged document each link's is a part of its own.
        parts: list[list[int]] = []
        for i, run in enumerate(runs):
            if run.image is None:
                if parts and (not tagging(page) or runs[parts[-1][0]].link == run.link):
                    parts[-1].append(i)
                else:
                    parts.append([i])
        for part in parts:
            opened = False
            if tagging(page):
                if self.element is None:
                    self.element = _Element(tag, self.doc._current_group())
                link = self.link_element(runs[part[0]].link)
                for i in part:
                    elements[i] = link
                opened = begin_part(page, link or self.element)
            c.save_state().begin_text()
            current_font: tuple[str, float] | None = None
            color = (0.0, 0.0, 0.0)
            for i in part:
                run, rx, line = runs[i], xs[i], shaped[i]
                font = self.font(run.style)
                resource = page._use_font(font, run.text, [line])  # type: ignore[list-item]
                if current_font != (resource, run.style.size):
                    c.set_font(resource, run.style.size)
                    current_font = (resource, run.style.size)
                run_color = run.style.color if run.style.color is not None else (0.0, 0.0, 0.0)
                if run_color != color:
                    c.set_fill_rgb(*run_color)
                    color = run_color
                c.set_text_matrix(1, 0, 0, 1, rx, baseline + run.style.rise)
                line.show(c, run.style.size)  # type: ignore[union-attr]
            c.end_text().restore_state()
            end(page, opened)

        for i, (run, rx) in enumerate(zip(runs, xs)):
            if run.image is not None:
                if tagging(page) and run.link is not None:
                    elements[i] = self.link_element(run.link)
                resource = self.doc._image_resource(run.image)
                page.images[resource] = run.image
                opened = begin(page, "Artifact" if run.decorative else "Figure", run.alt or None,
                               parent=elements[i])
                c.save_state().transform(run.width, 0, 0, run.height, rx, baseline + run.style.rise)
                c.draw_xobject(resource).restore_state()
                end(page, opened)

        for run, rx in zip(runs, xs):  # underline and line-through
            st = run.style
            if run.image is None and run.width > 0 and (st.underline or st.strike):
                color = st.color if st.color is not None else (0.0, 0.0, 0.0)
                if st.underline:
                    y = baseline + st.rise - st.size / 10
                    page.draw_line(rx, y, rx + run.width, y, width=st.size / 20, color=color)
                if st.strike:
                    y = baseline + st.rise + st.size * 3 / 10
                    page.draw_line(rx, y, rx + run.width, y, width=st.size / 20, color=color)

        for i, (run, rx) in enumerate(zip(runs, xs)):
            if run.link is None or run.width <= 0:
                continue
            element = elements[i]
            text = run.text if run.image is None else run.alt
            if run.image is None:
                a, b = self.metrics(run.style)
                y0, h = baseline - b, a + b
            else:
                y0, h = baseline + run.style.rise, run.height
            if self.links:
                lp, lx, ly, lw, lh, href, held, before = self.links[-1]
                if lp is page and href == run.link and held is element and ly == y0 and lh == h and abs(lx + lw - rx) < 1e-6:
                    self.links[-1] = (lp, lx, ly, lw + run.width, lh, href, held, before + text)
                    continue
                if levels and lp is page and href == run.link and held is element and ly == y0 and lh == h \
                        and abs(rx + run.width - lx) < 1e-6:  # it goes on to the left
                    self.links[-1] = (lp, rx, ly, lw + run.width, lh, href, held, before + text)
                    continue
            self.links.append((page, rx, y0, run.width, h, run.link, element, text))

    def level_runs(self, runs: list[_Part]) -> tuple[list[_Part], list[int], list[int]]:
        """The runs of a line of complex text, cut where the direction changes; the level of
        each; and their indexes from left to right."""
        segment = runs[0].segment
        assert segment is not None
        paragraph = segment.paragraph(self.font(runs[0].style))
        start = runs[0].start
        found = paragraph.line_levels(start, runs[-1].end)
        out: list[_Part] = []
        order: list[tuple[int, int]] = []  # index, or -1 for a control, which keeps what is around it apart; level
        at = start
        for run in runs:
            order += [(-1, level) for level in found[at - start:run.start - start]]
            first = run.start
            for i in range(first + 1, run.end + 1):
                if i == run.end or found[i - start] != found[first - start]:
                    order.append((len(out), found[first - start]))
                    out.append(run.slice(first, i))
                    first = i
            at = run.end
        levels = [level for i, level in order if i >= 0]
        return out, levels, [i for i, _ in _unicode.reorder(order) if i >= 0]

    def link_element(self, href: str | None) -> _Element | None:
        """The structure element of the link to ``href`` in the paragraph being
        drawn: the last one, if it goes on, or a new one. None if not in a link."""
        if href is None:
            self.link = None
            return None
        if self.link is None or self.link[0] != href:
            self.link = (href, _Element("Link", self.element or self.doc._current_group()))
        return self.link[1]

    def finish(self) -> None:
        from .actions import Action
        from .document import _link_rect

        self.flush(self.page)
        for page, x, y, w, h, href, element, text in self.links:
            rect = _link_rect(x, y, w, h)
            contents = text.strip(_WS) or None if element is not None else None
            if href.startswith("#"):
                target = self.anchors.get(href[1:])
                if target is not None:
                    page._link((rect, None, target[0], target[1], contents), element)
            else:
                uri = _uri(href)
                if uri is not None:
                    page._link((rect, Action.uri(uri), None, None, contents), element)


def _width(parts: list[_Part]) -> float:
    """The width of some parts. Not with ``sum``, which adds in other ways since Python 3.12."""
    total = 0.0
    for part in parts:
        total += part.width
    return total


def _sum(extent: tuple[float, float]) -> float:
    return extent[0] + extent[1]


def _cut_at_spaces(parts: list[_Part]) -> list[_Part]:
    """The parts of a line with every space a part of its own."""
    out: list[_Part] = []
    for part in parts:
        if part.image is not None or " " not in part.text or part.text == " ":
            out.append(part)
            continue
        start = 0
        for i in range(len(part.text) + 1):
            if i == len(part.text) or part.text[i] == " ":
                for a, b in ((start, i), (i, min(i + 1, len(part.text)))):
                    if a < b and part.segment is not None:
                        out.append(part.slice(part.start + a, part.start + b))
                    elif a < b:
                        out.append(_Part(part.style, part.link, part.text[a:b]))
                start = i + 1
    return out


def _int(text: str, default: int) -> int:
    text = text.strip(_WS)
    digits = text[1:] if text[:1] in ("-", "+") else text
    if not digits or not digits.isascii() or not digits.isdigit() or len(digits) > 9:
        return default
    return int(text)


def _marker(kind: str, n: int, font: Font) -> str:
    if kind == "none":
        return ""
    candidates = {"disc": ("•", "*"), "circle": ("◦", "–", "-"), "square": ("▪", "■", "·", "-")}.get(kind)
    if candidates is not None:
        for c in candidates:
            if font.can_encode(c):
                return c
        return ""
    if kind in ("lower-alpha", "lower-latin", "upper-alpha", "upper-latin") and n > 0:
        letters = ""
        while n > 0:
            n -= 1
            letters = chr(ord("a") + n % 26) + letters
            n //= 26
        return (letters.upper() if kind.startswith("upper") else letters) + "."
    if kind in ("lower-roman", "upper-roman") and 0 < n < 4000:
        numerals = ""
        for value, letters in ((1000, "m"), (900, "cm"), (500, "d"), (400, "cd"), (100, "c"), (90, "xc"),
                               (50, "l"), (40, "xl"), (10, "x"), (9, "ix"), (5, "v"), (4, "iv"), (1, "i")):
            while n >= value:
                numerals += letters
                n -= value
        return (numerals.upper() if kind == "upper-roman" else numerals) + "."
    return f"{n}."


def _plain(node: _Node) -> str:
    out: list[str] = []
    for kid in node.kids:
        if isinstance(kid, str):
            out.append(kid)
        elif kid.tag not in ("script", "style"):
            out.append(_plain(kid))
    return "".join(out)


def _first_direction(node: _Node) -> int:
    """The direction of the first letter in ``node``, as for ``dir="auto"``; see _unicode.direction."""
    for kid in node.kids:
        if isinstance(kid, str):
            found = _unicode.direction(kid)
        elif kid.tag in ("script", "style", "bdi") or "dir" in kid.attrs:
            continue
        else:
            found = _first_direction(kid)
        if found >= 0:
            return found
    return -1


def _cell_text(node: _Node) -> str:
    """A table cell's text: whitespace collapsed, lines at ``br`` and between blocks."""
    lines: list[str] = [""]

    def walk(n: _Node) -> None:
        for kid in n.kids:
            if isinstance(kid, str):
                lines[-1] += kid
            elif kid.tag == "br":
                lines.append("")
            elif kid.tag not in ("script", "style"):
                block = kid.tag in ("p", "div", "li", "h1", "h2", "h3", "h4", "h5", "h6", "pre", "ul", "ol")
                if block:
                    lines.append("")
                walk(kid)
                if block:
                    lines.append("")

    walk(node)
    cleaned = [" ".join(_split(line.replace(" ", " "))) for line in lines]
    while cleaned and not cleaned[0]:
        cleaned.pop(0)
    while cleaned and not cleaned[-1]:
        cleaned.pop()
    return "\n".join(cleaned)


def _all_th(row: _Node) -> bool:
    cells = [k for k in row.kids if isinstance(k, _Node) and k.tag in ("td", "th")]
    return bool(cells) and all(k.tag == "th" for k in cells)


_HEX = "0123456789abcdefABCDEF"


def _unquote(path: str) -> str:
    """Percent-decoding of a relative URL path."""
    raw = path.encode("utf-8")
    out = bytearray()
    i = 0
    while i < len(raw):
        if raw[i] == 0x25 and i + 2 < len(raw) and chr(raw[i + 1]) in _HEX and chr(raw[i + 2]) in _HEX:
            out.append(int(raw[i + 1:i + 3], 16))
            i += 3
        else:
            out.append(raw[i])
            i += 1
    return out.decode("utf-8", "replace")


def _uri(href: str) -> str | None:
    """A link's address as printable ASCII, other characters percent-encoded; None for script links."""
    if not href or _lower(href).startswith("javascript:"):
        return None
    out = []
    for ch in href:
        if 0x21 <= ord(ch) <= 0x7E:
            out.append(ch)
        else:
            out.extend(f"%{b:02X}" for b in ch.encode("utf-8"))
    return "".join(out)


def render(document: "Document", html: str, *, width: float, height: float, margins: Sequence[float], font: str,
           size: float, fonts: Mapping[str, TrueTypeFont | Sequence[TrueTypeFont | None]] | None,
           base_dir: str | None, bookmarks: bool) -> "Page":
    if not isinstance(html, str):
        raise TypeError("html is a string")
    if len(margins) != 4 or any(not 0 <= m for m in margins):
        raise ValueError("margins are four numbers of at least 0: top, right, bottom, left")
    if margins[0] + margins[2] >= height or margins[1] + margins[3] >= width:
        raise ValueError("the margins leave no room on the page")
    if not 0 < size <= 1000:
        raise ValueError("size must be a positive number of points, up to 1000")
    families: dict[str, Sequence[TrueTypeFont | None]] = {}
    for name, value in (fonts or {}).items():
        family = [value] if isinstance(value, TrueTypeFont) else list(value)
        if not family or len(family) > 4 or family[0] is None \
                or any(f is not None and not isinstance(f, TrueTypeFont) for f in family):
            raise ValueError(f"font family {name!r}: give a TrueTypeFont, or up to four: regular, bold, italic, "
                             "bold italic (None for a missing one)")
        families[name] = family
    parsed = _parse(html)
    sheets: list[_Rule] = []
    for sheet in parsed.styles:
        _stylesheet(sheet, sheets)
    rules = _Rules(sheets)
    rules.check_work(parsed.root)  # before anything is drawn
    layout = _Layout(document, width, height, margins, font, size, families, base_dir, bookmarks, rules)
    root = _Style()
    root.size = size
    root.family = [_lower(font)]
    root.display = "block"
    layout.flow(parsed.root, root, "P")
    layout.finish()
    if parsed.title and document.info.title is None:
        document.info.title = parsed.title
    return layout.page
