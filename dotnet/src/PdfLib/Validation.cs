using System.Numerics;

namespace PdfLib;

/// <summary>
/// What a document's security store (DSS; ISO 32000-2, 12.8.4.3) holds for long-term validation
/// of its signatures (PAdES B-LT): certificates, OCSP responses (RFC 6960) and certificate
/// revocation lists (RFC 5280), each as DER, in the order the DSS lists them, without repeats.
/// Certificates that cannot be read are left out. See <see cref="PdfReader.GetValidationData"/>
/// and <see cref="Editor.AddValidationData"/>.
/// </summary>
/// <param name="Certificates">The certificates.</param>
/// <param name="OcspResponses">The OCSP responses, each DER.</param>
/// <param name="Crls">The certificate revocation lists, each DER.</param>
public sealed record ValidationData(IReadOnlyList<CertificateInfo> Certificates, IReadOnlyList<byte[]> OcspResponses,
    IReadOnlyList<byte[]> Crls);

/// <summary>
/// Validation data for long-term validation of signatures (PAdES B-LT): the document security
/// store, DSS (ISO 32000-2, 12.8.4.3; ETSI EN 319 142-1, 5.4). The application fetches the data
/// (see <see cref="CertificateInfo.OcspRequest"/>); this library never opens a connection. It
/// checks that each item is what it claims to be, and adds it to the DSS in an update, keeping
/// what the DSS already holds.
/// </summary>
internal static class Validation
{
    /// <summary>At most this many items of each kind are read from a DSS.</summary>
    internal const int MaxItems = 4096;

    internal static readonly string[] Keys = { "Certs", "OCSPs", "CRLs" };

    /// <summary><paramref name="der"/> if it is a successful OCSP response (RFC 6960, 4.2.1); otherwise an ArgumentException.</summary>
    internal static byte[] CheckOcspResponse(byte[] der)
    {
        Asn1.Node node;
        BigInteger status;
        try
        {
            node = Asn1.Parse(der);
            Asn1.Node enumerated = node.Child(0, 0x0A); // responseStatus
            if (enumerated.Content.Length == 0)
            {
                throw new Asn1.Asn1Exception("empty status");
            }
            status = new BigInteger(enumerated.Content, isUnsigned: false, isBigEndian: true);
            if (status.IsZero)
            {
                node.Child(1, 0xA0).Child(0, Asn1.Sequence).Child(0, Asn1.Oid); // responseBytes: type and response
            }
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            throw new ArgumentException("not an OCSP response");
        }
        if (!status.IsZero)
        {
            throw new ArgumentException($"the OCSP response is not successful (status {status})");
        }
        return node.Raw;
    }

    /// <summary><paramref name="der"/> if it is a certificate revocation list (RFC 5280, 5.1); otherwise an ArgumentException.</summary>
    internal static byte[] CheckCrl(byte[] der)
    {
        try
        {
            Asn1.Node node = Asn1.Parse(der);
            Asn1.Node tbs = node.Child(0, Asn1.Sequence);
            node.Child(1, Asn1.Sequence); // signatureAlgorithm
            node.Child(2, Asn1.BitString); // signatureValue
            int i = tbs.Child(0).Tag == Asn1.Integer ? 1 : 0; // version, present in version 2
            tbs.Child(i, Asn1.Sequence); // signature
            tbs.Child(i + 1, Asn1.Sequence); // issuer
            return node.Raw;
        }
        catch (Exception e) when (e is Asn1.Asn1Exception or ArgumentOutOfRangeException or IndexOutOfRangeException)
        {
            throw new ArgumentException("not a certificate revocation list");
        }
    }

    /// <summary>The items to add, checked, in DSS order (certificates, OCSP responses, CRLs), without repeats.</summary>
    internal static List<byte[]>[] Prepare(IEnumerable<object> certificates, IEnumerable<byte[]> ocspResponses,
        IEnumerable<byte[]> crls)
    {
        var certs = new List<byte[]>();
        foreach (object item in certificates)
        {
            certs.Add(item switch
            {
                CertificateInfo info => info.Der,
                byte[] der => CertificateInfo.FromDer(der).Der,
                _ => throw new ArgumentException("a certificate is a CertificateInfo or its DER encoding"),
            });
        }
        return new[]
        {
            Unique(certs), Unique(ocspResponses.Select(CheckOcspResponse)), Unique(crls.Select(CheckCrl)),
        };
    }

    internal static List<byte[]> Unique(IEnumerable<byte[]> items)
    {
        var seen = new HashSet<byte[]>(Bytes.Comparer);
        return items.Where(seen.Add).ToList();
    }

    /// <summary>A DSS array's entries, as they are written and as their streams decode.</summary>
    internal static List<(PdfObject Written, byte[] Data)> Entries(PdfReader reader, PdfDictionary dss, string key)
    {
        var output = new List<(PdfObject, byte[])>();
        if (reader.Resolve(dss.Get(key)) is not PdfArray array)
        {
            return output;
        }
        var decoded = new Dictionary<PdfStream, byte[]?>(ReferenceEqualityComparer.Instance); // entries may share a stream
        foreach (PdfObject entry in array.Take(MaxItems))
        {
            if (reader.Resolve(entry) is not PdfStream stream)
            {
                continue;
            }
            if (!decoded.TryGetValue(stream, out byte[]? data))
            {
                try
                {
                    data = reader.DecodeStream(stream);
                }
                catch (PdfException)
                {
                    data = null;
                }
                decoded[stream] = data;
            }
            if (data is not null)
            {
                output.Add((entry, data));
            }
        }
        return output;
    }

    internal static ValidationData Read(PdfReader reader)
    {
        if (reader.Resolve(reader.Catalog.Get("DSS")) is not PdfDictionary dss)
        {
            return new ValidationData(Array.Empty<CertificateInfo>(), Array.Empty<byte[]>(), Array.Empty<byte[]>());
        }
        var found = Keys.Select(key => Unique(Entries(reader, dss, key).Select(e => e.Data))).ToList();
        var certificates = new List<CertificateInfo>();
        foreach (byte[] der in found[0])
        {
            try
            {
                certificates.Add(CertificateInfo.FromDer(der));
            }
            catch (ArgumentException)
            {
                // left out
            }
        }
        return new ValidationData(certificates, found[1], found[2]);
    }

    /// <summary>Byte arrays compared by content.</summary>
    internal sealed class Bytes : IEqualityComparer<byte[]>
    {
        internal static readonly Bytes Comparer = new();

        public bool Equals(byte[]? x, byte[]? y) => x.AsSpan().SequenceEqual(y);

        public int GetHashCode(byte[] obj)
        {
            var hash = new HashCode();
            hash.AddBytes(obj);
            return hash.ToHashCode();
        }
    }
}
