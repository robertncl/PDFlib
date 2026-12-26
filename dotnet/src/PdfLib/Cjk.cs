using System.Buffers.Binary;
using System.IO.Compression;
using System.Text;

namespace PdfLib;

/// <summary>
/// What readers have to know for Chinese, Japanese and Korean fonts (ISO 32000-1:2008): which
/// characters (CIDs) the codes of the predefined CMaps stand for (9.7.5.2, Table 118), and the text
/// of the characters in Adobe's character collections (9.7.3 and 9.10.2).
/// </summary>
/// <remarks>
/// Both come from Adobe's files. <c>tools/gen_cjk.py</c> makes <c>cjk.bin</c> of them, and says how
/// that is built. A table is read when a font first needs it, then kept.
/// </remarks>
internal static class Cjk
{
    private static readonly Lazy<(byte[] Data, int Start, Dictionary<string, string[]> Entries)> File = new(Read);
    private static readonly Dictionary<string, Collection> Collections = new();
    private static readonly Dictionary<string, Table> Tables = new();

    /// <summary>The file, where its tables start, and the words of its directory by the first two of each line.</summary>
    private static (byte[], int, Dictionary<string, string[]>) Read()
    {
        using Stream resource = typeof(Cjk).Assembly.GetManifestResourceStream("PdfLib.cjk.bin")!;
        var data = new byte[resource.Length];
        resource.ReadExactly(data);
        int start = 4 + (int)BinaryPrimitives.ReadUInt32BigEndian(data);
        var entries = new Dictionary<string, string[]>();
        foreach (string line in Encoding.ASCII.GetString(Inflate(data, 4, start - 4)).Split('\n', StringSplitOptions.RemoveEmptyEntries))
        {
            string[] words = line.Split(' ');
            entries[words[0] + " " + words[1]] = words;
        }
        return (data, start, entries);
    }

    private static byte[] Inflate(byte[] data, int from, int length)
    {
        using var zlib = new ZLibStream(new MemoryStream(data, from, length), CompressionMode.Decompress);
        using var output = new MemoryStream();
        zlib.CopyTo(output);
        return output.ToArray();
    }

    private static uint[] Numbers(string[] entry)
    {
        byte[] data = Inflate(File.Value.Data, File.Value.Start + int.Parse(entry[^2]), int.Parse(entry[^1]));
        var numbers = new uint[data.Length / 4];
        for (int i = 0; i < data.Length; i++)
        {
            numbers[i % numbers.Length] |= (uint)data[i] << (8 * (i / numbers.Length));
        }
        return numbers;
    }

    /// <summary>A number that is written as an unsigned one, less the 1 that tells it from 0 for none.</summary>
    private static int Signed(uint number) => (int)((number - 1) >> 1) ^ -(int)((number - 1) & 1);

    /// <summary>The text of the characters in a character collection.</summary>
    internal sealed class Collection
    {
        private readonly int[] _characters;
        private readonly string[] _texts; // those of more than one character

        internal Collection(uint[] numbers)
        {
            _characters = new int[numbers[0]];
            int following = 0;
            for (int cid = 0; cid < _characters.Length; cid++)
            {
                if (numbers[cid + 1] != 0)
                {
                    _characters[cid] = following + Signed(numbers[cid + 1]);
                    if (_characters[cid] < 0x110000)
                    {
                        following = _characters[cid] + 1;
                    }
                }
            }
            var all = new StringBuilder();
            foreach (uint number in numbers.Skip(_characters.Length + 1))
            {
                all.Append(char.ConvertFromUtf32((int)number));
            }
            _texts = all.ToString().Split('\0');
        }

        /// <summary>The text of a character, or "" if it is not known.</summary>
        internal string Text(long cid)
        {
            int character = cid >= 0 && cid < _characters.Length ? _characters[cid] : 0;
            return character >= 0x110000 ? _texts[character - 0x110000]
                : character != 0 ? char.ConvertFromUtf32(character) : "";
        }
    }

    /// <summary>The CIDs of the codes in a predefined CMap.</summary>
    internal sealed class Table
    {
        private readonly int? _undefined;
        private readonly long[] _starts;
        private readonly long[] _ends;
        private readonly int[] _cids;

        /// <summary>The name of the collection.</summary>
        internal string Collection { get; }

        /// <summary>Its code space ranges: each the first and last code, with a hyphen between them.</summary>
        internal string[] Spaces { get; }

        /// <summary>The CMap that this one is based on.</summary>
        internal Table? Base { get; }

        internal Table(string[] entry, Table? baseTable, uint[] numbers)
        {
            Collection = entry[2];
            Spaces = entry[3].Split(',');
            _undefined = entry[4] == "-" ? null : int.Parse(entry[4]);
            Base = baseTable;
            int count = numbers.Length / 3;
            _starts = new long[count];
            _ends = new long[count];
            _cids = new int[count];
            long code = 0;
            int following = 0;
            for (int i = 0; i < count; i++)
            {
                _starts[i] = code + numbers[i];
                _ends[i] = _starts[i] + numbers[count + i];
                code = _ends[i] + 1;
                _cids[i] = -1;
                if (numbers[2 * count + i] != 0)
                {
                    _cids[i] = following + Signed(numbers[2 * count + i]);
                    following = _cids[i] + (int)numbers[count + i] + 1;
                }
            }
        }

        /// <summary>The CID of a code, or null if it has none.</summary>
        internal long? CidOf(long code)
        {
            for (Table? table = this; table is not null; table = table.Base)
            {
                int i = Array.BinarySearch(table._starts, code);
                if (i < 0)
                {
                    i = ~i - 1;
                }
                if (i >= 0 && code <= table._ends[i])
                {
                    if (table._cids[i] < 0)
                    {
                        break;
                    }
                    return table._cids[i] + code - table._starts[i];
                }
            }
            return code < 32 ? _undefined : null;
        }
    }

    /// <summary>The character collection with this name (its <c>Ordering</c>), if it is known.</summary>
    internal static Collection? GetCollection(string name)
    {
        lock (Collections)
        {
            if (!Collections.TryGetValue(name, out Collection? collection)
                && File.Value.Entries.TryGetValue("text " + name, out string[]? entry))
            {
                collection = Collections[name] = new Collection(Numbers(entry));
            }
            return collection;
        }
    }

    /// <summary>The table of the predefined CMap with this name, if there is one.</summary>
    internal static Table? GetTable(string name)
    {
        lock (Tables)
        {
            if (!Tables.TryGetValue(name, out Table? table) && File.Value.Entries.TryGetValue("cmap " + name, out string[]? entry))
            {
                table = Tables[name] = new Table(entry, entry[5] == "-" ? null : GetTable(entry[5]), Numbers(entry));
            }
            return table;
        }
    }
}
