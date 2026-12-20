"""Writes sample.pdf, the document the redaction tests in all three languages redact.

Page 1 has text shown every way (Tj, TJ with kerning, ', " with word spacing), a
filled background rectangle, a stroked line and a curve crossing the area, a
line outside it, an 8-bit RGB image (Flate) and a "JPEG" (DCTDecode, never
decoded) both reaching into the area, an inline image inside it, a form
XObject with text that reaches into it, a note in the area with a pop-up, and
a link outside it. Page 2 draws the same form where nothing is redacted, with
resources of its own. Run
with pdflib on the path: python make_sample.py, from this directory."""

import zlib

from pdflib import PdfWriter
from pdflib.objects import PdfDictionary, PdfName, PdfStream, PdfString

N = PdfName
w = PdfWriter("1.7")
font = w.add(PdfDictionary({"Type": N("Font"), "Subtype": N("Type1"), "BaseFont": N("Helvetica"),
                            "Encoding": N("WinAnsiEncoding")}))
pixels = b"".join(bytes((x * 8 % 256, y * 8 % 256, 128)) for y in range(32) for x in range(32))
image = w.add(PdfStream(zlib.compress(pixels), PdfDictionary({
    "Type": N("XObject"), "Subtype": N("Image"), "Width": 32, "Height": 32, "BitsPerComponent": 8,
    "ColorSpace": N("DeviceRGB"), "Filter": N("FlateDecode")})))
jpeg = w.add(PdfStream(b"\xff\xd8 not really a JPEG \xff\xd9", PdfDictionary({
    "Type": N("XObject"), "Subtype": N("Image"), "Width": 8, "Height": 8, "BitsPerComponent": 8,
    "ColorSpace": N("DeviceGray"), "Filter": N("DCTDecode")})))
form = w.add(PdfStream(b"BT /F1 10 Tf 0 0 Td (Form text: secret code 4711) Tj ET 0 -5 m 200 -5 l S",
                       PdfDictionary({"Type": N("XObject"), "Subtype": N("Form"), "BBox": [0, -10, 220, 20],
                                      "Resources": {"Font": {"F1": font}}})))
resources = PdfDictionary({"Font": {"F1": font}, "XObject": {"Im1": image, "Jp1": jpeg, "Fm1": form}})
page1 = b"""0.9 0.9 1 rg 50 500 400 250 re f
0 g
BT /F1 12 Tf 72 720 Td (Name: John Smith, SSN 123-45-6789) Tj
0 -20 Td [(Kerned) -250 (secret) 120 (words)] TJ
14 TL (Next line via quote: hidden) '
5 1 (Spaced words with secret inside) "
ET
1 0 0 RG 2 w 60 600 m 440 600 l S
0 0 1 RG 300 520 m 320 700 340 700 360 520 c S
0 g 60 520 m 120 520 l S
q 60 0 0 60 260 560 cm /Im1 Do Q
q 40 0 0 40 330 570 cm /Jp1 Do Q
q 20 0 0 20 210 640 cm BI /W 2 /H 2 /BPC 8 /CS /G ID \x10\x20\x30\x40 EI Q
q 1 0 0 1 150 600 cm /Fm1 Do Q
"""
page2 = b"q 1 0 0 1 72 700 cm /Fm1 Do Q\n"
pages_ref = w.reserve()
p1, p2 = w.reserve(), w.reserve()
note = w.reserve()
popup = w.add(PdfDictionary({"Type": N("Annot"), "Subtype": N("Popup"), "Rect": [450, 600, 550, 650],
                             "Parent": note}))
w.set(note, PdfDictionary({"Type": N("Annot"), "Subtype": N("Text"), "Rect": [220, 690, 240, 710],
                           "Contents": PdfString.text("Secret note"), "Popup": popup}))
link = w.add(PdfDictionary({"Type": N("Annot"), "Subtype": N("Link"), "Rect": [72, 400, 200, 420],
                            "Border": [0, 0, 0], "A": {"S": N("URI"), "URI": PdfString(b"https://example.com/")}}))
w.set(p1, PdfDictionary({"Type": N("Page"), "Parent": pages_ref, "MediaBox": [0, 0, 612, 792],
                         "Resources": resources, "Contents": w.add(PdfStream(page1)),
                         "Annots": [note, popup, link]}))
w.set(p2, PdfDictionary({"Type": N("Page"), "Parent": pages_ref, "MediaBox": [0, 0, 612, 792],
                         "Resources": {"Font": {"F1": font}, "XObject": {"Fm1": form}}, "Contents": w.add(PdfStream(page2))}))
w.set(pages_ref, PdfDictionary({"Type": N("Pages"), "Kids": [p1, p2], "Count": 2}))
root = w.add(PdfDictionary({"Type": N("Catalog"), "Pages": pages_ref}))
with open("sample.pdf", "wb") as f:
    f.write(w.to_bytes(root))
