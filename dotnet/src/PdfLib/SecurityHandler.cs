using System.Numerics;
using System.Security.Cryptography;
using System.Text;

namespace PdfLib;

/// <summary>
/// What a user who opens a document with the user password may do (ISO 32000-1, Table 22).
/// Readers are expected, not forced, to respect these: the owner password, or any software that
/// ignores them, gets full access.
/// </summary>
[Flags]
public enum Permission
{
    /// <summary>No permissions.</summary>
    None = 0,

    /// <summary>Print the document.</summary>
    Print = 1 << 2,

    /// <summary>Change the document other than by the operations below.</summary>
    Modify = 1 << 3,

    /// <summary>Copy or extract text and graphics.</summary>
    Copy = 1 << 4,

    /// <summary>Add or change annotations, and fill in forms.</summary>
    Annotate = 1 << 5,

    /// <summary>Fill in existing form fields.</summary>
    FillForms = 1 << 8,

    /// <summary>Extract text and graphics for accessibility.</summary>
    ExtractForAccessibility = 1 << 9,

    /// <summary>Insert, rotate or delete pages and change bookmarks.</summary>
    Assemble = 1 << 10,

    /// <summary>Print at full quality.</summary>
    PrintHighQuality = 1 << 11,

    /// <summary>Everything.</summary>
    All = Print | Modify | Copy | Annotate | FillForms | ExtractForAccessibility | Assemble | PrintHighQuality,
}

/// <summary>
/// The standard security handler: password-based encryption (ISO 32000-1:2008, 7.6.3;
/// ISO 32000-2:2020, 7.6.4). Reading supports revisions 2-6: RC4 with 40 to 128-bit keys,
/// AES-128 and AES-256. Writing uses revision 6 (AES-256), the only one ISO 32000-2 does not
/// deprecate. Passwords for revisions 2-4 are encoded as PDFDocEncoding; for revisions 5 and 6 they
/// are normalized as SASLprep (RFC 4013) does, and encoded as UTF-8. Programs differ in this, so a
/// document is also opened by a password that fits when it is encoded as Latin-1, or as UTF-8 just as
/// it is given. Passwords are cut to the lengths the spec allows.
/// </summary>
internal sealed class SecurityHandler
{
    // Bits 7-8 and 13-32 are set; bits 1-2 are clear (Table 22).
    private const uint PFixed = 0xFFFFF0C0;

    private static readonly byte[] Padding = Convert.FromHexString("28BF4E5E4E758A4164004E56FFFA01082E2E00B6D0683E802F0CA9FE6453697A");

    /// <summary>Where random bytes come from when writing; tests replace it to get repeatable files.</summary>
    internal static Func<int, byte[]> RandomBytes = RandomNumberGenerator.GetBytes;

    private SecurityHandler(byte[]? key, int revision, string stringMethod, string streamMethod,
        Dictionary<string, string> cryptFilters, Permission permissions, bool encryptMetadata)
    {
        Key = key;
        Revision = revision;
        StringMethod = stringMethod;
        StreamMethod = streamMethod;
        AttachmentMethod = streamMethod;
        CryptFilters = cryptFilters;
        Permissions = permissions;
        EncryptMetadata = encryptMetadata;
    }

    /// <summary>The file key; null if only attachments are encrypted, and there was no password.</summary>
    internal byte[]? Key { get; }

    private string AttachmentMethod { get; set; }

    internal int Revision { get; }

    internal string StringMethod { get; } // "None", "V2" (RC4), "AESV2" or "AESV3"

    internal string StreamMethod { get; }

    internal Dictionary<string, string> CryptFilters { get; }

    internal Permission Permissions { get; }

    internal bool EncryptMetadata { get; }

    /// <summary>The encryption dictionary, when this handler was made for writing.</summary>
    internal PdfDictionary? Dictionary { get; private set; }

    /// <summary>The first file identifier, when this handler was made for writing.</summary>
    internal byte[] FileId { get; private set; } = Array.Empty<byte>();

    // -- primitives ------------------------------------------------------------

    internal static byte[] Concat(params byte[][] parts)
    {
        var output = new byte[parts.Sum(p => p.Length)];
        int pos = 0;
        foreach (byte[] part in parts)
        {
            part.CopyTo(output, pos);
            pos += part.Length;
        }
        return output;
    }

