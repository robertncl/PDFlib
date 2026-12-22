using System.Text;

namespace PdfLib;

/// <summary>
/// Subsetting of CFF outlines (Adobe Technical Notes 5176, CFF, and 5177, Type 2 charstrings).
/// </summary>
/// <remarks>
/// The subset is a CID-keyed CFF font program that has only the glyphs kept, the CID of each being its
/// glyph number in the original font, so nothing else in the PDF depends on the subset. Glyphs are
/// followed through the subroutines they call; the numbers of subroutines stay, and those not called
/// become empty. A glyph whose program does something unusual (arithmetic, an accented letter made of
/// two others, an error) is not followed: then the font is embedded whole.
/// </remarks>
internal sealed class Cff
{
    // DICT operators (Technical Note 5176, tables 9, 10 and 23). Two-byte ones are 12 << 8 | the second byte.
    private const int FontBBox = 5, Charset = 15, CharStrings = 17, Private = 18, Subrs = 19;
    private const int PaintType = 0x0C05, CharstringType = 0x0C06, FontMatrix = 0x0C07, StrokeWidth = 0x0C08;
    private const int Ros = 0x0C1E, CidCount = 0x0C22, FdArray = 0x0C24, FdSelect = 0x0C25, FontName = 0x0C26;

    private const int StandardStrings = 391;
    private const int MaxDepth = 10; // of subroutine calls (Technical Note 5177, appendix B)
    private const int MaxStack = 513;

    /// <summary>The most operators and numbers to read when following glyphs; subroutines can multiply them.</summary>
    internal const int MaxSteps = 5_000_000;

    private static readonly byte[] Return = { 11 };

    /// <summary>An operator, its operands (null for those that are not integers) and its bytes with the operands.</summary>
    private sealed record Entry(int Operator, List<int?> Operands, byte[] Raw);

    /// <summary>Where item i of an INDEX starts (Offsets[i]) and ends (Offsets[i + 1]), and where the INDEX ends.</summary>
    private sealed record Index(int[] Offsets, int End)
    {
        internal int Count => Offsets.Length - 1;
    }

    /// <summary>The subroutines called by the glyphs followed so far, and the state of the current glyph.</summary>
    private sealed class Following
    {
        internal int Steps;
        internal readonly HashSet<int> GlobalUsed = new();
        internal readonly Dictionary<int, HashSet<int>> LocalUsed = new();
        internal readonly int[] Stack = new int[MaxStack + 1];
        internal int Count; // on the stack
        internal int Stems;
        internal bool Ended;
    }

    private readonly byte[] _data;
    private readonly byte[] _name;
    private readonly List<Entry> _top;
    private readonly Index _globalSubrs;
    private readonly Index _charstrings;
    private readonly int _glyphs;
    private readonly bool _cidKeyed; // then a PDF names its glyphs by the CIDs of its charset
    private readonly int[] _select; // the Font DICT of each glyph
    private readonly List<List<Entry>> _fonts = new();
    private readonly List<List<Entry>> _privates = new();
    private readonly List<Index> _localSubrs = new();

    /// <summary>Reads the first font of a CFF table.</summary>
    /// <exception cref="FontFormatException">It cannot be subset.</exception>
    internal Cff(byte[] data, int glyphs)
    {
        _data = data;
        _glyphs = glyphs;
        if (data.Length < 4 || data[0] != 1)
        {
            throw new FontFormatException("the CFF table is not of version 1");
        }
        Index names = ReadIndex(data[2]);
        Index tops = ReadIndex(names.End);
        Index strings = ReadIndex(tops.End);
        _globalSubrs = ReadIndex(strings.End);
        if (names.Count == 0 || tops.Count == 0)
        {
            throw new FontFormatException("the CFF table has no font");
        }
        _name = Item(names, 0);
        _top = Dict(tops.Offsets[0], tops.Offsets[1]);
        if (Operand(_top, CharstringType) is int kind && kind != 2)
        {
            throw new FontFormatException("the CFF table has charstrings of another type than 2");
        }
        _charstrings = ReadIndex(Offset(CharStrings));
        if (_charstrings.Count < glyphs)
        {
            throw new FontFormatException("the CFF table has fewer glyphs than the font");
        }
        _cidKeyed = _top.Any(entry => entry.Operator == Ros);
        if (_cidKeyed)
        {
            Index array = ReadIndex(Offset(FdArray));
            for (int i = 0; i < array.Count; i++)
            {
                _fonts.Add(Dict(array.Offsets[i], array.Offsets[i + 1]));
            }
            _select = ReadFdSelect(Offset(FdSelect));
        }
        else
        {
            _fonts.Add(_top);
            _select = new int[glyphs];
        }
        foreach (List<Entry> font in _fonts)
        {
            var (size, start) = PrivateDict(font);
            List<Entry> entries = Dict(start, (long)start + size);
            _privates.Add(entries);
            _localSubrs.Add(Operand(entries, Subrs) is int subrs && subrs != 0
                ? ReadIndex((long)start + subrs) : new Index(new int[1], 0));
        }
    }

