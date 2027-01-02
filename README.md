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
| Images (JPEG, PNG, GIF, BMP) | ✅ | ✅ | ✅ |
| Merge and split (bookmarks, form fields and tags kept) | ✅ | ✅ | ✅ |
| Encryption (passwords: RC4, AES-128, AES-256; certificates: public-key handler, with RSA or EC keys) | ✅ | ✅ | ✅ |
| Text extraction | ✅ | ✅ | ✅ |
| Links and bookmarks (write and read) | ✅ | ✅ | ✅ |
| Actions of links, bookmarks, pages and documents (write, and list those of a file) | ✅ | ✅ | ✅ |
| Annotations: notes, markup, shapes, ink, free text, stamps (write and read) | ✅ | ✅ | ✅ |
| Forms (AcroForm): create, read, fill, flatten | ✅ | ✅ | ✅ |
| Form data as FDF and XFDF: read, write, export from a form, fill a form in | ✅ | ✅ | ✅ |
| Compressed output (FlateDecode), LZWDecode and BrotliDecode reading | ✅ | ✅ | ✅ |
| Editing: stamps, watermarks, rotation, links, info; incremental update | ✅ | ✅ | ✅ |
| Moving, deleting, adding and copying pages of an existing document; inserting pages of others | ✅ | ✅ | ✅ |
| Editing encrypted files (same passwords, permissions enforced) | ✅ | ✅ | ✅ |
| Redaction: text, images, paths, forms, patterns, soft masks, gradients and annotations removed from areas of a page | ✅ | ✅ | ✅ |
| Digital signatures: sign (PAdES B-B; RSA PKCS #1 v1.5, RSA-PSS, ECDSA on P-256/P-384/P-521, or the post-quantum ML-DSA and SLH-DSA) and verify; RFC 3161 time stamps on signatures (B-T) and documents; validation data in a DSS (B-LT, B-LTA); certification (DocMDP) and locked fields (FieldMDP); what changed after signing; trust in certificates: chains, OCSP and CRLs | ✅ | ✅ | ✅ |
| Tables: wrapped cells, column and row spans, repeated headers, page breaks, rows split across pages | ✅ | ✅ | ✅ |
| Barcodes: EAN-13, EAN-8, UPC-A, UPC-E (with add-ons), Code 128, GS1-128, Code 39, Interleaved 2 of 5, Codabar, MSI, POSTNET, PLANET, QR Code, Data Matrix, GS1 DataMatrix, PDF417 | ✅ | ✅ | ✅ |
| Text extraction from Chinese, Japanese and Korean fonts without ToUnicode: Adobe's CMaps and character collections | ✅ | ✅ | ✅ |
| Text extraction from embedded fonts without ToUnicode: encodings, glyph names and characters in Type 1, CFF, TrueType and OpenType programs | ✅ | ✅ | ✅ |
| Tagged PDF: structure tree, reading order, alternate text, artifacts, language; links, annotations and form fields | ✅ | ✅ | ✅ |
| Reading the structure tree and the text of its elements; role maps | ✅ | ✅ | ✅ |
| Tagging what is added to an existing tagged file | ✅ | ✅ | ✅ |
| PDF/A-2 and PDF/A-3, levels A, B and U | ✅ | ✅ | ✅ |
| PDF/UA-1 (accessible PDF) | ✅ | ✅ | ✅ |
| TrueType fonts: embedding with subsetting, any Unicode text | ✅ | ✅ | ✅ |
| OpenType CFF fonts (`.otf`, subset) and font collections (`.ttc`, `.otc`) | ✅ | ✅ | ✅ |
| Ligatures (GSUB `liga`) and kerning (GPOS `kern`, `kern` table) for TrueType/OpenType fonts | ✅ | ✅ | ✅ |
| Arabic, Hebrew and other right-to-left text: bidirectional order, joined letters, placed marks (GSUB, GPOS) | ✅ | ✅ | ✅ |
| Scripts written in syllables: Devanagari and the other scripts of India, Sinhala, Khmer, Myanmar, Thai and Lao | ✅ | ✅ | ✅ |
| Object streams and cross-reference streams on output | ✅ | ✅ | ✅ |
| Image extraction (JPEG and JPEG 2000 as they are, others as PNG); CCITT fax, JPEG, JPEG 2000 and JBIG2 decoding | ✅ | ✅ | ✅ |
| HTML and CSS to PDF (basic: blocks, inline styles, lists, tables, images, links, floats, flex) | ✅ | ✅ | ✅ |
| Page labels, page boxes and rotation, page layout and mode, viewer preferences | ✅ | ✅ | ✅ |
| File attachments (embedded files; PDF/A-3 associated files) | ✅ | ✅ | ✅ |
| Vector graphics: paths, circles, ellipses, polygons, rounded rectangles, dashes, caps, joins; gray, RGB, CMYK, spot, Lab and ICC colors; opacity, blend modes and soft masks; transforms; clipping; linear and radial gradients; tiling and gradient patterns | ✅ | ✅ | ✅ |
| Layers (optional content): visibility, printing, locking, nesting, radio groups; annotations and fields in layers; on new and edited documents; an existing file's layers shown, hidden or locked; read | ✅ | ✅ | ✅ |
| SVG drawn as vector graphics: shapes, paths and arcs, groups, `use` and symbols, viewports, transforms, colors, gradients, dashes, opacity, clipping, text, `data:` images, CSS | ✅ | ✅ | ✅ |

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
is damaged or missing, or leads to no page, it rebuilds it by scanning the file (`reader.repaired`
tells you this happened). A damaged object is then read as far as it makes sense: words and brackets
that do not belong in an array or a dictionary are left out, and one that lacks its end stops where
the object does. The pages of a file whose page tree is lost come in the order of their object numbers.
A page that the page tree lists more than once is there each time. An edit gives each of them an
object of its own, so what is done to one is not done to the others; bookmarks, links and the
structure tree go to the first. A page keeps its place, and gets an object of its own, if repairing
the file shows that its object is another one.
A file may lack its `%PDF-` header. Supported stream filters: FlateDecode and LZWDecode
(both with PNG and TIFF predictors), ASCIIHexDecode, ASCII85Decode,
RunLengthDecode, and the image codecs CCITTFaxDecode, DCTDecode, JBIG2Decode and
JPXDecode. BrotliDecode, which the PDF Association adds to PDF 2.0, is supported as well, with the same
predictors: the decoder is written from RFC 7932, and needs no other library. Streams with a
dictionary of their own are not, and the writer does not use Brotli, which few viewers
can read yet. A FlateDecode or BrotliDecode stream that is damaged or cut off gives what comes before the damage,
the same bytes in all three languages; only one that gives nothing raises `PdfSyntaxError`.
Encrypted files are covered below.

Limits for untrusted files: no filter may produce more than 256 MiB
(`pdflib.filters.MAX_DECODED_SIZE`; pass `max_size` to `decode_filters`, or `maxSize` in Java
and .NET, to change it), so a small, highly compressed stream cannot exhaust
memory. Brotli data may ask for 32 steps for each of its bytes, and 100,000 more. A chain of indirect `/Length` or object-stream references more than 32
objects deep stops being followed, so a hostile file cannot overflow the stack;
the stream is then read up to its `endstream`. Cross-reference streams and object
streams may list no more objects than the file has bytes (or 262,144, if that is more),
since a few hundred compressed bytes could otherwise claim millions of them; and decoded
object streams are kept for reuse only up to 64 MiB in all. What is read from object streams is
limited as well, to about a million objects and four more for each byte of the file, where 16
bytes count as an object, and so does an escape or a parenthesis in a string: many times what
real files hold. Each object is parsed only up
to the start of the next one (by the cross-reference offsets, or by the object
headers found when the file is repaired), so a damaged object such as an
unterminated string cannot make every object scan the rest of the file; reading
or repairing a file takes time linear in its size. An object that is too damaged to read is
tried once, however many others name it. Malformed input raises
`PdfSyntaxError` (`PdfSyntaxException`), including names containing `#00` and
numbers too large for a double. A string that many objects share (an outline
title, a field value) is turned into text once, so every use shares one copy.

Many objects can also share one array, dictionary or name, which would let a small file
ask for a great deal of work, so this is limited too. An array of kids that several nodes of
a tree name is read once, and so are the options and values that form fields share. A form gives
its fields up to 500,000 kids and 64 MiB of full names in all. A stream may have 32 filters
(`MAX_FILTERS`). The images of one page may decode to 1 GiB in all, and one edit may copy
10 million entries of the file's dictionaries and arrays, as each page it changes or redacts gets
its own; more raises `PdfSyntaxError`. Pages that inherit their resources from a node of the page tree
share one copy of them when they are merged.

Files also bring the keys their signatures are checked with. An RSA key may have 16,384 bits, and
its exponent 64 (256 in keys of up to 3,072 bits). `signatures()` checks a signature once, however
many fields have it, and stops after about 10 seconds of work: the signatures left are not valid,
and their `problem` says that they were not checked. Opening a file with a `CertificateKey` uses the
private key 64 times at most.

The whole file is still read into memory, so cap the size of files you accept.

The shared test files in `testdata/` are built byte by byte by
`testdata/generate.py`, without using this library. The exceptions are the
JPEGs (`make_jpegs.java`, Java's ImageIO, and `make_jpeg_decoding.py`, Pillow), the JBIG2 images (`make_jbig2.py`, which has an encoder and
checks each image with PDFium), the JPEG 2000 images (`make_jpeg2000.py`, OpenJPEG), the GIFs and BMPs (`make_bitmaps.py`, partly
Pillow and partly byte by byte) and the encrypted files
(`make_encrypted.java` with PDFBox, `make_encrypted_pypdf.py` with pypdf), which
come from independent implementations on purpose. `testdata/signing/` holds keys and
certificates made with OpenSSL (`make_keys.sh`). They exist only for the tests: the private
keys are public, so trust nothing they sign. It also holds a file whose signature OpenSSL made
(`make_signed.py`).

## Extracting text

```python
reader = PdfReader("input.pdf")
print(reader.extract_text(0))            # first page, a line of text per line
for chunk in reader.extract_chunks(0):   # the same text with positions, as drawn
    print(chunk.text, chunk.x, chunk.y, chunk.size)
```

Java: `reader.extractText(0)`, `reader.extractChunks(0)`. .NET: `reader.ExtractText(0)`,
`reader.ExtractChunks(0)`.

The extractor runs the page's content stream, places each piece of text on the
page, and reads the pieces back in lines, top to bottom and left to right; it
adds a space where a gap is wider than about half a space (an eighth of the font
size at most). It follows form XObjects, and handles rotated text, text rise,
kerning and word spacing. A Type 3 font may draw its glyphs at any scale, so the
`size` of its text is judged by how wide they are.

Text comes from ToUnicode maps when a font has one; otherwise from the font's
encoding (Standard, WinAnsi, MacRoman, those of Symbol and ZapfDingbats, with
`Differences` and the names of the Adobe Glyph List, of TeX fonts, and made of
others, such as `f_i`, `a.sc`, `uniXXXX` and `uXXXXX`). Composite (Type 0) fonts
are read through their CMap, in the file or known by its name, and the text of
their character collection (see below).

Where the PDF is silent, the program of an embedded font often is not: the
extractor reads the encoding and the glyph names of Type 1 and CFF fonts, and the
`cmap` and `post` tables of TrueType and OpenType ones (with `CIDToGIDMap`, if the
font has one). What a simple font still does not say is read by the code, as if it
were text, and a font that the page lacks is read as Helvetica, as viewers show it.
A glyph that is still not known leaves a gap between the texts on its two sides.

Text shown two or more times at the same place, to look bold, is there once in
`extract_text`, and marks that a file shows before their letter follow it.

`extract_text` gives right-to-left lines in reading order, and uses `ActualText` where a file has
it. The order is worked out from the letters on the line, as a PDF does not record it, so a line
that mixes both directions can come out differently from how it was written. `extract_chunks` gives
the characters from left to right, as they are drawn.

Chinese, Japanese and Korean fonts often have no ToUnicode map, but name a CMap or a character
collection that readers have to know. The library has tables for these, made from Adobe's files
(see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)) and the same in all three languages:

- the CMaps in ISO 32000-1 Table 118 and the others that Adobe has: Unicode (UCS-2, UTF-8, UTF-16
  and UTF-32), Shift-JIS, EUC, JIS, GB 2312, GBK, GB 18030, Big Five with the characters of Hong
  Kong, CNS 11643, KS X 1001, UHC and Johab;
- the text of the characters in the collections Adobe-Japan1, GB1, CNS1, Korea1 and KR, for fonts
  that have Identity-H, or a CMap in the file.

A CMap in the file may be based on another one (`UseCMap`). Characters for vertical writing, such as
turned brackets, are read as the ordinary ones. The tables add 0.3 MB to a package, and each is
loaded when a font first needs it.

Vertical lines are read from top to bottom, and one after the other from right to left. A font has
them if its CMap says so (`WMode`), as those with names that end in `-V` do, and its `DW2` and `W2`
say how far down each character goes. In `extract_chunks`, a vertical chunk goes from the top to the
bottom of its text, in the middle of the line. Numbers or letters set across a vertical line are
lines of their own.

Not yet: Type 3 glyph
procedures, and text in annotations. An Identity-H font gives no text if neither
ToUnicode, nor its program, nor one of these collections says what its glyphs are. Marked
content with an `ActualText` gives that text in
place of what its glyphs map to. For untrusted
files, the work for one page is capped at two million content operators and
256 MiB of content (`MAX_CONTENT_BYTES`), counting a form's content each time it
is drawn, so forms that draw each other many times over cannot run for hours,
and neither can a small form of white space drawn again and again. Long operands,
long strings, fonts and CMaps count as more operators, by the work they are. Each
content stream, form and CMap is decoded once per page, however often the page uses
it. Of one CMap, at most 262,144 codes are read, and one operator may have about a
million operands, where escapes in strings and stray delimiters count, too. Font programs
have a limit of their own for each page, and those beyond it are left unread, as if the
fonts were not embedded.

## Extracting images

```python
for image in reader.images(0):           # first page
    with open(f"{image.name.replace('/', '-')}.{image.format}", "wb") as f:
        f.write(image.data)
    print(image.name, image.width, image.height, image.color_space, image.filter)
```

Java: `reader.getImages(0)`, a list of `PageImage` records. .NET: `reader.GetImages(0)`.
To get JPEG and JPEG 2000 images decoded, as PNG: `reader.images(0, decode=True)`; Java: `getImages(0, true)`;
.NET: `GetImages(0, decode: true)`.

The images are the page's image XObjects, including those in the forms it uses: an image in form
`Fm1` is named `Fm1/Im1`. An image used twice is listed once. Each comes back as a file:

| Image | `format` | `data` |
| --- | --- | --- |
| DCTDecode | `jpg` | the JPEG data, unchanged (or `png`, decoded, if you ask for it) |
| JPXDecode | `jp2` | the JPEG 2000 data, unchanged (or `png`, decoded, if you ask for it) |
| Gray, RGB, CMYK, indexed or ICC-based, 1 to 16 bits a component, any other filter (CCITT fax and JBIG2 included) | `png` | a PNG of the decoded pixels |
| Anything else: Lab, Separation, DeviceN, damaged JBIG2, more than 2^22 rows or 256 MiB of pixels | `raw` | the data with the filters before the image codec undone |

