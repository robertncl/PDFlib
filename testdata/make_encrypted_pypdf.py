"""Writes the encrypted test files that PDFBox cannot: revision 2 (RC4, 40 bits)
and revision 5 (AES-256 as in Adobe's deprecated extension level 3).

Uses pypdf, an independent implementation (and the ``cryptography`` package
for AES). Run from this directory: python3 make_encrypted_pypdf.py
pypdf picks random keys, so each run gives different bytes.
"""

from pypdf import PdfWriter

for name, algorithm in (("rc4-40-r2.pdf", "RC4-40"), ("aes-256-r5.pdf", "AES-256-R5")):
    writer = PdfWriter(clone_from="classic.pdf")
    writer.add_metadata({"/Title": "Secret title"})
    writer.encrypt("user", "owner", algorithm=algorithm)
    with open(name, "wb") as f:
        writer.write(f)
