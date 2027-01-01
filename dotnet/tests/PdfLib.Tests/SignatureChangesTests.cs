using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;
using static PdfLib.Tests.TestUtil;

namespace PdfLib.Tests;

/// <summary>What changed in a document after it was signed, and locks on its fields.</summary>
public class SignatureChangesTests
{
    // The same document in the Python and Java suites: with a lock, filled in, and signed again.
    private const string LockedSha256 = "b7f13bafb4ab47b6597727e1ded2cc491aa132fb1b5a295f16113b4d1ae6eaac";

    private static byte[] Form(bool tagged = false)
    {
        var doc = new Document { Tagged = tagged };
        doc.Info.Title = "A form";
        Page page = doc.AddPage();
        page.DrawText("Contract", 72, 720);
        page.AddTextField("name", 72, 650, 200, 20, "Ann");
        page.AddTextField("city", 72, 620, 200, 20, "Hanoi");
        page.AddCheckbox("agreed", 72, 590);
        page.AddLink(72, 720, 50, 12, "https://example.com");
        doc.AddPage().DrawText("Second page", 72, 720);
        return doc.ToBytes();
    }

    private static byte[] Signed(byte[] data, Certification? level = null, FieldLock? locks = null)
    {
        var editor = new Editor(new PdfReader(data));
        editor.Sign(SignatureTests.MakeSigner(), new SignatureOptions
        {
            Rect = (72, 400, 220, 60), Time = SignatureTests.Time, Certify = level, Lock = locks,
        });
        return editor.ToBytes(incremental: true);
    }

    private static byte[] Update(byte[] data, Action<Editor> change)
    {
        var editor = new Editor(new PdfReader(data));
        change(editor);
        return editor.ToBytes(incremental: true);
    }

    private static void SignAgain(Editor editor) => editor.Sign(SignatureTests.MakeSigner(), new SignatureOptions
    {
        Field = "Approval", Rect = (320, 400, 200, 50), Time = SignatureTests.Time.AddHours(1),
    });

    private static string[] Changes(byte[] data, string name)
    {
        var reader = new PdfReader(data);
        SignatureInfo sig = reader.GetSignatures().Single(s => s.Name == name);
        Assert.True(sig.Valid);
        return reader.ChangesSince(sig).Select(c =>
            $"= {Regex.Replace(c.Kind.ToString(), "(?<=.)[A-Z]", " $0").ToLowerInvariant()} | {c.Action} | {c.Name} | "
            + $"{c.Page?.ToString(CultureInfo.InvariantCulture) ?? "-"} | {(c.Allowed ? "yes" : "no")}").ToArray();
    }

    /// <summary>The document with an update, as testdata/signature-changes.txt describes it.</summary>
    private static byte[] Append(byte[] data, IEnumerable<string> edits, bool tagged = false)
    {
        string file = Encoding.Latin1.GetString(data);
        var bodies = new List<(int Number, string Body)>();
        int catalog = tagged ? 25 : 16;
        string root = $"/Root {catalog} 0 R /Info {catalog + 1} 0 R";
        foreach (string edit in edits)
        {
            string[] parts = edit.Split(" | ");
            if (parts[0] == "trailer")
            {
                root = parts[1];
                continue;
            }
            int number = int.Parse(parts[0].Split(' ')[1], CultureInfo.InvariantCulture);
            if (parts[0].StartsWith("new ", StringComparison.Ordinal))
            {
                bodies.Add((number, parts[1]));
                continue;
            }
            int known = bodies.FindIndex(item => item.Number == number);
            string header = $"\n{number} 0 obj\n";
            int start = file.LastIndexOf(header, StringComparison.Ordinal) + header.Length;
            string body = known >= 0 ? bodies[known].Body : file[start..file.IndexOf("\nendobj", start, StringComparison.Ordinal)];
            int at = body.IndexOf(parts[1], StringComparison.Ordinal);
            Assert.True(at >= 0, edit);
            body = body[..at] + (parts[2] == "-" ? "" : parts[2]) + body[(at + parts[1].Length)..];
            if (known >= 0)
            {
                bodies[known] = (number, body);
            }
            else
            {
                bodies.Add((number, body));
            }
        }
        var output = new StringBuilder(file);
        var xref = new StringBuilder("xref\n");
        foreach (var (number, body) in bodies)
        {
            xref.Append(CultureInfo.InvariantCulture, $"{number} 1\n{output.Length:D10} 00000 n\r\n");
            output.Append(CultureInfo.InvariantCulture, $"{number} 0 obj\n{body}\nendobj\n");
        }
        string previous = file[(file.LastIndexOf("startxref", StringComparison.Ordinal) + 9)..file.LastIndexOf("%%EOF", StringComparison.Ordinal)];
        int place = output.Length;
        output.Append(xref).Append(CultureInfo.InvariantCulture,
            $"trailer\n<< /Size 5000 /Prev {previous.Trim()} {root} >>\nstartxref\n{place}\n%%EOF\n");
        return Encoding.Latin1.GetBytes(output.ToString());
    }