    internal static byte[] Rc4(byte[] key, byte[] data)
    {
        var state = new int[256];
        for (int i = 0; i < 256; i++)
        {
            state[i] = i;
        }
        int j = 0;
        for (int i = 0; i < 256; i++)
        {
            j = (j + state[i] + key[i % key.Length]) & 255;
            (state[i], state[j]) = (state[j], state[i]);
        }
        var output = new byte[data.Length];
        int x = 0;
        j = 0;
        for (int n = 0; n < data.Length; n++)
        {
            x = (x + 1) & 255;
            j = (j + state[x]) & 255;
            (state[x], state[j]) = (state[j], state[x]);
            output[n] = (byte)(data[n] ^ state[(state[x] + state[j]) & 255]);
        }
        return output;
    }

    private static Aes NewAes(byte[] key)
    {
        var aes = Aes.Create();
        aes.Key = key;
        return aes;
    }

    internal static byte[] CbcEncrypt(byte[] key, byte[] iv, byte[] data)
    {
        using Aes aes = NewAes(key);
        return aes.EncryptCbc(data, iv, PaddingMode.None);
    }

    internal static byte[] CbcDecrypt(byte[] key, byte[] iv, byte[] data)
    {
        using Aes aes = NewAes(key);
        return aes.DecryptCbc(data, iv, PaddingMode.None);
    }

    /// <summary>
    /// Decrypts a string or stream: a 16-byte IV, then CBC data with PKCS#7 padding. Lenient: data
    /// too short for an IV decrypts to nothing, a partial last block is dropped, and bad padding
    /// is left in place.
    /// </summary>
    private static byte[] AesDecrypt(byte[] key, byte[] data)
    {
        int bodyLength = data.Length < 16 ? 0 : (data.Length - 16) / 16 * 16;
        if (bodyLength == 0)
        {
            return Array.Empty<byte>();
        }
        byte[] plain = CbcDecrypt(key, data[..16], data[16..(16 + bodyLength)]);
        int pad = plain[^1];
        if (pad is >= 1 and <= 16 && plain.AsSpan(plain.Length - pad).IndexOfAnyExcept((byte)pad) < 0)
        {
            return plain[..^pad];
        }
        return plain;
    }

    private static byte[] AesEncrypt(byte[] key, byte[] data)
    {
        byte[] iv = RandomBytes(16);
        int pad = 16 - data.Length % 16;
        byte[] padded = new byte[data.Length + pad];
        data.CopyTo(padded, 0);
        padded.AsSpan(data.Length).Fill((byte)pad);
        return Concat(iv, CbcEncrypt(key, iv, padded));
    }

    /// <summary>The bytes that <paramref name="password"/> can stand for; the first are those the spec wants.</summary>
    internal static List<byte[]> PasswordForms(string password, int revision)
    {
        var forms = new List<byte[]>();
        void Add(byte[]? bytes)
        {
            byte[]? form = bytes?[..Math.Min(bytes.Length, revision >= 5 ? 127 : 32)];
            if (form is not null && !forms.Any(other => other.AsSpan().SequenceEqual(form)))
            {
                forms.Add(form);
            }
        }

        if (revision >= 5)
        {
            Add(Encoding.UTF8.GetBytes(SaslPrep(password)));
        }
        else
        {
            Add(PdfString.ToPdfDoc(password));
            Add(password.All(c => c <= 0xFF) ? Encoding.Latin1.GetBytes(password) : null);
        }
        Add(Encoding.UTF8.GetBytes(password));
        return forms;
    }

    /// <summary>
    /// What SASLprep does to <paramref name="password"/>: some spaces become a plain one, some
    /// characters are left out (RFC 3454, C.1.2 and B.1), and the rest is normalized (NFKC).
    /// </summary>
    private static string SaslPrep(string password)
    {
        var output = new StringBuilder();
        foreach (char c in password)
        {
            if (c is '\u00A0' or '\u1680' or (>= '\u2000' and <= '\u200B') or '\u202F' or '\u205F' or '\u3000')
            {
                output.Append(' ');
            }
            else if (c is not ('\u00AD' or '\u034F' or '\u1806' or (>= '\u180B' and <= '\u180D') or '\u200C' or '\u200D'
                or '\u2060' or (>= '\uFE00' and <= '\uFE0F') or '\uFEFF'))
            {
                output.Append(c);
            }
        }
        try
        {
            return output.ToString().Normalize(NormalizationForm.FormKC);
        }
        catch (Exception e) when (e is ArgumentException or PlatformNotSupportedException)
        {
            return output.ToString(); // half a surrogate pair, or a system without the tables
        }
    }

