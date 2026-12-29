"""Writes the FDF and XFDF samples here, by hand rather than with the library.

They have what other programs write: carriage returns, indirect fields and
values, values as text streams, names, arrays, UTF-16 and an encoding that the
file names; and in XFDF, prefixes, CDATA and character references. What each
holds is in values.txt.
"""

from pathlib import Path

HERE = Path(__file__).parent


def utf16(text: str) -> bytes:
    return b"<" + (b"\xfe\xff" + text.encode("utf-16-be")).hex().encode() + b">"


tree = b"\r".join([
    b"%FDF-1.2", b"%\xe2\xe3\xcf\xd3",
    b"1 0 obj", b"<</FDF<</F 5 0 R/Fields 2 0 R/ID[<00><01>]>>/Type/Catalog>>", b"endobj",
    b"2 0 obj", b"[<</T(person)/Kids[3 0 R<</T(city)/V(K\\370benhavn)>>]>>"
    b"<</T(notes)/V 4 0 R>><</T(agree)/V/Yes>><</T(size)/V(L)>><</T(colors)/V[(Red)" + utf16("Größe") + b"]>>"
    b"<</T(empty)>><</T(none)/V()>><</T(money)/V(\\240 5)>><</T(twice)/V(1)>><</T(twice)/V(2)>><</T(twice)>>]", b"endobj",
    b"3 0 obj", b"<</T(name)/V" + utf16("Zoë 日本 😀") + b">>", b"endobj",
    b"4 0 obj", b"<</Length 11>>stream", b"\none\rtwo\rend", b"endstream", b"endobj",
    b"5 0 obj", b"<</Type/Filespec/F(old.pdf)/UF" + utf16("påske.pdf") + b">>", b"endobj",
    b"trailer", b"<</Root 1 0 R>>", b"%%EOF", b""])

flat = ("%FDF-1.2\n1 0 obj\n<< /FDF << /Encoding /utf_8 /F (form.pdf) /Fields [\n"
        "<< /T (person.name) /V (Zoë 日本) >>\n<< /T (person.city) /V (Oslo) >>\n<< /T (agree) /V /Yes >>\n"
        "] >> >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n").encode("utf-8")

xml = """<?xml version="1.0" encoding="UTF-8"?>
<!-- <field name="not"/> -->
<x:xfdf xmlns:x="http://ns.adobe.com/xfdf/" xml:space="preserve">
  <x:f href="a &amp; b.pdf"/>
  <x:ids original="00" modified="01"/>
  <x:annots><x:text page="0" name="note"/></x:annots>
  <x:fields>
    <x:field name="person">
      <x:field name="name"><x:value>Zo&#xEB; &lt;日本&gt; 😀</x:value></x:field>
      <x:field name="city"><x:value><![CDATA[<b>&amp;]]> Oslo</x:value></x:field>
    </x:field>
    <x:field name="notes"><x:value>one&#13;two
end</x:value></x:field>
    <x:field name="colors"><x:value>Red</x:value><x:value> Blue </x:value></x:field>
    <x:field name="agree"><x:value>Yes</x:value></x:field>
    <x:field name="empty"/>
    <x:field name="none"><x:value></x:value></x:field>
    <x:field name="rich"><x:value-richtext><body>text</body></x:value-richtext></x:field>
  </x:fields>
</x:xfdf>
"""

if __name__ == "__main__":
    (HERE / "tree.fdf").write_bytes(tree)
    (HERE / "flat.fdf").write_bytes(flat)
    (HERE / "tree.xfdf").write_bytes(xml.replace("\n", "\r\n").encode("utf-8"))
    (HERE / "utf16.xfdf").write_bytes(b"\xff\xfe" + xml.replace("UTF-8", "UTF-16").encode("utf-16-le"))
