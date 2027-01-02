using System.Globalization;
using System.Numerics;
using System.Text;

namespace PdfLib;

/// <summary>
/// Digital signatures (ISO 32000-1, 12.8; PAdES, ETSI EN 319 142-1): reading and checking them,
/// and the parts of writing them that do not depend on the editor.
/// </summary>
/// <remarks>
/// A signature covers every byte of the file except its own value: the signature dictionary's
/// ByteRange lists the two parts that are signed, around the Contents hexadecimal string that holds
/// the signature, a CMS SignedData message (RFC 5652). Signatures written here are
/// ETSI.CAdES.detached (PAdES baseline B-B): RSA PKCS #1 v1.5 (RFC 8017), or ECDSA on P-256, P-384 or
/// P-521 with deterministic nonces (RFC 6979), over signed attributes
/// holding the content type, the message digest and the signing certificate (RFC 5035).
/// </remarks>
internal static class Signatures
{
    private const int MaxRsaBits = 16384;
    private const int MaxRanges = 100; // numbers read from a ByteRange, which has 4
    private const int MaxReferences = 100; // transforms read of a signature, which has one or two

    /// <summary>
    /// Checking all the signatures of a document may take about this many microseconds in Python, which counts
    /// the same here. A signature with a 2048-bit RSA key costs 300 and one on P-256 3,500, and each 10 MB of
    /// signed bytes 5,000.
    /// </summary>
    internal const long MaxCheckWork = 10_000_000;

    private const long Placeholder = 9_999_999_999L; // wide enough for any offset of a file written here

    // -- dates --------------------------------------------------------------------------

    /// <summary>A date as PDF writes it (7.9.4): <c>D:YYYYMMDDHHmmSS+HH'mm'</c>.</summary>
    internal static string PdfDate(DateTimeOffset time)
    {
        int minutes = (int)time.Offset.TotalMinutes;
        char sign = minutes < 0 ? '-' : '+';
        minutes = Math.Abs(minutes);
        return string.Create(CultureInfo.InvariantCulture,
            $"D:{time.Year:D4}{time.Month:D2}{time.Day:D2}{time.Hour:D2}{time.Minute:D2}{time.Second:D2}{sign}{minutes / 60:D2}'{minutes % 60:D2}'");
    }

    /// <summary>
    /// A PDF date (7.9.4) as a time; null if it cannot be read. Missing parts take their defaults,
    /// and a missing time zone means UTC.
    /// </summary>
    internal static DateTimeOffset? ParsePdfDate(string text)
    {
        text = text[..Math.Min(text.Length, 32)]; // a date has 23 characters at most, and what files give as one can have millions
        if (text.StartsWith("D:", StringComparison.Ordinal))
        {
            text = text[2..];
        }
        var digits = new StringBuilder();
        foreach (char c in text)
        {
            if (c < '0' || c > '9' || digits.Length == 14)
            {
                break;
            }
            digits.Append(c);
        }
        if (digits.Length < 4 || digits.Length % 2 != 0)
        {
            return null;
        }
        string d = digits.ToString();
        int[] parts = { int.Parse(d[..4], CultureInfo.InvariantCulture), 1, 1, 0, 0, 0 };
        for (int i = 4, p = 1; i < d.Length; i += 2, p++)
        {
            parts[p] = int.Parse(d.Substring(i, 2), CultureInfo.InvariantCulture);
        }
        string rest = text[d.Length..];
        TimeSpan zone = TimeSpan.Zero;
        if (rest.StartsWith('+') || rest.StartsWith('-'))
        {
            string numbers = new(rest[1..].Where(c => c >= '0' && c <= '9').ToArray());
            if (numbers.Length >= 2)
            {
                int hours = int.Parse(numbers[..2], CultureInfo.InvariantCulture);
                int mins = numbers.Length >= 4 ? int.Parse(numbers.Substring(2, 2), CultureInfo.InvariantCulture) : 0;
                if (mins > 59 || hours * 60 + mins > 14 * 60)
                {
                    return null; // no time zone is further from UTC than 14 hours
                }
                zone = new TimeSpan(hours, mins, 0);
                if (rest[0] == '-')
                {
                    zone = -zone;
                }
            }
        }
        try
        {
            return new DateTimeOffset(parts[0], parts[1], parts[2], parts[3], parts[4], parts[5], zone);
        }
        catch (ArgumentException)
        {
            return null;
        }
    }

    // -- RSA ------------------------------------------------------------------------------

    private static byte[] DigestInfo(string digest, byte[] value, bool withNull)
    {
        byte[] algorithm = Asn1.Concat(Asn1.ObjectId(Signer.Digests[digest].Oid), withNull ? Asn1.Null() : Array.Empty<byte>());
        return Asn1.Seq(Asn1.Tlv(Asn1.Sequence, algorithm), Asn1.Octets(value));
    }

    /// <summary>EMSA-PKCS1-v1_5 (RFC 8017, 9.2): the encoded message that is signed.</summary>
    private static byte[]? Pkcs1(byte[] digestInfo, int size)
    {
        if (size < digestInfo.Length + 11)
        {
            return null;
        }
        byte[] em = new byte[size];
        em[1] = 1;
        em.AsSpan(2, size - digestInfo.Length - 3).Fill(0xFF);
        digestInfo.CopyTo(em, size - digestInfo.Length);
        return em;
    }

    /// <summary>
    /// Whether an RSA key has a size this class works with. Files choose the keys they are checked with, and an
    /// exponent as long as a large modulus takes half a minute. In practice it is 65537.
    /// </summary>
    internal static bool RsaSupported(BigInteger n, BigInteger e) =>
        n.Sign > 0 && n.GetBitLength() <= MaxRsaBits && e >= 3 && e.GetBitLength() <= (n.GetBitLength() <= 3072 ? 256 : 64);