    /// <summary>Algorithm 2.B (ISO 32000-2), or plain SHA-256 for revision 5.</summary>
    internal static byte[] HashR6(byte[] password, byte[] salt, byte[] userKey, int revision)
    {
        byte[] k = SHA256.HashData(Concat(password, salt, userKey));
        if (revision == 5)
        {
            return k;
        }
        for (int round = 1; ; round++)
        {
            byte[] once = Concat(password, k, userKey);
            var k1 = new byte[once.Length * 64];
            for (int i = 0; i < 64; i++)
            {
                once.CopyTo(k1, i * once.Length);
            }
            byte[] e = CbcEncrypt(k[..16], k[16..32], k1);
            int choice = (int)(new BigInteger(e.AsSpan(0, 16), isUnsigned: true, isBigEndian: true) % 3);
            k = choice switch
            {
                0 => SHA256.HashData(e),
                1 => SHA384.HashData(e),
                _ => SHA512.HashData(e),
            };
            if (round >= 64 && e[^1] <= round - 32)
            {
                return k[..32];
            }
        }
    }

    private static byte[] StringBytes(PdfDictionary d, string key, int minimum)
    {
        if (d.Get(key) is not PdfString s || s.Value.Length < minimum)
        {
            throw new PdfSyntaxException($"the encryption dictionary's {key} entry is missing or too short");
        }
        return s.Value[..minimum].ToArray();
    }

    private static long Integer(PdfDictionary d, string key, long? fallback = null)
    {
        PdfObject? value = d.Get(key);
        if (value is PdfInteger i)
        {
            return i.Value;
        }
        if (value is null && fallback is not null)
        {
            return fallback.Value;
        }
        throw new PdfSyntaxException($"the encryption dictionary's {key} entry is missing or not an integer");
    }

    // -- opening -----------------------------------------------------------------

    /// <summary>
    /// Checks <paramref name="credential"/> (a password, or a <see cref="CertificateKey"/> for a
    /// document encrypted for certificates) against the encryption dictionary and returns the
    /// handler. Throws <see cref="PdfPasswordException"/> if a password is neither the user nor
    /// the owner password, or the document is not encrypted for the key's certificate; but not if
    /// the password is empty and only attachments are encrypted: then they cannot be read.
    /// </summary>
    internal static SecurityHandler Open(PdfDictionary encrypt, byte[] fileId, object credential)
    {
        PdfObject? handlerName = encrypt.Get("Filter");
        if (new PdfName("Adobe.PubSec").Equals(handlerName))
        {
            return OpenPublicKey(encrypt, credential);
        }
        if (credential is not string password)
        {
            throw new PdfPasswordException("the document is encrypted with a password, not for a certificate");
        }
        if (!new PdfName("Standard").Equals(handlerName))
        {
            throw new PdfUnsupportedException($"security handler {handlerName} is not supported");
        }
        long version = Integer(encrypt, "V", 0);
        long revisionValue = Integer(encrypt, "R");
        int revision = (int)Math.Clamp(revisionValue, int.MinValue, int.MaxValue);
        uint p = (uint)(Integer(encrypt, "P") & 0xFFFFFFFF);
        bool encryptMetadata = !(encrypt.Get("EncryptMetadata") is PdfBoolean b && !b.Value);
        int n;
        string[] methods;
        Dictionary<string, string> filters;
        if (version is 1 or 2 && revision is 2 or 3)
        {
            long length = version == 2 ? Integer(encrypt, "Length", 40) : 40;
            if (length % 8 != 0 || length < 40 || length > 128)
            {
                throw new PdfSyntaxException($"bad key length {length}");
            }
            n = revision == 2 ? 5 : (int)(length / 8);
            methods = new[] { "V2", "V2" };
            filters = new Dictionary<string, string>();
        }
        else if (version == 4 && revision == 4)
        {
            filters = ReadCryptFilters(encrypt, "V2", "AESV2");
            methods = Chosen(encrypt, filters);
            // AES-128 needs a 16-byte key; for RC4 the Length entry gives it.
            n = filters.ContainsValue("AESV2") ? 16 : (int)Math.Max(5, Math.Min(16, Integer(encrypt, "Length", 128) / 8));
        }
        else if (version == 5 && revision is 5 or 6)
        {
            n = 32;
            filters = ReadCryptFilters(encrypt, "AESV3");
            methods = Chosen(encrypt, filters);
        }
        else
        {
            throw new PdfUnsupportedException($"standard security handler version {version} revision {revisionValue} is not supported");
        }

        byte[]? key = null;
        bool owner = false;
        foreach (byte[] pw in PasswordForms(password, revision))
        {
            (key, owner) = OpenWith(pw, encrypt, p, fileId, revision, n, encryptMetadata);
            if (key is not null)
            {
                break;
            }
        }
        if (key is null && !(password.Length == 0 && methods[0] == "None" && methods[1] == "None"))
        {
            throw new PdfPasswordException("the password does not open this document");
        }
        if (key is not null && version == 4 && key.Length < 16) // Adobe's programs fill up a shorter key with zeros
        {
            Array.Resize(ref key, 16);
        }
        Permission granted = owner ? Permission.All : (Permission)(p & (uint)Permission.All);
        var handler = new SecurityHandler(key, revision, methods[0], methods[1], filters, granted, encryptMetadata);
        if (version >= 4 && encrypt.Get("EFF") is PdfName attachments)
        {
            handler.AttachmentMethod = filters.GetValueOrDefault(attachments.Value, methods[1]);
        }
        return handler;
    }