PNGs keep gray, indexed and 8- and 16-bit RGB images at their depth. CMYK is converted to RGB
without color management, as (1 − C)(1 − K) and so on, and RGB below 8 bits becomes 8-bit RGB.
Decode arrays are applied: one that only inverts keeps the depth, and any other makes 8 bits a
component (16 stays 16). Stencil masks (`ImageMask`) are gray, black where they paint. The decoded
pixels are the same in all three languages, though the PNG bytes may not be, since each zlib
compresses differently. PDFBox (Java) and PdfPig (.NET) decode the test images to the same pixels.

`CCITTFaxDecode` is also a filter now (ISO 32000-1, 7.4.6). It handles Group 3 one-dimensional
coding (`K` 0), mixed one- and two-dimensional coding (`K` > 0) and Group 4 (`K` < 0), with or
without EOL codes, byte alignment, `Rows` and the end-of-block code. A damaged line ends the image
there, and missing lines up to `Rows` are white. Uncompressed mode, a rarely used T.4 extension, is
not supported.

`DCTDecode` is a filter too (7.4.8): baseline, extended sequential and progressive JPEG images with
Huffman coding and 8 bits a sample, in gray, YCbCr, RGB, CMYK or YCCK, with the colors told by the
Adobe marker, then `ColorTransform`, then the components' names. The samples are the same in all three
languages, and within 3 levels of what libjpeg-turbo gives for the test images. A damaged image is
decoded as far as it goes, and the rest is gray. Python takes about half a second to a second for a
million pixels. A JPEG image whose own size or number of components is not what the PDF says stays
`jpg`.

`JBIG2Decode` is a filter too (7.4.7), written from ITU-T T.88: generic, refinement, text and halftone
regions, with symbol and pattern dictionaries, coded arithmetically, with Huffman codes or as Group 4
fax, and with the segments that images share (`JBIG2Globals`). The test images decode to the same bits
in all three languages and in PDFium. The extended templates and colors of the standard's later
amendments are not supported. An image that is damaged, or whose own size is not what the PDF says,
comes back as `raw`. The work for one image is limited to 2^28 pixels, decoded or copied.

`JPXDecode` is a filter too (7.4.9), written from ITU-T T.800: all of the standard's part 1, with both
wavelets, tiles, layers, precincts, every progression and code-block style, regions of interest and
subsampled components, up to 16 bits each. It gives the colors only: palettes are applied, opacity
channels left out, and sYCC becomes RGB. Samples come out with 8 bits, or 16 if any component has more
than 8. They are the same in all three languages; for the test images they are exactly OpenJPEG's where
the coding is reversible, and within 1 level elsewhere. A damaged image is decoded as far as it goes.
Python is slow at this: allow several seconds for a million pixels. A JPEG 2000 image whose own size or
number of components is not what the PDF says stays `jp2`; if the PDF gives no color space, the number
of components tells which it is.

Not yet: decoding the pixels of arithmetic-coded, lossless and 12-bit JPEG images;
inline images (`BI` … `EI` in content streams); soft masks (`SMask`) and color-key masking,
which are not applied; color management, since ICC profiles are read only for their number of
components.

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
The standard 14 fonts (Helvetica, Times, Courier, Symbol, ZapfDingbats
and their variants) are in every PDF viewer, so nothing is embedded for them. The Latin
fonts cover ASCII, Latin-1 and common typographic characters (WinAnsiEncoding);
other characters raise an error. For other scripts, use a TrueType font (below).
`draw_text_box` wraps lines at spaces and aligns
them left, center or right. For anything else, `page.content` gives direct access
to the content stream operators.

Images:

```python
from pdflib import Image

logo = Image.open("logo.png")        # or Image.from_bytes(data); JPEG, GIF and BMP work the same way
page.draw_image(logo, 72, 700, width=120)   # height follows the aspect ratio
```

JPEGs (gray, RGB, CMYK) are embedded unchanged. PNGs (every color type and bit
depth) keep their own compressed data unless they have an alpha channel or a
transparent palette; then the alpha goes into a soft mask. Interlaced PNGs
(Adam7) are decoded and their seven passes put back together, since PDF images
are not interlaced. An image drawn on several pages is stored once.

GIFs and BMPs are decoded and compressed again. A GIF gives its first frame, at
its own size, as an indexed image; its transparent color becomes a color key
mask, so those pixels are not painted. BMPs may be 1, 4 or 8 bits with a palette
(uncompressed, RLE8 or RLE4), or 16, 24 or 32 bits (with or without channel
masks), stored either way up, with any header from OS/2 1.x to version 5. A BMP
alpha channel that is not fully opaque goes into a soft mask; channels narrower
than 8 bits are scaled up and rounded. An image larger than 256 MiB decoded is
refused before anything is decoded, and so is a GIF or BMP that names a feature
this library does not read. A GIF whose image data ends early is decoded with the
missing pixels 0, but only while its data could have held them (LZW gives at most
10,922 pixels a byte): a few bytes cannot claim a 256 MiB image. Decoding is the same in all three languages: tests
in each check the same SHA-256 of the decoded pixels, and Java's tests also
compare every pixel with Java's own decoder (ImageIO).

Files are byte-identical across the three languages except where an image is
recompressed (PNGs with alpha, interlaced PNGs, GIFs and BMPs): each platform's
zlib may compress differently.

Font widths come from Adobe's AFM files: see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Shapes and graphics:

```python
from pdflib import Shape

page.draw_circle(300, 400, 50, stroke=None, fill=(0, 0.5, 1, 0))        # a CMYK fill
page.draw_rect(72, 600, 200, 80, fill=0.95, radius=10, dash=[4, 2])     # gray, rounded, dashed
page.draw_polygon([(72, 300), (122, 380), (172, 300)], fill=(0, 0.6, 0), join="round")
page.draw_line(72, 280, 522, 280, 3, (1, 0, 0), cap="round")
arrow = Shape().move_to(0, 0).line_to(40, 0).line_to(40, 10).curve_to(30, 20, 10, 20, 0, 10).close()
page.draw_shape(arrow, stroke=(0, 0, 1), fill=None, line_width=2)

with page.opacity(0.3), page.rotated(45, 300, 420):     # partly transparent, turned 45° about a point
    page.draw_text("DRAFT", 150, 420, size=96, color=(1, 0, 0))
with page.clip(Shape().circle(150, 150, 60)):           # draw only inside the circle
    page.draw_image(logo, 90, 90, width=120)
```

