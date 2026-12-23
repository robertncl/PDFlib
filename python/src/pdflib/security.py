"""The standard security handler: password-based encryption
(ISO 32000-1:2008, 7.6.3; ISO 32000-2:2020, 7.6.4).

Reading supports revisions 2-6: RC4 with 40 to 128-bit keys, AES-128 and
AES-256. Writing uses revision 6 (AES-256), the only one ISO 32000-2 does not
deprecate.

Passwords for revisions 2-4 are encoded as Latin-1 when possible and UTF-8
otherwise; for revisions 5 and 6 as UTF-8 (without SASLprep normalization).
Both are cut to the lengths the spec allows.
"""

from __future__ import annotations

import enum
import hashlib
import hmac
import os
from collections.abc import Sequence
from typing import TYPE_CHECKING, Callable

from ._aes import AES, cbc_decrypt, cbc_encrypt
from .errors import PdfPasswordError, PdfSyntaxError, PdfUnsupportedError
from .objects import (
    PdfArray,
    PdfBoolean,
    PdfDictionary,
    PdfInteger,
    PdfName,
    PdfObject,
    PdfStream,
    PdfString,
)

if TYPE_CHECKING:
    from .recipients import CertificateKey
    from .signatures import CertificateInfo

__all__ = ["Permission", "SecurityHandler"]


class Permission(enum.IntFlag):
    """What a user who opens a document with the user password may do (Table 22).

    Readers are expected, not forced, to respect these: the owner password, or
    any software that ignores them, gets full access.
    """

    PRINT = 1 << 2
    MODIFY = 1 << 3
    COPY = 1 << 4
    ANNOTATE = 1 << 5
    FILL_FORMS = 1 << 8
    EXTRACT_FOR_ACCESSIBILITY = 1 << 9
    ASSEMBLE = 1 << 10
    PRINT_HIGH_QUALITY = 1 << 11
    ALL = PRINT | MODIFY | COPY | ANNOTATE | FILL_FORMS | EXTRACT_FOR_ACCESSIBILITY | ASSEMBLE | PRINT_HIGH_QUALITY


# Bits 7-8 and 13-32 are set; bits 1-2 are clear (Table 22).
_P_FIXED = 0xFFFFF0C0

_PADDING = bytes.fromhex("28BF4E5E4E758A4164004E56FFFA01082E2E00B6D0683E802F0CA9FE6453697A")

RandomSource = Callable[[int], bytes]

#: Where random bytes come from when writing; tests replace it to get repeatable files.
random_bytes: RandomSource = os.urandom


def rc4(key: bytes, data: bytes) -> bytes:
    state = list(range(256))
    j = 0
    for i in range(256):
        j = (j + state[i] + key[i % len(key)]) & 255
        state[i], state[j] = state[j], state[i]
    out = bytearray(len(data))
    i = j = 0
    for n, byte in enumerate(data):
        i = (i + 1) & 255
        j = (j + state[i]) & 255
        state[i], state[j] = state[j], state[i]
        out[n] = byte ^ state[(state[i] + state[j]) & 255]
    return bytes(out)