    /// <summary>
    /// The file key, or null if <paramref name="pw"/> is no password of the document; and whether it
    /// is the owner's.
    /// </summary>
    private static (byte[]? Key, bool Owner) OpenWith(byte[] pw, PdfDictionary encrypt, uint p, byte[] fileId, int revision,
        int n, bool encryptMetadata)
    {
        if (revision <= 4)
        {
            byte[] o = StringBytes(encrypt, "O", 32);
            byte[] u = StringBytes(encrypt, "U", 32);
            return OwnerKey(pw, o, u, p, fileId, revision, n, encryptMetadata) is { } key
                ? (key, true)
                : (UserKey(pw, o, u, p, fileId, revision, n, encryptMetadata), false);
        }
        else
        {
            bool owner;
            byte[] o = StringBytes(encrypt, "O", 48);
            byte[] u = StringBytes(encrypt, "U", 48);
            byte[] intermediate;
            byte[] wrapped;
            if (CryptographicOperations.FixedTimeEquals(HashR6(pw, o[32..40], u, revision), o.AsSpan(0, 32)))
            {
                owner = true;
                intermediate = HashR6(pw, o[40..48], u, revision);
                wrapped = StringBytes(encrypt, "OE", 32);
            }
            else if (CryptographicOperations.FixedTimeEquals(HashR6(pw, u[32..40], Array.Empty<byte>(), revision), u.AsSpan(0, 32)))
            {
                owner = false;
                intermediate = HashR6(pw, u[40..48], Array.Empty<byte>(), revision);
                wrapped = StringBytes(encrypt, "UE", 32);
            }
            else
            {
                return (null, false);
            }
            return (CbcDecrypt(intermediate, new byte[16], wrapped), owner);
        }
    }

