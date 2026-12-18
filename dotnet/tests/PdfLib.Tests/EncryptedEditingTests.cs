using System.Security.Cryptography;
using System.Text;
using UglyToad.PdfPig;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

[Collection("RandomBytes")] // tests that encrypt share SecurityHandler.RandomBytes, so they run one at a time
public class EncryptedEditingTests
{
    private const string EncryptedEditSha256 = "68c4c4d851fd634a6963476d38deb6eaf45a802ac2e667a1183f630b644cd304";

    private static bool Contains(byte[] data, string text) => Encoding.Latin1.GetString(data).Contains(text);

    [Theory]
    [InlineData("rc4-40-r2.pdf", "user")]
    [InlineData("rc4-40.pdf", "user")]
    [InlineData("rc4-128.pdf", "user")]
    [InlineData("aes-128.pdf", "user")]
    [InlineData("aes-256.pdf", "user")]
    [InlineData("aes-256-r5.pdf", "user")]
    [InlineData("aes-256-no-user-password.pdf", "")]
    public void EditEncryptedFixtures(string name, string password)
    {
        byte[] data = File.ReadAllBytes(TestData(name));
        foreach (bool incremental in new[] { true, false })
        {
            var editor = new Editor(new PdfReader(data, password));
            editor.Page(0).DrawText("Edited text", 72, 100);
            editor.Page(0).AddNote(300, 100, "A secret note");
            editor.Info.Title = "Edited title";
            byte[] output = editor.ToBytes(incremental);
            if (incremental)
            {
                Assert.Equal(data, output[..data.Length]);
            }
            Assert.False(Contains(output, "Edited text") || Contains(output, "secret note") || Contains(output, "Edited title"));
            foreach (string pw in new[] { password, "owner" })
            {
                var reader = new PdfReader(output, pw);
                Assert.Contains("Edited text", reader.ExtractText(0));
                Assert.Equal("A secret note", reader.GetAnnotations(0)[^1].Contents);
                Assert.Equal("Edited title", ((PdfString)reader.Info!.Get("Title")!).ToText());
            }
            if (name is "rc4-40-r2.pdf" or "aes-256-r5.pdf")
            {
                continue; // PdfPig does not read these two even as they were (revisions 2 and 5)
            }
            using var pdf = PdfDocument.Open(output, new ParsingOptions { Password = password });
            Assert.Contains("Editedtext", pdf.GetPage(1).Text.Replace(" ", ""));
            Assert.Equal("Edited title", pdf.Information.Title);
        }
    }

    private static byte[] SecretForm(Permission permissions, bool objectStreams = false)
    {
        var doc = new Document { ObjectStreams = objectStreams };
        Page page = doc.AddPage();
        page.DrawText("Secret form", 72, 720);
        page.AddTextField("name", 72, 650, 200, 20, "Ann");
        page.AddCheckbox("ok", 72, 620);
        doc.Encrypt("user", "owner", permissions);
        return doc.ToBytes();
    }

    [Fact]
    public void IdenticalAcrossLanguages()
    {
        Func<int, byte[]> original = SecurityHandler.RandomBytes;
        SecurityHandler.RandomBytes = SecurityTests.DeterministicRandom();
        byte[] data;
        try
        {
            data = SecretForm(Permission.Print | Permission.FillForms);
            var owner = new Editor(new PdfReader(data, "owner"));
            owner.Page(0).DrawText("Approved", 300, 720, color: new Color(0, 0.5, 0));
            owner.Page(0).AddNote(400, 700, "Checked");
            data = owner.ToBytes(incremental: true);
            var user = new Editor(new PdfReader(data, "user"));
            user.SetField("name", "Bob");
            user.SetField("ok", true);
            data = user.ToBytes(incremental: true);
        }
        finally
        {
            SecurityHandler.RandomBytes = original;
        }
        Assert.Equal(EncryptedEditSha256, Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant());
        var reader = new PdfReader(data, "user");
        Assert.Equal(new[] { "name=Bob", "ok=Yes" }, reader.GetFields().Select(f => $"{f.Name}={f.Value}"));
        Assert.Contains("Approved", reader.ExtractText(0));
    }

    [Fact]
    public void Permissions()
    {
        byte[] data = SecretForm(Permission.Print | Permission.FillForms);
        var user = new PdfReader(data, "user");
        var refused = new List<Action<Editor>>
        {
            e => e.Page(0).DrawText("x", 0, 0),
            e => e.Page(0).Rotate(90),
            e => e.Info.Title = "x",
            e => e.FlattenFields(),
            e => e.AddLayer("Notes"),
            e => e.Page(0).AddNote(0, 0, "x"),
            e => e.Page(0).AddLink(0, 0, 10, 10, "https://example.com"),
            e => e.Page(0).AddTextField("new", 0, 0, 10, 10),
        };
        foreach (Action<Editor> change in refused)
        {
            var editor = new Editor(user);
            change(editor);
            Assert.Throws<PdfPermissionException>(() => editor.ToBytes());
        }
        var filler = new Editor(user);
        filler.SetField("name", "Bob");
        Assert.Equal("Bob", new PdfReader(filler.ToBytes(incremental: true), "owner").GetFields()[0].Value);
        var owner = new Editor(new PdfReader(data, "owner"));
        owner.Page(0).DrawText("x", 0, 0);
        owner.FlattenFields();
        Assert.Empty(new PdfReader(owner.ToBytes(), "user").GetFields());
        var printOnly = new Editor(new PdfReader(SecretForm(Permission.Print), "user"));
        printOnly.SetField("ok", true);
        Assert.Throws<PdfPermissionException>(() => printOnly.ToBytes());
        var annotate = new Editor(new PdfReader(SecretForm(Permission.Annotate), "user"));
        annotate.Page(0).AddNote(0, 0, "fine");
        annotate.SetField("ok", true);
        annotate.ToBytes();
    }

    [Fact]
    public void EncryptedFileWithObjectStreams()
    {
        byte[] data = SecretForm(Permission.All, objectStreams: true);
        var editor = new Editor(new PdfReader(data, "user"));
        editor.Page(0).DrawText("More", 72, 600);
        editor.SetField("name", "Bob");
        byte[] output = editor.ToBytes(incremental: true);
        Assert.Equal(data, output[..data.Length]);
        var reader = new PdfReader(output, "owner");
        Assert.Contains("More", reader.ExtractText(0));
        Assert.Equal("Bob", reader.GetFields()[0].Value);
        using var pdf = PdfDocument.Open(output, new ParsingOptions { Password = "owner" });
        Assert.Contains("More", pdf.GetPage(1).Text);
    }
}