    internal static bool RsaVerify(BigInteger n, BigInteger e, string digest, byte[] message, byte[] signature)
    {
        int size = (int)((n.GetBitLength() + 7) / 8);
        if (!RsaSupported(n, e) || signature.Length != size)
        {
            return false;
        }
        var s = new BigInteger(signature, isUnsigned: true, isBigEndian: true);
        if (s >= n)
        {
            return false;
        }
        byte[] m = BigInteger.ModPow(s, e, n).ToByteArray(isUnsigned: true, isBigEndian: true);
        byte[] em = new byte[size];
        int copy = Math.Min(m.Length, size);
        Array.Copy(m, m.Length - copy, em, size - copy, copy);
        byte[] value = Signer.Hash(digest, message);
        foreach (bool withNull in new[] { true, false })
        {
            byte[]? expected = Pkcs1(DigestInfo(digest, value, withNull), size);
            if (expected is not null && em.AsSpan().SequenceEqual(expected))
            {
                return true;
            }
        }
        return false;
    }

    // -- reading and verifying -----------------------------------------------------------

    internal static List<SignatureInfo> Read(PdfReader reader)
    {
        var checker = new Checker(reader);
        var output = new List<SignatureInfo>();
        foreach (Forms.Node node in Forms.FieldNodes(reader))
        {
            if (!new PdfName("Sig").Equals(node.Get("FT")))
            {
                continue;
            }
            if (node.Get("V") is PdfDictionary value)
            {
                output.Add(checker.Check(node.Name, value));
            }
        }
        return output;
    }

    private static string? OptionalText(PdfReader reader, PdfDictionary d, string key) =>
        reader.Resolve(d.Get(key)) is PdfString s ? s.ToText() : null;

    internal static string? DigestByOid(string oid) =>
        Signer.Digests.FirstOrDefault(entry => entry.Value.Oid == oid).Key;

    /// <summary>
    /// The certification signature the catalog's Perms name (12.8.4), and what it lets others change;
    /// null if there is none. A value that means nothing is taken as the strictest.
    /// </summary>
    internal static (Certification Allowed, PdfDictionary Signature)? ReadCertification(PdfReader reader)
    {
        if (reader.Resolve(reader.Catalog.Get("Perms")) is not PdfDictionary perms
            || reader.Resolve(perms.Get("DocMDP")) is not PdfDictionary signature)
        {
            return null;
        }
        PdfObject? given = Transform(reader, signature, "DocMDP");
        if (given is null)
        {
            return null;
        }
        PdfObject? p = given is PdfDictionary parameters ? reader.Resolve(parameters.Get("P")) : null;
        return (p switch
        {
            null or PdfNull => Certification.FormFilling, // the default
            PdfInteger { Value: 2 } => Certification.FormFilling,
            PdfInteger { Value: 3 } => Certification.Annotations,
            _ => Certification.NoChanges,
        }, signature);
    }

    /// <summary>The parameters of a transform of a signature (12.8.1, Table 253), or null if it does not have it.</summary>
    private static PdfObject? Transform(PdfReader reader, PdfDictionary signature, string method)
    {
        if (reader.Resolve(signature.Get("Reference")) is PdfArray references)
        {
            for (int i = 0; i < Math.Min(references.Count, MaxReferences); i++)
            {
                if (reader.Resolve(references[i]) is PdfDictionary reference
                    && reader.Resolve(reference.Get("TransformMethod")) is PdfName name && name.Value == method)
                {
                    return reader.Resolve(reference.Get("TransformParams"));
                }
            }
        }
        return null;
    }

    /// <summary>The fields that a signature locks (the FieldMDP transform, 12.8.2.4), or null.</summary>
    internal static FieldLock? LockOf(PdfReader reader, PdfDictionary signature) =>
        Transform(reader, signature, "FieldMDP") is PdfObject parameters
            ? FieldLock.Read(reader, parameters) ?? FieldLock.All() : null;

    /// <summary>The locks of the document's signatures.</summary>
    internal static List<FieldLock> Locks(PdfReader reader)
    {
        var signatures = new HashSet<PdfDictionary>(Forms.FieldNodes(reader)
            .Where(node => new PdfName("Sig").Equals(node.Get("FT")))
            .Select(node => node.Get("V")).OfType<PdfDictionary>(), ReferenceEqualityComparer.Instance);
        return signatures.Select(signature => LockOf(reader, signature)).OfType<FieldLock>().ToList();
    }

    /// <summary>What is signed: the data up to <c>First</c>, and from <c>Second</c> to <c>End</c>.</summary>
    internal readonly record struct Signed(byte[] Data, int First, int Second, int End)
    {
        internal static Signed All(byte[] data) => new(data, data.Length, data.Length, data.Length);

        internal byte[] Hash(string digest)
        {
            if (Keccak.Named(digest) is Keccak keccak)
            {
                keccak.Update(Data.AsSpan(0, First));
                keccak.Update(Data.AsSpan(Second, End - Second));
                return keccak.Digest();
            }
            using System.Security.Cryptography.IncrementalHash hash = Signer.CreateHash(digest);
            hash.AppendData(Data, 0, First);
            hash.AppendData(Data, Second, End - Second);
            return hash.GetHashAndReset();
        }

        internal byte[] Bytes()
        {
            byte[] output = new byte[First + End - Second];
            Data.AsSpan(0, First).CopyTo(output);
            Data.AsSpan(Second, End - Second).CopyTo(output.AsSpan(First));
            return output;
        }
    }