    /// <summary>
    /// The public-key security handler (7.6.5): the file key comes from the seed in the envelope
    /// made for <paramref name="credential"/>'s certificate.
    /// </summary>
    private static SecurityHandler OpenPublicKey(PdfDictionary encrypt, object credential)
    {
        if (credential is not CertificateKey key)
        {
            throw new PdfPasswordException("the document is encrypted for certificates: open it with a CertificateKey");
        }
        PdfObject? subFilter = encrypt.Get("SubFilter");
        long version = Integer(encrypt, "V", 0);
        bool known = new PdfName("adbe.pkcs7.s3").Equals(subFilter) || new PdfName("adbe.pkcs7.s4").Equals(subFilter)
            || new PdfName("adbe.pkcs7.s5").Equals(subFilter);
        bool inFilters = !encrypt.ContainsKey("Recipients") && encrypt.Get("CF") is PdfDictionary;
        PdfDictionary filterDict = encrypt;
        string[] methods;
        Dictionary<string, string> filters;
        bool sha256;
        int n;
        if (known && version is 1 or 2 or 4 or 5 && inFilters)
        {
            filters = ReadCryptFilters(encrypt, "V2", "AESV2", "AESV3");
            methods = Chosen(encrypt, filters);
            PdfObject? chosen = encrypt.Get("StmF") is PdfName name ? ((PdfDictionary)encrypt.Get("CF")!).Get(name.Value) : null;
            if (chosen is not PdfDictionary d)
            {
                throw new PdfSyntaxException("the crypt filter with the recipients is missing");
            }
            filterDict = d;
            var used = new HashSet<string>(methods);
            used.Remove("None");
            if (used.SetEquals(new[] { "AESV3" }))
            {
                sha256 = true;
                n = 32;
            }
            else if (used.Contains("AESV3"))
            {
                throw new PdfUnsupportedException("AES-256 mixed with other crypt filters is not supported");
            }
            else
            {
                sha256 = false;
                long length = Integer(filterDict, "Length", Integer(encrypt, "Length", version >= 4 ? 128 : 40));
                n = used.Contains("AESV2") ? 16 : (int)Math.Max(5, Math.Min(16, length > 16 ? length / 8 : length));
            }
        }
        else if (known && version is 1 or 2) // the recipients are in the encryption dictionary
        {
            long length = version == 2 ? Integer(encrypt, "Length", 40) : 40;
            if (length % 8 != 0 || length < 40 || length > 128)
            {
                throw new PdfSyntaxException($"bad key length {length}");
            }
            methods = new[] { "V2", "V2" };
            filters = new Dictionary<string, string>();
            sha256 = false;
            n = (int)(length / 8);
        }
        else
        {
            throw new PdfUnsupportedException($"public-key security handler {subFilter} version {version} is not supported");
        }
        if (filterDict.Get("Recipients") is not PdfArray recipients || recipients.Any(r => r is not PdfString))
        {
            throw new PdfSyntaxException("the recipients of the public-key security handler are missing");
        }
        List<byte[]> items = recipients.Take(4096).Select(r => ((PdfString)r).Value.ToArray()).ToList();
        byte[] content = key.OpenEnvelopes(items)
            ?? throw new PdfPasswordException("the document is not encrypted for this certificate");
        byte[] seed = content[..20];
        uint p = (uint)(content[20] << 24 | content[21] << 16 | content[22] << 8 | content[23]);
        PdfObject? flag = filterDict.ContainsKey("EncryptMetadata") ? filterDict.Get("EncryptMetadata") : encrypt.Get("EncryptMetadata");
        bool encryptMetadata = !(flag is PdfBoolean b && !b.Value);
        byte[] all = Concat(seed, Concat(items.ToArray()), encryptMetadata ? Array.Empty<byte>() : new byte[] { 0xFF, 0xFF, 0xFF, 0xFF });
        byte[] fileKey = (sha256 ? SHA256.HashData(all) : SHA1.HashData(all))[..n];
        return new SecurityHandler(fileKey, n == 32 ? 6 : 4, methods[0], methods[1], filters,
            (Permission)(p & (uint)Permission.All), encryptMetadata);
    }

    private static Dictionary<string, string> ReadCryptFilters(PdfDictionary encrypt, params string[] allowed)
    {
        var filters = new Dictionary<string, string> { ["Identity"] = "None" };
        if (encrypt.Get("CF") is PdfDictionary cf)
        {
            foreach (var (name, value) in cf)
            {
                if (name == "Identity" || value is not PdfDictionary filter)
                {
                    continue;
                }
                string method = filter.Get("CFM") is PdfName cfm ? cfm.Value : "None";
                if (method != "None" && !allowed.Contains(method))
                {
                    throw new PdfUnsupportedException($"crypt filter method {method} is not supported here");
                }
                filters[name] = method;
            }
        }
        return filters;
    }

    private static string[] Chosen(PdfDictionary encrypt, Dictionary<string, string> filters)
    {
        var result = new string[2];
        string[] keys = { "StrF", "StmF" };
        for (int i = 0; i < 2; i++)
        {
            string name = encrypt.Get(keys[i]) is PdfName n ? n.Value : "Identity";
            if (!filters.TryGetValue(name, out string? method))
            {
                throw new PdfSyntaxException($"crypt filter {name} is not defined");
            }
            result[i] = method;
        }
        return result;
    }

