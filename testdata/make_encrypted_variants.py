"""Writes small encrypted files as some programs make them, but none of those that make the other test files:

- saslprep.pdf: revision 6, with a password that SASLprep changes, and encrypted as what it becomes.
- indirect-entries.pdf: revision 6, with all entries of the encryption dictionary in objects of their own.
- attachments-only.pdf: revision 6, with nothing encrypted but two attachments: one names its crypt filter, the
  other one has that of EFF.
- rc4-short-key.pdf: version 4 with RC4 and a key of 40 bits, which Adobe's programs fill up with zeros.
- pdfdoc-password.pdf: revision 3, with a password that is not the same in Latin-1 as in PDFDocEncoding.

The encryption is written here from ISO 32000, on top of hashlib and the ``cryptography`` package, and shares nothing
with the library. Run from this directory: python3 make_encrypted_variants.py
The keys are fixed, so each run gives the same files.
"""

import hashlib
import os

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

HERE = os.path.dirname(os.path.abspath(__file__))
KEY = bytes(range(32))
IV = bytes(range(100, 116))
FILE_ID = bytes(range(16))
PADDING = bytes.fromhex("28BF4E5E4E758A4164004E56FFFA01082E2E00B6D0683E802F0CA9FE6453697A")


def cbc(key, iv, data):
    encryptor = Cipher(algorithms.AES(key), modes.CBC(iv)).encryptor()
    return encryptor.update(data) + encryptor.finalize()


def rc4(key, data):
    state, j, out = list(range(256)), 0, bytearray()
    for i in range(256):
        j = (j + state[i] + key[i % len(key)]) % 256
        state[i], state[j] = state[j], state[i]
    i = j = 0
    for byte in data:
        i = (i + 1) % 256
        j = (j + state[i]) % 256
        state[i], state[j] = state[j], state[i]
        out.append(byte ^ state[(state[i] + state[j]) % 256])
    return bytes(out)


def hash_2b(password, salt, more=b""):
    k = hashlib.sha256(password + salt + more).digest()
    i = 0
    while True:
        e = cbc(k[:16], k[16:32], (password + k + more) * 64)
        k = getattr(hashlib, ("sha256", "sha384", "sha512")[sum(e[:16]) % 3])(e).digest()
        i += 1
        if i >= 64 and e[-1] <= i - 32:
            return k[:32]


def aes_256(user, owner):
    """The entries of revision 6 for the passwords, and what encrypts data."""
    u = hash_2b(user, b"usersalt") + b"usersalt" + b"userkeys"
    o = hash_2b(owner, b"ownrsalt", u) + b"ownrsalt" + b"ownrkeys"
    entries = {
        "V": "5", "R": "6", "Length": "256", "P": "-4", "U": hexed(u), "O": hexed(o),
        "UE": hexed(cbc(hash_2b(user, b"userkeys"), bytes(16), KEY)),
        "OE": hexed(cbc(hash_2b(owner, b"ownrkeys", u), bytes(16), KEY)),
        "Perms": hexed(Cipher(algorithms.AES(KEY), modes.ECB()).encryptor().update(
            b"\xfc\xff\xff\xff\xff\xff\xff\xffTadbabcd")),
    }

    def encrypt(number, data):
        pad = 16 - len(data) % 16
        return IV + cbc(KEY, IV, data + bytes([pad]) * pad)

    return entries, encrypt


def rc4_40_or_128(user, owner, size, version, metadata=True):
    """The entries of revisions 3 and 4 with RC4, and what encrypts data."""
    owner_key = (owner + PADDING)[:32]
    for _ in range(51):
        owner_key = hashlib.md5(owner_key).digest()
    o = (user + PADDING)[:32]
    for i in range(20):
        o = rc4(bytes(b ^ i for b in owner_key[:size]), o)
    data = (user + PADDING)[:32] + o + b"\xfc\xff\xff\xff" + FILE_ID + (b"" if metadata else b"\xff" * 4)
    key = hashlib.md5(data).digest()
    for _ in range(50):
        key = hashlib.md5(key[:size]).digest()
    key = key[:size]
    u = hashlib.md5(PADDING + FILE_ID).digest()
    for i in range(20):
        u = rc4(bytes(b ^ i for b in key), u)
    entries = {"V": str(version), "R": "3" if version == 2 else "4", "Length": str(size * 8), "P": "-4",
               "O": hexed(o), "U": hexed(u + bytes(16))}
    if version == 4:
        key = key.ljust(16, b"\0")

    def encrypt(number, data):
        object_key = hashlib.md5(key + number.to_bytes(3, "little") + bytes(2)).digest()
        return rc4(object_key[:min(16, len(key) + 5)], data)

    return entries, encrypt


def hexed(data):
    return f"<{data.hex().upper()}>"