    /// <summary>The Contents of a signature, read once however many signatures have them.</summary>
    private sealed class Message
    {
        internal Message(byte[] contents, Certification? certification)
        {
            Contents = contents;
            Certification = certification;
        }

        internal byte[] Contents { get; }

        /// <summary>If they are the certification signature's.</summary>
        internal Certification? Certification { get; }

        /// <summary>If they were read as one.</summary>
        internal Token? Token { get; set; }

        /// <summary>If they were read, and could be.</summary>
        internal SignedDataInfo? SignedData { get; private set; }

        /// <summary>If they could not.</summary>
        internal string? Problem { get; private set; }

        internal void Read()
        {
            if (SignedData is null && Problem is null)
            {
                try
                {
                    SignedData = new SignedDataInfo(Contents);
                }
                catch (Asn1.Asn1Exception e)
                {
                    Problem = "the signature cannot be read: " + e.Message;
                }
            }
        }

        /// <summary>
        /// Whether these are what the file has from <paramref name="first"/> to <paramref name="second"/>, in
        /// hexadecimal digits.
        /// </summary>
        internal bool IsAt(byte[] data, int first, int second)
        {
            if (second - first != 2L * Contents.Length + 2 || data[first] != '<' || data[second - 1] != '>')
            {
                return false;
            }
            int at = first + 1;
            foreach (byte value in Contents)
            {
                if ((Digit(data[at]) << 4 | Digit(data[at + 1])) != value)
                {
                    return false;
                }
                at += 2;
            }
            return true;
        }

        /// <summary>The value of a hexadecimal digit, or a number no byte has.</summary>
        private static int Digit(byte c) => c switch
        {
            >= (byte)'0' and <= (byte)'9' => c - '0',
            >= (byte)'a' and <= (byte)'f' => c - 'a' + 10,
            >= (byte)'A' and <= (byte)'F' => c - 'A' + 10,
            _ => 0x1000,
        };
    }

    /// <summary>What checking a signature found.</summary>
    private sealed record Outcome(string? Problem, bool Intact = false, bool Valid = false)
    {
        internal long SignedLength { get; init; }

        internal bool Covers { get; init; }

        internal string Signer { get; init; } = "";

        internal IReadOnlyList<CertificateInfo> Certificates { get; init; } = Array.Empty<CertificateInfo>();

        internal CertificateInfo? Cert { get; init; }

        internal TimestampInfo? Timestamp { get; init; }

        /// <summary>A document time stamp's.</summary>
        internal DateTimeOffset? Time { get; init; }

        internal string? Digest { get; init; }
    }

    /// <summary>About how many microseconds a check with the key of <paramref name="cert"/> takes in Python.</summary>
    internal static long KeyWork(CertificateInfo? cert)
    {
        if (cert?.EcCurve is Ec.Curve curve)
        {
            long bits = curve.N.GetBitLength();
            return bits * bits * bits / 5000;
        }
        if (cert?.RsaModulus is BigInteger n && cert.RsaExponent is BigInteger e && RsaSupported(n, e))
        {
            return n.GetBitLength() * n.GetBitLength() * e.GetBitLength() / 400_000;
        }
        return cert?.PqKey?.Scheme.Work ?? 0;
    }

    /// <summary>
    /// Checks the signatures of a document. Many fields can have one signature, or many signatures one
    /// Contents: each is checked once, and the work they take together has a limit.
    /// </summary>
    private sealed class Checker
    {
        private readonly PdfReader _reader;
        private readonly byte[] _data;
        private readonly int _length; // of the data, without the blanks at the end
        private readonly Certification? _certified; // by the message with these contents
        private readonly PdfString? _certifying;
        private readonly Dictionary<PdfString, Message> _messages = new(ReferenceEqualityComparer.Instance);
        private readonly Dictionary<(Message?, long, long, long, string), Outcome> _outcomes = new();
        private readonly Dictionary<PdfDictionary, FieldLock?> _locks = new(ReferenceEqualityComparer.Instance); // by the signature
        private long _work;

        internal Checker(PdfReader reader)
        {
            _reader = reader;
            _data = reader.RawData;
            _length = _data.AsSpan().TrimEnd("\r\n\t \0\f"u8).Length;
            if (ReadCertification(reader) is var (allowed, signature) && reader.Resolve(signature.Get("Contents")) is PdfString value)
            {
                _certified = allowed;
                _certifying = value;
            }
        }

        private Message? MessageOf(PdfObject? contents)
        {
            if (contents is not PdfString text)
            {
                return null;
            }
            if (!_messages.TryGetValue(text, out Message? message))
            {
                bool certifies = _certifying is not null && _certifying.Value.Span.SequenceEqual(text.Value.Span);
                message = new Message(text.Value.ToArray(), certifies ? _certified : null);
                _messages[text] = message;
            }
            return message;
        }

