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
| Pages, text and standard 14 fonts | planned | planned | planned |
| Images | planned | planned | planned |
| Merge and split | planned | planned | planned |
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

## Writing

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