    private static byte[] Le(long value, int bytes)
    {
        var output = new byte[bytes];
        for (int i = 0; i < bytes; i++)
        {
            output[i] = (byte)(value >> (8 * i));
        }
        return output;
    }

    private static byte[] Padded(byte[] password) => Concat(password, Padding)[..32];

    private static byte[] Xor(byte[] key, int value) => key.Select(b => (byte)(b ^ value)).ToArray();

    /// <summary>Algorithm 2: the file key from a (user) password.</summary>
    private static byte[] FileKey(byte[] pw, byte[] o, uint p, byte[] fileId, int revision, int n, bool encryptMetadata)
    {
        byte[] data = Concat(Padded(pw), o, Le(p, 4), fileId);
        if (revision >= 4 && !encryptMetadata)
        {
            data = Concat(data, new byte[] { 0xFF, 0xFF, 0xFF, 0xFF });
        }
        byte[] digest = MD5.HashData(data);
        if (revision >= 3)
        {
            for (int i = 0; i < 50; i++)
            {
                digest = MD5.HashData(digest.AsSpan(0, n));
            }
        }
        return digest[..n];
    }

    /// <summary>Algorithms 4 and 5: the U entry for a file key (only the first 16 bytes count for R3+).</summary>
    private static byte[] UValue(byte[] key, byte[] fileId, int revision)
    {
        if (revision == 2)
        {
            return Rc4(key, Padding);
        }
        byte[] value = Rc4(key, MD5.HashData(Concat(Padding, fileId)));
        for (int i = 1; i < 20; i++)
        {
            value = Rc4(Xor(key, i), value);
        }
        return value;
    }

    /// <summary>Algorithm 6: the file key if <paramref name="pw"/> is the user password, else null.</summary>
    private static byte[]? UserKey(byte[] pw, byte[] o, byte[] u, uint p, byte[] fileId, int revision, int n, bool encryptMetadata)
    {
        byte[] key = FileKey(pw, o, p, fileId, revision, n, encryptMetadata);
        byte[] computed = UValue(key, fileId, revision);
        bool matches = revision == 2
            ? CryptographicOperations.FixedTimeEquals(computed, u)
            : CryptographicOperations.FixedTimeEquals(computed.AsSpan(0, 16), u.AsSpan(0, 16));
        return matches ? key : null;
    }

    /// <summary>
    /// Algorithm 7: the file key if <paramref name="pw"/> is the owner password, else null. For
    /// revision 3 or later the spec rehashes the whole MD5 digest 50 times; some writers (PDFBox,
    /// for one) rehash only its first n bytes, which differs for keys shorter than 128 bits. Both
    /// are tried.
    /// </summary>
    private static byte[]? OwnerKey(byte[] pw, byte[] o, byte[] u, uint p, byte[] fileId, int revision, int n, bool encryptMetadata)
    {
        bool[] variants = revision >= 3 && n < 16 ? new[] { true, false } : new[] { true };
        foreach (bool whole in variants)
        {
            byte[] digest = MD5.HashData(Padded(pw));
            if (revision >= 3)
            {
                for (int i = 0; i < 50; i++)
                {
                    digest = MD5.HashData(whole ? digest : digest[..n]);
                }
            }
            byte[] rc4Key = digest[..n];
            byte[] userPw;
            if (revision == 2)
            {
                userPw = Rc4(rc4Key, o);
            }
            else
            {
                userPw = o;
                for (int i = 19; i >= 0; i--)
                {
                    userPw = Rc4(Xor(rc4Key, i), userPw);
                }
            }
            byte[]? key = UserKey(userPw, o, u, p, fileId, revision, n, encryptMetadata);
            if (key is not null)
            {
                return key;
            }
        }
        return null;
    }

    // -- creating ------------------------------------------------------------------