    // -- reading

    private int Check(long start, long size)
    {
        if (start < 0 || start + size > _data.Length)
        {
            throw new FontFormatException("the CFF table is too short");
        }
        return (int)start;
    }

    private int U8(long position) => _data[Check(position, 1)];

    private int U16(long position)
    {
        int p = Check(position, 2);
        return _data[p] << 8 | _data[p + 1];
    }

    private byte[] Item(Index index, int i) => _data[index.Offsets[i]..index.Offsets[i + 1]];

    private Index ReadIndex(long position)
    {
        int count = U16(position);
        if (count == 0)
        {
            return new Index(new int[1], (int)position + 2);
        }
        int size = U8(position + 2);
        if (size is < 1 or > 4)
        {
            throw new FontFormatException("the CFF table has an INDEX with a bad offset size");
        }
        int p = Check(position + 3, (count + 1L) * size);
        long start = position + 2 + (count + 1L) * size;
        var offsets = new int[count + 1];
        long previous = start + 1;
        for (int i = 0; i <= count; i++)
        {
            long offset = 0;
            for (int k = 0; k < size; k++)
            {
                offset = offset << 8 | _data[p++];
            }
            offset += start;
            if (offset < previous || offset > _data.Length || i == 0 && offset != previous)
            {
                throw new FontFormatException("the CFF table has an INDEX with bad offsets");
            }
            offsets[i] = (int)offset;
            previous = offset;
        }
        return new Index(offsets, offsets[count]);
    }

    private static FontFormatException CutOff() => new("the CFF table has a DICT that is cut off");

    private List<Entry> Dict(long start, long stop)
    {
        int i = Check(start, stop - start);
        int end = (int)stop;
        var output = new List<Entry>();
        var operands = new List<int?>();
        int begin = i;
        while (i < end)
        {
            int b = _data[i++];
            if (b <= 21)
            {
                if (b == 12)
                {
                    if (i >= end)
                    {
                        throw CutOff();
                    }
                    b = 0x0C00 | _data[i++];
                }
                output.Add(new Entry(b, operands, _data[begin..i]));
                operands = new List<int?>();
                begin = i;
                continue;
            }
            int size = b switch { 28 => 2, 29 => 4, >= 247 and <= 254 => 1, _ => 0 };
            if (i + size > end)
            {
                throw CutOff();
            }
            switch (b)
            {
                case 30: // a real number: nibbles, up to an F
                    while (i < end && (_data[i] & 0x0F) != 0x0F && (_data[i] & 0xF0) != 0xF0)
                    {
                        i++;
                    }
                    if (++i > end)
                    {
                        throw CutOff();
                    }
                    operands.Add(null);
                    break;
                case 28:
                    operands.Add((short)U16(i));
                    break;
                case 29:
                    operands.Add(U16(i) << 16 | U16(i + 2));
                    break;
                case >= 32 and <= 246:
                    operands.Add(b - 139);
                    break;
                case >= 247 and <= 254:
                    operands.Add(Small(b, _data[i]));
                    break;
                default:
                    throw new FontFormatException("the CFF table has a DICT with a reserved byte");
            }
            i += size;
        }
        return output;
    }

    /// <summary>A number of two bytes, the first from 247 to 254.</summary>
    private static int Small(int b, int next) => b <= 250 ? (b - 247) * 256 + next + 108 : -(b - 251) * 256 - next - 108;

    private static Entry? Last(List<Entry> entries, int op) => entries.FindLast(entry => entry.Operator == op);