    private static string[] RunCase(string options, List<string> edits)
    {
        bool tagged = false;
        Certification? level = null;
        FieldLock? locks = null;
        foreach (string option in options.Split(' ', StringSplitOptions.RemoveEmptyEntries))
        {
            string value = option[(option.IndexOf('=') + 1)..];
            switch (option.Split('=')[0])
            {
                case "tagged":
                    tagged = true;
                    break;
                case "level":
                    level = (Certification)int.Parse(value, CultureInfo.InvariantCulture);
                    break;
                case "all":
                    locks = FieldLock.All();
                    break;
                case "only":
                    locks = FieldLock.Only(value.Split(','));
                    break;
                default:
                    locks = FieldLock.AllBut(value.Split(','));
                    break;
            }
        }
        byte[] data = Form(tagged);
        List<string> before = edits.Where(e => e.StartsWith("before ", StringComparison.Ordinal)).Select(e => e[7..]).ToList();
        if (before.Count > 0)
        {
            data = Append(data, before, tagged);
        }
        data = Append(Signed(data, level, locks), edits.Where(e => !e.StartsWith("before ", StringComparison.Ordinal)), tagged);
        return Changes(data, "Signature1");
    }

    [Fact]
    public void SharedCases()
    {
        string? name = null;
        string options = "";
        var edits = new List<string>();
        var expected = new List<string>();
        int count = 0;
        foreach (string line in File.ReadAllLines(TestData("signature-changes.txt")).Append("case "))
        {
            if (line.StartsWith("case ", StringComparison.Ordinal))
            {
                if (name is not null)
                {
                    Assert.Equal(expected.Prepend(name), RunCase(options, edits).Prepend(name));
                    count++;
                }
                string[] parts = line[5..].Split(" | ");
                name = parts[0];
                options = parts.Length > 1 ? parts[1] : "";
                edits.Clear();
                expected.Clear();
            }
            else if (line.StartsWith("= ", StringComparison.Ordinal))
            {
                expected.Add(line);
            }
            else if (line.Length > 0 && line[0] != '#')
            {
                edits.Add(line);
            }
        }
        Assert.True(count > 70);
    }

    [Fact]
    public void LockAndDigest()
    {
        byte[] data = Signed(Form(), Certification.FormFilling, FieldLock.Only(new[] { "name", "agreed" }));
        data = Update(Update(data, e => e.SetField("city", "Hue")), SignAgain);
        Assert.Equal(LockedSha256, Sha256(data));
        var sigs = new PdfReader(data).GetSignatures();
        Assert.Equal(FieldLock.Only(new[] { "name", "agreed" }), sigs[0].Lock);
        Assert.Null(sigs[1].Lock);
        Assert.Equal("SHA-256", sigs[0].Digest);
        Assert.Equal(new[] { "= field value | changed | city | 0 | yes", "= signature | added | Approval | 0 | yes" },
            Changes(data, "Signature1"));
        Assert.Empty(Changes(data, "Approval"));
    }

