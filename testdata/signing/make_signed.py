"""Writes openssl-signed.pdf: a document whose signature OpenSSL made, an
independent CMS implementation (its message has a signing time and S/MIME
capabilities, and lists the CA's certificate). The test suites check that
pdflib reads and verifies it. Needs pdflib (python/src) and the openssl
command. Run from this directory: python3 make_signed.py

With the argument "ec" it writes openssl-ec-signed.pdf instead: the same,
signed with ECDSA (P-256, SHA-384) by ec-signer.pem.

With "pss" it writes openssl-pss-signed.pdf: RSA-PSS with SHA-384, MGF1 with
SHA-256 and a salt of 20 bytes, by signer.pem. With "pss-only" it writes
openssl-pss-only-signed.pdf: RSA-PSS by pss-signer.pem, whose key is for
RSA-PSS with SHA-256 only (made by make_pss.sh).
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
    def _contents_size(self, timestamp=None):
        return ROOM

    def _cms(self, digest_value, signature=None, timestamp=None):
        return bytes(ROOM)


KIND = sys.argv[1] if len(sys.argv) > 1 else "rsa"
PSS = ["-keyopt", "rsa_padding_mode:pss"]
KEY, CERT, CA, MD, OPTIONS, OUT = {
    "rsa": ("signer-key.pem", "signer.pem", "ca.pem", "sha256", [], "openssl-signed.pdf"),
    "ec": ("ec-signer-key.pem", "ec-signer.pem", "ec-ca.pem", "sha384", [], "openssl-ec-signed.pdf"),
    "pss": ("signer-key.pem", "signer.pem", "ca.pem", "sha384",
            PSS + ["-keyopt", "rsa_mgf1_md:sha256", "-keyopt", "rsa_pss_saltlen:20"], "openssl-pss-signed.pdf"),
    "pss-only": ("pss-signer-key.pem", "pss-signer.pem", "ca.pem", "sha256", PSS, "openssl-pss-only-signed.pdf"),
}[KIND]

doc = Document()
doc.add_page().draw_text("Signed by OpenSSL", 72, 720)
editor = Editor(PdfReader(doc.to_bytes()))
signer = _Placeholder(Path(KEY).read_text(), Path(CERT).read_text())
editor.sign(signer, rect=(72, 600, 220, 40), reason="Test", time=datetime(2026, 12, 14, tzinfo=timezone.utc))
data = bytearray(editor.to_bytes())
a, b, c = (int(g) for g in re.search(rb"/ByteRange \[0 (\d+) (\d+) (\d+) *\]", data).groups())
with tempfile.TemporaryDirectory() as tmp:
    content = Path(tmp) / "content"
    content.write_bytes(data[:a] + data[b:b + c])
    subprocess.run(["openssl", "cms", "-sign", "-binary", "-outform", "DER", "-in", content, "-signer", CERT,
                    "-inkey", KEY, *OPTIONS, "-certfile", CA, "-md", MD, "-out", Path(tmp) / "cms"],
                   check=True)
    cms = (Path(tmp) / "cms").read_bytes().hex().upper().encode()
data[a + 1:a + 1 + len(cms)] = cms
Path(OUT).write_bytes(data)
