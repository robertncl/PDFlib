"""Writes openssl-signed.pdf: a document whose signature OpenSSL made, an
independent CMS implementation (its message has a signing time and S/MIME
capabilities, and lists the CA's certificate). The test suites check that
pdflib reads and verifies it. Needs pdflib (python/src) and the openssl
command. Run from this directory: python3 make_signed.py
"""

import re
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "python" / "src"))

from pdflib import Document, Editor, PdfReader, Signer  # noqa: E402

ROOM = 8000  # bytes kept for the CMS message


class _Placeholder(Signer):
    def _contents_size(self):
        return ROOM

    def _cms(self, digest_value, signature=None):
        return bytes(ROOM)


doc = Document()
doc.add_page().draw_text("Signed by OpenSSL", 72, 720)
editor = Editor(PdfReader(doc.to_bytes()))
signer = _Placeholder(Path("signer-key.pem").read_text(), Path("signer.pem").read_text())
editor.sign(signer, rect=(72, 600, 220, 40), reason="Test", time=datetime(2026, 12, 14, tzinfo=timezone.utc))
data = bytearray(editor.to_bytes())
a, b, c = (int(g) for g in re.search(rb"/ByteRange \[0 (\d+) (\d+) (\d+) *\]", data).groups())
with tempfile.TemporaryDirectory() as tmp:
    content = Path(tmp) / "content"
    content.write_bytes(data[:a] + data[b:b + c])
    subprocess.run(["openssl", "cms", "-sign", "-binary", "-outform", "DER", "-in", content, "-signer", "signer.pem",
                    "-inkey", "signer-key.pem", "-certfile", "ca.pem", "-md", "sha256", "-out", Path(tmp) / "cms"],
                   check=True)
    cms = (Path(tmp) / "cms").read_bytes().hex().upper().encode()
data[a + 1:a + 1 + len(cms)] = cms
Path("openssl-signed.pdf").write_bytes(data)
