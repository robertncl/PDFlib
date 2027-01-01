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
(StandardEncoding and the built-in encodings of Symbol and ZapfDingbats) and writes
the tables that text extraction uses to turn character codes back into Unicode:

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

## Adobe Glyph List

`third_party/adobe-glyph-list/` contains the Adobe Glyph List and the list for ITC
Zapf Dingbats, unmodified, from <https://github.com/adobe-type-tools/agl-aglfn>.
`tools/gen_glyph_names.py` reads them and writes the text that each glyph name stands
for, with changes that the script lists, into generated source files:

- `python/src/pdflib/_glyph_list.py`
- `java/src/main/java/io/github/robertncl/pdflib/GlyphList.java`
- `dotnet/src/PdfLib/GlyphList.cs`

`tools/gen_encodings.py` reads the list for ITC Zapf Dingbats too, for that font's
encoding in the files it writes (see above). The lists are under the following license:

```
Copyright 2002-2019 Adobe (http://www.adobe.com/).

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

Redistributions of source code must retain the above copyright notice,
this list of conditions and the following disclaimer.

Redistributions in binary form must reproduce the above copyright
notice, this list of conditions and the following disclaimer in the
documentation and/or other materials provided with the distribution.

Neither the name of Adobe nor the names of its contributors may be
used to endorse or promote products derived from this software without
specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

## Adobe CMap resources and mapping resources for PDF

`third_party/adobe-cmaps/cmaps.tar.xz` contains files, unmodified, from
<https://github.com/adobe-type-tools/cmap-resources> (the CMaps of the character
collections Adobe-CNS1, Adobe-GB1, Adobe-Japan1, Adobe-Korea1 and Adobe-KR, without
those that only say what they say in another form) and from
<https://github.com/adobe-type-tools/mapping-resources-pdf> (the text of the characters
of these collections). `tools/gen_cjk.py` reads them and writes, with changes that the
script lists, one compressed file with the tables that text extraction needs for
Chinese, Japanese and Korean fonts, which is the same in all three packages:

- `python/src/pdflib/cjk.bin`
- `java/src/main/resources/io/github/robertncl/pdflib/cjk.bin`
- `dotnet/src/PdfLib/cjk.bin`

The script also writes checksums of the tables, for the tests, into
`testdata/cjk-tables.txt`. The files are under the following license (in some of them
the years are 1990-2019, 1990-2020 or 1990-2022):

```
Copyright 1990-2023 Adobe. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

Redistributions of source code must retain the above copyright notice,
this list of conditions and the following disclaimer.

Redistributions in binary form must reproduce the above copyright
notice, this list of conditions and the following disclaimer in the
documentation and/or other materials provided with the distribution.

Neither the name of Adobe nor the names of its contributors may be
used to endorse or promote products derived from this software without
specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

## Brotli dictionary

`third_party/brotli/dictionary.bin` is the dictionary that is part of the Brotli format
(RFC 7932, appendix A), unmodified, from <https://github.com/google/brotli>.
`tools/gen_brotli.py` adds the tables of the RFC to it and writes one compressed file, which
is the same in all three packages:

- `python/src/pdflib/brotli.bin`
- `java/src/main/resources/io/github/robertncl/pdflib/brotli.bin`
- `dotnet/src/PdfLib/brotli.bin`

The decoder is not Google's. The dictionary is under the following license:

```
Copyright (c) 2009, 2010, 2013-2016 by the Brotli Authors.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.  IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```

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
