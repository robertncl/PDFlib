using System.Security.Cryptography;
using static PdfLib.Tests.SignatureTests;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

public class LtvTests
{
    /// <summary>The same bytes in the Python and Java suites.</summary>
    private const string LtvSha256 = "114541331384446c76066ac0f23295a7cf7bb41c6b0020d394b3b2e0723bc96b";

    internal static CertificateInfo Certificate(string name) =>
        CertificateInfo.FromDer(Convert.FromBase64String(string.Concat(Text(name).Split('\n')
            .Where(line => !line.StartsWith("-----", StringComparison.Ordinal)).Select(line => line.Trim()))));

    private static byte[] Bytes(string name) => File.ReadAllBytes(TestData(Path.Combine("signing", name)));

    private static byte[] Signed()
    {
        var editor = new Editor(new PdfReader(Contract()));
        editor.Sign(Signer.FromPem(Text("ltv-signer-key.pem"), Text("ltv-signer.pem") + Text("ltv-ca.pem")),
            new SignatureOptions { Reason = "I agree", Time = Time });
        return editor.ToBytes(incremental: true);
    }

    private static byte[] WithDss()
    {
        var editor = new Editor(new PdfReader(Signed()));
        editor.AddValidationData(new object[] { Certificate("ltv-signer.pem"), Certificate("ltv-ca.pem").GetEncoded() },
            new[] { Bytes("ltv-ocsp.der") }, new[] { Bytes("ltv.crl") });
        return editor.ToBytes(incremental: true);
    }

    private static List<string> Names(ValidationData data) => data.Certificates.Select(c => c.CommonName).ToList();

    [Fact]
    public void IdenticalAcrossLanguages() =>
        Assert.Equal(LtvSha256, Convert.ToHexString(SHA256.HashData(WithDss())).ToLowerInvariant());

    [Fact]
    public void CertificateUrlsAndOcspRequests()
    {
        CertificateInfo signer = Certificate("ltv-signer.pem"), ca = Certificate("ltv-ca.pem");
        Assert.Equal(new[] { "http://ocsp.pdflib.test/" }, signer.OcspUrls);
        Assert.Equal(new[] { "http://ca.pdflib.test/ltv-ca.cer" }, signer.CaIssuersUrls);
        Assert.Equal(new[] { "http://crl.pdflib.test/ltv.crl" }, signer.CrlUrls);
        Assert.Empty(ca.OcspUrls.Concat(ca.CrlUrls).Concat(ca.CaIssuersUrls));
        Assert.True(signer.IsIssuedBy(ca) && !ca.IsIssuedBy(signer) && ca.IsIssuedBy(ca));
        Assert.Equal(Bytes("ltv-ocsp-request.der"), signer.OcspRequest(ca)); // OpenSSL's
        Assert.NotEqual(signer.OcspRequest(ca), signer.OcspRequest(ca, "SHA-256"));
        Assert.Contains("did not issue", Assert.Throws<ArgumentException>(() => signer.OcspRequest(signer)).Message);
        Assert.Contains("SHA-1", Assert.Throws<ArgumentException>(() => signer.OcspRequest(ca, "MD5")).Message);
    }

    [Fact]
    public void AddAndRead()
    {
        byte[] before = Signed();
        byte[] data = WithDss();
        Assert.Equal(before, data[..before.Length]);
        var reader = new PdfReader(data);
        ValidationData found = reader.GetValidationData();
        Assert.Equal(new[] { "Dan Example", "PDFlib Test LTV CA" }, Names(found));
        Assert.Equal(Bytes("ltv-ocsp.der"), Assert.Single(found.OcspResponses));
        Assert.Equal(Bytes("ltv.crl"), Assert.Single(found.Crls));
        SignatureInfo sig = reader.GetSignatures()[0];
        Assert.True(sig.Valid && !sig.CoversDocument);
        var dss = (PdfDictionary)reader.Resolve(reader.Catalog.Get("DSS"));
        Assert.Equal(new PdfName("DSS"), dss.Get("Type"));
        ValidationData none = new PdfReader(before).GetValidationData();
        Assert.Empty(none.Certificates);
        Assert.Empty(none.OcspResponses);
        Assert.Empty(none.Crls);
    }

    [Fact]
    public void MergeKeepsWhatIsThere()
    {
        byte[] first = WithDss();
        var editor = new Editor(new PdfReader(first));
        byte[] crl = Bytes("ltv.crl");
        editor.AddValidationData(new object[] { Certificate("ltv-ca.pem").GetEncoded(), Certificate("tsa.pem") },
            new[] { Bytes("ltv-ocsp.der") }, new[] { crl, crl });
        byte[] second = editor.ToBytes(incremental: true);
        var reader = new PdfReader(second);
        ValidationData found = reader.GetValidationData();
        Assert.Equal(new[] { "Dan Example", "PDFlib Test LTV CA", "PDFlib Test TSA" }, Names(found));
        Assert.Single(found.OcspResponses);
        Assert.Single(found.Crls);
        var old = new PdfReader(first);
        var oldDss = (PdfDictionary)old.Resolve(old.Catalog.Get("DSS"));
        var newDss = (PdfDictionary)reader.Resolve(reader.Catalog.Get("DSS"));
        Assert.Equal((PdfArray)oldDss.Get("Certs")!, ((PdfArray)newDss.Get("Certs")!).Take(2));
        Assert.Equal(oldDss.Get("OCSPs"), newDss.Get("OCSPs"));
        editor = new Editor(new PdfReader(second));
        editor.AddValidationData(new object[] { Certificate("ltv-signer.pem") });
        byte[] third = editor.ToBytes(incremental: true);
        Assert.Equal(Names(found), Names(new PdfReader(third).GetValidationData()));
        Assert.Equal(Names(found), Names(new PdfReader(new Editor(new PdfReader(third)).ToBytes()).GetValidationData()));
    }

    [Fact]
    public void BadItemsAreRefused()
    {
        var editor = new Editor(new PdfReader(Contract()));
        byte[] ocsp = Bytes("ltv-ocsp.der"), crl = Bytes("ltv.crl");
        Assert.Equal("not an OCSP response",
            Assert.Throws<ArgumentException>(() => editor.AddValidationData(ocspResponses: new[] { crl })).Message);
        Assert.Equal("the OCSP response is not successful (status 1)", Assert.Throws<ArgumentException>(
            () => editor.AddValidationData(ocspResponses: new[] { Convert.FromHexString("30030a0101") })).Message);
        Assert.Equal("not a certificate revocation list",
            Assert.Throws<ArgumentException>(() => editor.AddValidationData(crls: new[] { ocsp })).Message);
        Assert.Contains("X.509",
            Assert.Throws<ArgumentException>(() => editor.AddValidationData(new object[] { ocsp })).Message);
        Assert.Empty(new PdfReader(editor.ToBytes()).GetValidationData().Certificates);
    }

    [Fact]
    public void HostileDss()
    {
        var hostile = new PdfReader(WithDss());
        var dss = (PdfDictionary)hostile.Resolve(hostile.Catalog.Get("DSS"));
        PdfObject one = ((PdfArray)dss.Get("OCSPs")!)[0];
        dss.Set("OCSPs", new PdfArray(Enumerable.Repeat<object?>(one, Validation.MaxItems + 10)));
        dss.Set("CRLs", new PdfArray(new object?[] { new PdfInteger(1), new PdfName("x"), PdfNull.Instance }));
        ValidationData found = hostile.GetValidationData();
        Assert.Single(found.OcspResponses);
        Assert.Empty(found.Crls);
        Assert.NotEmpty(found.Certificates);
    }
}