def write(name, entries, encrypt, attachments=None, indirect=False):
    """A page that says "Secret", with ``attachments``: entries, data, and whether the data is encrypted."""
    text = b"BT /F 12 Tf 20 20 Td (Secret) Tj ET"
    same = attachments is not None
    objects = {
        1: b"<</Type/Catalog/Pages 2 0 R" + (b"/Names<</EmbeddedFiles<</Names[%s]>>>>" % b"".join(
            b"(%d)<</Type/Filespec/F(%d.txt)/EF<</F %d 0 R>>>>" % (i, i, 20 + i)
            for i in range(len(attachments))) if same else b"") + b">>",
        2: b"<</Type/Pages/Kids[3 0 R]/Count 1>>",
        3: b"<</Type/Page/Parent 2 0 R/MediaBox[0 0 100 50]/Contents 4 0 R/Resources<</Font<</F 5 0 R>>>>>>",
        5: b"<</Type/Font/Subtype/Type1/BaseFont/Helvetica>>",
        6: b"<</Title %s>>" % (b"(Secret title)" if same else hexed(encrypt(6, b"Secret title")).encode()),
    }
    streams = {4: (b"", text if same else encrypt(4, text))}
    for i, (more, data, encrypted) in enumerate(attachments or []):
        streams[20 + i] = (b"/Type/EmbeddedFile" + more, encrypt(20 + i, data) if encrypted else data)
    for number, (more, data) in streams.items():
        objects[number] = b"<<%s/Length %d>>stream\n%s\nendstream" % (more, len(data), data)
    entries = {"Filter": "/Standard", **entries}
    if indirect:
        objects[28], objects[29] = b"/AESV3", b"<</CFM 28 0 R/AuthEvent/DocOpen/Length 32>>"
        for number, value in enumerate(entries.values(), 30):
            objects[number] = value.encode()
        entries = {key: f"{number} 0 R" for number, key in enumerate(entries, 30)}
    objects[7] = "<<{}>>".format("".join(f"/{key} {value}" for key, value in entries.items())).encode()

    out, offsets = bytearray(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n"), {}
    for number, body in sorted(objects.items()):
        offsets[number] = len(out)
        out += b"%d 0 obj\n%s\nendobj\n" % (number, body)
    start, size = len(out), max(objects) + 1
    out += b"xref\n0 %d\n0000000000 65535 f \n" % size
    for number in range(1, size):
        out += b"%010d 00000 n \n" % offsets[number] if number in offsets else b"0000000000 65535 f \n"
    out += b"trailer\n<</Size %d/Root 1 0 R/Info 6 0 R/Encrypt 7 0 R/ID[%s%s]>>\nstartxref\n%d\n%%%%EOF\n" % (
        size, hexed(FILE_ID).encode(), hexed(FILE_ID).encode(), start)
    with open(os.path.join(HERE, "encrypted", name), "wb") as f:
        f.write(out)


def main():
    os.makedirs(os.path.join(HERE, "encrypted"), exist_ok=True)
    aes = {"CF": "<</StdCF<</CFM/AESV3/AuthEvent/DocOpen/Length 32>>>>", "StmF": "/StdCF", "StrF": "/StdCF"}
    # The password is "\u2168 \u00aa\u00a0b\u00adc": a Roman nine, a feminine ordinal, two kinds of space, a soft hyphen.
    entries, encrypt = aes_256(b"IX a bc", b"owner")
    write("saslprep.pdf", {**entries, **aes}, encrypt)

    entries, encrypt = aes_256(b"", b"owner")
    write("indirect-entries.pdf", {**entries, **aes, "CF": "<</StdCF 29 0 R>>"}, encrypt, indirect=True)

    entries, encrypt = aes_256(b"user", b"owner")
    write("attachments-only.pdf", {**entries, **aes, "StmF": "/Identity", "StrF": "/Identity", "EFF": "/StdCF"}, encrypt,
          [(b"/Filter/Crypt/DecodeParms<</Name/StdCF>>", b"its own filter", True), (b"", b"the filter of EFF", True),
           (b"/Filter[/Crypt]", b"not encrypted", False)])

    entries, encrypt = rc4_40_or_128(b"", b"owner", 5, 4, metadata=False)
    write("rc4-short-key.pdf", {**entries, "EncryptMetadata": "false", "CF": "<</StdCF<</CFM/V2/AuthEvent/DocOpen/Length 5>>>>",
                                "StmF": "/StdCF", "StrF": "/StdCF"}, encrypt)

    entries, encrypt = rc4_40_or_128(b"\xa05 \x8dx\x8e", b"owner", 16, 2)  # \u20ac5 \u201cx\u201d
    write("pdfdoc-password.pdf", entries, encrypt)


if __name__ == "__main__":
    main()
