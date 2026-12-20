"""Writes pyhanko-*.pdf: one-page documents encrypted for recipient-a.pem by pyHanko
(https://github.com/MatthiasValvekens/pyHanko, MIT), which the tests open to check that
pdflib reads documents encrypted for certificates by another implementation:
RC4 40-bit (V1), AES-128 (V4) and AES-256 (V5), each allowing printing and filling in
forms. Needs pyhanko: python make_pyhanko.py, from this directory. Each run makes new
keys, so the files change; the tests only read them."""

import io

from pyhanko.keys import load_cert_from_pemder
from pyhanko.pdf_utils import generic
from pyhanko.pdf_utils.crypt import PubKeySecurityHandler
from pyhanko.pdf_utils.crypt.api import SecurityHandlerVersion
from pyhanko.pdf_utils.crypt.permissions import PubKeyPermissions
from pyhanko.pdf_utils.writer import PdfFileWriter

N = generic.NameObject


def write(name: str, version: SecurityHandlerVersion, key_bytes: int) -> None:
    w = PdfFileWriter()
    content = w.add_object(generic.StreamObject(stream_data=b"BT /F1 12 Tf 72 700 Td (Made by pyHanko) Tj ET"))
    font = generic.DictionaryObject({N("/Type"): N("/Font"), N("/Subtype"): N("/Type1"),
                                     N("/BaseFont"): N("/Helvetica")})
    w.insert_page(generic.DictionaryObject({
        N("/Type"): N("/Page"),
        N("/MediaBox"): generic.ArrayObject([generic.NumberObject(v) for v in (0, 0, 612, 792)]),
        N("/Resources"): generic.DictionaryObject({N("/Font"): generic.DictionaryObject({N("/F1"): font})}),
        N("/Contents"): content,
    }))
    handler = PubKeySecurityHandler.build_from_certs(
        [load_cert_from_pemder("recipient-a.pem")], keylen_bytes=key_bytes, version=version,
        perms=PubKeyPermissions.ALLOW_PRINTING | PubKeyPermissions.ALLOW_FORM_FILLING)
    w.security_handler = handler
    w._encrypt = w.add_object(handler.as_pdf_object())
    out = io.BytesIO()
    w.write(out)
    with open(name, "wb") as f:
        f.write(out.getvalue())


write("pyhanko-rc4-40.pdf", SecurityHandlerVersion.RC4_40, 5)
write("pyhanko-rc4-or-aes128.pdf", SecurityHandlerVersion.RC4_OR_AES128, 16)
write("pyhanko-aes256.pdf", SecurityHandlerVersion.AES256, 32)
