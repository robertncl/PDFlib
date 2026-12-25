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

Each generated file says that it was derived from the AFM files. Adobe's terms are:

> This file and the 14 PostScript(R) AFM files it accompanies may be used, copied,
> and distributed for any purpose and without charge, with or without modification,
> provided that all copyright notices are retained; that the AFM files are not
> distributed without this file; that all modifications to this file or any of the
> AFM files are prominently noted in the modified file(s); and that this paragraph
> is not modified. Adobe Systems has no responsibility or obligation to support the
> use of the AFM files.

The copyright notices in the AFM files are:

- Courier, Courier-Oblique: Copyright (c) 1989, 1990, 1991, 1992, 1993, 1997 Adobe
  Systems Incorporated. All Rights Reserved.
- Courier-Bold, Courier-BoldOblique: Copyright (c) 1989, 1990, 1991, 1993, 1997 Adobe
  Systems Incorporated. All Rights Reserved.
- Helvetica, Helvetica-Bold, Helvetica-Oblique, Helvetica-BoldOblique: Copyright (c)
  1985, 1987, 1989, 1990, 1997 Adobe Systems Incorporated. All Rights Reserved.
  Helvetica is a trademark of Linotype-Hell AG and/or its subsidiaries.
- Times-Roman, Times-Bold, Times-Italic, Times-BoldItalic: Copyright (c) 1985, 1987,
  1989, 1990, 1993, 1997 Adobe Systems Incorporated. All Rights Reserved. Times is a
  trademark of Linotype-Hell AG and/or its subsidiaries.
- Symbol: Copyright (c) 1985, 1987, 1989, 1990, 1997 Adobe Systems Incorporated. All
  rights reserved.
- ZapfDingbats: Copyright (c) 1985, 1987, 1988, 1989, 1997 Adobe Systems Incorporated.
  All Rights Reserved. ITC Zapf Dingbats is a registered trademark of International
  Typeface Corporation.

## Unicode Character Database

`tools/gen_unicode.py` reads files of the Unicode Character Database 16.0.0,
which are not in this repository, and writes the character properties that
right-to-left text, shaping and syllables need into generated source files:

- `python/src/pdflib/_unicode_tables.py`
- `java/src/main/java/io/github/robertncl/pdflib/UnicodeTables.java`
- `dotnet/src/PdfLib/UnicodeTables.cs`

`testdata/bidi.txt`, used only by the test suites, is a selection of the cases in
its `BidiCharacterTest.txt`. These files are under the following license:

```
UNICODE LICENSE V3

COPYRIGHT AND PERMISSION NOTICE

Copyright © 1991-2026 Unicode, Inc.

NOTICE TO USER: Carefully read the following legal agreement. BY
DOWNLOADING, INSTALLING, COPYING OR OTHERWISE USING DATA FILES, AND/OR
SOFTWARE, YOU UNEQUIVOCALLY ACCEPT, AND AGREE TO BE BOUND BY, ALL OF THE
TERMS AND CONDITIONS OF THIS AGREEMENT. IF YOU DO NOT AGREE, DO NOT
DOWNLOAD, INSTALL, COPY, DISTRIBUTE OR USE THE DATA FILES OR SOFTWARE.

Permission is hereby granted, free of charge, to any person obtaining a
copy of data files and any associated documentation (the "Data Files") or
software and any associated documentation (the "Software") to deal in the
Data Files or Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, and/or sell
copies of the Data Files or Software, and to permit persons to whom the
Data Files or Software are furnished to do so, provided that either (a)
this copyright and permission notice appear with all copies of the Data
Files or Software, or (b) this copyright and permission notice appear in
associated Documentation.

THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY
KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF
THIRD PARTY RIGHTS.

IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS INCLUDED IN THIS NOTICE
BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL INDIRECT OR CONSEQUENTIAL DAMAGES,
OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS,
WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION,
ARISING OUT OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THE DATA
FILES OR SOFTWARE.

Except as contained in this notice, the name of a copyright holder shall
not be used in advertising or otherwise to promote the sale, use or other
dealings in these Data Files or Software without prior written
authorization of the copyright holder.
```

## Other

No other third-party code or data is included in the libraries. pypdf, PDFBox and
PdfPig are used only by the test suites and are not distributed with this project.