        internal SignatureInfo Check(string name, PdfDictionary d)
        {
            string sub = _reader.Resolve(d.Get("SubFilter")) is PdfName n ? PdfName.Text(n.Value) : "";
            string? timeText = OptionalText(_reader, d, "M");
            var ranges = new List<long>();
            int count = 0;
            if (_reader.Resolve(d.Get("ByteRange")) is PdfArray array)
            {
                count = Math.Min(array.Count, MaxRanges);
                for (int i = 0; i < count; i++)
                {
                    if (_reader.Resolve(array[i]) is PdfInteger number)
                    {
                        ranges.Add(number.Value);
                    }
                }
            }
            Message? message = MessageOf(_reader.Resolve(d.Get("Contents")));
            Outcome? found;
            if (ranges.Count != 4 || count != 4 || ranges[0] != 0 || ranges.Any(v => v < 0))
            {
                found = new Outcome("the byte range is not two parts that start at the beginning of the file");
            }
            else
            {
                var key = (message, ranges[1], ranges[2], ranges[3], sub);
                if (!_outcomes.TryGetValue(key, out found))
                {
                    if (_work > MaxCheckWork)
                    {
                        found = new Outcome("not checked: the signatures of this document take too long to check");
                    }
                    else
                    {
                        _outcomes[key] = found = OutcomeOf(message, ranges[1], ranges[2], ranges[3], sub);
                    }
                }
            }
            DateTimeOffset? time = found.Time ?? (string.IsNullOrEmpty(timeText) ? null : ParsePdfDate(timeText));
            if (!_locks.TryGetValue(d, out FieldLock? locked))
            {
                _locks[d] = locked = LockOf(_reader, d);
            }
            return new SignatureInfo(name, found.Signer, time, OptionalText(_reader, d, "Reason"),
                OptionalText(_reader, d, "Location"), OptionalText(_reader, d, "ContactInfo"), sub, ranges.ToArray(),
                found.SignedLength, found.Covers, found.Intact, found.Valid, found.Problem, found.Certificates,
                found.Cert, found.Timestamp, message?.Certification, found.Digest, locked);
        }

        private Outcome OutcomeOf(Message? message, long first, long second, long length, string sub)
        {
            long end = second + length;
            if (!(first < second && second <= end && end <= _data.Length))
            {
                return new Outcome("the byte range is outside the file");
            }
            _work += 100 + (second - first) / 200 + (first + length) / 2000;
            if (message is null || !message.IsAt(_data, (int)first, (int)second))
            {
                return new Outcome("the bytes left out of the byte range are not the signature's Contents");
            }
            var found = new Outcome(null) { SignedLength = end, Covers = end >= _length };
            var signed = new Signed(_data, (int)first, (int)second, (int)end);
            if (sub == "ETSI.RFC3161") // a document time stamp (ISO 32000-2, 12.8.5)
            {
                message.Token ??= new Token(message.Contents);
                TimestampInfo stamp = message.Token.Check(signed);
                _work += KeyWork(stamp.Certificate);
                return found with
                {
                    Problem = stamp.Problem,
                    Intact = stamp.Intact,
                    Valid = stamp.Valid,
                    Signer = stamp.Authority,
                    Certificates = stamp.Certificates,
                    Cert = stamp.Certificate,
                    Timestamp = stamp,
                    Time = stamp.Time,
                    Digest = stamp.Digest,
                };
            }
            if (sub is not ("adbe.pkcs7.detached" or "ETSI.CAdES.detached"))
            {
                return found with { Problem = $"signatures of the kind {(sub.Length == 0 ? "(none)" : sub)} are not supported" };
            }
            message.Read();
            if (message.SignedData is not SignedDataInfo sd)
            {
                return found with { Problem = message.Problem };
            }
            _work += KeyWork(sd.Cert);
            if (sd.TimestampToken is not null && sd.Timestamp is null)
            {
                sd.Timestamp = new Token(sd.TimestampToken).Check(Signed.All(sd.Signature));
                _work += KeyWork(sd.Timestamp.Certificate);
            }
            var (intact, valid, problem) = sd.Verify(signed);
            return found with
            {
                Problem = problem,
                Intact = intact,
                Valid = valid,
                Signer = sd.Cert?.CommonName ?? "",
                Certificates = sd.Certificates,
                Cert = sd.Cert,
                Timestamp = sd.Timestamp,
                Digest = sd.Digest,
            };
        }
    }

    /// <summary>A CMS SignedData message (RFC 5652, 5) and its first signer, read.</summary>
    internal sealed class SignedDataInfo
    {
        internal SignedDataInfo(byte[] der)
        {
            Asn1.Node cms = Asn1.Parse(der);
            if (cms.Tag != Asn1.Sequence || cms.Child(0, Asn1.Oid).ToOid() != PdfLib.Signer.SignedData)
            {
                throw new Asn1.Asn1Exception("not CMS signed data");
            }
            Asn1.Node signedData = cms.Child(1, 0xA0).Child(0, Asn1.Sequence);
            List<Asn1.Node> parts = signedData.Children();
            Asn1.Node contentInfo = signedData.Child(2);
            ContentType = contentInfo.Child(0, Asn1.Oid).ToOid();
            Content = contentInfo.Children().Count > 1 ? contentInfo.Child(1, 0xA0).Child(0, Asn1.OctetString).Content : null;
            var found = new List<CertificateInfo>();
            foreach (Asn1.Node part in parts.Skip(3))
            {
                if (part.Tag != 0xA0) // [0] certificates
                {
                    continue;
                }
                foreach (Asn1.Node item in part.Children().Where(item => item.Tag == Asn1.Sequence))
                {
                    try
                    {
                        found.Add(CertificateInfo.FromDer(item.Raw));
                    }
                    catch (ArgumentException)
                    {
                        // another kind of certificate, or a damaged one
                    }
                }
            }
            Certificates = found;
            Asn1.Node infos = parts[^1];
            if (infos.Tag != Asn1.Set || infos.Children().Count == 0)
            {
                throw new Asn1.Asn1Exception("no signer");
            }
            Asn1.Node info = infos.Child(0, Asn1.Sequence);
            Asn1.Node sid = info.Child(1);
            if (info.Child(2).Tag != Asn1.Sequence)
            {
                throw new Asn1.Asn1Exception("bad digest algorithm");
            }
            if (sid.Tag == Asn1.Sequence) // issuerAndSerialNumber
            {
                byte[] issuer = sid.Child(0).Raw;
                BigInteger serial = sid.Child(1, Asn1.Integer).ToBigInteger();
                Cert = found.Find(c => c.IssuerRaw.AsSpan().SequenceEqual(issuer) && c.SerialNumber == serial);
            }
            else if (sid.Tag == 0x80) // [0] subjectKeyIdentifier
            {
                byte[] keyId = sid.Content;
                Cert = found.Find(c => c.KeyId is not null && c.KeyId.AsSpan().SequenceEqual(keyId));
            }
            Digest = DigestByOid(info.Child(2).Child(0, Asn1.Oid).ToOid());
            int i = 3;
            if (info.Child(i).Tag == 0xA0)
            {
                Attributes = info.Child(i);
                i++;
            }
            Algorithm = info.Child(i).Child(0, Asn1.Oid).ToOid();
            if (Attributes is null && PostQuantum.Schemes.ContainsKey(Algorithm))
            {
                Digest = null; // the message itself is signed, and this says nothing (RFC 9882, 3.3)
            }
            if (Algorithm == CertificateInfo.RsassaPss && info.Child(i).Children().Count > 1)
            {
                PssParameters = Pss.Read(info.Child(i).Child(1));
            }
            Signature = info.Child(i + 1).ToOctets();
            foreach (Asn1.Node extra in info.Children().Skip(i + 2).Where(extra => extra.Tag == 0xA1)) // [1] unsigned attributes
            {
                foreach (Asn1.Node attribute in extra.Children())
                {
                    if (attribute.Child(0, Asn1.Oid).ToOid() == SignatureTimeStamp)
                    {
                        TimestampToken = attribute.Child(1, Asn1.Set).Child(0).Raw;
                    }
                }
            }
        }

