# Third-party notices

## Adobe Core 14 AFM files

`third_party/adobe-core14-afm/` contains the font metrics (AFM) files for the
14 standard PDF fonts, unmodified, together with Adobe's `MustRead.html`, which
sets the terms under which they may be used, copied and distributed. They are
Copyright Adobe Systems Incorporated; see each file's header.

`tools/gen_standard14.py` reads these files and writes the glyph widths into
generated source files, re-indexed by character code:

- `python/src/pdflib/_standard14.py`
- `java/src/main/java/io/github/robertncl/pdflib/Standard14Data.java`
- `dotnet/src/PdfLib/Standard14Data.cs`

`tools/gen_encodings.py` reads the glyph names and codes in the same AFM files
(StandardEncoding and the Symbol font's built-in encoding) and writes the
tables that text extraction uses to turn character codes back into Unicode:

- `python/src/pdflib/_encodings.py`
- `java/src/main/java/io/github/robertncl/pdflib/EncodingData.java`
- `dotnet/src/PdfLib/EncodingData.cs`

Each generated file says that it was derived from the AFM files. No other
third-party code or data is included in the libraries. pypdf, PDFBox and PdfPig
are used only by the test suites and are not distributed with this project.
