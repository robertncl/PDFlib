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
                if (hours < 24 && mins < 60)
                {
                    zone = new TimeSpan(hours, mins, 0);
                    if (rest[0] == '-')
                    {
                        zone = -zone;
                    }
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

    private static string? DigestByOid(string oid) =>
        Signer.Digests.FirstOrDefault(entry => entry.Value.Oid == oid).Key;

    private static bool IsHex(byte b) => b is >= (byte)'0' and <= (byte)'9' or >= (byte)'a' and <= (byte)'f'
        or >= (byte)'A' and <= (byte)'F';

    private static bool Blank(byte b) => b is (byte)'\r' or (byte)'\n' or (byte)'\t' or (byte)' ' or 0 or 0x0C;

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
        DateTimeOffset? signingTime = string.IsNullOrEmpty(timeText) ? null : ParsePdfDate(timeText);
        SignatureInfo Done(string? problem, bool intact, bool valid) => new(name, signer, signingTime,
            OptionalText(reader, d, "Reason"), OptionalText(reader, d, "Location"), OptionalText(reader, d, "ContactInfo"),
            sub, ranges.ToArray(), signedLength, covers, intact, valid, problem, certificates, cert);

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
        if (sub is not ("adbe.pkcs7.detached" or "ETSI.CAdES.detached"))
        {
            return Done($"signatures of the kind {(sub.Length == 0 ? "(none)" : sub)} are not supported", false, false);
        }
        string? digest;
        Asn1.Node? attributes = null;
        string algorithm;
        byte[] signature;
        var found = new List<CertificateInfo>();
        try
        {
            Asn1.Node cms = Asn1.Parse(contents.Value.ToArray());
            if (cms.Tag != Asn1.Sequence || cms.Child(0, Asn1.Oid).ToOid() != Signer.SignedData)
            {
                throw new Asn1.Asn1Exception("not CMS signed data");
            }
            Asn1.Node signedData = cms.Child(1, 0xA0).Child(0, Asn1.Sequence);
            List<Asn1.Node> parts = signedData.Children();
            foreach (Asn1.Node part in parts.Skip(3))
            {
                if (part.Tag != 0xA0) // [0] certificates
                {
                    continue;
                }
                foreach (Asn1.Node item in part.Children())
                {
                    if (item.Tag == Asn1.Sequence)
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
            }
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
                        cert = candidate;
                        break;
                    }
                }
                else if (sid.Tag == 0x80 && candidate.KeyId is byte[] keyId && keyId.AsSpan().SequenceEqual(sid.Content))
                {
                    cert = candidate; // [0] subjectKeyIdentifier
                    break;
                }
            }
            digest = DigestByOid(fields[2].Child(0, Asn1.Oid).ToOid());
            int at = 3;
            if (fields[at].Tag == 0xA0)
            {
                attributes = fields[at];
                at++;
            }
            algorithm = fields[at].Child(0, Asn1.Oid).ToOid();
            signature = fields[at + 1].ToOctets();
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            cert = null;
            return Done("the signature cannot be read: " + e.Message, false, false);
        }
        signer = cert?.CommonName ?? "";
        certificates = found;
        if (digest is null)
        {
            return Done("the digest algorithm is not supported", false, false);
        }
        string? ecdsaDigest = Ec.EcdsaWith.FirstOrDefault(entry => entry.Value == algorithm).Key;
        if (algorithm == Ec.EcPublicKey)
        {
            ecdsaDigest = digest;
        }
        if (algorithm != CertificateInfo.Rsa && algorithm != Signer.Digests[digest].RsaOid && ecdsaDigest is null)
        {
            return Done($"the signature algorithm {algorithm} is not supported", false, false);
        }
        byte[] actual = Signer.Hash(digest, signed);
        bool? intact;
        byte[] message;
        if (attributes is not null)
        {
            byte[]? value = null;
            try
            {
                foreach (Asn1.Node attribute in attributes.Children())
                {
                    if (attribute.Child(0, Asn1.Oid).ToOid() == Signer.MessageDigest)
                    {
                        value = attribute.Child(1, Asn1.Set).Child(0).ToOctets();
                    }
                }
            }
            catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException)
            {
                // no readable digest: not intact
            }
            intact = value is not null && value.AsSpan().SequenceEqual(actual);
            message = (byte[])attributes.Raw.Clone();
            message[0] = Asn1.Set; // the attributes are signed as a SET (RFC 5652, 5.4)
        }
        else
        {
            intact = null; // only the signature itself can tell
            message = signed;
        }
        if (cert is null)
        {
            return Done("the signer's certificate is not in the signature", intact == true, false);
        }
        bool verified;
        if (ecdsaDigest is not null)
        {
            if (cert.EcCurve is not Ec.Curve curve || cert.EcPoint is not Ec.Point point)
            {
                return Done("the signer's key is not an EC key on P-256, P-384 or P-521", intact == true, false);
            }
            verified = Ec.Verify(curve, point, ecdsaDigest, message, signature);
        }
        else if (cert.RsaModulus is not BigInteger modulus || cert.RsaExponent is not BigInteger exponent)
        {
            return Done("the signer's key is not an RSA key", intact == true, false);
        }
        else
        {
            verified = RsaVerify(modulus, exponent, digest, message, signature);
        }
        intact ??= verified;
        if (intact != true)
        {
            return Done("the document was changed after it was signed", false, false);
        }
        if (!verified)
        {
            return Done("the signature does not match the signer's certificate", true, false);
        }
        return Done(null, true, true);
    }

    // -- writing ---------------------------------------------------------------------------

    /// <summary>
    /// The signature dictionary (12.8.1, Table 252), with room for the byte range and the
    /// signature, which are filled in when the file is written.
    /// </summary>
    internal static PdfDictionary SignatureDictionary(Signer signer, DateTimeOffset time, string? reason,
        string? location, string? contactInfo)
    {
        PdfDictionary d = new PdfDictionary()
            .Set("Type", new PdfName("Sig"))
            .Set("Filter", new PdfName("Adobe.PPKLite"))
            .Set("SubFilter", new PdfName("ETSI.CAdES.detached"))
            .Set("ByteRange", new PdfArray(new object[] { 0L, Placeholder, Placeholder, Placeholder }))
            .Set("Contents", new PdfString(new byte[signer.ContentsSize()], hex: true))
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
    /// Fills in the byte range and the signature of the signature dictionary written at
    /// <paramref name="offset"/>: everything else in <paramref name="output"/> is final.
    /// </summary>
    internal static void Finish(byte[] output, int offset, Signer signer)
    {
        int marker = IndexOf(output, "/ByteRange [", offset) + "/ByteRange ".Length;
        int close = IndexOf(output, "]", marker) + 1;
        int holeStart = IndexOf(output, "/Contents <", offset) + "/Contents ".Length;
        int holeEnd = IndexOf(output, ">", holeStart) + 1;
        string ranges = $"[0 {holeStart} {holeEnd} {output.Length - holeEnd}";
        byte[] text = Encoding.ASCII.GetBytes(ranges + new string(' ', close - marker - ranges.Length - 1) + "]");
        text.CopyTo(output, marker);
        byte[] digestValue = Signer.Hash(signer.Digest, output[..holeStart], output[holeEnd..]);
        byte[] value = Encoding.ASCII.GetBytes(Convert.ToHexString(signer.Cms(digestValue)));
        int room = holeEnd - holeStart - 2;
        if (value.Length > room)
        {
            throw new InvalidOperationException("the signature does not fit the room left for it");
        }
        value.CopyTo(output, holeStart + 1);
        output.AsSpan(holeStart + 1 + value.Length, room - value.Length).Fill((byte)'0'); // zeros pad a shorter one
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