def _aes_decrypt(key: bytes, data: bytes) -> bytes:
    """Decrypt a string or stream: a 16-byte IV, then CBC data with PKCS#7 padding.

    Lenient: data too short for an IV decrypts to nothing, a partial last
    block is dropped, and bad padding is left in place.
    """
    body = data[16 : 16 + (len(data) - 16) // 16 * 16]
    if not body:
        return b""
    plain = cbc_decrypt(key, data[:16], body)
    pad = plain[-1]
    if 1 <= pad <= 16 and plain[-pad:] == bytes([pad]) * pad:
        plain = plain[:-pad]
    return plain


def _aes_encrypt(key: bytes, data: bytes) -> bytes:
    iv = random_bytes(16)
    pad = 16 - len(data) % 16
    return iv + cbc_encrypt(key, iv, data + bytes([pad]) * pad)


def _password_bytes(password: str, revision: int) -> bytes:
    if revision >= 5:
        return password.encode("utf-8")[:127]
    try:
        return password.encode("latin-1")[:32]
    except UnicodeEncodeError:
        return password.encode("utf-8")[:32]


def _hash_r6(password: bytes, salt: bytes, user_key: bytes, revision: int) -> bytes:
    """Algorithm 2.B (ISO 32000-2), or plain SHA-256 for revision 5."""
    k = hashlib.sha256(password + salt + user_key).digest()
    if revision == 5:
        return k
    round_number = 0
    while True:
        k1 = (password + k + user_key) * 64
        e = cbc_encrypt(k[:16], k[16:32], k1)
        choice = int.from_bytes(e[:16], "big") % 3
        k = (hashlib.sha256, hashlib.sha384, hashlib.sha512)[choice](e).digest()
        round_number += 1
        if round_number >= 64 and e[-1] <= round_number - 32:
            return k[:32]


def _string_bytes(d: PdfDictionary, key: str, minimum: int) -> bytes:
    value = d.get(key)
    if not isinstance(value, PdfString) or len(value.value) < minimum:
        raise PdfSyntaxError(f"the encryption dictionary's {key} entry is missing or too short")
    return value.value


def _int(d: PdfDictionary, key: str, default: int | None = None) -> int:
    value = d.get(key)
    if isinstance(value, PdfInteger):
        return value.value
    if value is None and default is not None:
        return default
    raise PdfSyntaxError(f"the encryption dictionary's {key} entry is missing or not an integer")


class SecurityHandler:
    """The keys of one encrypted document, for decrypting or encrypting its objects."""

    def __init__(self, key: bytes, revision: int, string_method: str, stream_method: str,
                 crypt_filters: dict[str, str], permissions: int, encrypt_metadata: bool) -> None:
        self.key = key
        self.revision = revision
        self.string_method = string_method  # "None", "V2" (RC4), "AESV2" or "AESV3"
        self.stream_method = stream_method
        self.crypt_filters = crypt_filters
        self.permissions = permissions
        self.encrypt_metadata = encrypt_metadata
        #: The encryption dictionary, when this handler was made for writing.
        self.dictionary: PdfDictionary | None = None
        #: The first file identifier, when this handler was made for writing.
        self.file_id: bytes = b""

    # -- opening -----------------------------------------------------------

    @classmethod
    def open(cls, encrypt: PdfDictionary, file_id: bytes, password: "str | CertificateKey") -> "SecurityHandler":
        """Check ``password`` against the encryption dictionary and return the handler.

        Raises PdfPasswordError if the password is neither the user nor the owner password.
        ``password`` is a CertificateKey for a document encrypted for certificates.
        """
        handler_name = encrypt.get("Filter")
        if handler_name == PdfName("Adobe.PubSec"):
            return cls._open_public_key(encrypt, password)
        if not isinstance(password, str):
            raise PdfPasswordError("the document is encrypted with a password, not for a certificate")
        if handler_name != PdfName("Standard"):
            raise PdfUnsupportedError(f"security handler {handler_name!r} is not supported")
        version = _int(encrypt, "V", 0)
        revision = _int(encrypt, "R")
        p = _int(encrypt, "P") & 0xFFFFFFFF
        encrypt_metadata = encrypt.get("EncryptMetadata") != PdfBoolean(False)
        if version in (1, 2) and revision in (2, 3):
            length = _int(encrypt, "Length", 40) if version == 2 else 40
            if length % 8 or not 40 <= length <= 128:
                raise PdfSyntaxError(f"bad key length {length}")
            n = 5 if revision == 2 else length // 8
            methods = ("V2", "V2", {})
        elif version == 4 and revision == 4:
            methods = cls._crypt_filters(encrypt, ("V2", "AESV2"))
            # AES-128 needs a 16-byte key; for RC4 the Length entry gives it.
            n = 16 if "AESV2" in methods[2].values() else max(5, min(16, _int(encrypt, "Length", 128) // 8))
        elif version == 5 and revision in (5, 6):
            n = 32
            methods = cls._crypt_filters(encrypt, ("AESV3",))
        else:
            raise PdfUnsupportedError(f"standard security handler version {version} revision {revision} is not supported")

        string_method, stream_method, filters = methods
        if revision <= 4:
            o = _string_bytes(encrypt, "O", 32)[:32]
            u = _string_bytes(encrypt, "U", 32)[:32]
            pw = _password_bytes(password, revision)
            key = cls._owner_key(pw, o, u, p, file_id, revision, n, encrypt_metadata)
            owner = key is not None
            if key is None:
                key = cls._user_key(pw, o, u, p, file_id, revision, n, encrypt_metadata)
            if key is None:
                raise PdfPasswordError("the password does not open this document")
        else:
            o = _string_bytes(encrypt, "O", 48)[:48]
            u = _string_bytes(encrypt, "U", 48)[:48]
            pw = _password_bytes(password, revision)
            if hmac.compare_digest(_hash_r6(pw, o[32:40], u, revision), o[:32]):
                owner = True
                intermediate = _hash_r6(pw, o[40:48], u, revision)
                wrapped = _string_bytes(encrypt, "OE", 32)[:32]
            elif hmac.compare_digest(_hash_r6(pw, u[32:40], b"", revision), u[:32]):
                owner = False
                intermediate = _hash_r6(pw, u[40:48], b"", revision)
                wrapped = _string_bytes(encrypt, "UE", 32)[:32]
            else:
                raise PdfPasswordError("the password does not open this document")
            key = cbc_decrypt(intermediate, bytes(16), wrapped)
        permissions = int(Permission.ALL) if owner else p & int(Permission.ALL)
        return cls(key, revision, string_method, stream_method, filters, permissions, encrypt_metadata)

    @classmethod
    def _open_public_key(cls, encrypt: PdfDictionary, key: "str | CertificateKey") -> "SecurityHandler":
        """The public-key security handler (7.6.5): the file key comes from the seed in the
        envelope made for ``key``'s certificate."""
        from .recipients import CertificateKey

        if not isinstance(key, CertificateKey):
            raise PdfPasswordError("the document is encrypted for certificates: open it with a CertificateKey")
        sub_filter = encrypt.get("SubFilter")
        version = _int(encrypt, "V", 0)
        filter_dict: PdfDictionary = encrypt
        known = sub_filter in (PdfName("adbe.pkcs7.s3"), PdfName("adbe.pkcs7.s4"), PdfName("adbe.pkcs7.s5"))
        in_filters = "Recipients" not in encrypt and isinstance(encrypt.get("CF"), PdfDictionary)
        if known and version in (1, 2, 4, 5) and in_filters:
            string_method, stream_method, filters = cls._crypt_filters(encrypt, ("V2", "AESV2", "AESV3"))
            name = encrypt.get("StmF")
            cf = encrypt.get("CF")
            chosen = cf.get(name.value) if isinstance(cf, PdfDictionary) and isinstance(name, PdfName) else None
            if not isinstance(chosen, PdfDictionary):
                raise PdfSyntaxError("the crypt filter with the recipients is missing")
            filter_dict = chosen
            methods = {string_method, stream_method} - {"None"}
            if methods == {"AESV3"}:
                digest, n = hashlib.sha256, 32
            elif "AESV3" in methods:
                raise PdfUnsupportedError("AES-256 mixed with other crypt filters is not supported")
            else:
                digest = hashlib.sha1
                length = _int(filter_dict, "Length", _int(encrypt, "Length", 128 if version >= 4 else 40))
                n = 16 if "AESV2" in methods else max(5, min(16, length // 8 if length > 16 else length))
        elif known and version in (1, 2):  # the recipients are in the encryption dictionary
            length = _int(encrypt, "Length", 40) if version == 2 else 40
            if length % 8 or not 40 <= length <= 128:
                raise PdfSyntaxError(f"bad key length {length}")
            string_method, stream_method, filters, digest, n = "V2", "V2", {}, hashlib.sha1, length // 8
        else:
            raise PdfUnsupportedError(f"public-key security handler {sub_filter!r} version {version} is not supported")
        recipients = filter_dict.get("Recipients")
        if not isinstance(recipients, PdfArray) or not all(isinstance(r, PdfString) for r in recipients):
            raise PdfSyntaxError("the recipients of the public-key security handler are missing")
        items = [r.value for r in recipients if isinstance(r, PdfString)][:4096]
        seed = None
        for item in items:
            content = key.open_envelope(item)
            if content is not None and len(content) >= 24:
                seed, p = content[:20], int.from_bytes(content[20:24], "big")
                break
        if seed is None:
            raise PdfPasswordError("the document is not encrypted for this certificate")
        flag = filter_dict.get("EncryptMetadata", encrypt.get("EncryptMetadata"))
        encrypt_metadata = flag != PdfBoolean(False)
        file_key = digest(seed + b"".join(items) + (b"" if encrypt_metadata else b"\xff" * 4)).digest()[:n]
        return cls(file_key, 6 if n == 32 else 4, string_method, stream_method, filters, p & int(Permission.ALL),
                   encrypt_metadata)

    @staticmethod
    def _crypt_filters(encrypt: PdfDictionary, allowed: tuple[str, ...]) -> tuple[str, str, dict[str, str]]:
        filters: dict[str, str] = {"Identity": "None"}
        cf = encrypt.get("CF")
        if isinstance(cf, PdfDictionary):
            for name, value in cf.items():
                if name == "Identity" or not isinstance(value, PdfDictionary):
                    continue
                method = value.get("CFM")
                method = method.value if isinstance(method, PdfName) else "None"
                if method not in allowed + ("None",):
                    raise PdfUnsupportedError(f"crypt filter method {method} is not supported here")
                filters[name] = method

        def chosen(key: str) -> str:
            name = encrypt.get(key)
            name = name.value if isinstance(name, PdfName) else "Identity"
            if name not in filters:
                raise PdfSyntaxError(f"crypt filter {name} is not defined")
            return filters[name]

        return chosen("StrF"), chosen("StmF"), filters

    @staticmethod
    def _file_key(pw: bytes, o: bytes, p: int, file_id: bytes, revision: int, n: int, encrypt_metadata: bool) -> bytes:
        """Algorithm 2: the file key from a (user) password."""
        data = (pw + _PADDING)[:32] + o + p.to_bytes(4, "little") + file_id
        if revision >= 4 and not encrypt_metadata:
            data += b"\xff\xff\xff\xff"
        digest = hashlib.md5(data).digest()
        if revision >= 3:
            for _ in range(50):
                digest = hashlib.md5(digest[:n]).digest()
        return digest[:n]

    @staticmethod
    def _u_value(key: bytes, file_id: bytes, revision: int) -> bytes:
        """Algorithms 4 and 5: the U entry for a file key (only the first 16 bytes count for R3+)."""
        if revision == 2:
            return rc4(key, _PADDING)
        value = rc4(key, hashlib.md5(_PADDING + file_id).digest())
        for i in range(1, 20):
            value = rc4(bytes(b ^ i for b in key), value)
        return value

    @classmethod
    def _user_key(cls, pw, o, u, p, file_id, revision, n, encrypt_metadata) -> bytes | None:
        """Algorithm 6: the file key if ``pw`` is the user password."""
        key = cls._file_key(pw, o, p, file_id, revision, n, encrypt_metadata)
        computed = cls._u_value(key, file_id, revision)
        matches = hmac.compare_digest(computed, u) if revision == 2 else hmac.compare_digest(computed[:16], u[:16])
        return key if matches else None

    @classmethod
    def _owner_key(cls, pw, o, u, p, file_id, revision, n, encrypt_metadata) -> bytes | None:
        """Algorithm 7: the file key if ``pw`` is the owner password.

        For revision 3 or later the spec rehashes the whole MD5 digest 50 times;
        some writers (PDFBox, for one) rehash only its first n bytes, which
        differs for keys shorter than 128 bits. Both are tried.
        """
        for whole in (True, False) if revision >= 3 and n < 16 else (True,):
            digest = hashlib.md5((pw + _PADDING)[:32]).digest()
            if revision >= 3:
                for _ in range(50):
                    digest = hashlib.md5(digest if whole else digest[:n]).digest()
            rc4_key = digest[:n]
            if revision == 2:
                user_pw = rc4(rc4_key, o)
            else:
                user_pw = o
                for i in range(19, -1, -1):
                    user_pw = rc4(bytes(b ^ i for b in rc4_key), user_pw)
            key = cls._user_key(user_pw, o, u, p, file_id, revision, n, encrypt_metadata)
            if key is not None:
                return key
        return None

    # -- creating ----------------------------------------------------------

    @classmethod
    def create(cls, user_password: str = "", owner_password: str | None = None,
               permissions: int = Permission.ALL) -> "SecurityHandler":
        """Make keys for a new document: revision 6, AES-256.

        Without an owner password, a random one is used, so nobody can open
        the document as its owner.
        """
        owner_pw = random_bytes(32) if owner_password is None else _password_bytes(owner_password, 6)
        user_pw = _password_bytes(user_password, 6)
        key = random_bytes(32)
        u_salts = random_bytes(16)
        u = _hash_r6(user_pw, u_salts[:8], b"", 6) + u_salts
        ue = cbc_encrypt(_hash_r6(user_pw, u_salts[8:], b"", 6), bytes(16), key)
        o_salts = random_bytes(16)
        o = _hash_r6(owner_pw, o_salts[:8], u, 6) + o_salts
        oe = cbc_encrypt(_hash_r6(owner_pw, o_salts[8:], u, 6), bytes(16), key)
        p = (_P_FIXED | (int(permissions) & int(Permission.ALL))) & 0xFFFFFFFF
        perms = AES(key).encrypt_block(p.to_bytes(4, "little") + b"\xff\xff\xff\xffTadb" + random_bytes(4))
        handler = cls(key, 6, "AESV3", "AESV3", {"StdCF": "AESV3", "Identity": "None"},
                      int(Permission.ALL), True)
        handler.dictionary = PdfDictionary({
            "Filter": PdfName("Standard"),
            "V": 5,
            "R": 6,
            "Length": 256,
            "CF": {"StdCF": {"CFM": PdfName("AESV3"), "AuthEvent": PdfName("DocOpen"), "Length": 32}},
            "StmF": PdfName("StdCF"),
            "StrF": PdfName("StdCF"),
            "O": PdfString(o, hex=True),
            "U": PdfString(u, hex=True),
            "OE": PdfString(oe, hex=True),
            "UE": PdfString(ue, hex=True),
            "Perms": PdfString(perms, hex=True),
            "P": p - (1 << 32) if p >= 1 << 31 else p,
        })
        handler.file_id = random_bytes(16)
        return handler

    @classmethod
    def create_for(cls, groups: Sequence[tuple[Sequence[CertificateInfo], int, bool]]) -> "SecurityHandler":
        """Make keys for a new document encrypted for certificates (7.6.5): AES-256,
        SubFilter adbe.pkcs7.s5. Each group of certificates gets its permissions,
        and RSA keys RSAES-OAEP if it says so."""
        from .recipients import envelope

        seed = random_bytes(20)
        recipients = []
        for certificates, permissions, oaep in groups:
            p = (_P_FIXED | (int(permissions) & int(Permission.ALL))) & 0xFFFFFFFF
            recipients.append(envelope(certificates, seed + p.to_bytes(4, "big"), oaep))
        key = hashlib.sha256(seed + b"".join(recipients)).digest()
        handler = cls(key, 6, "AESV3", "AESV3", {"DefaultCryptFilter": "AESV3", "Identity": "None"},
                      int(Permission.ALL), True)
        handler.dictionary = PdfDictionary({
            "Filter": PdfName("Adobe.PubSec"),
            "SubFilter": PdfName("adbe.pkcs7.s5"),
            "V": 5,
            "Length": 256,
            "CF": {"DefaultCryptFilter": {
                "CFM": PdfName("AESV3"), "AuthEvent": PdfName("DocOpen"), "Length": 32,
                "Recipients": PdfArray([PdfString(r, hex=True) for r in recipients]),
            }},
            "StmF": PdfName("DefaultCryptFilter"),
            "StrF": PdfName("DefaultCryptFilter"),
        })
        handler.file_id = random_bytes(16)
        return handler

    # -- strings and streams -----------------------------------------------

    def _object_key(self, method: str, number: int, generation: int) -> bytes:
        """Algorithm 1: the key for one object's strings and streams."""
        if method == "AESV3":
            return self.key
        data = self.key + number.to_bytes(4, "little")[:3] + generation.to_bytes(4, "little")[:2]
        if method == "AESV2":
            data += b"sAlT"
        return hashlib.md5(data).digest()[: min(len(self.key) + 5, 16)]

    def _crypt(self, method: str, data: bytes, number: int, generation: int, encrypt: bool) -> bytes:
        if method == "None":
            return data
        key = self._object_key(method, number, generation)
        if method == "V2":
            return rc4(key, data)
        return _aes_encrypt(key, data) if encrypt else _aes_decrypt(key, data)

    def decrypt_object(self, obj: PdfObject, number: int, generation: int) -> PdfObject:
        """Return ``obj`` (an indirect object as read) with its strings and stream data decrypted."""
        return self._transform(obj, number, generation, encrypt=False)

    def encrypt_object(self, obj: PdfObject, number: int, generation: int = 0) -> PdfObject:
        """Return a copy of ``obj`` with its strings and stream data encrypted, for writing."""
        return self._transform(obj, number, generation, encrypt=True)

    def _transform(self, obj: PdfObject, number: int, generation: int, encrypt: bool) -> PdfObject:
        def strings(item: PdfObject) -> PdfObject:
            if isinstance(item, PdfString):
                return PdfString(self._crypt(self.string_method, item.value, number, generation, encrypt), item.hex)
            if isinstance(item, PdfDictionary):
                # A signature's Contents is not encrypted (it is signed as it stands in the file).
                signature = "ByteRange" in item
                return PdfDictionary({key: value if signature and key == "Contents" else strings(value)
                                      for key, value in item.items()})
            if isinstance(item, PdfArray):
                return PdfArray([strings(x) for x in item])
            return item

        if isinstance(obj, PdfStream):
            d = obj.dictionary
            dictionary = strings(d)
            assert isinstance(dictionary, PdfDictionary)
            kind = d.get("Type")
            if kind == PdfName("XRef") or (kind == PdfName("Metadata") and not self.encrypt_metadata):
                return PdfStream(obj.data, dictionary)
            method = self.stream_method
            stream_filter = d.get("Filter")
            first = stream_filter[0] if isinstance(stream_filter, PdfArray) and len(stream_filter) else stream_filter
            if first == PdfName("Crypt"):  # the stream names its own crypt filter (7.4.10)
                parms = d.get("DecodeParms")
                if isinstance(parms, PdfArray):
                    parms = parms[0] if len(parms) else None
                name = parms.get("Name") if isinstance(parms, PdfDictionary) else None
                name = name.value if isinstance(name, PdfName) else "Identity"
                if name not in self.crypt_filters:
                    raise PdfSyntaxError(f"crypt filter {name} is not defined")
                method = self.crypt_filters[name]
            return PdfStream(self._crypt(method, obj.data, number, generation, encrypt), dictionary)
        return strings(obj)