A color is a gray level (`0.5`), an RGB triple or a CMYK quadruple, each component from 0 to 1, or a
[spot, Lab or ICC color](#spot-lab-and-icc-colors).
`draw_shape` strokes and fills any `Shape`: subpaths of lines, Bézier curves, rectangles
(optionally rounded), ellipses, circles and polygons, with the nonzero or even-odd rule
(`even_odd=True`). Lines take a width, a dash pattern (`dash`, `dash_phase`), a cap (`"butt"`,
`"round"`, `"square"`) and a join (`"miter"`, `"round"`, `"bevel"`). Ellipses are four Bézier curves,
which is within 0.03% of the radius.

`opacity`, `transform` (any invertible matrix), `rotated` and `clip` change what is drawn until the
block ends; they nest, and the page cannot be written while one is open. The same opacity is one
ExtGState resource however often it is used. These work on the layers of an `Editor` page too.

`blend` mixes what is drawn with what is under it by a blend mode (ISO 32000-1, 11.3.5): `"normal"`,
`"multiply"`, `"screen"`, `"overlay"`, `"darken"`, `"lighten"`, `"color-dodge"`, `"color-burn"`,
`"hard-light"`, `"soft-light"`, `"difference"`, `"exclusion"`, `"hue"`, `"saturation"`, `"color"`
and `"luminosity"`. `soft_mask` fades what is drawn by a gray gradient, 1 showing and 0 hiding it (a
luminosity soft mask, 11.6.5.2):

```python
with page.blend("multiply"):
    page.draw_shape(Shape().circle(200, 400, 80), stroke=None, fill=(1, 0.8, 0))
with page.soft_mask(LinearGradient(72, 0, 522, 0, [(0, 1), (1, 0)])):   # fades out to the right
    page.draw_image(photo, 72, 400, 450, 300)
```

Both are scopes like `opacity`. The mask's gradient is in the coordinates in force when the scope
opens, and the mask covers the page whatever transformations are open. Java:
`page.blend(BlendMode.MULTIPLY)`, `page.softMask(gradient)`; .NET: `page.Blend(BlendMode.Multiply)`,
`page.SoftMask(gradient)`. PDF/A-2 and -3 allow both.

Java uses a `ShapeStyle` builder and try-with-resources:

```java
page.drawCircle(300, 400, 50, new ShapeStyle().stroke(null).fill(Paint.cmyk(0, 0.5, 1, 0)));
page.drawRect(72, 600, 200, 80, 10, new ShapeStyle().fill(Paint.gray(0.95)).dash(4, 2));
try (var faint = page.opacity(0.3); var turned = page.rotated(45, 300, 420)) {
    page.drawText("DRAFT", 150, 420, "Helvetica", 96, Color.rgb(1, 0, 0));
}
```

.NET uses `ShapeStyle` with init properties and `using`:

```csharp
page.DrawCircle(300, 400, 50, new ShapeStyle { Stroke = null, Fill = Paint.Cmyk(0, 0.5, 1, 0) });
using (page.Opacity(0.3))
using (page.Rotated(45, 300, 420))
{
    page.DrawText("DRAFT", 150, 420, "Helvetica", 96, new Color(1, 0, 0));
}
```

`Paint` is gray, RGB or CMYK; a `Color` is an RGB `Paint`, so it works wherever a `Paint` does.

Gradients fill a shape with colors that blend into each other:

```python
from pdflib import LinearGradient, RadialGradient

rainbow = LinearGradient(72, 0, 522, 0, [(0, (1, 0, 0)), (0.5, (0, 1, 0)), (1, (0, 0, 1))])
page.fill_gradient(Shape().rect(72, 700, 450, 40, radius=8), rainbow)
glow = RadialGradient(300, 400, 0, 300, 400, 80, [(0, 1), (1, 0.2)], extend=False)
page.fill_gradient(Shape().circle(300, 400, 80), glow)
```

A `LinearGradient` changes color along a line and a `RadialGradient` from one circle to another,
both in page coordinates. Stops are offsets from 0 to 1 in increasing order with colors all gray,
all RGB or all CMYK. With `extend` (the default) the end colors carry on past the ends. Java:
`page.fillGradient(shape, new LinearGradient(x0, y0, x1, y1, List.of(new Gradient.Stop(0, Paint.rgb(1, 0, 0)), …)))`;
.NET: `page.FillGradient(shape, new LinearGradient(x0, y0, x1, y1, new Gradient.Stop[] { new(0, Paint.Rgb(1, 0, 0)), … }))`.
Each gradient is an axial or radial shading (ISO 32000-1, 8.7.4.5) with exponential interpolation
functions, stitched together when there are more than two stops. A gradient used twice on a page is
one resource.

Patterns stroke and fill shapes in place of a color: a `TilingPattern` repeats a cell of shapes, and
a gradient can stroke or fill too (a shading pattern):

```python
from pdflib import TilingPattern

checks = TilingPattern(20, 20).fill(Shape().rect(0, 0, 10, 10).rect(10, 10, 10, 10), (0, 0, 0.8))
page.draw_rect(72, 600, 200, 100, stroke=None, fill=checks)
stripes = TilingPattern(10, 4, x_step=12).stroke(Shape().polygon([(0, 2), (10, 2)], close=False), 0.3, 2)
page.draw_shape(Shape().circle(300, 400, 60), stroke=rainbow, fill=stripes, line_width=4)
```

The cell is `width` by `height` points, drawn with `fill` and `stroke` in its own coordinates, and
repeated every `x_step` and `y_step` points (its size by default). Patterns line up with the
coordinates in force where they are used, so a pattern inside `rotated` turns with the shape.
`draw_shape`, `draw_rect`, `draw_circle`, `draw_ellipse`, `draw_polygon`, `draw_polyline` and
`draw_line` take them. Java: `new ShapeStyle().fillPattern(checks).strokePattern(rainbow)`; .NET:
`new ShapeStyle { FillPattern = checks, StrokePattern = rainbow }`. Each is a colored tiling pattern
(PatternType 1, 8.7.3.3) or a shading pattern (PatternType 2, 8.7.3.4).

### Spot, Lab and ICC colors

A `SpotColor` is an ink of its own on the press, such as a PANTONE color or varnish. `LabColors` are
colors as the eye sees them, and an `IccProfile` has the colors of the device it describes. Their
colors go wherever a paint does: text, shapes, lines, barcodes, gradients and pattern cells:

```python
from pdflib import IccProfile, LabColors, SpotColor

red = SpotColor("PANTONE 185 C", (0, 0.91, 0.76, 0))    # the ink's name, and what it looks like without it
page.draw_text("Sale", 72, 700, color=red.tint())       # the full ink
page.draw_rect(72, 600, 200, 50, stroke=None, fill=red.tint(0.3))

teal = LabColors().color(60, -40, -10)                  # lightness 0 to 100, a and b -128 to 127
press = IccProfile.open("coated.icc")                   # gray, RGB or CMYK, up to version 4
page.draw_circle(300, 400, 50, stroke=teal, fill=press.color(0, 0.6, 1, 0))
```

Java: `new SpotColor("PANTONE 185 C", Paint.cmyk(0, 0.91, 0.76, 0)).tint(0.3)`, `new LabColors().color(…)`,
`IccProfile.open(path).color(…)`. .NET: `new SpotColor("PANTONE 185 C", Paint.Cmyk(0, 0.91, 0.76, 0)).Tint(0.3)`,
`new LabColors().Color(…)`, `IccProfile.Open(path).Color(…)`.

Make one object for each ink or profile and use it throughout the document, which then holds it once. A
spot color may look like a gray, RGB, CMYK, Lab or ICC color; its tints are blends of that color and white.
The stops of a gradient must all be of one space. These are Separation, Lab and ICCBased color spaces
(ISO 32000-1, 8.6.6.4, 8.6.5.4 and 8.6.5.5). PDF/A allows them all, but not a spot color that looks like a
CMYK color, nor two looks for one ink. Only the header of a profile is checked. Annotations, form fields,
tables and HTML take RGB colors only, and images keep theirs without a profile. Not yet: DeviceN, for
mixes of several inks.

Not yet: text filled with patterns, uncolored tiling patterns, images or text in a pattern cell, soft
masks from drawings or images (rather than gradients), and knockout and isolated groups.

Layers (optional content, ISO 32000-1 8.11) are parts of a page a viewer can show or hide:

```python
notes = doc.add_layer("Notes")
draft = doc.add_layer("Draft", visible=False, printable=True)   # hidden on screen, always printed
grid = doc.add_layer("Grid", locked=True, parent=notes)         # nested under Notes, cannot be toggled
english, french = doc.add_layer("English"), doc.add_layer("Français", visible=False)
doc.add_layer_radio_group([english, french])                    # showing one hides the other

with page.layer(notes):
    page.draw_text("Check these figures", 72, 700)
    with page.layer(grid):
        page.draw_line(72, 690, 522, 690)

for layer in PdfReader("in.pdf").layers():
    print(layer.name, layer.visible, layer.locked, layer.printable, layer.parent)
```

Annotations, links and form fields added while a layer is open go in it too: they show, hide and
print with it.

```python
with page.layer(notes):
    page.add_note(72, 700, "Check these figures")
    page.add_text_field("checked_by", 72, 660, 150, 20)

editor = Editor.open("in.pdf")              # an existing file's layers, by their index in reader.layers()
editor.set_layer_visible(0, False)          # hidden when the document opens
editor.set_layer_locked(2, True)            # the user cannot show or hide it
```

`visible` is whether a layer shows when the document opens; `printable`, if given, whether it
prints whatever is shown; `parent` nests it in the viewer's list. Drawing in a layer is a scope like
`opacity` and nests with them; marked content opened inside it (tagged text) closes first. An
`Editor` adds layers the same way (`editor.add_layer`, then `editor.page(0).layer(...)`, also on
`under`), after any the file has, and marks a file older than PDF 1.5 as 1.5. Java:
`doc.addLayer(name, visible, printable, locked, parent)`, `try (var s = page.layer(notes)) { … }`,
`reader.getLayers()`; .NET: `doc.AddLayer(name, visible: false, printable: true)`,
`using (page.Layer(notes)) { … }`, `reader.GetLayers()`. `set_layer_visible` changes the default
configuration's ON and OFF arrays, and showing a layer of a radio group hides the others in it;
a layer's print setting still applies when printing. Java: `editor.setLayerVisible(0, false)`;
.NET: `editor.SetLayerVisible(0, false)`. Layers need PDF 1.5. PDF/A allows them
but not `printable`, which needs the configuration's AS entry (ISO 19005-2, 6.9). Reading takes the
default configuration's ON, OFF, Locked and Order entries, and at most 10,000 groups and 40,000
Order items, 32 levels deep.

Not yet: membership dictionaries (OCMDs) and visibility expressions, alternate configurations,
and renaming, removing or re-nesting an existing file's layers.

TrueType and OpenType fonts:

```python
from pdflib import TrueTypeFont

font = TrueTypeFont.open("NotoSans-Regular.ttf")   # or TrueTypeFont(data)
cjk = TrueTypeFont.open("NotoSansCJK-Regular.ttc", index=2)   # font 2 of a collection
page.draw_text("Привет, мир — Γειά σου — 你好", 72, 700, font=font, size=14)
page.draw_text_box(long_text, 72, 680, width=450, font=font, size=11)
```

Java: `TrueTypeFont.open(path)` or `open(path, index)`, `page.drawText(text, x, y, font, size)`.
.NET: `TrueTypeFont.Open(path, index = 0)`, `page.DrawText(text, x, y, font, size)`. Both
standard fonts and TrueType fonts extend `Font`.

Each document embeds only the glyphs it draws. Composite glyphs bring their
parts with them, and glyph numbers are kept, so the subset is still a valid
font. The font is written as a Type 0 font with Identity-H encoding over a
CIDFontType2 font (ISO 32000-1, 9.7), with a ToUnicode CMap, so the text can be
copied, searched and extracted. Any character the font has a glyph for works,
including characters past U+FFFF. One font object can be shared by any number
of documents.

Fonts with CFF outlines (`.otf`, `isCff` / `IsCff`) are subset too: the PDF gets a CID-keyed CFF
font program (`FontFile3`, subtype `CIDFontType0C`) of the glyphs used and the subroutines they
call, under a CIDFontType0 font whose CIDs are the font's glyph numbers. Such a font is embedded
whole, as an OpenType font program, if it may not be subset, or if one of the glyphs used is
drawn in a way the subsetter does not follow (arithmetic, or an accented letter put together from
two others). A font taken from a collection (`.ttc` or `.otc`, by index) is written out as a font
file of its own.

The font's ligatures (GSUB `liga`: single and ligature substitutions) are
formed within words. Pairs are kerned with the GPOS `kern` feature (pair adjustment, by glyph and
by class), or else with the legacy `kern` table. Kerned text is written with `TJ`, and the
measured widths include the kerning, so wrapping and alignment match what is drawn. A ligature
copies and extracts as the letters it replaces. Turn either off before drawing with
`font.ligatures = False` and `font.kerning = False`; in Java, `setLigatures(false)` and
`setKerning(false)`; in .NET, the `Ligatures` and `Kerning` properties. A damaged layout table is
ignored, and the font then draws without shaping.

Right-to-left text, connected scripts and combining marks work in the same calls, with a font that
has them:

```python
font = TrueTypeFont.open("Amiri-Regular.ttf")
page.draw_text("السعر 1,250 ريال (خصم 10%)", 72, 700, font=font, size=16)
page.draw_text_box(text, 72, 660, width=300, font=font, size=14, align="right")
```

- Strings are in reading order, as they are typed. Each line is put in its visual order with the
  Unicode bidirectional algorithm (UAX #9), including brackets, numbers and the direction controls.
  A paragraph's direction comes from its first strong letter. Text stays left-aligned unless you ask
  for `right`.
- Letters of Arabic, Syriac and the other joining scripts take their initial, medial, final and
  isolated forms, also across a line break inside a word. The font's GSUB lookups of all types are
  applied, and its GPOS lookups place marks and connected letters. If a font has no glyph for an
  accented letter it is drawn as the letter and its mark, and the other way round.
- `font.ligatures = False` leaves the ligatures a script requires, such as lam-alef.
- Copying and searching give the characters back. Where glyphs do not stand for characters one by
  one, the PDF says what they are with `ActualText`. That is up to the viewer: some ignore it, or
  give words of a line in another order.
- Text without such characters is drawn exactly as before.

So do the scripts whose letters change places and join within a syllable: Devanagari, Bengali,
Gurmukhi, Gujarati, Oriya, Tamil, Telugu, Kannada, Malayalam, Sinhala, Khmer and Myanmar, and the
marks of Thai and Lao:

```python
font = TrueTypeFont.open("NotoSansDevanagari-Regular.ttf")
page.draw_text("क्षेत्र में हिन्दी", 72, 700, font=font, size=16)
```

- The font's GSUB features make the conjuncts, half forms and rephs; fonts made for the older
  script tags work too. Joiners (U+200C, U+200D) ask for other forms, as Unicode describes.
- A sign without a letter is drawn on a dotted circle, if the font has one.
- Lines are not broken inside a syllable. Thai, Lao, Khmer and Myanmar do not put spaces between
  words, and the words are not looked up in a dictionary: a line breaks at spaces, and a longer
  piece where it is full. Put a space where a line should rather break.
- Copying and searching give the text in the order it was typed, again with `ActualText`.

`draw_text`, text boxes, tables, form fields, annotations and HTML all use this. HTML takes the
direction from its markup: see [HTML](#html).

The font's embedding permissions are honored (OS/2 `fsType`): a restricted
font is refused, and a font that may not be subset is embedded whole. Fonts are
read defensively: a damaged or hostile font raises `FontFormatError`
(`FontFormatException` in Java and .NET), never reads out of bounds, and
cannot loop through composite glyphs.

Not yet: other scripts written in syllables, such as Tibetan, Javanese and Tai Tham, Arabic
with fonts that have only the old presentation forms and no GSUB table, the extra final forms
of Syriac alaph, kerning for the standard fonts, and vertical writing. CFF2 (variable `.otf`) fonts are refused.

## HTML

```python
doc = Document()
doc.add_html(html, margin=54, font="Times", size=11,
             fonts={"Noto Sans": (regular, bold, italic, bold_italic)},  # TrueTypeFont, None if missing
             base_dir="site/")                                        # where <img src="..."> files are
doc.save("out.pdf")
```

Java: `doc.addHtml(html, new HtmlOptions().margin(54).font("Times").size(11).addFont("Noto Sans", regular,
bold, italic, boldItalic).baseDirectory(Path.of("site")))`. .NET: `doc.AddHtml(html, new HtmlOptions { Font =
"Times", Size = 11, BaseDirectory = "site" }.AddFont("Noto Sans", regular, bold, italic, boldItalic))`.

This is a small layout engine for documents, not a web browser. It lays HTML out on new pages and
returns the last one. The three languages write the same bytes. What it does:

- **Parsing.** The HTML parser is forgiving: unclosed `p`, `li`, `dt`, `dd` and table elements close
  themselves, as in browsers. CSS comes from `<style>` elements and `style` attributes.
- **Selectors.** CSS selectors can be a type, classes and an id (`p`, `.note`, `#top`, `td.total`),
  in comma-separated lists. Rules with other selectors (descendants, `>`, pseudo-classes) are
  skipped, and so are `@media` and other at-rules.
- **Blocks.** `p`, `div` and the sectioning elements, `h1`–`h6`, `blockquote`, `pre`, `hr`, `ul`,
  `ol` (with `start`, `type` and `value`), `dl` and `table`. Vertical margins collapse as in CSS.
  `page-break-before`/`-after` (or `break-before`/`-after`) start new pages.
- **Inline text.** Fonts, sizes, bold, italic, colors, underline, line-through, background colors,
  `sub`, `sup` and `br`. Lines break at spaces; a word longer than a line breaks between letters.
  `text-align: justify` stretches the spaces of every line but the last one.
- **Tables.** `colspan` and `rowspan`, `thead`, `tbody` and `tfoot`, `caption`. Header rows repeat on
  each page.
- **Right to left.** As in browsers, text goes from left to right unless the markup says otherwise:
  put `dir="rtl"` (or `auto`) on `html` or any element, or use `direction` in CSS. It turns lines,
  alignment, list markers and indents, and the columns of tables. `bdi`, `bdo` and `unicode-bidi`
  work too, and letters stay joined where the style changes inside a word.
- **Floats.** `float` puts an element (or `<img align="left">`) at a side, and text, tables and
  blocks with `overflow: hidden` go beside it. `clear`, `width`, `box-sizing` and columns made of
  floats work as in browsers. A float that does not fit on the rest of the page starts the next
  page, with its line; one taller than a page is laid out as a block of its width.
- **Flex.** `display: flex` puts what is in an element next to each other, or in a column, with
  `gap`, growing and shrinking, wrapping, `order`, automatic margins and alignment as in browsers. A
  row that does not fit on the rest of the page starts the next page; in one taller than a page, each
  item goes on on the next pages, beside the others. A column can break between pages anywhere. Items
  that cannot shrink enough for a line go to the next one, even without `flex-wrap`, so that nothing
  is off the page.
- **Links.** `<a href>` makes a link to a web address, or to an element's `id` in the document.
- **Images.** `img` loads JPEG, PNG, GIF or BMP from `data:` URIs, and from files under `base_dir` (never
  outside it); `alt` text stands in for an image that cannot be loaded. Nothing is fetched over a
  network.
- **Document information.** Headings become nested bookmarks and `<title>` becomes the document
  title. In a tagged document, the text is tagged as P, H1–H6, L, LI, Lbl, LBody, BlockQuote,
  Figure (with `alt`) and Table.

CSS properties: `display` (none, block, inline, list-item, flex), `color`, `background-color`,
`font-family`, `font-size`, `font-weight`, `font-style`, `text-align` (left, center, right, start,
end, and justify, but not in table cells), `direction`, `unicode-bidi`,
`text-decoration`, `line-height`, `white-space` (pre or not), `margin`, `padding` (added to the
margin; also `-inline-start` and `-inline-end`), `vertical-align` (sub, super), `list-style-type`, `width` and `height` (images and
tables; `width` also on floats and in flex containers), `float`, `clear`, `overflow`, `box-sizing` (on floats and
in flex containers), `border` (on tables: borders drawn or not), and for flex containers and what is in
them `flex-direction`, `flex-wrap`, `flex-flow`, `justify-content`, `align-items`, `align-self` (`baseline`
is as `start`), `gap`, `row-gap`, `column-gap`, `flex`, `flex-grow`, `flex-shrink`, `flex-basis`, `order`,
`min-width` and `max-width` (lengths, not percentages).

Font families are `Helvetica`, `Times` and `Courier` (with `sans-serif`, `serif`, `monospace`,
`Arial`, `Georgia` and other common names mapped to them), or TrueType families you give. The
standard fonts show only the Windows-1252 characters; other characters show as `?`.

Style sheets are bounded too: a document whose rules would take more than 50 million steps to apply
(each element, times the rules that may select it and their declarations) is refused before
anything is drawn.

So are tables, as a few bytes can ask for very many cells: `colspan=1000` leaves 999 empty cells in
every shorter row, and header rows repeat on every page. A document whose tables would draw more than
about a million cells that are not in its markup is refused, too. Every cell in the markup allows two
more, so a long table has room for its headers.

Not supported: positioning, grid layout, `inline-flex`, `align-content`, borders and padding drawn as boxes,
rich text inside table cells (each cell is plain text in one style),
backgrounds behind tables, scripts, forms, and CSS selectors beyond the simple ones above. A table
row taller than a page is split between pages, as `add_table` does.

## SVG

```python
svg = Svg.open("logo.svg")              # or Svg(text) / Svg(data)
page = doc.add_page()
page.draw_svg(svg, 72, 600)             # at its own size: svg.width × svg.height points
page.draw_svg(svg, 72, 300, width=200)  # the height follows from the aspect ratio
```

Java: `Svg.open(path)`, `new Svg(bytes)` or `Svg.fromString(text)`, and `page.drawSvg(svg, x, y)` or
`page.drawSvg(svg, x, y, width, height)` with either one null. .NET: `Svg.Open(path)`, `new Svg(text)`
or `new Svg(bytes)`, and `page.DrawSvg(svg, x, y, width: 200)`. It works on edited pages too.

An SVG is drawn as PDF paths, text and images, not as a picture of itself, so it stays sharp and its
text can be selected. A CSS pixel is 0.75 point. With both a width and a height, the SVG's
`preserveAspectRatio` decides how it fits. The three languages write the same bytes: even arcs and
rotations, which are worked out with arithmetic each language rounds the same way.

What is drawn:

- **Shapes.** `rect` (with rounded corners), `circle`, `ellipse`, `line`, `polyline`, `polygon` and
  `path` with every command, arcs included.
- **Structure.** Groups, nested `svg` elements, `symbol` and `use` (`href` or `xlink:href`), `switch`
  (its first child), `transform`, `viewBox` and `preserveAspectRatio`.
- **Paint.** Fill and stroke as colors (names, `#rgb`, `#rrggbb` and with alpha, `rgb()`, `rgba()`,
  `hsl()`, `hsla()`, `currentColor`), and linear and radial gradients (stops, `gradientUnits`,
  `gradientTransform`, `href` to another gradient). `fill-rule`, stroke width, caps, joins, dashes,
  `opacity`, `fill-opacity` and `stroke-opacity`.
- **Clipping.** `clip-path` with a `clipPath` of shapes, in user space or object bounding box units.
- **Text.** `text` and `tspan` in the standard fonts (sans-serif families as Helvetica, serif as
  Times, monospace as Courier, with bold and italic), `x`, `y`, `dx`, `dy`, `text-anchor` and
  `font-size`.
- **Images.** `image` with a `data:` URI (JPEG, PNG, GIF or BMP).
- **Styles.** Presentation attributes, `style` attributes and `<style>` sheets with type, class and
  id selectors, in order of specificity; `display` and `visibility`.

Not drawn: filters, masks, patterns, markers, `textPath`, and images that are not `data:` URIs:
nothing is read from files or the network. Text uses the first `x` and `y` of a run, not one for each
character, and characters the standard fonts cannot show become `?`. `opacity` on a group applies to
each thing in it rather than to the group as a whole, gradients spread as `pad`, and `stop-opacity`
and the `font` shorthand are ignored.

Hostile SVG is safe to read. The XML parser reads no DTD and expands no entities but the five
predefined ones and character references, so there is no entity expansion and nothing external is
read. Nesting is limited to 128 levels, chains of `use` to 32. Before anything is drawn, the work
of drawing (elements, `use` copies, characters, and style rules tried) is counted, and an SVG over
50 million steps is refused. A `use` of itself or of an element it is in draws nothing. Malformed
SVG raises `ValueError` (`IllegalArgumentException` in Java, `ArgumentException` in .NET);
malformed values in a well-formed SVG are ignored, as browsers do.

## Tables

```python
from pdflib import Cell, Document, Table

table = Table([1, 3, 1, 1.5], size=9)            # relative column widths
table.add_header_row(["#", "Description", "Qty", "Price"])
for n, (item, qty, price) in enumerate(items, 1):
    table.add_row([str(n), item, Cell(str(qty), align="center"), Cell(price, align="right")])
table.add_row([Cell("Total", colspan=3, align="right", font="Helvetica-Bold"), Cell("1234.00", align="right")])

doc = Document()
result = doc.add_table(table, x=50, top=800, width=495, bottom=50)   # adds pages as needed
result.page.draw_text("Thank you", 50, result.bottom - 20)
```

Java: `new Table(1, 3, 1, 1.5).size(9)`, `table.addHeaderRow(...)`, `table.addRow("a", new
Cell("b").colspan(2).align(Page.Align.RIGHT))`, `doc.addTable(table, 50, 800, 495)`. .NET:
`new Table(1, 3, 1, 1.5) { Size = 9 }`, `new Cell("b") { Colspan = 2, Align = Align.Right }`,
`doc.AddTable(table, 50, 800, 495)`.

Columns take a share of the width given when the table is drawn. Cell text wraps like
`draw_text_box`, in any standard or TrueType font. Cells can set their own:

- font, size and color;
- background;
- horizontal alignment (left, center, right);
- vertical alignment (top, middle, bottom);
- column span and row span.

Otherwise they take the row's background and the table's style. Each row is as tall as its
tallest cell. Header rows (bold on light gray by default) repeat at the top of each page.

A cell with a row span (`Cell("2025", rowspan=3)`, `new Cell("2025").rowspan(3)`,
`new Cell("2025") { Rowspan = 3 }`) covers its columns in the rows below, which leave those cells out.
Its last row is made taller if its text needs it. It ends with the header rows, or with the table,
at the latest.

`page.draw_table` draws the rows that fit above `bottom` and returns the next row to draw.
That works on the pages of an `Editor` too. `Document.add_table` keeps adding pages until the
table is done.

Rows are split between pages, between lines of their cells' text:

- `add_table` moves a row that does not fit to the next page, unless it would not fit on a page
  of its own either. Then the row is split at once, over as many pages as it needs, so a tall
  row never leaves a page empty.
- With `split_rows=True` (Java `addTable(..., true)`, .NET `splitRows: true`), every row that
  reaches the end of a page is split there, so pages fill up.
- `page.draw_table(..., split=True)` splits the row that does not fit. Give the result as
  `start` to the next call (Java and .NET: the overload that takes a `TableResult`), with the
  same width, to go on with that row's next lines; `result.split` says whether the row was
  split.
- Rows joined by a cell with a row span move to the next page together, like one row. If they do
  not fit on a page, or with `split_rows`, they are split between rows where possible, and the
  text of the cell goes on on the next page.

Each part of a split row shows the lines of each cell that fit, aligned to the top, and
keeps the cells' backgrounds and borders. In a tagged document the row stays one `TR`
element, and each cell one `TD`, across the pages. Not yet: splitting a single line
taller than a page, and fixed row heights.

`rtl` on a table puts its first column at the right: `Table(3, rtl=True)`, `new Table(…).rtl(true)`,
`new Table(…) { Rtl = true }`.

## Barcodes

```python
from pdflib import EAN13, Code128, QRCode

page.draw_barcode(EAN13("978030640615", "51299"), 72, 740, 150, font="Helvetica")  # with its digits
page.draw_barcode(Code128("PDFlib-128"), 72, 700, 200)              # 30 points tall by default
page.draw_barcode(QRCode("https://example.com", "Q"), 72, 520, 120)  # 120 by 120 points
```

Java: `page.drawBarcode(new QRCode("https://example.com", QRCode.Level.Q), 72, 520, 120)`. .NET:
`page.DrawBarcode(new QRCode("https://example.com", QRLevel.Q), 72, 520, 120)`.

The encoders are written from ISO/IEC 15420 (EAN and UPC), ISO/IEC 15417 (Code 128), ISO/IEC 16388
(Code 39), ISO/IEC 16390 (Interleaved 2 of 5), EN 798 (Codabar), ISO/IEC 18004 (QR Code),
ISO/IEC 16022 (Data Matrix), ISO/IEC 15438 (PDF417) and the Domestic Mail Manual of the United
States Postal Service (POSTNET, PLANET). MSI has no standard.

- **EAN and UPC**: `EAN13`, `EAN8`, `UPCA` and `UPCE` add the check digit, or check it if it is
  given. `UPCE` also takes a UPC-A number that has a short form. A second argument of two or five
  digits is the add-on symbol of magazines and books.

- **Code 128** encodes ASCII text. The code sets are chosen for the shortest symbol: digits go
  in pairs in code set C, and a lone character of the other set is shifted.
- **GS1-128**: `Code128.gs1("(01)09501101530003(17)271231(10)AB-123")` (`Code128.Gs1` in .NET) takes
  the application identifiers in parentheses, and puts the function characters where they belong.
  Lengths fixed by GS1 are checked, and the check digits of (00), (01) and (02).
- **Code 39** (`Code39`) can encode all of ASCII (`full_ascii`) and add a check character.
  **Interleaved 2 of 5** (`ITF`) can add the GS1 check digit, for ITF-14. **Codabar** has a choice of
  start and stop characters. Wide elements are 3 modules, or 2.
- **MSI** (`MSI`) encodes digits, with no check digit, one or two (`check_digits`, modulo 10).
- **POSTNET** (`POSTNET`: 5, 9 or 11 digits) and **PLANET** (`PLANET`: 11 or 13) add the check digit,
  or check it if it is given. They have bars of two heights, and their nominal proportions by default.
  USPS has replaced both by the Intelligent Mail barcode, so they are for systems that still read them.
- **QR Code** has the four error correction levels (`L`, `M`, `Q`, `H`) and versions 1–40; the
  smallest version that holds the data is used. Text goes in numeric, alphanumeric or byte mode,
  whichever fits all of it. Text outside ISO 8859-1 is encoded as UTF-8 with an ECI saying so.
  Bytes are encoded as they are. The mask is chosen by the standard's penalty rules.
- **Data Matrix** (`DataMatrix`, ECC 200) uses the smallest symbol that holds the data: square, or
  with `rectangular=True` one that is wider than tall. It switches between the six encodation
  schemes to keep the symbol small. Text and bytes are treated as in a QR Code.
  `DataMatrix.gs1(...)` (`DataMatrix.Gs1` in .NET) takes the same data as `Code128.gs1`.
- **PDF417** (`PDF417`) switches between text, byte and numeric compaction to keep the symbol small.
  The error correction level (`level`, 0–8) is the one the standard recommends for the amount of
  data, and the symbol about twice as wide as tall, unless `level` and `columns` say otherwise.
- `draw_barcode(code, x, y, width, height=None, color=..., alt=None)` fills the dark modules
  with a color or a pattern. By default the modules of QR Code and Data Matrix are square, those of
  PDF417 are three times as tall as wide, EAN and UPC have their nominal proportions, and other
  linear barcodes are 15% of their width tall, and at least 18 points. Leave the quiet zone clear:
  11 modules either side of EAN and UPC, 10 beside other linear barcodes, 4 all round a QR Code, 1
  round Data Matrix, 2 round PDF417, 1/8 inch beside POSTNET and PLANET. In a tagged document the
  barcode is a `Figure`, described by the text it encodes unless `alt` says otherwise.
- With `font` (and `font_size`), the text of a linear barcode is written below its bars, in the
  arrangement usual for EAN and UPC. Java and .NET: `drawBarcode(barcode, x, y, width, font)`.
- `code.shape(x, y, width, height)` gives the modules as a `Shape`, to draw or clip with in
  any other way.

The symbols are the same in all three languages: the tests share SHA-256 digests of the QR
modules and of a sample file, and the bars of the linear barcodes. While writing the encoders, every
version, level and mode, and random data in every other kind of barcode, were checked by decoding
with an independent reader (zxing-cpp), which is not part of the tests.
Not yet: Code 128 beyond ASCII, bearer bars round ITF-14, mixed-mode QR segments, Kanji mode,
structured append, Macro and compact PDF417, Micro QR, and the Intelligent Mail barcode.

## Tagged PDF

A tagged document carries a structure tree (ISO 32000-1 14.7–14.8). It gives screen readers,
reflow and text extraction the reading order and the role of each piece of content.

Set `tagged` before adding pages. Each drawing call then becomes one structure element, in the
order of the calls:

| Call | Element |
| --- | --- |
| `draw_text` and `draw_text_box` | `P` |
| `draw_image` | `Figure` |
| `draw_table` and `add_table` | `Table` of `TR` rows of `TH` and `TD` cells |

`TH` cells carry column scope and `TD` cells their column span. A table drawn across pages is one
`Table`. Lines, rectangles, table borders and backgrounds are artifacts, and so are header rows
repeated on later pages.

```python
doc = Document()
doc.tagged = True
doc.language = "en-US"
page = doc.add_page()
with page.mark("H1"):                       # another role for what is drawn inside
    page.draw_text("Results", 72, 760, size=20)
page.draw_text_box(summary, 72, 730, 450)   # a P
with doc.group("L"):                        # an element that holds others
    with doc.group("LI"):
        with page.mark("Lbl"):
            page.draw_text("1.", 72, 680)
        with page.mark("LBody"):
            page.draw_text("First point", 90, 680)
with page.mark("Figure", alt="Sales by region"):
    page.draw_image(chart, 72, 400, width=300)
with page.mark("Artifact"):                 # decoration: not read out
    page.draw_text("Page 1", 290, 30, size=8)
```

The same calls exist in the other languages:

- **Java:** `doc.setTagged(true)`, `doc.setLanguage("en-US")`, `try (var h = page.mark("H1")) { ... }`,
  `try (var l = doc.group("L")) { ... }`.
- **.NET:** `new Document { Tagged = true, Language = "en-US" }`, `using (page.Mark("H1")) { ... }`,
  `using (doc.Group("L")) { ... }`.

The writer:

- marks content with MCIDs (`BDC`/`EMC`);
- writes the parent tree, `StructParents` on each page and `MarkInfo`;
- sets the tab order to structure order on pages with annotations;
- writes `Lang` whenever `language` is set, tagged or not.

Links, annotations and form fields are in the tree too, where they are added: a link in a `Link`
element, a field's widget in a `Form`, and any other annotation in an `Annot`. Open a `Link` around
the text and its link, so that they are read together; `contents` describes a link for people who
cannot see it:

```python
with page.mark("Link"):
    page.draw_text("our site", 72, 700)
    page.add_link(72, 697, 44, 14, "https://example.com", "Our web site")
```

A link over several lines is one `doc.group("Link")` with a drawing call and a link for each line.
In HTML, each `<a href>` becomes a `Link` that holds its text, on all its lines, and describes its
annotations by it.

Tags are the standard structure types. To use a name of your own, give it a role first: readers
then treat it as that standard type (the role map, 14.7.3).

```python
doc.add_role("Chapter", "Sect")
with doc.group("Chapter"):
    ...
```

### Reading the structure tree

`structure()` gives the top elements of a tagged file, and `structure_text(element)` an element's
text in the tree's reading order: one line for each paragraph, however many lines it takes on the
page, and one for each table row, with tabs between its cells.

```python
reader = PdfReader.open("report.pdf")
for top in reader.structure():
    for element in top.children:
        print(element.type, element.role, element.alt, reader.structure_text(element))
```

An element has its `type`, the standard type that stands for (`role`), `title`, `alt`,
`actual_text`, `language`, `id`, `attributes`, and its `kids` in order: elements, marked content
(page and MCID) and objects such as annotations. Actual text replaces the text it covers. At most
1,000,000 nodes are read, 200 levels deep, and each element once.

- **Java:** `doc.addRole("Chapter", "Sect")`, `reader.getStructure()`, `reader.structureText(element)`.
- **.NET:** `doc.AddRole("Chapter", "Sect")`, `reader.GetStructure()`, `reader.StructureText(element)`.

### Adding to a tagged file

What an `Editor` adds to a tagged file is left out of the structure tree unless you set `tagged`
first. Then drawing calls make elements, and `mark`, `group` and `add_role` work as in a `Document`:

```python
editor = Editor(PdfReader.open("report.pdf"))
editor.tagged = True
page = editor.page(0)
with page.mark("Note"):
    page.draw_text("Approved", 72, 60)
with page.under.mark("Artifact"):
    page.under.draw_text("DRAFT", 200, 400, size=60)
editor.save("report-approved.pdf", incremental=True)
```

New elements go in the file's `Document` element (or at the top of the tree, if it is made another
way), after the last element there that begins on their page or before it. Links, annotations, form
fields and a visible signature get their places too. The file must have a structure tree already.
Java: `editor.setTagged(true)`; .NET: `editor.Tagged = true`.

## PDF/A

PDF/A (ISO 19005) is the format for documents made to be kept. Set the level before writing:
`"2B"`, `"2U"`, `"3B"` or `"3U"`; or `"2A"` or `"3A"` for a tagged document with a language.

```python
font = TrueTypeFont.open("NotoSans-Regular.ttf")   # PDF/A embeds every font
doc = Document()
doc.pdfa = "2U"            # Java: doc.setPdfA("2U"); .NET: new Document { PdfA = "2U" }
doc.info.title = "Annual report"
page = doc.add_page()
page.draw_text("Annual report", 72, 760, font=font, size=20)
doc.save("report.pdf")
```

Writing then adds:

- **XMP metadata** with the PDF/A identification and the document information. The metadata
  matches the Info dictionary and is left uncompressed.
- **An sRGB output intent.** Its ICC profile is built in code from the IEC 61966-2-1
  constants, so no profile file is shipped.
- **A file identifier:** the MD5 of the file up to the trailer, so the same content always gets
  the same ID.
- **The print flag on links.**

Writing raises an error for what PDF/A does not allow, or what this library cannot yet make
conformant:

- standard (non-embedded) fonts, including the default Helvetica, so pass a `TrueTypeFont`;
- encryption;
- form fields and free-text or stamp annotations in a standard font, so give them a `TrueTypeFont`;
- CMYK images and CMYK colors, since the output intent is sRGB (CMYK of an `IccProfile` is fine);
- PDF 2.0;
- pages larger than 14,400 points.

Level U also needs every character to map to Unicode. Embedded TrueType fonts always carry a
ToUnicode map, so here a document that meets level B also meets level U. Level A
asks also that the tags fit the content, which only a person can check.

Not yet: converting existing files to PDF/A. The output has
not been checked with a PDF/A validator such as veraPDF.

## PDF/UA

PDF/UA-1 (ISO 14289-1) is the format for documents that people who use screen readers and other
assistive technology can read. Set it before adding pages; it makes the document tagged:

```python
doc = Document()
doc.pdfua = True
doc.language = "en"
doc.info.title = "Annual report"
page = doc.add_page()
with page.mark("H1"):
    page.draw_text("Annual report", 72, 760, font=font, size=24)
with page.mark("Figure", alt="Sales rose by a third"):
    page.draw_image(chart, 72, 500)
```

Java: `doc.setPdfUa(true)`. .NET: `PdfUa = true`.

Writing adds the PDF/UA identification to the XMP metadata, shows the title in the window's title
bar, gives each `Note` an ID, and describes each web link by its address if you give no `contents`.
It raises an error for what it can see does not conform:

- no title or language, or PDF 2.0;
- a font that is not embedded, also in form fields, free text and stamps;
- a form field without a `tooltip`, which describes it;
- a `Figure` or `Formula` without alternate text (put decoration in an `Artifact`);
- headings that skip a level, or mix `H` with `H1` to `H6`;
- table and list parts outside a table or list;
- a page link or other annotation without `contents`;
- encryption that denies extraction for accessibility.

In HTML, an image with `alt=""` is decoration, as browsers take it, and is left out of the reading
order. PDF/UA goes together with PDF/A: set both.

No program can tell whether the tags fit the content or the alternate text says what the picture
shows; have a person check. The output has not been checked with a PDF/UA validator such as veraPDF.

## Links and bookmarks

```python
doc = Document()
cover, chapter = doc.add_page(), doc.add_page()
cover.draw_text("Read the docs", 72, 700)
cover.add_link(72, 696, 90, 16, "https://example.com/docs")      # a web link
cover.add_page_link(72, 650, 120, 16, chapter, top=792)         # a link to a page
part = doc.add_bookmark("Part 1", cover)                        # the bookmarks panel
part.add("Chapter 1", chapter, top=792, open=False)

for item in PdfReader(doc.to_bytes()).outline():               # read them back
    print(item.title, item.page, [c.title for c in item.children])
```

Java: `page.addLink`, `page.addPageLink`, `doc.addBookmark`, `bookmark.add`,
`reader.getOutline()`. .NET: `AddLink`, `AddPageLink`, `AddBookmark`, `Add`,
`reader.GetOutline()`.

Links are link annotations (ISO 32000-1, 12.5.6.5). A link opens a URI action
(12.6.4.7) or a destination in the document (12.3.2). A URI must be printable
ASCII: percent-encode other characters. A destination with `top` opens the
page with that height at the top of the window; otherwise it shows the whole
page. Bookmarks are the document outline (12.3.3); the file opens with the
bookmarks panel showing.

Reading follows explicit destinations, named destinations (the catalog's
`Dests` and the `Dests` name tree) and GoTo actions. Titles are decoded from
PDFDocEncoding, UTF-16 or UTF-8. For untrusted files, loops in the outline or
name tree end the walk, and the outline is read at most 64 levels deep and
100,000 items in all.

Merging and splitting keep links between the pages that are copied, and the
bookmarks that point at them: see "Merging and splitting".

## Actions

A link or a bookmark can do more than open a page or an address, and so can opening the document or a page
(12.6):

```python
from pdflib import Action, Document, PdfReader

doc = Document()
page = doc.add_page()
plan = doc.add_layer("Plan", visible=False)
page.add_action_link(72, 700, 90, 16, Action.go_to_file("annex.pdf", page=2), "The annex")
page.add_action_link(72, 670, 90, 16, Action.set_layers(toggle=[plan]), "Show or hide the plan")
page.add_action_link(72, 640, 90, 16, Action.submit_form("https://example.com/form", "xfdf"), "Send")
doc.add_bookmark("Print", Action.named("Print"))
page.on_open = Action.javascript("app.alert(twice(21));")
doc.open_action = Action.go_to(page, top=500).then(Action.named("NextPage"))    # one after another
doc.add_script("helpers", "function twice(x) { return 2 * x; }")                # run when the file opens

for action in PdfReader(doc.to_bytes()).actions():
    print(action.place, action.trigger, action.kind, action.value)              # script open JavaScript function...
```

| Action | What it does |
| --- | --- |
| `uri(address)` | opens an address |
| `go_to(page, top)` | goes to a page of the document |
| `go_to_file(file, page, top, new_window)` | goes to a page of another PDF file |
| `launch(file, new_window)` | opens a file with its application |
| `named(name)` | `NextPage`, `PrevPage`, `FirstPage`, `LastPage` or `Print` |
| `submit_form(address, format, fields, exclude, include_empty)` | sends the form as `fdf`, `xfdf`, `html` or `pdf` |
| `reset_form(fields, exclude)` | gives fields their default values again |
| `hide(fields, hidden)` | hides form fields, or shows them |
| `set_layers(show, hide, toggle)` | shows and hides layers |
| `javascript(code)` | runs a script |

Java: `Action.goToFile("annex.pdf", 2)`, `page.addActionLink`, `page.setOnOpen`, `doc.setOpenAction`,
`doc.addScript`, `reader.getActions()`. .NET: `PdfAction.GoToFile("annex.pdf", 2)`, `AddActionLink`, `OnOpen`,
`OpenAction`, `AddScript`, `GetActions()`.

All of this also works in an `Editor`. The open action and the page's own (`on_open`, `on_close`) take the place
of those that the file has, and a script that of one of the same name. Links need the permission to annotate, the
rest that to change the content.

Viewers decide what they do: many run no scripts, most ask before they open a file or send a form. PDF/A allows
only `uri`, `go_to`, `go_to_file`, `submit_form` and `named` without `Print`, and no scripts or page actions;
other ones are refused when the document is written.

**Untrusted files.** `reader.actions()` lists what a file does when it is opened, clicked, printed or filled in,
with the scripts, paths and addresses, so that a program can refuse it or show it to someone; the library runs
none of it. Fields that no page shows are included. A file with more than 500,000 actions, or 50 million
characters of scripts, is refused instead of cut short, so that nothing hides behind the rest; a script whose
stream cannot be read is listed without its text. Not in the list: destinations without an action, the scripts
of XFA forms, and what attached files do.

## Page labels, viewer settings, page boxes and attachments

```python
from datetime import datetime, timezone
from pdflib import Document, PdfReader, ViewerPreferences

doc = Document()
for _ in range(6):
    doc.add_page()
doc.add_page_label(0, "roman")                    # i, ii, iii
doc.add_page_label(3, "decimal", prefix="A-")     # A-1, A-2, A-3
doc.pages[0].rotation = 90                        # shown turned clockwise
doc.pages[1].crop_box = (36, 36, 523, 770)        # x, y, width, height; also bleed_box, trim_box, art_box
doc.page_layout = "TwoColumnLeft"
doc.page_mode = "UseAttachments"
doc.viewer_preferences = ViewerPreferences(display_doc_title=True, print_scaling="None")
doc.attach_file("totals.csv", b"item,total\nA,1\n", mime_type="text/csv", description="Totals",
                relationship="Data", modified=datetime.now(timezone.utc))

reader = PdfReader(doc.to_bytes())
reader.page_labels()   # ['i', 'ii', 'iii', 'A-1', 'A-2', 'A-3']
reader.attachments()   # [Attachment(name='totals.csv', data=b'item,total...', mime_type='text/csv', ...)]
```

Java: `doc.addPageLabel(3, PageLabelStyle.DECIMAL, "A-", 1)`, `page.setRotation(90)`,
`page.setBox(PageBox.CROP, 36, 36, 523, 770)`, `doc.setPageLayout("TwoColumnLeft")`,
`doc.setViewerPreferences(new ViewerPreferences().setDisplayDocTitle(true))`,
`doc.attachFile(name, data, mimeType, description, relationship, modified)`,
`reader.getPageLabels()`, `reader.getAttachments()`. .NET: `doc.AddPageLabel(3, PageLabelStyle.Decimal, "A-")`,
`page.Rotation = 90`, `page.SetBox(PageBox.Crop, ...)`, `doc.PageLayout`, `doc.ViewerPreferences`,
`doc.AttachFile(...)`, `reader.GetPageLabels()`, `reader.GetAttachments()`.

Page labels (ISO 32000-1, 12.4.2) are the page numbers a viewer shows: a range
starts at a page and gives a prefix and a numbering style (`decimal`, `roman`,
`ROMAN`, `letters` for a to z then aa to zz, `LETTERS`, or none), from a first
number. Pages before the first range are numbered 1, 2, 3, and so is a document
without labels. Page boxes (14.11.2) and rotation also work on the pages of the
`Editor`. The page layout, page mode and viewer preferences (12.2) are hints to
the viewer. When `page_mode` is not set, a document with bookmarks opens with
them showing.

Attachments are embedded files (7.11.4), listed in the catalog's `EmbeddedFiles`
name tree in name order. PDF/A-2 allows only PDF/A files as attachments, which
the library cannot check, so it refuses them. Under PDF/A-3 every attachment is
an associated file (the catalog's `AF`) with an `AFRelationship`,
`Unspecified` unless you give one, and needs its modification date. That is how
hybrid invoices such as Factur-X and ZUGFeRD carry their XML. Reading follows
the name tree's `Kids` at most 32 levels deep, each node once, and reads at most
100,000 entries. Page label trees are read the same way. Letters and Roman
numerals give way to decimal for numbers too large to write that way, and a
label's prefix is cut to 256 characters, since every page of its range repeats
it. A stream that several attachments share is decoded once, and they share its
data.

## Annotations

Notes, text markup, shapes, freehand ink, text boxes and stamps are
annotations (ISO 32000-1, 12.5): they sit on top of the page, a viewer can
select, move and comment on them, and they are not part of the page text.
Every one is written with an appearance stream (12.5.5) and the Print flag, so
it looks the same in every viewer and prints.

```python
page.add_note(400, 700, "Check this figure", author="Ann")   # an icon with a pop-up
page.add_highlight(72, 696, 140, 16)                          # yellow, over text
page.add_underline(72, 676, 140, 16)                          # also add_strikeout, add_squiggly
page.add_square(72, 500, 100, 60, fill=(0.9, 0.9, 1), opacity=0.5)
page.add_circle(200, 500, 100, 60, color=None, fill=(0, 1, 0))
page.add_line(72, 450, 300, 420, color=(0, 0, 1), line_width=2)
page.add_ink([[(72, 380), (100, 400), (130, 370)]])           # freehand strokes
page.add_free_text(72, 250, 200, 80, "Wrapped text in a box", border=(0, 0, 0))
page.add_stamp(350, 250, 150, 50, "APPROVED")

for a in PdfReader("in.pdf").annotations(0):                  # links included
    print(a.subtype, a.rect, a.contents, a.author, a.color, a.uri)
```

The same calls work on a page of an `Editor`, and are then added to the
annotations the page already has. Java: `page.addNote`, `addHighlight`,
`addUnderline`, `addStrikeOut`, `addSquiggly`, `addSquare`, `addCircle`,
`addLine`, `addInk`, `addFreeText`, `addStamp`, `reader.getAnnotations(i)`;
short forms take the defaults, full forms take every option, with null for
"none". .NET: the same names starting with a capital, with named optional
arguments; `noOutline: true` gives a square or circle with no outline.

Notes show one of the icons in `NOTE_ICONS` (Note, Comment, Key, Help,
NewParagraph, Paragraph, Insert). Free text and stamps use the standard 14
fonts; a stamp sizes its text to fit on one line. Reading gives the subtype,
the rectangle, Contents, the author (T), the color (C), a link's URI and the
whole dictionary, and reads at most 100,000 annotations a page. Not yet:
replies and pop-up annotations, polygons and polylines, file attachments,
sound, and editing or removing annotations a file already has.

## Forms

Interactive forms (AcroForm, ISO 32000-1, 12.7): text fields, check boxes,
radio buttons, combo boxes and list boxes. Every field is written with
appearance streams, so it shows its value in any viewer, and its text is
drawn in one of the standard 14 fonts or in an embedded `TrueTypeFont`.

```python
page.add_text_field("name", 140, 700, 200, 20, "Ann")
page.add_text_field("notes", 140, 600, 200, 80, multiline=True, size=10)
page.add_text_field("pin", 140, 560, 80, 20, password=True, max_length=4)
page.add_checkbox("agree", 140, 530, checked=True)              # states Yes and Off
page.add_radio_group("size", [("S", 140, 500), ("M", 160, 500)], selected="M")
page.add_combo_box("country", 140, 460, 120, 20, ["France", "Japan"], "Japan")
page.add_list_box("color", 140, 380, 120, 60, ["Red", "Green", "Blue"])
page.add_list_box("extras", 140, 300, 120, 60, ["Tea", "Milk", "Sugar"], ["Tea", "Sugar"], multiple=True)

for f in PdfReader("form.pdf").fields():            # full names, kinds, values
    print(f.name, f.kind, f.value, f.options, f.widgets)

editor = Editor(PdfReader("form.pdf"))
editor.set_field("name", "Bob")                     # text or a choice
editor.set_field("agree", False)                    # a check box
editor.set_field("size", "S")                       # a radio button's value
editor.set_field("extras", ["Milk", "Sugar"])       # options of a list box that takes several
editor.save("filled.pdf", incremental=True)

editor = Editor(PdfReader("filled.pdf"))
editor.flatten_fields()                             # draw the fields into the pages
editor.save("flat.pdf")
```

Field names are unique and have no periods; a field read from a file has its
full name, the parts joined by periods (`address.city`). Options for new
fields: `font`, `size` (0 fits the text to the field), `color`, `align`,
`border` and `background` (None for none), `multiline`, `password`,
`max_length`, `read_only`, `required`, `tooltip` (describes the field, also to
people who cannot see it), `editable` for a combo box and `multiple` for a list
box in which any number of options can be chosen. Java:
`page.addTextField`, `addCheckbox`, `addRadioGroup` (with `RadioButton`s),
`addComboBox`, `addListBox`, each with an optional `FieldOptions` built with
chained setters (`new FieldOptions().multiple(true).chosen(List.of("Tea", "Sugar"))`);
`reader.getFields()`, `editor.setField`, `editor.flattenFields()`.
.NET: `AddTextField` and the others with a `FieldOptions` initializer
(`new FieldOptions { Multiline = true }`), `GetFields`, `SetField`,
`FlattenFields`. Fields can also be added to the pages of an `Editor`; they
join the document's form.

Filling a field gives it a new appearance in the font, size, color and
alignment its default appearance (DA) names, with its border and background,
turned as its widget is (MK R). If the DA names a font that is not one of the
standard 14 (a subset prefix such as `ABCDEF+` is ignored), Helvetica stands
in; text the standard fonts cannot show (outside Windows-1252) is refused. A field's
old value as rich text (RV) is dropped. A list box draws all of its options in
every place it is shown, so a small hostile file could ask for gigabytes: the
fields that one editor fills in may draw 5 million characters together. Give
`set_field` a `TrueTypeFont` to draw the text in, and it becomes the field's font:
`editor.set_field("name", "Ирина", font)`.

An embedded font holds the characters of the values and options and, where a
person may type, the Latin-1 characters the font has. A viewer shows other
characters typed there in a font of its own.

Flattening draws
each visible widget's appearance into its page, as a viewer places it (12.5.5),
drops widgets that are not seen on the screen (hidden, or NoView, even if they
are printed) and removes the form; fields added in the same edit must
be saved before they can be flattened. A widget without an appearance in the file
is drawn from the field's value, since that is what a viewer shows: text, the
chosen options of a choice, a check mark or dot, and the caption of a push
button, with their border and background. If the form has `NeedAppearances`, viewers draw all
texts and choices anew, since programs that fill in a form set it and may leave the old
values in the appearances: then only an appearance that has the text of the field's
value is kept, and the other texts and choices, and all list boxes, are drawn from
their values. If the standard fonts cannot show such
a value, saving is refused with the field's name: give it a value in a font of
your own with `set_field` first. Reading follows the field tree with
inherited values, at most 64 levels deep and 100,000 nodes, and stops at loops.
Not yet: push buttons and signature fields (made or filled), comb and rich-text
fields, scripts and calculations of fields, and XFA forms.

### Form data: FDF and XFDF

The values of a form can be kept apart from it, in an FDF file (ISO 32000-1,
12.7.7) or an XFDF file, the same in XML (ISO 19444-1):

```python
data = PdfReader("filled.pdf").form_data()          # the values of its fields
data.file = "form.pdf"                              # optional: the form they are for
Path("data.xfdf").write_bytes(data.to_xfdf())       # or to_fdf()

data = FormData.open("data.xfdf")                   # FDF or XFDF; FormData.read for bytes
print(data.values)                                  # {"name": ("Bob",), "extras": ("Milk", "Sugar"), ...}
data.values["address.city"] = "Oslo"                # by full name: a text, or several

editor = Editor(PdfReader("form.pdf"))
missing = editor.set_fields(data)                   # the names of those that could not be set
editor.save("filled.pdf")
```

`set_fields` does what `set_field` does for each value. Fields that the data
lists without a value stay as they are, and those that the form does not have,
or that cannot take the value, are named in the result. `form_data` leaves out
push buttons, signatures and the fields marked as not to be exported (NoExport).
`states` names the check boxes and radio buttons, whose values FDF writes as
names and not as text; forms are filled in the same without it.

Names are split at their periods into the tree of fields that both formats have.
Text can have any character in FDF, but XML has no way to write most control
characters, so `to_xfdf` refuses them. No DTD or entity of an XFDF file is
followed. Values that are text streams are read too, and values in an encoding
that the FDF names if it is UTF-8 or UTF-16. Only fields and their values are
read and written: not annotations, rich text, scripts, pages or the differences
of an incremental update. Java: `reader.getFormData()`, `FormData.read` and
`open`, `getValues()` or `set(name, values...)`, `toFdf()`, `toXfdf()`,
`editor.setFields(data)`. .NET: `GetFormData()`, `FormData.Read` and `Open`,
`Values`, `ToFdf()`, `ToXfdf()`, `SetFields(data)`.

## Editing existing documents

```python
editor = Editor(PdfReader.open("report.pdf"))
page = editor.page(0)
page.draw_text("DRAFT", 150, 400, font="Helvetica-Bold", size=60, color=(1, 0, 0))   # over the content
page.under.draw_rect(0, 0, page.width, page.height, fill=(1, 1, 0.9), stroke=None)   # under it
page.rotate(90)
page.add_link(36, 36, 100, 20, "https://example.com")
editor.info.title = "Report (draft)"
editor.save("report-draft.pdf", incremental=True)    # or incremental=False to write it anew
```

Java: `new Editor(reader)`, `editor.page(0)`, `page.getUnder()`, `page.rotate(90)`,
`editor.toBytes(true)`. .NET: `new Editor(reader)`, `editor.Page(0)`, `page.Under`,
`page.Rotate(90)`, `editor.ToBytes(incremental: true)`.

Every drawing method of a new page also works on an edited page. Coordinates
are the page's default user space, before rotation. Drawings go into a form
XObject with its own resources, so their names cannot clash with the page's.
The page's own content is wrapped in `q`/`Q`, so the graphics state it leaves
behind cannot move or recolor the stamp. Resources inherited from the page tree
or shared with other pages are copied, never changed.

An incremental update (ISO 32000-1, 7.5.6) keeps the original file byte for
byte and appends the changed objects after it. That keeps earlier revisions
and signatures intact. The update uses a cross-reference stream if the file
does, and a table otherwise. A file whose cross-reference information had to be
repaired cannot be updated in place: save it whole instead. A whole save writes
only the objects the document still uses, numbered 1, 2, 3... in their original
order, so a file with sparse object numbers or a hostile `Size` cannot make the
cross-reference table grow. New objects are numbered above every object the
file has and every number it refers to, so a reference to an object that does
not exist stays null (7.3.10) instead of coming to mean a new object. An update
needs object numbers below 2³¹ − 1; when a file leaves no room, the editor raises
`PdfSyntaxError`. All three languages write the same bytes for the same edits.

An encrypted document stays encrypted when it is edited, whole or
incrementally. The editor keeps its encryption dictionary, file identifier and
key, so the same passwords open it, and it encrypts every object it writes
(7.6). Cross-reference streams and a signature's `Contents` stay in the clear,
as the spec requires. Opened with the owner password, anything may be changed.
Opened with the user password, only what the document's permissions allow
(Table 22). Drawing, rotating, changing the information and flattening fields
need *modify*. Links and annotations need *annotate*, and new form fields need
both. Filling fields in needs *annotate* or *fill forms*. Anything else raises
`PdfPermissionError` (`PdfPermissionException` in Java and .NET).

```python
editor = Editor(PdfReader("secret.pdf", password="user"))
editor.set_field("name", "Ann")              # allowed by "fill forms"
editor.save("secret-filled.pdf", incremental=True)  # opens with the same passwords
```

Not yet: changing a document's passwords or encryption while editing it.

### Moving, deleting, adding and copying pages

```python
editor = Editor(PdfReader.open("report.pdf"))
editor.delete_page(3)                    # indexes are from zero
editor.move_page(0, 4)                   # the first page is now the fifth
cover = editor.insert_page(0)            # an empty A4 page, or insert_page(0, width, height)
cover.draw_text("Report", 72, 700, size=30)
editor.insert_pages(5, PdfReader.open("annex.pdf"), [0, 1])   # copies of another file's pages, or of all
editor.insert_pages(0, editor.reader, [2])                    # a copy of a page of this file
editor.select_pages([0, 2, 1])           # keep only these, in this order
editor.save("report-2.pdf")
```

Java: `editor.deletePage(3)`, `movePage(0, 4)`, `insertPage(0)`, `insertPage(0, PageSize.LETTER)`,
`insertPages(5, reader, 0, 1)`, `selectPages(List.of(0, 2, 1))`. .NET: `editor.DeletePage(3)`, `MovePage(0, 4)`,
`InsertPage(0)`, `InsertPage(0, PageSize.Letter)`, `InsertPages(5, reader, new[] { 0, 1 })`,
`SelectPages(new[] { 0, 2, 1 })`.

Unlike the `Assembler`, which makes a new document out of pages, this keeps the document: its form, bookmarks,
named destinations, tags, attachments and information. Indexes are of the pages as they are at that
moment; a page got earlier stays the same page, and its `index` says where it is now.

What belongs to a deleted page goes with it: its annotations; its form fields, though a field that is
also on another page stays there; the bookmarks and named destinations that open it; the document's
open action if it leads there; and its content in the structure tree, with the elements this leaves
empty. A bookmark with others below it that stay opens the first one's page instead. Links to the page
from other pages lead nowhere. Saved whole, the file no longer has the page's content (unless another
page uses it too); an incremental save keeps it in the earlier version of the document, so do not
use that to take something out of a file.

Each page keeps its page label, and what it inherited from the page tree (Resources, MediaBox, CropBox,
Rotate). A new page has an empty label. When pages change places, the parts of the structure tree are
put in the order of the pages they begin on. All of it can be done in one edit with drawing, filling
fields, redacting and signing. A page cannot be deleted in the edit that adds tagged content or the
signature field to it. The user password is enough if the document allows *modify* or *assemble*, and an
incremental save is refused if a certification signature does not allow it. At most 1,000,000 nodes
of each of the form, the name trees and the structure tree are read; a document with more raises
`PdfSyntaxError` when pages are deleted.

`insert_pages` puts copies of pages before a page. They can be drawn on, moved and deleted like the others, and they
come with what the [`Assembler`](#merging-and-splitting) keeps, which joins what the document has:

- Links between the pages keep working. The bookmarks that open the pages go after the last bookmark at the top of
  the outline that opens a page before them.
- Form fields join the form. A field at the top that is called as one of the document gets a new name (`name_2`).
  They can be filled in when the document is saved and opened again. Flattening draws them into the pages too.
- If the document is tagged, so are the pages: their elements go where the pages are, and types, classes and IDs that
  the document has for something else get new names. A document without tags does not get any.
- Layers that the pages use keep their settings, and join the document's list of layers.
- Copies of the document's own pages use the images, fonts and layers that it has. They are copies of the pages as
  they are in the file, without what the same edit draws on them.

`bookmarks=False`, `forms=False` and `tags=False` leave these out (Java:
`insertPages(5, reader, new int[] {0, 1}, false, false, false)`; .NET: `bookmarks: false` and so on). Pages cannot
be inserted and redacted in one edit: save, then redact.

### Redaction

`redact` takes what lies in a rectangle out of the page, not just out of sight,
and paints over it (black unless you give another fill, or none):

```python
editor = Editor(PdfReader.open("statement.pdf"))
editor.page(0).redact(72, 690, 200, 14)               # x, y, width, height
editor.page(0).redact(300, 400, 120, 90, fill=None)   # remove, paint nothing
editor.save("statement-redacted.pdf")                 # saved whole
```

Java: `page.redact(x, y, w, h)` or `page.redact(x, y, w, h, paint)`, with null
for no fill. .NET: `page.Redact(x, y, w, h, fill: paint)` or `noFill: true`.

The page's content is rewritten when the document is saved:

- **Text.** Glyphs whose boxes touch an area (the advance width, and from 0.2
  em below the baseline to 0.8 em above it) are taken out of the string. A
  `TJ` adjustment the width of each glyph removed takes its place, so the
  text after it stays where it was. In vertical lines, the box is as wide as
  the character and goes down as far as the next one, and lies where the font's
  `DW2` and `W2` put the character.
  A glyph of a Type 3 font is as large as its description or the font's box
  says that it paints; if neither does, it reaches from 0.5 em below the
  baseline to 1.5 em above it.
- **Text of unknown width.** If the file does not say how wide a glyph is, it
  counts as 1 em wide, and what follows it on the line may be anywhere up to
  that much further on: it goes if any of those places touches an area. If the
  page lacks the font, or nothing says which bytes of its strings are a
  character, a string goes whole or stays whole. A glyph 0 wide, such as an
  accent on the letter before it, reaches from 0.5 em before its place to 1 em
  after it. Text in a form that sets no font goes whole, as the page sets its
  size. So more may be removed than what one sees in the area.
- **Images.** An 8-bit image in gray, RGB or CMYK (also ICC-based, indexed,
  separation, calibrated or Lab), and a 1-bit image or mask of one component, gets a copy with the pixels under the area set
  to zero, its soft mask or stencil mask too; its alternates are dropped. A JPEG, JPEG 2000, JBIG2 or fax image is decoded for
  this, and its copy compressed without loss, so it takes more room. Other images under an area are
  removed whole: images of 2, 4 or 16 bits, and images whose own size is not what
  the PDF says. So are inline images.
- **Paths.** Subpaths whose bounds (with half the line width for strokes)
  touch an area are removed. A filled rectangle that is not rotated or skewed
  keeps its parts outside the areas, as up to four new rectangles. Clipping
  paths lose the subpaths that lie inside an area; the others are kept as they
  were.
- **Forms.** A form XObject that reaches into an area is copied and its copy
  redacted, under a new name (`Fm1` becomes `Fm1R1`). Other pages that draw the
  form keep the original. An image or form drawn again in the same place is
  copied once.
- **Soft masks.** The form that a soft mask of a graphics state is made of is
  redacted like one that the page draws, in a copy of the graphics state.
- **Tiling patterns.** Where something painted with a pattern touches an area,
  the pattern's cell is redacted in a copy: what is under the area in any of its
  repeats goes from all of them. The pattern stays as it is where a whole cell
  shows beside the area anyway, as with hatching in a rectangle. A cell that is
  under the areas more than 16 times, and is not seen elsewhere, is emptied.
  What the page paints elsewhere with the same pattern gets a copy as well.
- **Gradients** are clipped to what is outside the areas. Those that can be a
  picture, made of a mesh or of a table with two inputs, cannot be cut, and are
  removed whole, as is what the page paints elsewhere with them.
- **Annotations** that touch an area are removed, with their pop-ups: with their
  rectangle, or with the points that a line, polygon, ink or text markup
  annotation is drawn through. A form
  field under an area is an error: flatten the form (`flatten_fields`), save,
  then redact. The page's thumbnail, private application data (`PieceInfo`),
  metadata and associated files (`AF`) are removed. The copies of images and
  forms go without theirs, and without a form's reference to a page of another
  file (`Ref`).
- **What says the same in words.** Where something was removed from marked
  content, that content, its structure elements and those around them lose their
  alternate and actual text, expansions and titles, table summaries and user
  properties. The structure tree also lets go of removed annotations and of the
  originals of redacted forms. Other elements keep theirs.

Images and forms that the page draws no more leave its resources, and a whole
save writes only the objects the document still uses, so what was removed
leaves the file unless something else still uses it. Often another page only
names it in its resources, as when all pages share one dictionary of them: such
names are taken off pages, forms, patterns and Type 3 fonts whose content does
not mention them, and off the page tree. That is why a redaction must be saved
whole: `to_bytes(incremental=True)` raises, since an incremental update keeps
every earlier byte. Flattening and redacting in one edit is also
refused. Redaction changes the page, so an encrypted file opened with the user
password needs the *modify* permission.

Content is read with the same limits as text extraction, and the image copies
count against them, so hostile content cannot make the work or the output run
away. What is so far out, or so large, that numbers cannot say where it lies
counts as under the areas.

Not changed: text in other places that says the same thing, such as
bookmarks, the document's own attached files (also when a page lists one as an
associated file), its metadata and information, or form field values elsewhere;
and the outlines of clipping paths that lie only partly in an area. An image,
form or pattern that something else draws too, such as another page or a form
that no area touches, stays in the file as it was. Check those yourself. All
three languages write the same bytes for the same redaction.

## Digital signatures

```python
from pdflib import Editor, PdfReader, Signer

signer = Signer(open("key.pem").read(), open("cert.pem").read() + open("ca.pem").read())
editor = Editor(PdfReader("contract.pdf"))
editor.sign(signer, rect=(72, 72, 200, 50), reason="I agree", location="Hanoi")
editor.save("contract-signed.pdf", incremental=True)

for sig in PdfReader("contract-signed.pdf").signatures():
    print(sig.name, sig.signer, sig.signing_time, sig.valid, sig.covers_document, sig.problem)
```

Java: `Signer.fromPem(key, certificates)`, `Signer.of(privateKey, chain, "SHA-256")` (from a
`KeyStore`, such as a PKCS #12 file), `editor.sign(signer, new SignatureOptions().rect(72, 72,
200, 50).reason("I agree"))`, `reader.getSignatures()`. .NET: `Signer.FromPem(key, certificates)`,
`Signer.FromCertificate(x509WithKey, chain)`, `editor.Sign(signer, new SignatureOptions { Rect =
(72, 72, 200, 50), Reason = "I agree" })`, `reader.GetSignatures()`. In all three,
`Signer.external` / `External` takes the certificates and a function that signs. That lets the
key stay in a hardware token or a cloud key service, and in Python it is the way to use a
PKCS #12 file.

A signature covers the whole file except its own value, so it is the last change of an edit
(ISO 32000-1, 12.8). Write the file incrementally to keep earlier signatures valid. `sign`
makes a new field (invisible, or visible with a rectangle showing who signed and when) or
signs an empty signature field the document already has. The signature is
`ETSI.CAdES.detached`, PAdES baseline B-B (ETSI EN 319 142-1): a CMS SignedData message
(RFC 5652), signed over SHA-256, SHA-384 or SHA-512 with RSA PKCS #1 v1.5, RSA-PSS or ECDSA on
P-256, P-384 or P-521 (FIPS 186-4), or with a [post-quantum](#post-quantum-signatures) key. Its signed
attributes are the content type, the message digest and the signing certificate (RFC 5035).
The signing time goes in the signature dictionary. Signatures in encrypted files work too:
their value stays unencrypted, as readers expect. Except with RSA-PSS and post-quantum keys, signing
is deterministic, so all three languages write the same bytes: ECDSA takes its nonces from the key
and the message (RFC 6979), not from a random source. An ECDSA signature is a few bytes shorter than the
room kept for it at times, and the rest of `Contents` is zeros. OpenSSL verifies the
signatures in the tests; the tests also check the RFC 6979 test vector, Java's and .NET's own
ECDSA, and (in Python) pyca/cryptography's deterministic ECDSA.

For RSA-PSS (RFC 8017, 8.1) write `Signer(key, certificates, pss=True)`; Java:
`signer.withPss()`; .NET: `signer.WithPss()`. It uses MGF1 with the same digest and a random salt
as long as the digest, so each signature is different. A certificate whose key is for RSA-PSS
only (RFC 4055) gets it without asking, and the digest it names is kept to. A function given to
`Signer.external` must then sign that way itself. When checking signatures, any salt length and
any of the supported digests for MGF1 will do. Older PDF readers may not know RSA-PSS.

EC keys are read in SEC 1 (`EC PRIVATE KEY`) or PKCS #8 form, on named curves only. A function
given to `Signer.external` for an EC certificate may return DER or r and s side by side, as
PKCS #11 tokens do. Java's `Signer.of` and .NET's `Signer.FromCertificate` sign with
RFC 6979 when they can read the key's scalar, and otherwise through the platform (random
nonces, still valid). The elliptic curve and RSA arithmetic here is not constant-time: where a
key must resist timing attacks from other programs on the same machine, keep it in a token
or a key service and use `Signer.external`.

`signatures()` checks every signature it finds, `adbe.pkcs7.detached` or
`ETSI.CAdES.detached`:

- the byte range must leave out exactly the signature value and nothing else;
- the signed bytes must match the message digest (`intact`);
- the signature must match the signer's certificate (`valid`);
- `covers_document` is false if anything was appended after signing.

`problem` says why a signature is not valid. A valid signature can still be anyone's: whether its
certificate deserves trust is another question, for `check_trust` ([below](#trust-in-certificates)). A signature that names its signing certificate, as
PAdES ones do, must name the one it carries. `digest` says what hashed the signed bytes, so an
application can refuse the old SHA-1. Signatures over SHA3-256, SHA3-384 and SHA3-512 are checked
too, but not made. Not yet: encrypted private keys.

### Post-quantum signatures

Large quantum computers, if they come to be, could forge RSA and ECDSA signatures. Two new kinds
are made to withstand them, and the same calls sign with them, check them and follow chains of
certificates that use them. Only the key and the certificate are different:

```python
signer = Signer(open("ml-dsa-key.pem").read(), open("ml-dsa-cert.pem").read())
editor.sign(signer)
```

| Kind | Sets | Size of a signature | Rests on |
| --- | --- | --- | --- |
| ML-DSA (FIPS 204) | 44, 65, 87 | 2,420 to 4,627 bytes | problems of lattices |
| SLH-DSA (FIPS 205) | SHA2 and SHAKE, each 128s/f, 192s/f, 256s/f | 7,856 to 49,856 bytes | hash functions only |

- Keys are read in unencrypted PKCS #8: for ML-DSA as a seed, the whole key or both (RFC 9881), and
  for SLH-DSA as RFC 9909 has them. A whole key that is not consistent is refused, and so is one that
  its seed does not make.
- The digest is the one that the standards name unless you choose: SHA-512 for ML-DSA (RFC 9882), and
  for SLH-DSA SHA-256 or SHA-512, or for its SHAKE sets SHAKE128 or SHAKE256 (RFC 9814). One that is
  weaker than the key is refused.
- Signatures take random bytes, as the standards advise, so each is different. Each is checked
  before it is written.
- `Signer.external` gets the bytes to sign, not their digest, and returns a "pure" signature without
  a context.
- ML-DSA takes some milliseconds (up to about 50 in Python). SLH-DSA with a set ending in `f` takes up to
  about 0.3 seconds, and with one ending in `s`, whose signatures are smaller, up to a few seconds.

**Before you use them:** these signatures follow the internet's standards for CMS, in the
`ETSI.CAdES.detached` form that the others have too. We know of no public ISO standard that says how PDF
files are to hold them, and many readers will call such a signature unknown or invalid, so ask who
will check it. Not yet: signing with two keys at once (an old kind and a new one), the variants that
hash first (HashML-DSA, HashSLH-DSA; the RFCs do not let certificates use the former), and encrypting
files to post-quantum keys (ML-KEM).

The tests have examples of NIST's ACVP server, and ML-DSA signatures and certificates that OpenSSL made
through the cryptography package (`testdata/signing/make_post_quantum.py`).

### Certification signatures

The author of a document can certify it: the first signature then also says what others may
change afterwards (the DocMDP transform, ISO 32000-1, 12.8.2.2).

```python
from pdflib import Certification

editor.sign(signer, certify=Certification.FORM_FILLING)
editor.save("form.pdf")

PdfReader("form.pdf").signatures()[0].certification  # Certification.FORM_FILLING
```

- `NO_CHANGES`: nothing but validation data and document time stamps;
- `FORM_FILLING`: forms filled in, and more signatures;
- `ANNOTATIONS`: that, and annotations.

An `Editor` keeps to this: an incremental save with a change the certification does not allow
raises `PdfPermissionError`. Saving the whole file anew is allowed, but its signatures are no
longer valid. For a signature someone else has added to, `certification` says what was allowed;
`changes_since`, below, whether later changes kept to it. Java: `new
SignatureOptions().certify(Certification.FORM_FILLING)`; .NET: `new SignatureOptions { Certify =
Certification.FormFilling }`.

### Locked fields

Any signature can lock form fields, which must then keep the values they have (the FieldMDP
transform, ISO 32000-1, 12.8.2.4):

```python
from pdflib import FieldLock

editor.sign(signer, lock=FieldLock.only(["amount", "address"]))  # or all(), or all_but([...])

PdfReader("signed.pdf").signatures()[0].lock.covers("address.city")  # True: below "address"
```

An empty signature field can say itself what its signature is to lock (its `Lock` entry); `sign`
does as it says. An `Editor` refuses an incremental save that fills in a locked field
(`PdfPermissionError`). The fields are not marked read-only, so a viewer that does not know these
locks still lets people type in them; a reader that checks the signature notices. Java: `new
SignatureOptions().lock(FieldLock.only(List.of("amount")))`; .NET: `new SignatureOptions { Lock =
FieldLock.Only(new[] { "amount" }) }`.

### What changed after signing

A signature stays valid when something is appended to the file, for the version that was signed.
What a reader shows is the newest version, so for a signature whose `covers_document` is false
the question is what was added:

```python
reader = PdfReader("contract-filled.pdf")
for sig in reader.signatures():
    if sig.valid:
        for change in reader.changes_since(sig):
            print(sig.name, change.kind, change.action, change.name, change.page, change.allowed)
```

Java: `reader.changesSince(signature)`; .NET: `reader.ChangesSince(signature)`. Both versions are
opened and compared from the catalog down, object by object, so it does not matter how an update
was written, and objects that nothing refers to are no change. Each change has a `kind`, an
`action` (added, changed or removed), a name, and the page it is on:

| Kind | What | Allowed if the document is certified |
|---|---|---|
| `VALIDATION_DATA` | the security store (DSS) | always |
| `TIMESTAMP` | a document time stamp | always, if it is invisible |
| `SIGNATURE` | a new field or an empty one was signed | from `FORM_FILLING` |
| `FIELD_VALUE`, `FIELD_APPEARANCE` | a field was filled in, or only looks different | from `FORM_FILLING` |
| `FIELD` | a field was added, removed, moved, given a script...; a signed one changed at all | no (becoming read-only: from `FORM_FILLING`) |
| `ANNOTATION` | other annotations, links included | from `ANNOTATIONS` |
| `STRUCTURE` | the tags | if elements were only added |
| `METADATA` | title, author, dates, PDF version | from `FORM_FILLING`; the version always |
| `PAGE` | what a page shows, or which pages there are | no |
| `OTHER` | bookmarks, scripts, attachments, layers... | no |

`allowed` is this table, for the document's certification, with the signature's own lock: a locked
field that was filled in or signed is not allowed. Without a certification it is taken as
`ANNOTATIONS`, the most that one can allow. `changes_since` raises an error for a signature that
is not `intact` (then it is not known what was signed), and for a file whose versions cannot be
compared (damaged, or made to take too long); do not trust such a file.

Other programs can be stricter: pyHanko does not accept a new *visible* signature field after a
certification signature (an invisible one, or one that was there already, it does).

Limits: what was allowed can still mislead. The look of a field that was filled in need not show
its value, and an added annotation or visible signature can cover text of the page; the list says
on which page to look. Added signatures are listed whether they are valid or not: check each. Forms
made with XFA are reported as `OTHER` once filled in. What a viewer itself repairs in a damaged
update is not foreseen.

### Time stamps

A time stamp authority (RFC 3161) vouches that data existed at a time. pdflib reaches one
through a function you give it, which sends the request and returns the answer, so it never
opens a connection itself and you choose the transport, proxy and credentials:

```python
import urllib.request
from pdflib import TimestampAuthority

def send(request: bytes) -> bytes:
    post = urllib.request.Request("https://tsa.example/", data=request,
                                  headers={"Content-Type": "application/timestamp-query"})
    with urllib.request.urlopen(post, timeout=30) as answer:
        return answer.read()

tsa = TimestampAuthority(send)                       # digest="SHA-256", size=8192, policy=None
editor.sign(signer, reason="I agree", timestamp=tsa)  # PAdES B-T: the signature is stamped
...
editor = Editor(PdfReader("contract-signed.pdf"))
editor.timestamp(tsa)                                 # a document time stamp (PAdES B-LTA)
editor.save("contract-stamped.pdf", incremental=True)
```

Java: `new TimestampAuthority(request -> post(request))`, `new SignatureOptions().timestamp(tsa)`,
`editor.timestamp(tsa)`. .NET: `new TimestampAuthority(request => Post(request))`,
`new SignatureOptions { Timestamp = tsa }`, `editor.Timestamp(tsa)`.

With `timestamp=`, the authority stamps the signature value as it is made, and its token is
kept in the signature as an unsigned attribute (RFC 3161, appendix A; PAdES B-T).
`Editor.timestamp` adds a document time stamp (ISO 32000-2, 12.8.5): a `DocTimeStamp`
dictionary whose `ETSI.RFC3161` token covers the whole file like a signature, in a new
invisible field `Timestamp1` (or an empty signature field you name). Like a signature, it is
the last change of an edit. Requests ask for the authority's certificate and carry no nonce,
so they depend only on the data; every answer is checked before it is used: it must be
granted, be for the data's hash and be signed by the certificate it carries. `size` is the
room kept for the token (8 KiB by default); a token that does not fit is an error, so raise
it for an authority whose tokens carry a long chain.

Reading, `signature.timestamp` is the time stamp of a signature, and for a document time
stamp (`sub_filter == "ETSI.RFC3161"`) the time stamp itself, whose time is also the
`signing_time`. It is a `TimestampInfo`: `time` (UTC), `authority` (the common name of the
authority's certificate), `policy`, `serial_number`, `digest`, `intact` (the token is for that
data), `valid` (and its signature matches its certificate) and `problem`. Whether to
trust the authority is a question for `check_trust`, as with signers. The tests run OpenSSL (`openssl ts -reply`)
as the authority and check the tokens in pdflib's files with `openssl ts -verify`; recorded
answers (`testdata/signing/make_timestamps.py`) make the stamped files byte-identical in all
three languages.

### Long-term validation

Years after signing, the signer's certificate will have expired and its CA's responders may
be gone. To keep a signature checkable, PAdES B-LT puts what a verifier needs into the
document's security store (DSS; ISO 32000-2, 12.8.4.3): the certificates of the chain, and
OCSP responses (RFC 6960) or certificate revocation lists (RFC 5280) showing they were not
revoked when signed. A document time stamp over all of that (B-LTA) protects it in turn.
As with time stamps, pdflib gives you the requests and the addresses, and you fetch the
answers:

```python
reader = PdfReader("contract-signed.pdf")
[signature] = reader.signatures()
signer = signature.signer_certificate
issuer = next(c for c in signature.certificates if signer.is_issued_by(c))
request = signer.ocsp_request(issuer)         # RFC 6960; SHA-1 CertID, no nonce
answer = post(signer.ocsp_urls[0], request, "application/ocsp-request")
crl = get(signer.crl_urls[0])                  # or a CRL instead; signer.ca_issuers_urls: the issuer

editor = Editor(reader)
editor.add_validation_data(certificates=signature.certificates, ocsp_responses=[answer], crls=[crl])
editor.timestamp(tsa)                          # optional: B-LTA
editor.save("contract-ltv.pdf", incremental=True)

reader.validation_data()                       # ValidationData(certificates, ocsp_responses, crls)
```

Java: `cert.ocspUrls()`, `cert.ocspRequest(issuer)`, `editor.addValidationData(certs, ocsps, crls)`,
`reader.getValidationData()`. .NET: `cert.OcspUrls`, `cert.OcspRequest(issuer)`,
`editor.AddValidationData(certs, ocsps, crls)`, `reader.GetValidationData()`.

`add_validation_data` checks that each item is what it claims to be (a certificate, a
*successful* OCSP response, a CRL) but not what it says: whether the response is signed by
someone you trust, says "good" and is fresh is what `check_trust` finds. It keeps what the DSS holds and adds each item once. Adding validation data needs
the "fill forms" or "annotate" permission in an encrypted document, as signing does; the
items are encrypted like every other new object. Reading caps each DSS array at 4096
entries and decodes a stream once however often it is listed. Per-signature VRI
dictionaries are not written: PAdES does not require them, and verifiers look in the DSS
arrays. The test files come from OpenSSL (`testdata/signing/make_ltv.sh`): a CA, a signer
whose certificate names an OCSP responder, a CRL and a CA issuer, OpenSSL's own OCSP request
for it (pdflib's is byte-identical) and its responder's answer.

### Trust in certificates

`valid` says that a signature was made with the key of the certificate that it carries. Anyone can
make a certificate with any name, so the next question is whether someone you trust vouches for it:

```python
reader = PdfReader("contract-ltv.pdf")
[signature] = [s for s in reader.signatures() if s.sub_filter != "ETSI.RFC3161"]
trust = reader.check_trust(signature, open("roots.pem").read())   # the authorities that you trust

trust.trusted            # False: see trust.problem
trust.chain              # from the signer's certificate to the trusted one
trust.time, trust.proven # the time that counts, and whether a trusted time stamp shows it
trust.revocation         # Revocation.GOOD, REVOKED or UNKNOWN
for cert in trust.unchecked:                 # not known to be good: ask, and check again
    cert.ocsp_urls, cert.crl_urls
```

Java: `reader.checkTrust(signature, TrustOptions.ofPem(roots).ocspResponses(List.of(answer)))`. .NET:
`reader.CheckTrust(signature, new TrustOptions(roots) { OcspResponses = new[] { answer } })`. In Python,
`certificates`, `ocsp_responses`, `crls`, `time` and `allow_sha1` are arguments.

- **You choose whom to trust.** The library has no list of authorities. Each certificate that you give is
  trusted as it is, whatever its dates and limits, as RFC 5280 has it; give a root, an authority
  below it, or the signer's own certificate.
- **The chain** (RFC 5280, 6) is made of the certificates in the signature, in the document's security store
  and those that you give. Each must be signed by the next, in force, and allowed to do what it does:
  authorities issue certificates, with no more below them than they may have, signers sign, and time
  stamp authorities stamp.
- **The time** is the present, or the one you give, unless a time stamp shows that the signature is older. Its
  authority must lead to a certificate that you trust too. So a signature outlives its certificate, and the
  time stamp of one that was archived is checked as of the document time stamp after it. `timestamp_problem` says
  why one was not used.
- **Revocation** is read from the OCSP responses and lists in the signature (also Adobe's attribute for them),
  in the security store, and those that you give. Each must be signed by the issuer, or for OCSP by
  one that the issuer has given that task, and be recent enough for the time that counts. A certificate that was
  revoked before then is not trusted. **If nothing is at hand, `trusted` can still be true**, and
  `revocation` is `UNKNOWN`: if you need proof, ask for `GOOD`. For a time stamp authority it is only checked that
  it is not known to have been revoked.
- SHA-1 does not count, in certificates, answers and signatures, unless `allow_sha1` is set.

The library never opens a connection: you fetch what is missing. Limits: a chain has up to 10 certificates, and a
check stops after about 10 seconds of work, with a problem and no trust. Certificates with name constraints are
refused, except those that you trust, and policies are not looked at. Lists of changes (delta CRLs) and those
by others than the issuer are left out, and a certificate that was on hold counts as revoked. This is not a
validation by the letter of ETSI EN 319 102-1, nor a check against the EU's trusted lists.
The test certificates and cases are in `testdata/trust.txt` (`testdata/signing/make_trust.py`, with the
`cryptography` package).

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
source are copied once. Links between copied pages keep working, also those by name (a named
destination), which get the page itself; links to pages left out become null.

Bookmarks come along. Each `add_pages` call adds the source's bookmarks that
open one of its pages, pointing to the first copy of that page. Bookmarks above
them come too, so the tree keeps its shape. A bookmark whose own page was left
out opens its first child's page. Each bookmark's view becomes the top of its
page at the height it gave, or else the whole page. Pass `bookmarks=False`
(Java: `addPages(reader, indexes, false)`; .NET: `bookmarks: false`) to leave
them out.

Form fields stay fields. Each keeps the widgets it has on the pages that are copied; one that has none
there is left out. Names stay as they are, except for a field at the top of the form that is called as
a field of another reader's: two fields of one name would be one field with one value, so the later one
becomes `name_2`, `name_3` and so on, and `address.city` becomes `address_2.city`. Pages of one
reader keep one form however many calls add them, but a page that is added twice shares its fields.
The fonts that the fields use come along, and so does the order of calculations.

- A signed signature field only shows its picture, as a stamp annotation: the signature is of the source file and could not be
  valid in another. An empty one stays a field.
- When a group of radio buttons loses some of its buttons, one that was chosen may be among them: then
  none is chosen.
- XFA forms and the document's own scripts are not copied.

Pass `forms=False` (Java: `addPages(reader, indexes, true, false)`; .NET: `forms: false`) for pages whose
fields should only be shown.

Tags come along as well: the elements of a tagged source's structure tree that have content on the pages
that are copied, and those above them. An element that goes over several pages keeps what is on the copied
ones. If some are left out, it does not keep its title, its texts (`Alt`, `ActualText`, `E`) and attached
files, nor a table's summary and user properties: they can say what is on the pages that are left out. Elements without content, such as empty table cells, go with the content before them, or else after
them. The elements of each `add_pages` call come after those of the call before it, and pages that are
added in another order than the source's have their elements in that order.

- Types with a role, attribute classes and IDs that another source has for something else get a new name
  (`Heading_2`), and so do the IDs of a page that is added again. The headers of table cells follow their IDs.
- The result says that it is tagged, and has a language, if all of its pages come with tags and their sources
  say so. If they do not have one language, the elements at the top say theirs.
- A reference to an element that is left out becomes null. Content that says it is on no page of the file is
  left out. A tree of more than 1,000,000 nodes is not copied, nor are elements more than 200 levels deep.
- A merged file may still not meet PDF/UA: its metadata and title are yours to give.

Pass `tags=False` (Java: `addPages(reader, indexes, true, true, false)`; .NET: `tags: false`) to leave them out.
Named destinations are not copied.

Layers that the pages use keep their settings: whether each is hidden or locked, its place in the viewer's list with
the layers and labels above it, its radio groups, and whether it is printed. Layers that nothing on the pages uses are
left out. Layers of two sources stay two layers, also if they have one name.

## Encryption

```python
from pdflib import Document, Permission, PdfReader

doc = Document()
doc.add_page().draw_text("Confidential", 72, 700)
doc.encrypt(user_password="open me", owner_password="admin",
            permissions=Permission.PRINT | Permission.COPY)
doc.save("locked.pdf")

reader = PdfReader("locked.pdf", password="open me")   # or the owner password
print(reader.permissions)                              # Permission.PRINT|COPY
```

Java: `doc.encrypt("open me", "admin", Permission.PRINT | Permission.COPY)` and
`new PdfReader(path, "open me").getPermissions()`. .NET:
`doc.Encrypt("open me", "admin", Permission.Print | Permission.Copy)` and
`PdfReader.Open(path, "open me").Permissions`.

Reading works with the standard security handler, revisions 2 to 6: RC4 with
40 to 128-bit keys, AES-128 and AES-256. Either password opens a file; a wrong
one raises `PdfPasswordError` (`PdfPasswordException` in Java and .NET). Other
security handlers raise `PdfUnsupportedError`, except the public-key one (below).

Writing always uses AES-256 (revision 6), the only method ISO 32000-2 does not
deprecate. `encrypt` works on `Document`, `Assembler` and `PdfWriter`. Without
an owner password a random one is used, so nobody has owner access. Pages
copied from an encrypted file come out decrypted unless the `Assembler` is
encrypted too.

Permissions are advisory. The spec asks readers to respect them; nothing
enforces them. `reader.permissions` reports them so applications can choose to.
`Assembler` does not check them either: it copies pages from a file opened with
the user password even if that file forbids copying or assembly.

### Encryption for certificates

A document can also be encrypted for certificates instead of a password (the public-key
security handler, ISO 32000-2, 7.6.5): it opens with the private key of any of them, and
each can get its own permissions.

```python
from pdflib import CertificateKey, Document, Permission, PdfReader

doc = Document()
doc.add_page().draw_text("For Eve and Fay", 72, 700)
doc.encrypt_for(open("eve.pem").read(), Permission.PRINT)   # PEM, DER or CertificateInfo; or a list
doc.encrypt_for(open("fay.pem").read())                     # call again for other permissions
doc.save("for-them.pdf")

reader = PdfReader("for-them.pdf", CertificateKey(open("eve-key.pem").read(), open("eve.pem").read()))
print(reader.permissions)                                   # Permission.PRINT
```

Java: `doc.encryptFor(List.of(eve), Permission.PRINT)` and
`new PdfReader(data, CertificateKey.fromPem(key, cert))`. .NET:
`doc.EncryptFor(new object[] { eve }, Permission.Print)` and
`new PdfReader(data, CertificateKey.FromPem(key, cert))`; certificates are
`CertificateInfo` or DER there.

Writing uses SubFilter `adbe.pkcs7.s5` with AES-256 (V 5). The file key is the SHA-256 of a
random seed and of the recipients: one CMS EnvelopedData (RFC 5652) per set of permissions,
holding the seed and the permissions, its content encrypted with AES-256-CBC. How the
envelope's key gets to each recipient depends on the certificate:

- an RSA key: RSAES-PKCS1-v1_5, the key transport every reader knows, or RSAES-OAEP with
  SHA-256 if you ask for it (`encrypt_for(cert, oaep=True)`; Java:
  `encryptFor(certs, permissions, true)`; .NET: `EncryptFor(certs, oaep: true)`);
- an EC key on P-256, P-384 or P-521: ECDH with a one-time key (RFC 5753) and AES-256 key wrap
  (RFC 3394). Older readers may not know it.

`encrypt_for` works on
`Document` and `PdfWriter`, and replaces password encryption (and the other way round).

Reading takes `adbe.pkcs7.s3`, `s4` and `s5` with RC4 (40 to 128 bits), AES-128 and
AES-256, recipients in the encryption dictionary or in the crypt filter, identified by
issuer and serial number or by subject key identifier, with envelopes in AES-128, AES-192
or AES-256, and with RSAES-OAEP or ECDH in any of the usual digests. RSA decryption uses the platform's implementation in Java and .NET, and a
blinded, self-checked one in Python (and in .NET for OAEP with two digests or a label, which
its platform does not offer); a key that does not match any recipient raises
`PdfPasswordError` without saying more. Files edited after opening with a `CertificateKey`
stay encrypted for the same recipients. The tests check the envelopes with OpenSSL both
ways (`openssl cms -decrypt` opens pdflib's, pdflib opens `openssl cms -encrypt`'s) and
open files that pyHanko encrypted with RC4-40, AES-128 and AES-256
(`testdata/signing/make_pyhanko.py`); pyHanko also opens pdflib's.

Notes:
- Python has no AES in its standard library, so the Python package includes its
  own (FIPS-197, checked against the standard's test vectors). It runs at about
  1 MB a second, and opening or writing an AES-256 file takes about half a second,
  because the password hashing is deliberately slow. With the optional
  `cryptography` package installed (`pip install 'pdflib[fast]'`), the Python
  package uses its AES instead: the same bytes, hundreds of times faster
  (2 ms to open an AES-256 file). Java and .NET use their platforms' AES. The
  pure-Python AES is table-based and not constant-time, so it can leak key bits
  through cache timing to code running on the same machine. That rarely matters
  for files at rest; avoid it where an attacker shares the CPU, or install
  `cryptography`.
- Passwords for AES-256 are normalized as the spec says (SASLprep, without its checks for characters
  that are not allowed), so any Unicode form opens the file; the older methods take them in
  PDFDocEncoding. Not all programs do this, so a password is also tried as plain UTF-8 and Latin-1.
- A document in which only the attachments are encrypted opens without a password, but its
  attachments cannot be read then, nor can it be edited.
- Signature `Contents`, cross-reference streams and Identity crypt filters are
  left unencrypted, as the spec requires.

## Compression

```python
doc = Document(compress=True)                 # page content is FlateDecode-compressed
merge(readers, compress=True)                 # also split(..., compress=True), Assembler(compress=True)
writer = PdfWriter(compress=True)             # any stream without a filter
```

Java: `setCompress(true)` on `Document`, `Assembler` and `PdfWriter`, or
`Assembler.merge(readers, info, true)`. .NET: `Compress = true`, or
`Assembler.Merge(readers, compress: true)`.

When it writes the file, the writer compresses each stream that has no filter
yet, before encrypting it. It keeps a stream as it is if compressing would not
make it smaller, and it leaves XMP metadata uncompressed so that other tools
can find it. Your own objects are not changed. Compression is off by default.
Uncompressed files are byte-for-byte the same in Python, Java and .NET, but
each platform's zlib may compress differently. The decoded content is always
the same.

For the smallest files, add object streams (ISO 32000-1, 7.5.7):

```python
doc = Document(compress=True, object_streams=True)
merge(readers, compress=True, object_streams=True)   # also split, Assembler, PdfWriter
```

Java: `setObjectStreams(true)`. .NET: `ObjectStreams = true`.

Every object that is not a stream goes into an object stream, with up to 100
objects each, and the cross-reference table becomes a cross-reference stream
(7.5.8). Together with compression, this usually makes files a third smaller
or more. It needs PDF 1.5 or later. In an encrypted file, each object stream is
encrypted as a whole. The catalog stays outside object streams, because some
readers load it before they set up decryption.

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

MIT: see [LICENSE](LICENSE). The libraries need no other library at run time. They hold tables made
from Adobe's font metrics and Unicode's character data, whose terms are in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md); the wheel, the jar and the NuGet package carry
both files.