        internal string ContentType { get; }

        /// <summary>The encapsulated content, or null.</summary>
        internal byte[]? Content { get; }

        internal IReadOnlyList<CertificateInfo> Certificates { get; }

        internal CertificateInfo? Cert { get; }

        internal string? Digest { get; }

        internal Asn1.Node? Attributes { get; }

        internal string Algorithm { get; }

        /// <summary>Null if the algorithm is not RSA-PSS, or these are not supported.</summary>
        internal Pss.Parameters? PssParameters { get; }

        internal byte[] Signature { get; }

        internal byte[]? TimestampToken { get; }

        /// <summary>Once it is checked.</summary>
        internal TimestampInfo? Timestamp { get; set; }

        /// <summary>
        /// False if the signed attributes name another signing certificate than <paramref name="cert"/>
        /// (RFC 5035, 5.4). They are signed, and the certificates are not.
        /// </summary>
        private bool NamesCertificate(CertificateInfo cert)
        {
            var hashes = new Dictionary<string, byte[]>();
            try
            {
                foreach (Asn1.Node attribute in Attributes?.Children() ?? new List<Asn1.Node>())
                {
                    string kind = attribute.Child(0, Asn1.Oid).ToOid();
                    bool first = kind == "1.2.840.113549.1.9.16.2.12"; // of RFC 2634, always SHA-1
                    if (!first && kind != PdfLib.Signer.SigningCertificateV2)
                    {
                        continue;
                    }
                    Asn1.Node id = attribute.Child(1, Asn1.Set).Child(0).Child(0).Child(0); // the first ESSCertID
                    string? named = first ? "SHA-1" : "SHA-256";
                    int at = 0;
                    if (id.Child(0).Tag == Asn1.Sequence)
                    {
                        named = DigestByOid(id.Child(0).Child(0, Asn1.Oid).ToOid());
                        at = 1;
                    }
                    if (named is null)
                    {
                        continue;
                    }
                    if (!hashes.TryGetValue(named, out byte[]? hash))
                    {
                        hashes[named] = hash = PdfLib.Signer.Hash(named, cert.Der);
                    }
                    if (!id.Child(at).ToOctets().AsSpan().SequenceEqual(hash))
                    {
                        return false;
                    }
                }
            }
            catch (Asn1.Asn1Exception)
            {
                // not readable: it names none
            }
            return true;
        }