    /// <summary>
    /// Makes keys for a new document encrypted for certificates (7.6.5): AES-256, SubFilter
    /// adbe.pkcs7.s5. Each group of certificates gets its permissions.
    /// </summary>
    internal static SecurityHandler CreateFor(IReadOnlyList<(List<CertificateInfo> Certificates, Permission Permissions, bool Oaep)> groups)
    {
        byte[] seed = RandomBytes(20);
        var recipients = new List<byte[]>();
        foreach (var (certificates, permissions, oaep) in groups)
        {
            uint p = PFixed | ((uint)permissions & (uint)Permission.All);
            recipients.Add(Recipients.Envelope(certificates,
                Concat(seed, new[] { (byte)(p >> 24), (byte)(p >> 16), (byte)(p >> 8), (byte)p }), oaep));
        }
        byte[] key = SHA256.HashData(Concat(seed, Concat(recipients.ToArray())));
        var handler = new SecurityHandler(key, 6, "AESV3", "AESV3",
            new Dictionary<string, string> { ["DefaultCryptFilter"] = "AESV3", ["Identity"] = "None" }, Permission.All, true);
        handler.Dictionary = new PdfDictionary()
            .Set("Filter", new PdfName("Adobe.PubSec"))
            .Set("SubFilter", new PdfName("adbe.pkcs7.s5"))
            .Set("V", 5)
            .Set("Length", 256)
            .Set("CF", new PdfDictionary().Set("DefaultCryptFilter", new PdfDictionary()
                .Set("CFM", new PdfName("AESV3"))
                .Set("AuthEvent", new PdfName("DocOpen"))
                .Set("Length", 32)
                .Set("Recipients", new PdfArray(recipients.Select(r => (object?)new PdfString(r, hex: true))))))
            .Set("StmF", new PdfName("DefaultCryptFilter"))
            .Set("StrF", new PdfName("DefaultCryptFilter"));
        handler.FileId = RandomBytes(16);
        return handler;
    }

    /// <summary>
    /// Makes keys for a new document: revision 6, AES-256. Without an owner password (null), a
    /// random one is used, so nobody can open the document as its owner.
    /// </summary>
    internal static SecurityHandler Create(string userPassword, string? ownerPassword, Permission permissions)
    {
        byte[] ownerPw = ownerPassword is null ? RandomBytes(32) : PasswordForms(ownerPassword, 6)[0];
        byte[] userPw = PasswordForms(userPassword, 6)[0];
        byte[] key = RandomBytes(32);
        byte[] uSalts = RandomBytes(16);
        byte[] u = Concat(HashR6(userPw, uSalts[..8], Array.Empty<byte>(), 6), uSalts);
        byte[] ue = CbcEncrypt(HashR6(userPw, uSalts[8..], Array.Empty<byte>(), 6), new byte[16], key);
        byte[] oSalts = RandomBytes(16);
        byte[] o = Concat(HashR6(ownerPw, oSalts[..8], u, 6), oSalts);
        byte[] oe = CbcEncrypt(HashR6(ownerPw, oSalts[8..], u, 6), new byte[16], key);
        uint p = PFixed | ((uint)permissions & (uint)Permission.All);
        byte[] perms;
        using (Aes aes = NewAes(key))
        {
            perms = aes.EncryptEcb(Concat(Le(p, 4), new byte[] { 0xFF, 0xFF, 0xFF, 0xFF, (byte)'T', (byte)'a', (byte)'d', (byte)'b' }, RandomBytes(4)), PaddingMode.None);
        }
        var handler = new SecurityHandler(key, 6, "AESV3", "AESV3",
            new Dictionary<string, string> { ["StdCF"] = "AESV3", ["Identity"] = "None" }, Permission.All, true);
        handler.Dictionary = new PdfDictionary()
            .Set("Filter", new PdfName("Standard"))
            .Set("V", 5)
            .Set("R", 6)
            .Set("Length", 256)
            .Set("CF", new PdfDictionary().Set("StdCF", new PdfDictionary()
                .Set("CFM", new PdfName("AESV3"))
                .Set("AuthEvent", new PdfName("DocOpen"))
                .Set("Length", 32)))
            .Set("StmF", new PdfName("StdCF"))
            .Set("StrF", new PdfName("StdCF"))
            .Set("O", new PdfString(o, hex: true))
            .Set("U", new PdfString(u, hex: true))
            .Set("OE", new PdfString(oe, hex: true))
            .Set("UE", new PdfString(ue, hex: true))
            .Set("Perms", new PdfString(perms, hex: true))
            .Set("P", (int)p);
        handler.FileId = RandomBytes(16);
        return handler;
    }

