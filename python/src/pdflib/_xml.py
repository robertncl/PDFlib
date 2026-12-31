"""A small XML parser (XML 1.0), for the formats that are read: SVG and XFDF.

Written for untrusted input: no DTD is read, so none can define entities, and
nothing outside the document is; only the predefined entities and character
references are replaced; elements nest at most :data:`MAX_DEPTH` deep; and it
takes time in step with the length of the text. Names are read without their
namespace prefix, and attributes with one are left out, except ``href``.
"""

from __future__ import annotations

__all__ = ["HEX", "MAX_DEPTH", "Node", "WS", "decode", "entities", "lower", "parse"]

#: The deepest that elements may nest.
MAX_DEPTH = 128

WS = " \t\n\r"
HEX = "0123456789abcdefABCDEF"


def lower(text: str) -> str:
    """ASCII lowercase, the same in every language."""
    return "".join(chr(ord(c) + 32) if "A" <= c <= "Z" else c for c in text)


def _error(what: str, message: str) -> ValueError:
    return ValueError(f"{what} is not well-formed: {message}")


class Node:
    __slots__ = ("_classes", "attrs", "children", "kids", "name", "parent")

    def __init__(self, name: str, attrs: dict[str, str]) -> None:
        self.name = name
        self.attrs = attrs
        self.children: list[Node | str] = []  # elements and text, in order
        self.kids: list[Node] = []  # the elements alone
        self.parent: Node | None = None
        self._classes: dict[str, None] | None = None

    def classes(self) -> dict[str, None]:
        """The names in its class attribute, each once."""
        if self._classes is None:
            self._classes = dict.fromkeys(c for c in self.attrs.get("class", "").split(" ") if c)
        return self._classes

    def elements(self) -> list[Node]:
        return self.kids

    def text(self) -> str:
        return "".join(c for c in self.children if isinstance(c, str))


def decode(data: bytes, what: str) -> str:
    """The text of a document; ``what`` is what error messages call it."""
    try:
        if data.startswith(b"\xef\xbb\xbf"):
            return data[3:].decode("utf-8")
        if data.startswith(b"\xfe\xff"):
            return data[2:].decode("utf-16-be")
        if data.startswith(b"\xff\xfe"):
            return data[2:].decode("utf-16-le")
        if data.startswith(b"<?xml"):
            end = data.find(b"?>")
            declaration = lower(data[:max(end, 0)].decode("latin-1"))
            for quote in ('"', "'"):
                at = declaration.find("encoding=" + quote)
                if at >= 0:
                    close = declaration.find(quote, at + 10)
                    name = declaration[at + 10:close if close >= 0 else len(declaration)]
                    if name in ("iso-8859-1", "latin1", "latin-1", "us-ascii", "ascii"):
                        return data.decode("latin-1")
                    if name not in ("utf-8", "utf8"):
                        raise ValueError(f"{what}'s encoding {name!r} is not supported: use UTF-8")
        return data.decode("utf-8")
    except UnicodeDecodeError:
        raise ValueError(f"{what} is not valid UTF-8 or UTF-16") from None


_PREDEFINED = {"lt": "<", "gt": ">", "amp": "&", "quot": '"', "apos": "'"}


def entities(text: str) -> str:
    """Replace the predefined entities and character references (XML 1.0, 4.1
    and 4.6); anything else is left as it is."""
    if "&" not in text:
        return text
    out = []
    pos = 0
    while True:
        at = text.find("&", pos)
        if at < 0:
            out.append(text[pos:])
            return "".join(out)
        out.append(text[pos:at])
        end = text.find(";", at, at + 13)
        name = text[at + 1:end] if end > 0 else ""
        value = _PREDEFINED.get(name)
        if value is None and len(name) > 1 and name[0] == "#":
            hexadecimal = name[1] in "xX"
            digits = name[2:] if hexadecimal else name[1:]
            if digits and all(c in (HEX if hexadecimal else "0123456789") for c in digits):
                code = int(digits, 16 if hexadecimal else 10)
                if 0 < code <= 0x10FFFF and not 0xD800 <= code <= 0xDFFF:
                    value = chr(code)
        if value is None:
            out.append("&")
            pos = at + 1
        else:
            out.append(value)
            pos = end + 1