        /// <summary>Whether the content is what was signed, whether the signature matches, and why not.</summary>
        internal (bool Intact, bool Valid, string? Problem) Verify(Signed signed)
        {
            PostQuantum.IScheme? pq = PostQuantum.Schemes.GetValueOrDefault(Algorithm);
            if (Digest is null && (pq is null || Attributes is not null))
            {
                return (false, false, "the digest algorithm is not supported");
            }
            string digest = Digest ?? ""; // none is needed then
            string? ecdsaDigest = Ec.EcdsaWith.FirstOrDefault(entry => entry.Value == Algorithm).Key;
            if (Algorithm == Ec.EcPublicKey)
            {
                ecdsaDigest = digest;
            }
            if (Algorithm == CertificateInfo.RsassaPss)
            {
                if (PssParameters?.Digest != digest) // the same digest (RFC 4056, 3)
                {
                    return (false, false, "the RSA-PSS parameters are not supported");
                }
            }
            else if (pq is null && ecdsaDigest is null && Algorithm != CertificateInfo.Rsa
                && Algorithm != PdfLib.Signer.Digests[digest].RsaOid)
            {
                return (false, false, $"the signature algorithm {Algorithm} is not supported");
            }
            bool? intact;
            byte[] message;
            if (Attributes is not null)
            {
                byte[] actual = signed.Hash(digest);
                byte[]? found = null;
                try
                {
                    foreach (Asn1.Node attribute in Attributes.Children())
                    {
                        if (attribute.Child(0, Asn1.Oid).ToOid() == PdfLib.Signer.MessageDigest)
                        {
                            found = attribute.Child(1, Asn1.Set).Child(0).ToOctets();
                        }
                    }
                }
                catch (Asn1.Asn1Exception)
                {
                    // no readable digest: not intact
                }
                intact = found is not null && found.AsSpan().SequenceEqual(actual);
                message = Attributes.Raw;
                message[0] = Asn1.Set; // the attributes are signed as a SET (RFC 5652, 5.4)
            }
            else
            {
                intact = null; // only the signature itself can tell
                message = signed.Bytes();
            }
            if (Cert is not CertificateInfo cert)
            {
                return (intact == true, false, "the signer's certificate is not in the signature");
            }
            if (!NamesCertificate(cert))
            {
                return (intact == true, false, "the signature names another certificate as its signer's");
            }
            bool verified;
            if (ecdsaDigest is not null)
            {
                if (cert.EcCurve is not Ec.Curve curve || cert.EcPoint is not Ec.Point point)
                {
                    return (intact == true, false, "the signer's key is not an EC key on P-256, P-384 or P-521");
                }
                verified = Ec.Verify(curve, point, ecdsaDigest, message, Signature);
            }
            else if (pq is not null)
            {
                if (cert.PqKey is not PostQuantum.PublicKey key || key.Scheme != pq)
                {
                    return (intact == true, false, $"the signer's key is not an {pq.Name} key");
                }
                verified = key.Verify(message, Signature);
            }
            else if (cert.RsaModulus is not BigInteger modulus || cert.RsaExponent is not BigInteger exponent)
            {
                return (intact == true, false, "the signer's key is not an RSA key");
            }
            else if (!RsaSupported(modulus, exponent))
            {
                return (intact == true, false, "the size of the signer's RSA key is not supported");
            }
            else if (PssParameters is { } pss)
            {
                verified = Pss.Allowed(cert, pss) && Pss.Verify(modulus, exponent, pss, message, Signature);
            }
            else if (cert.PssOnly)
            {
                verified = false;
            }
            else
            {
                verified = RsaVerify(modulus, exponent, digest, message, Signature);
            }
            intact ??= verified;
            if (intact != true)
            {
                return (false, false, "the document was changed after it was signed");
            }
            if (!verified)
            {
                return (true, false, "the signature does not match the signer's certificate");
            }
            return (true, true, null);
        }
    }

    // -- time stamps -----------------------------------------------------------------------

    internal const string SignatureTimeStamp = "1.2.840.113549.1.9.16.2.14"; // id-aa-signatureTimeStampToken
    private const string RevocationInfo = "1.2.840.113583.1.1.8"; // what Adobe's programs keep with a signature
    internal const string TstInfo = "1.2.840.113549.1.9.16.1.4"; // id-ct-TSTInfo

    private static readonly System.Text.RegularExpressions.Regex GeneralizedTimePattern = new(
        @"^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?:[.,](\d{1,9}))?Z\z", System.Text.RegularExpressions.RegexOptions.CultureInvariant);

    /// <summary>A GeneralizedTime in UTC, as RFC 3161 writes it: YYYYMMDDHHMMSS[.f...]Z.</summary>
    private static DateTimeOffset GeneralizedTime(Asn1.Node node)
    {
        var m = GeneralizedTimePattern.Match(Encoding.Latin1.GetString(node.Content));
        if (node.Tag != 0x18 || !m.Success)
        {
            throw new Asn1.Asn1Exception("bad time");
        }
        int Part(int i) => int.Parse(m.Groups[i].Value, CultureInfo.InvariantCulture);
        string fraction = m.Groups[7].Success ? m.Groups[7].Value : "0";
        int micro = int.Parse((fraction + "000000")[..6], CultureInfo.InvariantCulture);
        try
        {
            return new DateTimeOffset(Part(1), Part(2), Part(3), Part(4), Part(5), Part(6), TimeSpan.Zero).AddTicks(micro * 10L);
        }
        catch (ArgumentOutOfRangeException)
        {
            throw new Asn1.Asn1Exception("bad time");
        }
    }

    /// <summary>
    /// A time as certificates have it (RFC 5280, 4.1.2.5): a UTCTime, whose years are from 1950 to 2049, or a
    /// GeneralizedTime; null if it is neither.
    /// </summary>
    internal static DateTimeOffset? CertificateTime(Asn1.Node node)
    {
        try
        {
            if (node.Tag == 0x17)
            {
                byte[] content = node.Content;
                string century = content.Length > 0 && content[0] >= '5' ? "19" : "20";
                node = Asn1.Parse(Asn1.Tlv(0x18, Asn1.Concat(Encoding.ASCII.GetBytes(century), content)));
            }
            return GeneralizedTime(node);
        }
        catch (Asn1.Asn1Exception)
        {
            return null;
        }
    }

    /// <summary>
    /// The OCSP responses and revocation lists that a signature itself has, in a signed attribute (12.8.3.3.2).
    /// </summary>
    internal static (List<byte[]> OcspResponses, List<byte[]> Crls) OptionalRevocation(PdfReader reader, SignatureInfo signature)
    {
        var responses = new List<byte[]>();
        var crls = new List<byte[]>();
        PdfDictionary? value = Forms.FieldNodes(reader).Where(node => node.Name == signature.Name)
            .Select(node => node.Get("V")).OfType<PdfDictionary>().FirstOrDefault();
        try
        {
            Asn1.Node? attributes = reader.Resolve(value?.Get("Contents")) is PdfString contents
                ? new SignedDataInfo(contents.Value.ToArray()).Attributes : null;
            foreach (Asn1.Node attribute in attributes?.Children() ?? new List<Asn1.Node>())
            {
                if (attribute.Child(0, Asn1.Oid).ToOid() != RevocationInfo)
                {
                    continue;
                }
                foreach (Asn1.Node part in attribute.Child(1, Asn1.Set).Child(0, Asn1.Sequence).Children())
                {
                    if (part.Tag is 0xA0 or 0xA1)
                    {
                        (part.Tag == 0xA0 ? crls : responses).AddRange(
                            part.Child(0, Asn1.Sequence).Children().Select(item => item.Raw));
                    }
                }
            }
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException)
        {
            // what was found until there
        }
        return (responses, crls);
    }