    /// <summary>The last operand of <paramref name="op"/>; null if it is missing or not an integer.</summary>
    private static int? Operand(List<Entry> entries, int op) => Last(entries, op)?.Operands.LastOrDefault();

    private int Offset(int op) =>
        Operand(_top, op) is int value && value > 0 ? value : throw new FontFormatException("the CFF table lacks a part");

    private static (int Size, int Offset) PrivateDict(List<Entry> font)
    {
        if (Last(font, Private) is not Entry entry)
        {
            return (0, 0);
        }
        if (entry.Operands.Count != 2 || entry.Operands[0] is not int size || entry.Operands[1] is not int offset || size < 0)
        {
            throw new FontFormatException("the CFF table has a bad Private DICT");
        }
        return (size, offset);
    }

    private int[] ReadFdSelect(int position)
    {
        var output = new int[_glyphs];
        int kind = U8(position);
        int filled = 0;
        if (kind == 0)
        {
            Check(position + 1L, _glyphs);
            for (; filled < _glyphs; filled++)
            {
                output[filled] = U8(position + 1L + filled);
            }
        }
        else if (kind == 3)
        {
            int ranges = U16(position + 1L);
            for (int i = 0; i < ranges; i++)
            {
                long at = position + 3L + 3L * i;
                int first = U16(at);
                int after = U16(at + 3);
                if (first != filled && filled < _glyphs || after <= first)
                {
                    throw new FontFormatException("the CFF table has a bad FDSelect");
                }
                int font = U8(at + 2);
                for (; filled < Math.Min(after, _glyphs); filled++)
                {
                    output[filled] = font;
                }
            }
        }
        else
        {
            throw new FontFormatException("the CFF table has an FDSelect of an unknown format");
        }
        if (filled != _glyphs || output.Max() >= _fonts.Count)
        {
            throw new FontFormatException("the CFF table has a bad FDSelect");
        }
        return output;
    }

    /// <summary>Whether the CID of each glyph is its glyph number, or it has no CID.</summary>
    internal bool Identity()
    {
        if (!_cidKeyed)
        {
            return true;
        }
        if (Operand(_top, Charset) is not int at || at <= 2) // a predefined charset, which is not for CIDs
        {
            return false;
        }
        int kind = U8(at);
        long position = at + 1L;
        int glyph = 1;
        while (glyph < _glyphs)
        {
            if (U16(position) != glyph)
            {
                return false;
            }
            switch (kind)
            {
                case 0:
                    glyph++;
                    position += 2;
                    break;
                case 1:
                    glyph += U8(position + 2) + 1;
                    position += 3;
                    break;
                case 2:
                    glyph += U16(position + 2) + 1;
                    position += 4;
                    break;
                default:
                    throw new FontFormatException("the CFF table has a charset of an unknown format");
            }
        }
        return true;
    }

    // -- following glyphs

    /// <summary>
    /// Reads a charstring or subroutine, noting the subroutines it calls. The stack holds the operands:
    /// only their number matters, and the last, which may be the number of a subroutine. Returns false
    /// if the glyph is not followed.
    /// </summary>
    private bool Follow(Following state, int start, int end, int font, int depth)
    {
        int i = start;
        while (i < end)
        {
            if (++state.Steps > MaxSteps || state.Count > MaxStack)
            {
                return false;
            }
            int b = _data[i++];
            if (b >= 32 || b == 28) // a number
            {
                int size = b switch { 28 => 2, <= 246 => 0, 255 => 4, _ => 1 };
                if (i + size > end)
                {
                    return false;
                }
                state.Stack[state.Count++] = b is 28 or 255 ? (short)U16(i) // 255: 16.16 fixed point
                    : b <= 246 ? b - 139 : Small(b, _data[i]);
                i += size;
                continue;
            }
            switch (b)
            {
                case 10 or 29: // callsubr, callgsubr
                    Index subrs = b == 10 ? _localSubrs[font] : _globalSubrs;
                    int bias = subrs.Count < 1240 ? 107 : subrs.Count < 33900 ? 1131 : 32768;
                    if (state.Count == 0 || depth >= MaxDepth)
                    {
                        return false;
                    }
                    int number = state.Stack[--state.Count] + bias;
                    if (number < 0 || number >= subrs.Count)
                    {
                        return false;
                    }
                    if (b == 29)
                    {
                        state.GlobalUsed.Add(number);
                    }
                    else
                    {
                        if (!state.LocalUsed.TryGetValue(font, out HashSet<int>? used))
                        {
                            state.LocalUsed[font] = used = new HashSet<int>();
                        }
                        used.Add(number);
                    }
                    if (!Follow(state, subrs.Offsets[number], subrs.Offsets[number + 1], font, depth + 1))
                    {
                        return false;
                    }
                    if (state.Ended)
                    {
                        return true;
                    }
                    break;
                case 11: // return
                    return true;
                case 14: // endchar; with 4 operands, a letter and an accent
                    state.Ended = true;
                    return state.Count < 4;
                case 1 or 3 or 18 or 23: // hstem, vstem, hstemhm, vstemhm
                    state.Stems += state.Count / 2;
                    state.Count = 0;
                    break;
                case 19 or 20: // hintmask, cntrmask: a bit for each stem follows
                    state.Stems += state.Count / 2;
                    state.Count = 0;
                    i += (state.Stems + 7) / 8;
                    break;
                case 4 or 5 or 6 or 7 or 8 or 21 or 22 or 24 or 25 or 26 or 27 or 30 or 31: // lines, curves, moves
                    state.Count = 0;
                    break;
                default:
                    if (b != 12 || i >= end || _data[i++] is not (0 or 34 or 35 or 36 or 37)) // dotsection and flexes
                    {
                        return false;
                    }
                    state.Count = 0;
                    break;
            }
        }
        return true;
    }

