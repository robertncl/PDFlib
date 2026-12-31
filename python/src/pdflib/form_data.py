"""The values of a form apart from the form: FDF and XFDF files.

Implemented from ISO 32000-1:2008, 12.7.7 "Forms Data Format": an FDF file is
written as a PDF file is, and its catalog has an FDF dictionary with the fields,
a tree like that of the form, and the file they are for; and from ISO 19444-1,
XFDF 3.0, which says the same in XML.

Get the data of a form with :meth:`PdfReader.form_data`, or read a file with
:meth:`FormData.read`; write it with :meth:`FormData.to_fdf` or
:meth:`FormData.to_xfdf`; fill in a form with :meth:`Editor.set_fields`. Only the
fields and their values are read and written, not annotations, rich text,
scripts or pages.
"""

from __future__ import annotations

import os
from collections.abc import Sequence
from dataclasses import dataclass, field

from . import _xml
from .errors import PdfSyntaxError
from .objects import PdfArray, PdfDictionary, PdfName, PdfObject, PdfString

__all__ = ["FormData"]

#: The most characters of names and values that are written: fields can share a long value.
MAX_CHARACTERS = 64 * 1024 * 1024
_MAX_LEVELS = 64  # of the tree of fields, as forms are read


class _Entry:
    """A name in the tree of fields: the values of the field with that name, and the names below it."""

    __slots__ = ("kids", "name", "values")

    def __init__(self) -> None:
        self.name = ""  # the full name of the field, if there is one
        self.values: tuple[str, ...] | None = None
        self.kids: dict[str, _Entry] = {}


@dataclass
class FormData:
    """The values of a form's fields, as FDF and XFDF files hold them.

    ``values`` maps the full name of each field to its value, or to a sequence of
    them for a list box, which is empty if the field has none. The value of a check
    box or radio button is the name of a state, as in :class:`FormField`; the
    names of these fields are also in ``states``, for FDF writes such values in a
    way of its own. ``file`` is the name of the file with the form, or None.
    """

    values: dict[str, str | Sequence[str]] = field(default_factory=dict)
    states: set[str] = field(default_factory=set)
    file: str | None = None

    @classmethod
    def read(cls, data: bytes) -> "FormData":
        """Read an FDF or an XFDF file, whichever it is.

        Raises PdfSyntaxError if it is neither, and PdfUnsupportedError if its
        values are in an encoding other than those of PDF or Unicode."""
        data = bytes(data)
        if b"%FDF-" in data[:1024]:
            return _read_fdf(data)
        start = data[:1024].lstrip(b" \t\r\n")
        if not start.startswith((b"<", b"\xef\xbb\xbf", b"\xfe\xff", b"\xff\xfe")):
            raise PdfSyntaxError("the file is neither FDF nor XFDF")
        try:
            return _read_xfdf(data)
        except ValueError as e:
            raise PdfSyntaxError(str(e)) from None

    @classmethod
    def open(cls, path: str | os.PathLike[str]) -> "FormData":
        """Read an FDF or XFDF file from disk."""
        with open(path, "rb") as f:
            return cls.read(f.read())

    def to_fdf(self) -> bytes:
        """The data as an FDF file. Names are split at their periods."""

        def write(entry: _Entry) -> PdfArray:
            out = PdfArray()
            for part, kid in entry.kids.items():
                if kid.values is not None:
                    d = PdfDictionary({"T": PdfString.text(part)})
                    texts = [PdfName(v) if kid.name in self.states else PdfString.text(v) for v in kid.values]
                    if texts:
                        d["V"] = texts[0] if len(texts) == 1 else texts
                    out.append(d)
                if kid.kids:
                    out.append(PdfDictionary({"T": PdfString.text(part), "Kids": write(kid)}))
            return out

        fdf = PdfDictionary()
        if self.file is not None:
            fdf["F"] = PdfString.text(self.file)
            if not self.file.isascii():  # an F string has no encoding that every reader knows (7.11.2)
                fdf["F"] = PdfDictionary({"Type": PdfName("Filespec"), "F": PdfString.text(self.file),
                                          "UF": PdfString.text(self.file)})
        fdf["Fields"] = write(self._tree())
        out = bytearray(b"%FDF-1.2\n%\xe2\xe3\xcf\xd3\n1 0 obj\n")
        PdfDictionary({"FDF": fdf}).write_to(out)
        out += b"\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n"
        return bytes(out)

    def to_xfdf(self) -> bytes:
        """The data as an XFDF file. Names are split at their periods.

        Raises ValueError for the few characters that XML has no way to write, such as
        most control characters; FDF can hold them."""
        out = ['<?xml version="1.0" encoding="UTF-8"?>\n'
               '<xfdf xmlns="http://ns.adobe.com/xfdf/" xml:space="preserve">\n']
        if self.file is not None:
            out.append(f'<f href="{_escaped(self.file, True)}"/>\n')
        out.append("<fields>\n")

        def write(entry: _Entry) -> None:
            for part, kid in entry.kids.items():
                name = _escaped(part, True)
                if kid.values is not None:
                    values = "".join(f"<value>{_escaped(v, False)}</value>" for v in kid.values)
                    out.append(f'<field name="{name}">{values}</field>\n' if values else f'<field name="{name}"/>\n')
                if kid.kids:
                    out.append(f'<field name="{name}">\n')
                    write(kid)
                    out.append("</field>\n")

        write(self._tree())
        out.append("</fields>\n</xfdf>\n")
        return "".join(out).encode("utf-8")

    def _tree(self) -> _Entry:
        root = _Entry()
        left = MAX_CHARACTERS
        for name, value in self.values.items():
            if not name:
                raise ValueError("a field needs a name")
            values = _values(value)
            left -= len(name)
            for v in values:
                left -= len(v) + 1
                if left < 0:
                    break
            if left < 0:
                raise ValueError(f"the names and values are longer than {MAX_CHARACTERS} characters together")
            parts = name.split(".")
            if "" in parts:  # read back, it would not be there
                parts = [name]
            elif len(parts) > _MAX_LEVELS:
                parts[_MAX_LEVELS - 1:] = [".".join(parts[_MAX_LEVELS - 1:])]
            entry = root
            for part in parts:
                kid = entry.kids.get(part)
                if kid is None:
                    kid = entry.kids[part] = _Entry()
                entry = kid
            entry.name = name
            entry.values = values
        return root

    def _add(self, name: str, values: tuple[str, ...], state: bool = False) -> None:
        """Add what a file says of a field; the last value counts, if it does so twice."""
        if name and (values or name not in self.values):
            self.values[name] = values
            if state:
                self.states.add(name)
            else:
                self.states.discard(name)