    /// <summary>A time stamp token (a CMS SignedData of a TSTInfo, RFC 3161, 2.4.2), read.</summary>
    internal sealed class Token
    {
        private readonly SignedDataInfo? _signedData; // null if it cannot be read
        private readonly byte[] _hashed = Array.Empty<byte>();
        private readonly TimestampInfo _info; // but for the check

        internal Token(byte[] token)
        {
            try
            {
                var sd = new SignedDataInfo(token);
                if (sd.ContentType != TstInfo || sd.Content is null)
                {
                    throw new Asn1.Asn1Exception("not a time stamp token");
                }
                Asn1.Node info = Asn1.Parse(sd.Content);
                string policy = info.Child(1, Asn1.Oid).ToOid();
                Asn1.Node imprint = info.Child(2, Asn1.Sequence);
                string? digest = DigestByOid(imprint.Child(0, Asn1.Sequence).Child(0, Asn1.Oid).ToOid());
                _hashed = imprint.Child(1, Asn1.OctetString).Content;
                BigInteger serial = info.Child(3, Asn1.Integer).ToBigInteger();
                DateTimeOffset time = GeneralizedTime(info.Child(4));
                string authority = sd.Cert is null ? "" : sd.Cert.CommonName.Length > 0 ? sd.Cert.CommonName : sd.Cert.Subject;
                _info = new TimestampInfo(time, authority, policy, serial, digest, false, false, null, sd.Certificates, sd.Cert);
                _signedData = sd;
            }
            catch (Asn1.Asn1Exception e)
            {
                _info = new TimestampInfo(null, "", "", BigInteger.Zero, null, false, false,
                    "the time stamp token cannot be read: " + e.Message, Array.Empty<CertificateInfo>(), null);
            }
        }

        /// <summary>What the token is worth as a time stamp of <paramref name="data"/>.</summary>
        internal TimestampInfo Check(Signed data)
        {
            if (_signedData is null)
            {
                return _info;
            }
            if (_info.Digest is null)
            {
                return _info with { Problem = "the time stamp's digest algorithm is not supported" };
            }
            if (!data.Hash(_info.Digest).AsSpan().SequenceEqual(_hashed))
            {
                return _info with { Problem = "the time stamp is for other data" };
            }
            var (_, valid, problem) = _signedData.Verify(Signed.All(_signedData.Content!));
            return valid ? _info with { Intact = true, Valid = true }
                : _info with { Intact = true, Problem = "the time stamp token is not valid: " + problem };
        }
    }

    // -- writing ---------------------------------------------------------------------------

    /// <summary>
    /// The signature dictionary (12.8.1, Table 252), with room for the byte range and the
    /// signature, which are filled in when the file is written.
    /// </summary>
    internal static PdfDictionary SignatureDictionary(Signer signer, DateTimeOffset time, string? reason,
        string? location, string? contactInfo, TimestampAuthority? timestamp = null, Certification? certify = null,
        FieldLock? locks = null, PdfReference? catalog = null)
    {
        PdfDictionary d = new PdfDictionary()
            .Set("Type", new PdfName("Sig"))
            .Set("Filter", new PdfName("Adobe.PPKLite"))
            .Set("SubFilter", new PdfName("ETSI.CAdES.detached"))
            .Set("ByteRange", new PdfArray(new object[] { 0L, Placeholder, Placeholder, Placeholder }))
            .Set("Contents", new PdfString(new byte[signer.ContentsSize(timestamp)], hex: true))
            .Set("M", new PdfString(Encoding.ASCII.GetBytes(PdfDate(time))));
        if (signer.Certificate.CommonName.Length > 0)
        {
            d.Set("Name", PdfString.Text(signer.Certificate.CommonName));
        }
        if (reason is not null)
        {
            d.Set("Reason", PdfString.Text(reason));
        }
        if (location is not null)
        {
            d.Set("Location", PdfString.Text(location));
        }
        if (contactInfo is not null)
        {
            d.Set("ContactInfo", PdfString.Text(contactInfo));
        }
        var references = new PdfArray();
        if (certify is Certification changes) // the DocMDP transform (12.8.2.2)
        {
            references.Add(new PdfDictionary().Set("Type", new PdfName("SigRef"))
                .Set("TransformMethod", new PdfName("DocMDP"))
                .Set("TransformParams", new PdfDictionary().Set("Type", new PdfName("TransformParams"))
                    .Set("P", (int)changes).Set("V", new PdfName("1.2"))));
        }
        if (locks is not null) // the FieldMDP transform (12.8.2.4), of the whole document
        {
            references.Add(new PdfDictionary().Set("Type", new PdfName("SigRef"))
                .Set("TransformMethod", new PdfName("FieldMDP"))
                .Set("TransformParams", locks.Dictionary("TransformParams").Set("V", new PdfName("1.2")))
                .Set("Data", catalog));
        }
        if (references.Count > 0)
        {
            d.Set("Reference", references);
        }
        return d;
    }

    private static int IndexOf(byte[] data, string text, int from)
    {
        int found = data.AsSpan(from).IndexOf(Encoding.ASCII.GetBytes(text));
        if (found < 0)
        {
            throw new InvalidOperationException($"'{text}' is missing from the signature dictionary");
        }
        return from + found;
    }

