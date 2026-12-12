# PDFlib

An MIT-licensed PDF library for **Python**, **Java** and **.NET**, written from
the PDF specification (ISO 32000-1:2008 and ISO 32000-2).

All code here is original. It is written from the public specification and is not
derived from iText, PDFBox, PdfPig or any other PDF library. Some of those
libraries are used **only in the test suites**, as independent readers that check
that our output is valid PDF. They are not shipped with the library.

The three implementations share one design and one set of test vectors, so the
same calls produce byte-identical files in every language.

## Status

| Feature | Python | Java | .NET |
| --- | :---: | :---: | :---: |
| Object model and file writer | ✅ | ✅ | ✅ |
| Parser and reader | ✅ | ✅ | ✅ |
| Pages, text and standard 14 fonts | ✅ | ✅ | ✅ |
| Images (JPEG, PNG) | ✅ | ✅ | ✅ |
| Merge and split | ✅ | ✅ | ✅ |
| Encryption | planned | planned | planned |

## Reading

```python
from pdflib import PdfReader

reader = PdfReader("input.pdf")
print(reader.version, len(reader.pages))
if reader.info:
    print(reader.info.get("Title"))
content = reader.resolve(reader.pages[0]["Contents"])
print(reader.decode_stream(content))
```

The reader handles cross-reference tables and streams, object streams,
incremental updates and hybrid files. When a file's cross-reference information
is damaged or missing, it rebuilds it by scanning the file (`reader.repaired`
tells you this happened). Supported stream filters: FlateDecode (with PNG and
TIFF predictors), ASCIIHexDecode, ASCII85Decode and RunLengthDecode. Image
codecs, LZWDecode and encryption raise `PdfUnsupportedError` for now.

The shared test files in `testdata/` are built byte by byte by
`testdata/generate.py`, without using this library.

## Making documents

```python
from pdflib import Document, PageSize

doc = Document()
doc.info.title = "Report"
page = doc.add_page(*PageSize.A4)
page.draw_text("Quarterly report", 72, 770, font="Helvetica-Bold", size=24)
bottom = page.draw_text_box(long_text, 72, 740, width=450, font="Times-Roman", size=11, align="left")
page.draw_line(72, bottom - 10, 522, bottom - 10, width=0.5, color=(0.5, 0.5, 0.5))
page.draw_rect(72, 100, 200, 50, fill=(0.9, 0.9, 1))
doc.save("report.pdf")
```

Java and .NET have the same API (`page.drawTextBox(...)`, `page.DrawTextBox(...)`).
Text uses the standard 14 fonts (Helvetica, Times, Courier, Symbol, ZapfDingbats
and their variants), which every PDF viewer has, so no font is embedded. The Latin
fonts cover ASCII, Latin-1 and common typographic characters (WinAnsiEncoding);
other characters raise an error. `draw_text_box` wraps lines at spaces and aligns
them left, center or right. For anything else, `page.content` gives direct access
to the content stream operators.

Images:

```python
from pdflib import Image

logo = Image.open("logo.png")        # or Image.from_bytes(data); JPEG works the same way
page.draw_image(logo, 72, 700, width=120)   # height follows the aspect ratio
```

JPEGs (gray, RGB, CMYK) are embedded unchanged. PNGs (every color type and bit
depth, but not interlaced) keep their own compressed data unless they have an
alpha channel or a transparent palette; then the alpha goes into a soft mask.
An image drawn on several pages is stored once.

Files are byte-identical across the three languages except where an image is
recompressed (PNGs with alpha): each platform's zlib may compress differently.

Font widths come from Adobe's AFM files: see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## Merging and splitting

```python
from pdflib import Assembler, PdfReader, merge, split

data = merge([PdfReader.open("a.pdf"), PdfReader.open("b.pdf")])   # bytes
parts = split(PdfReader.open("book.pdf"), 10)                        # 10 pages each

out = Assembler()
out.add_pages(PdfReader.open("a.pdf"), [2, 0])   # third page, then first (zero-based)
out.add_pages(PdfReader.open("b.pdf"))           # every page
out.save("picked.pdf")
```

Java: `Assembler.merge(List.of(...), null)`, `Assembler.split(reader, 10)`,
`out.addPages(reader, 2, 0)`. .NET: `Assembler.Merge(...)`, `Assembler.Split(reader, 10)`,
`output.AddPages(reader, 2, 0)`.

Each page is copied with everything it uses, including the attributes it
inherits from its source page tree. Fonts and images shared by pages of one
source are copied once. Links between copied pages keep working; links to pages
left out become null. Outlines, named destinations, forms and the structure
tree are not copied.

## Low-level writing

```python
from pdflib import PdfName, PdfStream, PdfWriter

writer = PdfWriter()
pages = writer.reserve()
content = writer.add(PdfStream(b"0 0 m 100 100 l S"))
page = writer.add({"Type": PdfName("Page"), "Parent": pages,
                   "MediaBox": [0, 0, 612, 792], "Contents": content})
writer.set(pages, {"Type": PdfName("Pages"), "Kids": [page], "Count": 1})
root = writer.add({"Type": PdfName("Catalog"), "Pages": pages})
writer.save("line.pdf", root)
```

Java (`io.github.robertncl.pdflib`) and .NET (`PdfLib`) have the same classes:
`PdfWriter`, `PdfDictionary`, `PdfArray`, `PdfName`, `PdfString`, `PdfStream`,
`PdfReference` and so on.

## Layout and building

| Directory | Build and test | Requires |
| --- | --- | --- |
| `python/` | `pip install -e '.[test]' && pytest` | Python 3.10+ |
| `java/` | `mvn test` | JDK 17+, Maven |
| `dotnet/` | `dotnet test` | .NET 8 SDK |

## License

MIT: see [LICENSE](LICENSE).