def parse(text: str, what: str) -> Node:
    """The document element, read by a small XML parser: no DTD is read and no
    entities but the predefined ones are expanded."""
    stack: list[Node] = []
    root: Node | None = None
    pos, n = 0, len(text)
    while pos < n:
        lt = text.find("<", pos)
        if lt < 0:
            lt = n
        if lt > pos:
            if stack:
                stack[-1].children.append(entities(text[pos:lt]))
            pos = lt
            continue
        if text.startswith("<?", pos):
            end = text.find("?>", pos)
            if end < 0:
                raise _error(what, "an unclosed processing instruction")
            pos = end + 2
        elif text.startswith("<!--", pos):
            end = text.find("-->", pos + 4)
            if end < 0:
                raise _error(what, "an unclosed comment")
            pos = end + 3
        elif text.startswith("<![CDATA[", pos):
            end = text.find("]]>", pos)
            if end < 0:
                raise _error(what, "an unclosed CDATA section")
            if stack:
                stack[-1].children.append(text[pos + 9:end])
            pos = end + 3
        elif text.startswith("<!", pos):  # a DOCTYPE: its internal subset is skipped, not read
            end = text.find(">", pos)
            bracket = text.find("[", pos, max(end, pos))
            if bracket >= 0:
                close = text.find("]", bracket)
                end = text.find(">", close) if close >= 0 else -1
            if end < 0:
                raise _error(what, "an unclosed declaration")
            pos = end + 1
        elif text.startswith("</", pos):
            end = text.find(">", pos)
            if end < 0:
                raise _error(what, "an unclosed end tag")
            name = text[pos + 2:end].strip(WS)
            if not stack or stack[-1].name != name[name.rfind(":") + 1:]:
                raise _error(what, f"</{name}> does not close the open element")
            stack.pop()
            pos = end + 1
        else:
            if root is not None and not stack:
                raise _error(what, "more than one document element")
            node, empty, pos = _start_tag(text, pos + 1, what)
            if stack:
                stack[-1].children.append(node)
                stack[-1].kids.append(node)
                node.parent = stack[-1]
            else:
                root = node
            if not empty:
                if len(stack) >= MAX_DEPTH:
                    raise ValueError(f"{what} nests elements more than {MAX_DEPTH} deep")
                stack.append(node)
    if root is None:
        raise _error(what, "no document element")
    if stack:
        raise _error(what, "the document ends inside an element")
    return root


def _start_tag(text: str, pos: int, what: str) -> tuple[Node, bool, int]:
    """A start tag's element, whether it is empty (``/>``), and where it ends."""
    n = len(text)
    start = pos
    while pos < n and text[pos] not in WS and text[pos] not in "/>":
        pos += 1
    name = text[start:pos]
    if not name:
        raise _error(what, "a tag without a name")
    attrs: dict[str, str] = {}
    while True:
        while pos < n and text[pos] in WS:
            pos += 1
        if pos >= n:
            raise _error(what, f"an unclosed <{name}> tag")
        if text[pos] == ">":
            return Node(name[name.rfind(":") + 1:], attrs), False, pos + 1
        if text.startswith("/>", pos):
            return Node(name[name.rfind(":") + 1:], attrs), True, pos + 2
        start = pos
        while pos < n and text[pos] not in WS and text[pos] not in "=/>":
            pos += 1
        key = text[start:pos]
        while pos < n and text[pos] in WS:
            pos += 1
        if not key or pos >= n or text[pos] != "=":
            raise _error(what, f"an attribute without a value in <{name}>")
        pos += 1
        while pos < n and text[pos] in WS:
            pos += 1
        if pos >= n or text[pos] not in "\"'":
            raise _error(what, f"an unquoted attribute in <{name}>")
        end = text.find(text[pos], pos + 1)
        if end < 0:
            raise _error(what, f"an unclosed attribute in <{name}>")
        value = entities(text[pos + 1:end].replace("\t", " ").replace("\n", " ").replace("\r", " "))
        pos = end + 1
        colon = key.find(":")
        if colon < 0:
            attrs.setdefault(key, value)
        elif key[colon + 1:] == "href" and "href" not in attrs:  # xlink:href
            attrs["href"] = value