    // -- strings and streams -----------------------------------------------------------

    /// <summary>Algorithm 1: the key for one object's strings and streams.</summary>
    private byte[] ObjectKey(string method, int number, int generation)
    {
        if (Key is null)
        {
            throw new PdfPasswordException("this attachment is encrypted: open the document with its password");
        }
        if (method == "AESV3")
        {
            return Key;
        }
        byte[] data = Concat(Key, Le(number, 3), Le(generation, 2));
        if (method == "AESV2")
        {
            data = Concat(data, "sAlT"u8.ToArray());
        }
        return MD5.HashData(data)[..Math.Min(Key.Length + 5, 16)];
    }

    private byte[] Crypt(string method, byte[] data, int number, int generation, bool encrypt)
    {
        if (method == "None")
        {
            return data;
        }
        byte[] objectKey = ObjectKey(method, number, generation);
        if (method == "V2")
        {
            return Rc4(objectKey, data);
        }
        return encrypt ? AesEncrypt(objectKey, data) : AesDecrypt(objectKey, data);
    }

    /// <summary>Returns <paramref name="obj"/> (an indirect object as read) with its strings and stream data decrypted.</summary>
    internal PdfObject DecryptObject(PdfObject obj, int number, int generation) => Transform(obj, number, generation, false);

    /// <summary>Returns a copy of <paramref name="obj"/> with its strings and stream data encrypted, for writing.</summary>
    internal PdfObject EncryptObject(PdfObject obj, int number) => Transform(obj, number, 0, true);

    /// <summary>A copy of <paramref name="obj"/> with its strings and stream data encrypted, as object <paramref name="number"/> <paramref name="generation"/>.</summary>
    internal PdfObject EncryptObject(PdfObject obj, int number, int generation) => Transform(obj, number, generation, true);

    private PdfObject Strings(PdfObject item, int number, int generation, bool encrypt)
    {
        switch (item)
        {
            case PdfString s:
                return new PdfString(Crypt(StringMethod, s.Value.ToArray(), number, generation, encrypt), s.IsHex);
            case PdfDictionary dict:
            {
                // A signature's Contents is not encrypted (it is signed as it stands in the file).
                bool signature = dict.ContainsKey("ByteRange");
                var copy = new PdfDictionary();
                foreach (var (key, value) in dict)
                {
                    copy.Set(key, signature && key == "Contents" ? value : Strings(value, number, generation, encrypt));
                }
                return copy;
            }
            case PdfArray array:
            {
                var copy = new PdfArray();
                foreach (PdfObject x in array)
                {
                    copy.Add(Strings(x, number, generation, encrypt));
                }
                return copy;
            }
            default:
                return item;
        }
    }

    private PdfObject Transform(PdfObject obj, int number, int generation, bool encrypt)
    {
        if (obj is not PdfStream stream)
        {
            return Strings(obj, number, generation, encrypt);
        }
        PdfDictionary d = stream.Dictionary;
        var dictionary = (PdfDictionary)Strings(d, number, generation, encrypt);
        PdfObject? kind = d.Get("Type");
        if (new PdfName("XRef").Equals(kind) || (new PdfName("Metadata").Equals(kind) && !EncryptMetadata))
        {
            return new PdfStream(stream.Data, dictionary);
        }
        string method = new PdfName("EmbeddedFile").Equals(kind) ? AttachmentMethod : StreamMethod;
        PdfObject? filter = d.Get("Filter");
        PdfObject? first = filter is PdfArray a ? (a.Count > 0 ? a[0] : null) : filter;
        if (new PdfName("Crypt").Equals(first)) // the stream names its own crypt filter (7.4.10)
        {
            PdfObject? parms = d.Get("DecodeParms");
            if (parms is PdfArray pa)
            {
                parms = pa.Count > 0 ? pa[0] : null;
            }
            string name = parms is PdfDictionary pd && pd.Get("Name") is PdfName nm ? nm.Value : "Identity";
            if (!CryptFilters.TryGetValue(name, out string? named))
            {
                throw new PdfSyntaxException($"crypt filter {name} is not defined");
            }
            method = named;
        }
        return new PdfStream(Crypt(method, stream.Data, number, generation, encrypt), dictionary);
    }
}