    /// <summary>
    /// The dictionary of a document time stamp (ISO 32000-2, 12.8.5), with room for the byte range
    /// and the token, which are filled in when the file is written.
    /// </summary>
    internal static PdfDictionary TimestampDictionary(TimestampAuthority timestamp) => new PdfDictionary()
        .Set("Type", new PdfName("DocTimeStamp"))
        .Set("Filter", new PdfName("Adobe.PPKLite"))
        .Set("SubFilter", new PdfName("ETSI.RFC3161"))
        .Set("ByteRange", new PdfArray(new object[] { 0L, Placeholder, Placeholder, Placeholder }))
        .Set("Contents", new PdfString(new byte[timestamp.Size], hex: true));

    /// <summary>
    /// Fills in the byte range of the signature dictionary written at <paramref name="offset"/>;
    /// returns the start and end of the Contents string.
    /// </summary>
    private static (int Start, int End) ByteRange(byte[] output, int offset)
    {
        int marker = IndexOf(output, "/ByteRange [", offset) + "/ByteRange ".Length;
        int close = IndexOf(output, "]", marker) + 1;
        int holeStart = IndexOf(output, "/Contents <", offset) + "/Contents ".Length;
        int holeEnd = IndexOf(output, ">", holeStart) + 1;
        string ranges = $"[0 {holeStart} {holeEnd} {output.Length - holeEnd}";
        byte[] text = Encoding.ASCII.GetBytes(ranges + new string(' ', close - marker - ranges.Length - 1) + "]");
        text.CopyTo(output, marker);
        return (holeStart, holeEnd);
    }

    private static void Fill(byte[] output, (int Start, int End) hole, byte[] der, string what)
    {
        byte[] value = Encoding.ASCII.GetBytes(Convert.ToHexString(der));
        int room = hole.End - hole.Start - 2;
        if (value.Length > room)
        {
            throw new InvalidOperationException(
                $"the {what} ({der.Length} bytes) does not fit the room left for it ({room / 2} bytes)");
        }
        value.CopyTo(output, hole.Start + 1);
        output.AsSpan(hole.Start + 1 + value.Length, room - value.Length).Fill((byte)'0'); // zeros pad a shorter one
    }

    /// <summary>
    /// Fills in the byte range and the signature of the signature dictionary written at
    /// <paramref name="offset"/>: everything else in <paramref name="output"/> is final.
    /// </summary>
    internal static void Finish(byte[] output, int offset, Signer signer, TimestampAuthority? timestamp = null)
    {
        var hole = ByteRange(output, offset);
        byte[] digestValue = Signer.Hash(signer.Digest, output[..hole.Start], output[hole.End..]);
        Fill(output, hole, signer.Cms(digestValue, null, timestamp),
            timestamp is null ? "signature" : "signature and its time stamp");
    }

    /// <summary>Fills in the byte range and the token of the document time stamp written at <paramref name="offset"/>.</summary>
    internal static void FinishTimestamp(byte[] output, int offset, TimestampAuthority timestamp)
    {
        var hole = ByteRange(output, offset);
        Fill(output, hole, timestamp.Stamp(Asn1.Concat(output[..hole.Start], output[hole.End..])), "time stamp token");
    }

    /// <summary><paramref name="text"/> in a standard font's encoding, with ? for what it cannot show.</summary>
    private static byte[] Shown(StandardFont font, string text)
    {
        var output = new List<byte>();
        foreach (Rune rune in text.EnumerateRunes())
        {
            try
            {
                output.AddRange(font.Encode(rune.ToString()));
            }
            catch (ArgumentException)
            {
                output.Add((byte)'?');
            }
        }
        return output.ToArray();
    }

    /// <summary>What a visible signature shows: who signed, when, and why and where if given.</summary>
    internal static List<string> AppearanceLines(Signer signer, DateTimeOffset time, string? reason, string? location)
    {
        string date = PdfDate(time); // D:YYYYMMDDHHmmSS+HH'mm'
        CertificateInfo cert = signer.Certificate;
        var lines = new List<string>
        {
            "Digitally signed by " + (cert.CommonName.Length == 0 ? cert.Subject : cert.CommonName),
            $"Date: {date[2..6]}-{date[6..8]}-{date[8..10]} {date[10..12]}:{date[12..14]}:{date[14..16]} {date[16..19]}:{date[20..22]}",
        };
        if (!string.IsNullOrEmpty(reason))
        {
            lines.Add("Reason: " + reason);
        }
        if (!string.IsNullOrEmpty(location))
        {
            lines.Add("Location: " + location);
        }
        return lines;
    }

    /// <summary>The lines in Helvetica (resource name Helv), as large as fits, at most 12 points.</summary>
    internal static byte[] Appearance(IReadOnlyList<string> lines, double width, double height)
    {
        StandardFont font = StandardFont.Of("Helvetica");
        var codes = lines.Select(line => Shown(font, line)).ToList();
        double widest = codes.Max(c => font.CodeWidth(c)) / 1000.0;
        double size = Math.Min(12.0, (height - 4) / (codes.Count * 1.2));
        if (widest > 0)
        {
            size = Math.Min(size, (width - 4) / widest);
        }
        size = Math.Max(size, 1.0);
        var c = new ContentBuilder();
        c.BeginText().SetFont("Helv", size).Raw(Encoding.ASCII.GetBytes("0 g"));
        double baseline = height - 2 - font.Ascent * size / 1000;
        foreach (byte[] line in codes)
        {
            c.SetTextMatrix(1, 0, 0, 1, 2, baseline);
            c.ShowText(line);
            baseline -= size * 1.2;
        }
        c.EndText();
        return c.Data;
    }
}
