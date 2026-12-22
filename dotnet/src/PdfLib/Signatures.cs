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

    private static bool RsaVerify(BigInteger n, BigInteger e, string digest, byte[] message, byte[] signature)
    {
        int size = (int)((n.GetBitLength() + 7) / 8);
        if (n.GetBitLength() > MaxRsaBits || e.GetBitLength() > MaxRsaBits || e < 3 || signature.Length != size)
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
        var output = new List<SignatureInfo>();
        foreach (Forms.Node node in Forms.FieldNodes(reader))
        {
            if (!new PdfName("Sig").Equals(node.Get("FT")))
            {
                continue;
            }
            if (node.Get("V") is PdfDictionary value)
            {
                output.Add(Check(reader, node.Name, value));
            }
        }
        return output;
    }

    private static string? OptionalText(PdfReader reader, PdfDictionary d, string key) =>
        reader.Resolve(d.Get(key)) is PdfString s ? s.ToText() : null;

    internal static string? DigestByOid(string oid) =>
        Signer.Digests.FirstOrDefault(entry => entry.Value.Oid == oid).Key;

    private static bool IsHex(byte b) => b is >= (byte)'0' and <= (byte)'9' or >= (byte)'a' and <= (byte)'f'
        or >= (byte)'A' and <= (byte)'F';

    private static bool Blank(byte b) => b is (byte)'\r' or (byte)'\n' or (byte)'\t' or (byte)' ' or 0 or 0x0C;

    /// <summary>
    /// The certification signature the catalog's Perms name (12.8.4), and what it lets others change;
    /// null if there is none. A value that means nothing is taken as the strictest.
    /// </summary>
    internal static (Certification Allowed, PdfDictionary Signature)? ReadCertification(PdfReader reader)
    {
        if (reader.Resolve(reader.Catalog.Get("Perms")) is not PdfDictionary perms
            || reader.Resolve(perms.Get("DocMDP")) is not PdfDictionary signature
            || reader.Resolve(signature.Get("Reference")) is not PdfArray references)
        {
            return null;
        }
        foreach (PdfObject item in references)
        {
            if (reader.Resolve(item) is not PdfDictionary reference
                || reader.Resolve(reference.Get("TransformMethod")) is not PdfName { Value: "DocMDP" })
            {
                continue;
            }
            PdfObject? p = reader.Resolve(reference.Get("TransformParams")) is PdfDictionary parameters
                ? reader.Resolve(parameters.Get("P")) : null;
            return (p switch
            {
                null or PdfNull => Certification.FormFilling, // the default
                PdfInteger { Value: 2 } => Certification.FormFilling,
                PdfInteger { Value: 3 } => Certification.Annotations,
                _ => Certification.NoChanges,
            }, signature);
        }
        return null;
    }

    private static SignatureInfo Check(PdfReader reader, string name, PdfDictionary d)
    {
        byte[] data = reader.RawData;
        string sub = reader.Resolve(d.Get("SubFilter")) is PdfName n ? n.Value : "";
        string? timeText = OptionalText(reader, d, "M");
        var ranges = new List<long>();
        int count = 0;
        if (reader.Resolve(d.Get("ByteRange")) is PdfArray array)
        {
            foreach (PdfObject item in array)
            {
                count++;
                if (reader.Resolve(item) is PdfInteger i)
                {
                    ranges.Add(i.Value);
                }
            }
        }
        string signer = "";
        IReadOnlyList<CertificateInfo> certificates = Array.Empty<CertificateInfo>();
        CertificateInfo? cert = null;
        long signedLength = 0;
        bool covers = false;
        TimestampInfo? timestamp = null;
        DateTimeOffset? signingTime = string.IsNullOrEmpty(timeText) ? null : ParsePdfDate(timeText);
        Certification? certification = null;
        if (ReadCertification(reader) is var (allowed, certifying) && reader.Resolve(d.Get("Contents")) is PdfString own
            && reader.Resolve(certifying.Get("Contents")) is PdfString named && own.Value.Span.SequenceEqual(named.Value.Span))
        {
            certification = allowed;
        }
        SignatureInfo Done(string? problem, bool intact, bool valid) => new(name, signer, signingTime,
            OptionalText(reader, d, "Reason"), OptionalText(reader, d, "Location"), OptionalText(reader, d, "ContactInfo"),
            sub, ranges.ToArray(), signedLength, covers, intact, valid, problem, certificates, cert, timestamp,
            certification);

        if (ranges.Count != 4 || count != 4 || ranges[0] != 0 || ranges.Any(v => v < 0))
        {
            return Done("the byte range is not two parts that start at the beginning of the file", false, false);
        }
        long holeStart = ranges[0] + ranges[1];
        long holeEnd = ranges[2];
        long end = ranges[2] + ranges[3];
        if (!(holeStart < holeEnd && holeEnd <= end && end <= data.Length))
        {
            return Done("the byte range is outside the file", false, false);
        }
        byte[] hole = data[(int)holeStart..(int)holeEnd];
        bool hexOnly = hole.Length >= 2 && hole[0] == '<' && hole[^1] == '>' && hole.Length % 2 == 0
            && hole[1..^1].All(IsHex);
        if (!hexOnly || reader.Resolve(d.Get("Contents")) is not PdfString contents
            || !Convert.FromHexString(Encoding.ASCII.GetString(hole, 1, hole.Length - 2)).AsSpan()
                .SequenceEqual(contents.Value.Span))
        {
            return Done("the bytes left out of the byte range are not the signature's Contents", false, false);
        }
        covers = data.AsSpan((int)end).ToArray().All(Blank);
        signedLength = end;
        byte[] signed = Asn1.Concat(data[..(int)holeStart], data[(int)holeEnd..(int)end]);
        if (sub == "ETSI.RFC3161") // a document time stamp (ISO 32000-2, 12.8.5)
        {
            TimestampInfo stamp = CheckToken(contents.Value.ToArray(), signed);
            signer = stamp.Authority;
            certificates = stamp.Certificates;
            cert = stamp.Certificate;
            timestamp = stamp;
            signingTime = stamp.Time;
            return Done(stamp.Problem, stamp.Intact, stamp.Valid);
        }
        if (sub is not ("adbe.pkcs7.detached" or "ETSI.CAdES.detached"))
        {
            return Done($"signatures of the kind {(sub.Length == 0 ? "(none)" : sub)} are not supported", false, false);
        }
        SignedDataInfo sd;
        try
        {
            sd = new SignedDataInfo(contents.Value.ToArray());
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            return Done("the signature cannot be read: " + e.Message, false, false);
        }
        signer = sd.Cert?.CommonName ?? "";
        certificates = sd.Certificates;
        cert = sd.Cert;
        if (sd.TimestampToken is not null)
        {
            timestamp = CheckToken(sd.TimestampToken, sd.Signature);
        }
        var (intact, valid, problem) = sd.Verify(signed);
        return Done(problem, intact, valid);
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
            Asn1.Node contentInfo = parts[2];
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
            List<Asn1.Node> fields = infos.Child(0, Asn1.Sequence).Children();
            Asn1.Node sid = fields[1];
            if (fields[2].Tag != Asn1.Sequence)
            {
                throw new Asn1.Asn1Exception("bad digest algorithm");
            }
            foreach (CertificateInfo candidate in found)
            {
                if (sid.Tag == Asn1.Sequence)
                {
                    if (candidate.IssuerRaw.AsSpan().SequenceEqual(sid.Child(0).Raw)
                        && candidate.SerialNumber == sid.Child(1, Asn1.Integer).ToBigInteger())
                    {
                        Cert = candidate;
                        break;
                    }
                }
                else if (sid.Tag == 0x80 && candidate.KeyId is byte[] keyId && keyId.AsSpan().SequenceEqual(sid.Content))
                {
                    Cert = candidate; // [0] subjectKeyIdentifier
                    break;
                }
            }
            Digest = DigestByOid(fields[2].Child(0, Asn1.Oid).ToOid());
            int i = 3;
            if (fields[i].Tag == 0xA0)
            {
                Attributes = fields[i];
                i++;
            }
            Algorithm = fields[i].Child(0, Asn1.Oid).ToOid();
            if (Algorithm == CertificateInfo.RsassaPss && fields[i].Children().Count > 1)
            {
                PssParameters = Pss.Read(fields[i].Child(1));
            }
            Signature = fields[i + 1].ToOctets();
            foreach (Asn1.Node extra in fields.Skip(i + 2).Where(extra => extra.Tag == 0xA1)) // [1] unsigned attributes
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

        /// <summary>
        /// False if the signed attributes name another signing certificate than <paramref name="cert"/>
        /// (RFC 5035, 5.4). They are signed, and the certificates are not.
        /// </summary>
        private bool NamesCertificate(CertificateInfo cert)
        {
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
                    if (named is not null && !id.Child(at).ToOctets().AsSpan().SequenceEqual(PdfLib.Signer.Hash(named, cert.Der)))
                    {
                        return false;
                    }
                }
            }
            catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
            {
                // not readable: it names none
            }
            return true;
        }

        /// <summary>Whether the content is what was signed, whether the signature matches, and why not.</summary>
        internal (bool Intact, bool Valid, string? Problem) Verify(byte[] signed)
        {
            if (Digest is not string digest)
            {
                return (false, false, "the digest algorithm is not supported");
            }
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
            else if (Algorithm != CertificateInfo.Rsa && Algorithm != PdfLib.Signer.Digests[digest].RsaOid && ecdsaDigest is null)
            {
                return (false, false, $"the signature algorithm {Algorithm} is not supported");
            }
            byte[] actual = PdfLib.Signer.Hash(digest, signed);
            bool? intact;
            byte[] message;
            if (Attributes is not null)
            {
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
                catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
                {
                    // no readable digest: not intact
                }
                intact = found is not null && found.AsSpan().SequenceEqual(actual);
                message = (byte[])Attributes.Raw.Clone();
                message[0] = Asn1.Set; // the attributes are signed as a SET (RFC 5652, 5.4)
            }
            else
            {
                intact = null; // only the signature itself can tell
                message = signed;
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
            else if (cert.RsaModulus is not BigInteger modulus || cert.RsaExponent is not BigInteger exponent)
            {
                return (intact == true, false, "the signer's key is not an RSA key");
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
    internal const string TstInfo = "1.2.840.113549.1.9.16.1.4"; // id-ct-TSTInfo

    private static readonly System.Text.RegularExpressions.Regex GeneralizedTimePattern = new(
        @"^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(?:[.,](\d{1,9}))?Z$", System.Text.RegularExpressions.RegexOptions.CultureInvariant);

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

    /// <summary>Checks the time stamp token <paramref name="token"/> (RFC 3161, 2.4.2) of <paramref name="data"/>.</summary>
    internal static TimestampInfo CheckToken(byte[] token, byte[] data)
    {
        SignedDataInfo sd;
        string policy;
        string? digest;
        byte[] hashed;
        BigInteger serial;
        DateTimeOffset time;
        try
        {
            sd = new SignedDataInfo(token);
            if (sd.ContentType != TstInfo || sd.Content is null)
            {
                throw new Asn1.Asn1Exception("not a time stamp token");
            }
            Asn1.Node info = Asn1.Parse(sd.Content);
            policy = info.Child(1, Asn1.Oid).ToOid();
            Asn1.Node imprint = info.Child(2, Asn1.Sequence);
            digest = DigestByOid(imprint.Child(0, Asn1.Sequence).Child(0, Asn1.Oid).ToOid());
            hashed = imprint.Child(1, Asn1.OctetString).Content;
            serial = info.Child(3, Asn1.Integer).ToBigInteger();
            time = GeneralizedTime(info.Child(4));
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            return new TimestampInfo(null, "", "", BigInteger.Zero, null, false, false,
                "the time stamp token cannot be read: " + e.Message, Array.Empty<CertificateInfo>(), null);
        }
        CertificateInfo? cert = sd.Cert;
        string authority = cert is null ? "" : cert.CommonName.Length > 0 ? cert.CommonName : cert.Subject;
        if (digest is null)
        {
            return new TimestampInfo(time, authority, policy, serial, null, false, false,
                "the time stamp's digest algorithm is not supported", sd.Certificates, cert);
        }
        if (!PdfLib.Signer.Hash(digest, data).AsSpan().SequenceEqual(hashed))
        {
            return new TimestampInfo(time, authority, policy, serial, digest, false, false,
                "the time stamp is for other data", sd.Certificates, cert);
        }
        var (_, valid, problem) = sd.Verify(sd.Content);
        if (!valid)
        {
            return new TimestampInfo(time, authority, policy, serial, digest, true, false,
                "the time stamp token is not valid: " + problem, sd.Certificates, cert);
        }
        return new TimestampInfo(time, authority, policy, serial, digest, true, true, null, sd.Certificates, cert);
    }

    // -- writing ---------------------------------------------------------------------------

    /// <summary>
    /// The signature dictionary (12.8.1, Table 252), with room for the byte range and the
    /// signature, which are filled in when the file is written.
    /// </summary>
    internal static PdfDictionary SignatureDictionary(Signer signer, DateTimeOffset time, string? reason,
        string? location, string? contactInfo, TimestampAuthority? timestamp = null, Certification? certify = null)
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
        if (certify is Certification changes) // the DocMDP transform (12.8.2.2)
        {
            d.Set("Reference", new PdfArray(new object[]
            {
                new PdfDictionary().Set("Type", new PdfName("SigRef")).Set("TransformMethod", new PdfName("DocMDP"))
                    .Set("TransformParams", new PdfDictionary().Set("Type", new PdfName("TransformParams"))
                        .Set("P", (int)changes).Set("V", new PdfName("1.2"))),
            }));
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