    private static string Sha256(byte[] data) =>
        Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(data)).ToLowerInvariant();

    [Fact]
    public void WhatALockCovers()
    {
        string[] names = { "a", "b.c" };
        Assert.All(new[] { "a", "a.x", "a.x.y", "b.c", "b.c.d" }, covered =>
            Assert.True(FieldLock.Only(names).Covers(covered) && !FieldLock.AllBut(names).Covers(covered)));
        Assert.All(new[] { "ab", "b", "b.cd", "" }, free =>
            Assert.True(!FieldLock.Only(names).Covers(free) && FieldLock.AllBut(names).Covers(free) && FieldLock.All().Covers(free)));
        Assert.Throws<ArgumentException>(() => FieldLock.Only(Array.Empty<string>()));
        Assert.Throws<ArgumentException>(() => FieldLock.AllBut(new[] { "a", "" }));
    }

    [Fact]
    public void UpdatesKeepToALock()
    {
        byte[] data = Signed(Form(), null, FieldLock.AllBut(new[] { "city" }));
        Update(data, e => e.SetField("city", "Hue"));
        Update(data, SignAgain); // a new field has no value that was locked
        var editor = new Editor(new PdfReader(data));
        editor.SetField("name", "Bo");
        var error = Assert.Throws<PdfPermissionException>(() => editor.ToBytes(incremental: true));
        Assert.Contains("locks the field 'name'", error.Message, StringComparison.Ordinal);
        editor.ToBytes(); // whole, without the signatures
    }

    [Fact]
    public void AnEmptyFieldSaysWhatItLocks()
    {
        byte[] data = Append(Form(), new[]
        {
            "edit 16 | /Fields [ | /Fields [41 0 R ", "edit 2 | /Annots [ | /Annots [41 0 R ",
            "new 41 | << /Type /Annot /Subtype /Widget /FT /Sig /T (here) /Rect [0 0 9 9] "
                + "/Lock << /Action /Include /Fields [(other)] >> >>",
        });
        var editor = new Editor(new PdfReader(data));
        Signer signer = SignatureTests.MakeSigner();
        Assert.Throws<ArgumentException>(() => editor.Sign(signer, new SignatureOptions { Field = "here", Lock = FieldLock.All() }));
        editor.Sign(signer, new SignatureOptions { Field = "here", Time = SignatureTests.Time });
        SignatureInfo sig = Assert.Single(new PdfReader(editor.ToBytes()).GetSignatures());
        Assert.True(sig.Valid);
        Assert.Equal(FieldLock.Only(new[] { "other" }), sig.Lock);
    }

    [Fact]
    public void Encrypted()
    {
        var doc = new Document();
        doc.AddPage().AddTextField("name", 72, 650, 200, 20, "Ann");
        doc.Encrypt("user", "owner");
        var editor = new Editor(new PdfReader(doc.ToBytes(), "user"));
        editor.Sign(SignatureTests.MakeSigner());
        editor = new Editor(new PdfReader(editor.ToBytes(incremental: true), "user"));
        editor.SetField("name", "Bo");
        var reader = new PdfReader(editor.ToBytes(incremental: true), "user");
        Assert.Equal(new[] { new DocumentChange(ChangeKind.FieldValue, "changed", "name", 0, true) },
            reader.ChangesSince(reader.GetSignatures()[0]));
    }

    [Fact]
    public void WhatCannotBeCompared()
    {
        byte[] updated = Update(Signed(Form()), e => e.SetField("name", "Bo"));
        var reader = new PdfReader(updated);
        SignatureInfo sig = reader.GetSignatures()[0];
        Assert.Throws<PdfSyntaxException>(() => reader.ChangesSince(sig with { Name = "Another" }));
        byte[] tampered = (byte[])updated.Clone();
        tampered[SignatureTests.IndexOf(updated, "(Contract)") + 1] = (byte)'K';
        var other = new PdfReader(tampered);
        Assert.Throws<ArgumentException>(() => other.ChangesSince(other.GetSignatures()[0]));
        string file = Encoding.Latin1.GetString(updated);
        var repaired = new PdfReader(Encoding.Latin1.GetBytes(
            file[..file.LastIndexOf("startxref", StringComparison.Ordinal)] + "startxref\n99999999\n%%EOF\n"));
        Assert.Throws<PdfSyntaxException>(() => repaired.ChangesSince(repaired.GetSignatures()[0]));
    }

    private static IEnumerable<string> Crossed(int first, int count, int power) => Enumerable.Range(0, count).Select(n =>
        $"new {first + n} | [" + string.Join(" ", Enumerable.Range(0, count)
            .Select(i => $"{first + ((power == 2 ? n * n : n) + power * i) % count} 0 R")) + "]");

    /// <summary>Objects that all refer to each other, and an update with as many that do so in another order.</summary>
    [Fact]
    public void VersionsThatTakeTooLongToCompare()
    {
        byte[] data = Append(Form(), Crossed(1000, 250, 1).Append("edit 3 | /Contents | /X 1000 0 R /Contents"));
        var reader = new PdfReader(Append(Signed(data), Crossed(2000, 250, 2).Append("edit 3 | /X 1000 0 R | /X 2000 0 R")));
        SignatureInfo sig = Assert.Single(reader.GetSignatures());
        Assert.Throws<PdfUnsupportedException>(() => reader.ChangesSince(sig));
    }

    /// <summary>Whatever an update does, there is an answer or an error.</summary>
    [Fact]
    public void DamagedUpdates()
    {
        byte[] data = Signed(Form(tagged: true), null, FieldLock.Only(new[] { "name" }));
        byte[] updated = Append(data, new[]
        {
            "edit 9 | /V (Ann) | /V (Bob)", "edit 17 | 20 0 R | 20 0 R 61 0 R", "edit 2 | /Annots [ | /Annots [41 0 R ",
            "new 41 | << /Subtype /Text /Rect [0 0 9 9] >>", "new 61 | << /Type /StructElem /S /P /P 17 0 R >>",
            "edit 24 | 1 [23 0 R] | 1 [23 0 R]", "edit 25 | /Type /Catalog | /Type /Catalog",
        }, tagged: true);
        var random = new Random(3);
        byte[] bytes = Encoding.ASCII.GetBytes("0123456789 /<>[]()R");
        int compared = 0;
        for (int i = 0; i < 400; i++)
        {
            byte[] damaged = (byte[])updated.Clone();
            for (int j = random.Next(3); j >= 0; j--)
            {
                damaged[random.Next(data.Length, damaged.Length)] = bytes[random.Next(bytes.Length)];
            }
            try
            {
                var reader = new PdfReader(damaged);
                foreach (SignatureInfo sig in reader.GetSignatures())
                {
                    reader.ChangesSince(sig);
                    compared++;
                }
            }
            catch (PdfException)
            {
                // an answer as well
            }
        }
        Assert.True(compared > 50, $"compared {compared}");
    }
}