def _values(value: str | Sequence[str]) -> tuple[str, ...]:
    values = (value,) if isinstance(value, str) else tuple(value)
    if not all(isinstance(v, str) for v in values):
        raise TypeError("a value is text or a sequence of texts")
    return values


# -- FDF -------------------------------------------------------------------------


def _read_fdf(data: bytes) -> FormData:
    from .forms import _Values, _tree_nodes
    from .reader import PdfReader

    reader = PdfReader(data)
    fdf = reader.resolve(reader.catalog.get("FDF"))
    if not isinstance(fdf, PdfDictionary):
        raise PdfSyntaxError("the file has no FDF dictionary")
    out = FormData()
    file = reader.resolve(fdf.get("F"))
    if isinstance(file, PdfDictionary):
        named = [reader.resolve(file.get(key)) for key in ("UF", "F")]
        file = next((n for n in named if isinstance(n, PdfString)), None)
    if isinstance(file, PdfString):
        out.file = file.to_text()
    encoding = reader.resolve(fdf.get("Encoding"))
    texts = _Values(reader, encoding.value if isinstance(encoding, PdfName) else None)
    fields = reader.resolve(fdf.get("Fields"))
    for node in _tree_nodes(reader, fields) if isinstance(fields, PdfArray) else []:
        value: PdfObject = reader.resolve(node.dictionary.get("V"))
        out._add(node.name, texts.all(value), isinstance(value, PdfName))
    return out


# -- XFDF ------------------------------------------------------------------------


def _escaped(text: str, attribute: bool) -> str:
    for c in text:
        if c < " " and c not in "\t\n\r" or c in "\ufffe\uffff" or "\ud800" <= c <= "\udfff":
            raise ValueError(f"XML has no way to write the character U+{ord(c):04X}: use FDF")
    text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\r", "&#13;")
    if attribute:
        text = text.replace('"', "&quot;").replace("\t", "&#9;").replace("\n", "&#10;")
    return text


def _read_xfdf(data: bytes) -> FormData:
    from .forms import _MAX_NAME_BYTES, _MAX_NODES

    # Line breaks are single newlines, unless written as character references (XML 1.0, 2.11).
    text = _xml.decode(data.lstrip(b" \t\r\n"), "the XFDF").replace("\r\n", "\n").replace("\r", "\n")
    root = _xml.parse(text, "the XFDF")
    if root.name != "xfdf":
        raise ValueError(f"the document element is <{root.name}>, not <xfdf>")
    out = FormData()
    stack: list[tuple[_xml.Node, str]] = []
    for kid in reversed(root.kids):
        if kid.name == "f":
            out.file = kid.attrs.get("href", out.file)
        elif kid.name == "fields":
            stack += [(f, "") for f in reversed(kid.kids) if f.name == "field"]
    count = characters = 0
    while stack:
        node, parent = stack.pop()
        part = node.attrs.get("name", "")
        name = f"{parent}.{part}" if parent and part else part or parent
        count += 1
        characters += len(name)
        if count > _MAX_NODES or characters > _MAX_NAME_BYTES:
            raise ValueError("the XFDF has too many fields, or too long names")
        kids = [k for k in node.kids if k.name == "field"]
        values = tuple(k.text() for k in node.kids if k.name == "value")
        if values or not kids:
            out._add(name, values)
        stack += [(k, name) for k in reversed(kids)]
    return out