    // -- writing

    /// <summary>A CID-keyed CFF font of <paramref name="wanted"/> and glyph 0; null if one cannot be followed.</summary>
    internal byte[]? Subset(IEnumerable<int> wanted)
    {
        List<int> kept = wanted.Append(0).Distinct().Order().ToList();
        var state = new Following();
        foreach (int glyph in kept)
        {
            state.Count = 0;
            state.Stems = 0;
            state.Ended = false;
            if (!Follow(state, _charstrings.Offsets[glyph], _charstrings.Offsets[glyph + 1], _select[glyph], 0))
            {
                return null;
            }
        }
        return Build(kept, state);
    }

    /// <summary>The same font, with the glyph numbers as CIDs.</summary>
    internal byte[] Whole() => Build(Enumerable.Range(0, _glyphs).ToList(), null);

    private byte[] WriteSubrs(Index subrs, HashSet<int>? used) =>
        WriteIndex(used is { Count: 0 } ? new List<byte[]>()
            : Enumerable.Range(0, subrs.Count).Select(i => used is null || used.Contains(i) ? Item(subrs, i) : Return).ToList());

    /// <summary><paramref name="state"/> says which subroutines to keep; null keeps all.</summary>
    private byte[] Build(List<int> kept, Following? state)
    {
        List<int> used = kept.Select(glyph => _select[glyph]).Distinct().Order().ToList();
        byte[] front = Asn1.Concat(new byte[] { 1, 0, 4, 4 }, WriteIndex(new List<byte[]> { _name }));
        byte[] strings = WriteIndex(new List<byte[]> { Encoding.ASCII.GetBytes("Adobe"), Encoding.ASCII.GetBytes("Identity"), _name });
        byte[] global = WriteSubrs(_globalSubrs, state?.GlobalUsed);
        byte[] copied = Asn1.Concat(Raw(_top, FontBBox), Raw(_top, PaintType), Raw(_top, FontMatrix), Raw(_top, StrokeWidth));

        var charset = new List<byte> { 2 };
        foreach (var (first, count, _) in Runs(kept.Skip(1).Select(glyph => (glyph, 0))))
        {
            PutU16(charset, first);
            PutU16(charset, count - 1);
        }
        List<(int First, int Count, int Value)> runs = Runs(kept.Select((glyph, i) => (i, _select[glyph])));
        var select = new List<byte> { 3 };
        PutU16(select, runs.Count);
        foreach (var (first, _, font) in runs)
        {
            PutU16(select, first);
            select.Add((byte)used.IndexOf(font));
        }
        PutU16(select, kept.Count);
        byte[] charstrings = WriteIndex(kept.Select(glyph => Item(_charstrings, glyph)).ToList());

        var privates = new List<(int Size, byte[] Bytes)>();
        foreach (int font in used)
        {
            byte[] entries = Asn1.Concat(_privates[font].Where(entry => entry.Operator != Subrs).Select(entry => entry.Raw).ToArray());
            int size = entries.Length;
            byte[] subrs = WriteSubrs(_localSubrs[font],
                state is null ? null : state.LocalUsed.GetValueOrDefault(font) ?? new HashSet<int>());
            if (subrs.Length > 2) // right after the Private DICT, from whose start the offset counts
            {
                size += 6;
                entries = Asn1.Concat(entries, Write(Subrs, size), subrs);
            }
            privates.Add((size, entries));
        }

        byte[] Top(int charsetAt, int selectAt, int charstringsAt, int fontsAt) => WriteIndex(new List<byte[]>
        {
            Asn1.Concat(Write(Ros, StandardStrings, StandardStrings + 1, 0), copied, Write(CidCount, kept[^1] + 1),
                Write(Charset, charsetAt), Write(FdSelect, selectAt), Write(CharStrings, charstringsAt), Write(FdArray, fontsAt)),
        });

        byte[] FontArray(int position)
        {
            var items = new List<byte[]>();
            for (int i = 0; i < used.Count; i++)
            {
                items.Add(Asn1.Concat(_cidKeyed ? Raw(_fonts[used[i]], FontMatrix) : Array.Empty<byte>(),
                    Write(FontName, StandardStrings + 2), Write(Private, privates[i].Size, position)));
                position += privates[i].Bytes.Length;
            }
            return WriteIndex(items);
        }

        // Numbers take 5 bytes each, so the lengths do not depend on the offsets.
        int charsetStart = front.Length + Top(0, 0, 0, 0).Length + strings.Length + global.Length;
        int selectStart = charsetStart + charset.Count;
        int charstringsStart = selectStart + select.Count;
        int fontsStart = charstringsStart + charstrings.Length;
        int privatesStart = fontsStart + FontArray(0).Length;
        var parts = new List<byte[]>
        {
            front, Top(charsetStart, selectStart, charstringsStart, fontsStart), strings, global, charset.ToArray(),
            select.ToArray(), charstrings, FontArray(privatesStart),
        };
        parts.AddRange(privates.Select(p => p.Bytes));
        return Asn1.Concat(parts.ToArray());
    }

    /// <summary>The bytes of the last <paramref name="op"/>, with its operands; none if it is missing.</summary>
    private static byte[] Raw(List<Entry> entries, int op) => Last(entries, op)?.Raw ?? Array.Empty<byte>();

    /// <summary>Runs of consecutive numbers with the same value.</summary>
    private static List<(int First, int Count, int Value)> Runs(IEnumerable<(int Number, int Value)> items)
    {
        var output = new List<(int First, int Count, int Value)>();
        foreach (var (number, value) in items)
        {
            if (output.Count > 0 && output[^1] is var run && run.First + run.Count == number && run.Value == value)
            {
                output[^1] = (run.First, run.Count + 1, value);
            }
            else
            {
                output.Add((number, 1, value));
            }
        }
        return output;
    }

    /// <summary>An operator with integer operands, always 5 bytes each.</summary>
    private static byte[] Write(int op, params int[] operands)
    {
        var output = new List<byte>();
        foreach (int value in operands)
        {
            output.Add(29);
            PutU16(output, value >> 16);
            PutU16(output, value);
        }
        if (op >= 0x0C00)
        {
            output.Add(12);
        }
        output.Add((byte)op);
        return output.ToArray();
    }

    private static byte[] WriteIndex(List<byte[]> items)
    {
        if (items.Count == 0)
        {
            return new byte[2];
        }
        int end = 1 + items.Sum(item => item.Length);
        int size = (39 - System.Numerics.BitOperations.LeadingZeroCount((uint)end)) / 8;
        var output = new MemoryStream();
        output.WriteByte((byte)(items.Count >> 8));
        output.WriteByte((byte)items.Count);
        output.WriteByte((byte)size);
        int offset = 1;
        for (int i = 0; i <= items.Count; i++)
        {
            for (int shift = 8 * (size - 1); shift >= 0; shift -= 8)
            {
                output.WriteByte((byte)(offset >> shift));
            }
            offset += i < items.Count ? items[i].Length : 0;
        }
        items.ForEach(item => output.Write(item));
        return output.ToArray();
    }

    private static void PutU16(List<byte> output, int value)
    {
        output.Add((byte)(value >> 8));
        output.Add((byte)value);
    }
}
