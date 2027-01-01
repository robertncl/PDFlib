using System.IO.Compression;
using System.Numerics;

namespace PdfLib;

/// <summary>
/// Decoding of Brotli data (RFC 7932), for the BrotliDecode filter that the PDF Association adds to PDF 2.0.
/// </summary>
/// <remarks>
/// <para>Data are a series of meta-blocks, each with prefix codes of its own. A meta-block is commands: some literal
/// bytes, and then a copy of earlier bytes or a word of a dictionary that every decoder knows. The codes change
/// with the place in the data (block types) and with the bytes before (contexts).</para>
/// <para><c>tools/gen_brotli.py</c> makes <c>brotli.bin</c>, with the dictionary and two tables. The decoder of .NET
/// does not say what it read before a mistake, and has no limit for data that ask for too much.</para>
/// </remarks>
internal sealed class Brotli
{
    private const int Root = 8; // codes of more bits are in tables of their own
    private const int MaxCode = 15;

    /// <summary>
    /// Steps that data may ask for beyond 32 for each of its bytes. A code may have no bits, so that a few bytes
    /// could ask for hundreds of millions of steps. Encoders need fewer than 32 for a byte, and a few hundred more.
    /// </summary>
    private const int FreeSteps = 100_000;

    // Words of 4 to 24 letters: how many there are, as a power of 2 (appendix A).
    private static readonly int[] WordBits =
        { 0, 0, 0, 0, 10, 10, 11, 11, 10, 10, 10, 10, 10, 9, 9, 8, 7, 7, 8, 7, 7, 6, 6, 5, 5 };

    // The first length of each code and its extra bits (sections 5 and 6).
    private static readonly int[] Insert =
        { 0, 1, 2, 3, 4, 5, 6, 8, 10, 14, 18, 26, 34, 50, 66, 98, 130, 194, 322, 578, 1090, 2114, 6210, 22594 };
    private static readonly int[] InsertBits =
        { 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24 };
    private static readonly int[] Copy =
        { 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 14, 18, 22, 30, 38, 54, 70, 102, 134, 198, 326, 582, 1094, 2118 };
    private static readonly int[] CopyBits =
        { 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24 };
    private static readonly int[] Count =
    {
        1, 5, 9, 13, 17, 25, 33, 41, 49, 65, 81, 97, 113, 145, 177, 209, 241, 305, 369, 497, 753, 1265, 2289, 4337, 8433,
        16625,
    };
    private static readonly int[] CountBits =
        { 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24 };

    // The codes for the two lengths, by the upper bits of the command.
    private static readonly int[] FirstInsert = { 0, 0, 0, 0, 8, 8, 0, 16, 8, 16, 16 };
    private static readonly int[] FirstCopy = { 0, 8, 0, 8, 0, 8, 16, 0, 16, 8, 16 };

    // The order of the lengths of code lengths, and the code they are written in, by its next 4 bits.
    private static readonly int[] LengthOrder = { 1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15 };
    private static readonly int[] Lengths = { 0, 4, 3, 2, 0, 4, 3, 1, 0, 4, 3, 2, 0, 4, 3, 5 };
    private static readonly int[] LengthsBits = { 2, 2, 2, 3, 2, 2, 2, 4, 2, 2, 2, 3, 2, 2, 2, 4 };

    private readonly byte[] _data;
    private readonly int _maxSize;
    private byte[] _out = new byte[256];
    private int _size; // of _out
    private long _steps; // that are left
    private int _window;
    private readonly int[] _last = { 4, 11, 15, 16 }; // distances, from the last
    private int _pos; // the next byte to take
    private ulong _held; // bits, the lowest of each byte first
    private int _count; // of the bits held

    private Brotli(byte[] data, int maxSize)
    {
        _data = data;
        _maxSize = maxSize;
        _steps = FreeSteps + 32L * data.Length;
    }

    /// <summary>
    /// The bytes that Brotli data stand for, at most <paramref name="maxSize"/>. Of data that are cut off, or that
    /// have a mistake in them, it is what comes before; <see cref="PdfSyntaxException"/> if there is nothing before
    /// a mistake.
    /// </summary>
    internal static byte[] Decode(byte[] data, int maxSize)
    {
        if (data.Length == 0)
        {
            return data;
        }
        var decoder = new Brotli(data, maxSize);
        try
        {
            decoder.Run();
        }
        catch (MistakeException e)
        {
            if (!e.End && decoder._size == 0)
            {
                throw new PdfSyntaxException("corrupt BrotliDecode data");
            }
        }
        return decoder._out.AsSpan(0, decoder._size).ToArray();
    }

    /// <summary>The data cannot go on like this, or end too early.</summary>
    private sealed class MistakeException : Exception
    {
        public MistakeException(bool end = false) => End = end;

        public bool End { get; }
    }

    /// <summary>What brotli.bin has: the dictionary, the transformations of its words, and tables for contexts.</summary>
    private static class Shared
    {
        public static readonly byte[] Data = Read();
        public static readonly byte[][] Before = new byte[121][];
        public static readonly int[] Kind = new int[121];
        public static readonly byte[][] After = new byte[121][];
        public static readonly int Contexts = Transforms(); // where the three tables are

        private static int Transforms()
        {
            int at = 122784;
            for (int i = 0; i < 121; i++)
            {
                int end = Array.IndexOf(Data, (byte)0, at);
                int last = Array.IndexOf(Data, (byte)0, end + 2);
                Before[i] = Data[at..end];
                Kind[i] = Data[end + 1];
                After[i] = Data[(end + 2)..last];
                at = last + 1;
            }
            return at;
        }

        private static byte[] Read()
        {
            using Stream resource = typeof(Brotli).Assembly.GetManifestResourceStream("PdfLib.brotli.bin")!;
            using var zlib = new ZLibStream(resource, CompressionMode.Decompress);
            using var all = new MemoryStream();
            zlib.CopyTo(all);
            return all.ToArray();
        }
    }

    private void Spend(long number)
    {
        _steps -= number;
        if (_steps < 0)
        {
            throw new PdfSyntaxException("BrotliDecode data that ask for too many steps");
        }
    }

    // -- Bits: what comes after the data reads as zeros until Check()

    private void Fill()
    {
        while (_count <= 24)
        {
            if (_pos < _data.Length)
            {
                _held |= (ulong)_data[_pos] << _count;
            }
            _pos++;
            _count += 8;
        }
    }

    private void Check()
    {
        if (_pos > _data.Length && 8L * (_pos - _data.Length) > _count)
        {
            throw new MistakeException(true);
        }
    }

    /// <summary>Up to 24 bits.</summary>
    private int Read(int bits)
    {
        Fill();
        int value = (int)_held & (1 << bits) - 1;
        _held >>= bits;
        _count -= bits;
        Check();
        return value;
    }

    private int Symbol(int[] code)
    {
        Fill();
        int bits = (int)_held;
        int entry = code[1 + (bits & code[0])];
        if (entry < 0)
        {
            entry = code[(-entry >> 4) + (bits >> Root & (1 << (-entry & 15)) - 1)];
        }
        _held >>= entry & 15;
        _count -= entry & 15;
        Check();
        return entry >> 4;
    }

    /// <summary>Skips to the next byte; the bits before it must be zeros.</summary>
    private void Align()
    {
        if (Read(_count & 7) != 0)
        {
            throw new MistakeException();
        }
        _pos -= _count / 8;
        _held = 0;
        _count = 0;
    }

    // -- Prefix codes. A code is a table: first the mask for the bits to look up; then, for these bits, the symbol
    // times 16 plus the number of bits; or for longer codes, as a negative number, where their table is, times 16,
    // plus how many of the next bits it is for.

    private static int[] Single(int symbol) => new[] { 0, symbol << 4 };

    /// <summary>The canonical code (section 3.2) with these lengths, by symbol; 0 is for none.</summary>
    private static int[] Code(int[] lengths)
    {
        var number = new int[MaxCode + 1]; // how many codes there are of each length
        foreach (int length in lengths)
        {
            number[length]++;
        }
        number[0] = 0;
        int longest = Array.FindLastIndex(number, n => n > 0);
        var next = new int[MaxCode + 1];
        for (int length = 1, code = 0; length <= MaxCode; length++)
        {
            next[length] = code;
            code = code + number[length] << 1;
        }
        int root = Math.Min(longest, Root);
        var mirrored = new int[lengths.Length];
        int[]? most = longest > Root ? new int[1 << Root] : null; // the longest code after each beginning
        for (int i = 0; i < lengths.Length; i++)
        {
            int length = lengths[i];
            if (length > 0)
            {
                int code = next[length]++;
                for (int k = 0; k < length; k++) // a code starts with its highest bit
                {
                    mirrored[i] |= (code >> k & 1) << length - 1 - k;
                }
                if (length > Root)
                {
                    ref int longer = ref most![mirrored[i] & (1 << Root) - 1];
                    longer = Math.Max(longer, length);
                }
            }
        }
        int total = 1 + (1 << root);
        var first = new int[1 << root];
        for (int i = 0; most is not null && i < most.Length; i++)
        {
            first[i] = total;
            total += most[i] > 0 ? 1 << most[i] - Root : 0;
        }
        var table = new int[total];
        table[0] = (1 << root) - 1;
        for (int i = 0; most is not null && i < most.Length; i++)
        {
            if (most[i] > 0)
            {
                table[1 + i] = -(first[i] << 4 | most[i] - Root);
            }
        }
        for (int i = 0; i < lengths.Length; i++)
        {
            int length = lengths[i];
            if (length == 0)
            {
                continue;
            }
            int entry = i << 4 | length;
            if (length <= root)
            {
                for (int k = mirrored[i]; k < 1 << root; k += 1 << length)
                {
                    table[1 + k] = entry;
                }
            }
            else
            {
                int begin = mirrored[i] & (1 << Root) - 1;
                for (int k = mirrored[i] >> Root; k < 1 << most![begin] - Root; k += 1 << length - Root)
                {
                    table[first[begin] + k] = entry;
                }
            }
        }
        return table;
    }

    /// <summary>Reads a prefix code of <paramref name="number"/> symbols (sections 3.4 and 3.5).</summary>
    private int[] ReadCode(int number)
    {
        int skip = Read(2);
        var found = new int[number];
        if (skip == 1)
        {
            var symbols = new int[Read(2) + 1];
            for (int i = 0; i < symbols.Length; i++)
            {
                symbols[i] = Read(32 - BitOperations.LeadingZeroCount((uint)(number - 1)));
                if (symbols[i] >= number || Array.IndexOf(symbols, symbols[i], 0, i) >= 0)
                {
                    throw new MistakeException();
                }
            }
            Spend(symbols.Length);
            if (symbols.Length == 1)
            {
                return Single(symbols[0]);
            }
            int[] simple = symbols.Length == 2 ? new[] { 1, 1 } : symbols.Length == 3 ? new[] { 1, 2, 2 }
                : Read(1) == 1 ? new[] { 1, 2, 3, 3 } : new[] { 2, 2, 2, 2 };
            for (int i = 0; i < symbols.Length; i++)
            {
                found[symbols[i]] = simple[i];
            }
            return Code(found);
        }
        // The lengths are written in a code of their own, of which these are the lengths.
        var own = new int[18];
        int used = 0, only = 0, room = 32;
        for (int i = skip; i < 18 && room > 0; i++)
        {
            Fill();
            int bits = (int)_held & 15;
            Read(LengthsBits[bits]);
            int length = Lengths[bits];
            if (length > 0)
            {
                only = LengthOrder[i];
                own[only] = length;
                used++;
                room -= 32 >> length;
            }
        }
        if (room < 0 || (room > 0 && used != 1))
        {
            throw new MistakeException();
        }
        int[] code = used == 1 ? Single(only) : Code(own);
        room = 1 << MaxCode;
        int before = 8, repeated = 0, repeat = 0, at = 0, present = 0;
        while (room > 0 && at < number)
        {
            int symbol = Symbol(code);
            if (symbol < 16)
            {
                found[at++] = symbol;
                if (symbol > 0)
                {
                    before = symbol;
                    present++;
                    room -= 1 << MaxCode >> symbol;
                }
            }
            else // the length before once more, or none, several times
            {
                if (repeated != symbol)
                {
                    repeat = 0;
                }
                int extra = symbol - 14;
                int more = (repeat > 0 ? repeat - 2 << extra : 0) + 3 + Read(extra) - repeat;
                repeat += more;
                if (at + more > number)
                {
                    throw new MistakeException();
                }
                if (symbol == 16)
                {
                    Array.Fill(found, before, at, more);
                    present += more;
                    room -= more << MaxCode - before;
                }
                at += more;
            }
            repeated = symbol;
        }
        if (room != 0)
        {
            throw new MistakeException();
        }
        Spend(present);
        return Code(found);
    }

    private int[][] ReadCodes(int number, int symbols)
    {
        var codes = new int[number][];
        for (int i = 0; i < number; i++)
        {
            codes[i] = ReadCode(symbols);
        }
        return codes;
    }

    /// <summary>A number from 1 to 256: of block types or of codes (section 9.2).</summary>
    private int ReadCount()
    {
        if (Read(1) == 0)
        {
            return 1;
        }
        int extra = Read(3);
        return (1 << extra) + 1 + Read(extra);
    }

    /// <summary>How many codes there are, and the one for each context (section 7.3).</summary>
    private (int Codes, int[] Map) ReadContextMap(int contexts)
    {
        var map = new int[contexts];
        int codes = ReadCount();
        if (codes == 1)
        {
            return (codes, map);
        }
        int most = Read(1) == 1 ? Read(4) + 1 : 0;
        int[] code = ReadCode(codes + most);
        int found = 0, runs = 0;
        while (found < contexts)
        {
            int symbol = Symbol(code);
            runs++;
            if (symbol > most)
            {
                map[found++] = symbol - most;
            }
            else
            {
                found += (1 << symbol) + Read(symbol);
            }
        }
        if (found > contexts)
        {
            throw new MistakeException();
        }
        Spend(contexts / 4 + runs);
        if (Read(1) == 1) // each is a place in the list of those used last
        {
            int[] front = Enumerable.Range(0, 256).ToArray();
            for (int i = 0; i < contexts; i++)
            {
                int place = map[i], value = front[place];
                Array.Copy(front, 0, front, 1, place);
                front[0] = value;
                map[i] = value;
            }
        }
        return (codes, map);
    }

    /// <summary>The types and lengths of the blocks of literals, commands or distances (section 6).</summary>
    private sealed class Blocks
    {
        private readonly Brotli _decoder;
        private readonly int[] _typeCode = Array.Empty<int>();
        private readonly int[] _countCode = Array.Empty<int>();
        private int _before = 1;

        public readonly int Types;
        public int Type;
        public int Left = 1 << 30; // longer than any meta-block

        public Blocks(Brotli decoder)
        {
            _decoder = decoder;
            Types = decoder.ReadCount();
            if (Types > 1)
            {
                _typeCode = decoder.ReadCode(Types + 2);
                _countCode = decoder.ReadCode(26);
                Left = Length();
            }
        }

        private int Length()
        {
            int symbol = _decoder.Symbol(_countCode);
            return Count[symbol] + _decoder.Read(CountBits[symbol]);
        }

        /// <summary>The next block starts.</summary>
        public void Change()
        {
            if (Types == 1)
            {
                throw new MistakeException();
            }
            int symbol = _decoder.Symbol(_typeCode);
            int next = symbol == 0 ? _before : symbol == 1 ? (Type + 1) % Types : symbol - 2;
            _before = Type;
            Type = next;
            Left = Length();
        }
    }

    // -- The output

    private void Reserve(int more)
    {
        if (_size + more > _out.Length)
        {
            Array.Resize(ref _out, (int)Math.Min(Math.Max(2L * _out.Length, _size + more), Array.MaxLength));
        }
    }

    private void Write(ReadOnlySpan<byte> bytes)
    {
        Reserve(bytes.Length);
        bytes.CopyTo(_out.AsSpan(_size));
        _size += bytes.Length;
    }

    private void Run()
    {
        int bits = 16;
        if (Read(1) == 1)
        {
            bits = 17 + Read(3);
            if (bits == 17)
            {
                bits = Read(3);
                if (bits == 1)
                {
                    throw new MistakeException();
                }
                bits = bits == 0 ? 17 : 8 + bits;
            }
        }
        _window = (1 << bits) - 16;
        bool last = false;
        while (!last)
        {
            Spend(1);
            last = Read(1) == 1;
            if (last && Read(1) == 1)
            {
                return;
            }
            int nibbles = 4 + Read(2);
            if (nibbles == 7) // no data, but what is not for the decoder
            {
                if (Read(1) == 1)
                {
                    throw new MistakeException();
                }
                int bytes = Read(2);
                int skipped = bytes > 0 ? Read(8 * bytes) + 1 : 0;
                if (bytes > 1 && skipped - 1 >> 8 * (bytes - 1) == 0)
                {
                    throw new MistakeException();
                }
                Align();
                if (skipped > _data.Length - _pos)
                {
                    throw new MistakeException(true);
                }
                _pos += skipped;
                continue;
            }
            int length = Read(16);
            length |= Read(4 * nibbles - 16) << 16;
            if (nibbles > 4 && length >> 4 * nibbles - 4 == 0)
            {
                throw new MistakeException();
            }
            length++;
            if ((long)_size + length > _maxSize)
            {
                throw new PdfSyntaxException($"decoded stream data exceeds {_maxSize} bytes");
            }
            if (!last && Read(1) == 1)
            {
                Align();
                int there = Math.Min(length, _data.Length - _pos);
                Write(_data.AsSpan(_pos, there));
                _pos += there;
                if (there < length)
                {
                    throw new MistakeException(true);
                }
                continue;
            }
            Commands(_size + length);
        }
    }

    /// <summary>Writes a word of the dictionary, transformed (section 8).</summary>
    private void Word(int length, int number, int end)
    {
        if (length is < 4 or > 24)
        {
            throw new MistakeException();
        }
        int bits = WordBits[length];
        int transform = number >> bits;
        if (transform >= 121)
        {
            throw new MistakeException();
        }
        int start = length * (number & (1 << bits) - 1);
        for (int n = 4; n < length; n++)
        {
            start += n << WordBits[n];
        }
        int kind = Shared.Kind[transform];
        int from = kind is >= 3 and <= 11 ? Math.Min(kind - 2, length) : 0;
        int to = kind >= 12 ? Math.Max(0, length - (kind - 11)) : length;
        byte[] before = Shared.Before[transform], after = Shared.After[transform];
        if (before.Length + to - from + after.Length > end - _size)
        {
            throw new MistakeException();
        }
        Write(before);
        int at = _size;
        Write(Shared.Data.AsSpan(start + from, to - from));
        if (kind is 1 or 2) // capitals, as far as UTF-8 lets this be guessed
        {
            for (int i = at; i < _size && (i == at || kind == 2);)
            {
                byte c = _out[i];
                int step = c < 192 ? 1 : c < 224 ? 2 : 3;
                if (c is >= (byte)'a' and <= (byte)'z')
                {
                    _out[i] ^= 32;
                }
                else if (step > 1 && i + step - 1 < _size)
                {
                    _out[i + step - 1] ^= (byte)(step == 2 ? 32 : 5);
                }
                i += step;
            }
        }
        Write(after);
    }

    /// <summary>A compressed meta-block, until there are <paramref name="end"/> bytes (section 9.3).</summary>
    private void Commands(int end)
    {
        Blocks literals = new(this), inserts = new(this), distances = new(this);
        int postfix = Read(2);
        int direct = Read(4) << postfix;
        var modes = new int[literals.Types];
        for (int i = 0; i < modes.Length; i++)
        {
            modes[i] = Read(2);
        }
        var (literalNumber, literalMap) = ReadContextMap(64 * literals.Types);
        var (distanceNumber, distanceMap) = ReadContextMap(4 * distances.Types);
        int[][] literalCodes = ReadCodes(literalNumber, 256);
        int[][] insertCodes = ReadCodes(inserts.Types, 704);
        int[][] distanceCodes = ReadCodes(distanceNumber, 16 + direct + (48 << postfix));
        while (_size < end)
        {
            Spend(4);
            if (inserts.Left == 0)
            {
                inserts.Change();
            }
            inserts.Left--;
            int command = Symbol(insertCodes[inserts.Type]);
            int code = FirstInsert[command >> 6] + (command >> 3 & 7);
            int insert = Insert[code] + Read(InsertBits[code]);
            code = FirstCopy[command >> 6] + (command & 7);
            int copy = Copy[code] + Read(CopyBits[code]);
            if (insert > end - _size)
            {
                throw new MistakeException();
            }
            while (insert > 0)
            {
                if (literals.Left == 0)
                {
                    literals.Change();
                }
                int run = Math.Min(insert, literals.Left);
                insert -= run;
                literals.Left -= run;
                Literals(run, literalCodes, literalMap.AsSpan(64 * literals.Type, 64), modes[literals.Type]);
            }
            if (_size >= end)
            {
                break;
            }
            int symbol = 0;
            if (command >= 128)
            {
                if (distances.Left == 0)
                {
                    distances.Change();
                }
                distances.Left--;
                symbol = Symbol(distanceCodes[distanceMap[4 * distances.Type + Math.Min(copy, 5) - 2]]);
            }
            int distance;
            if (symbol < 4)
            {
                distance = _last[symbol];
            }
            else if (symbol < 16)
            {
                int near = symbol < 10 ? symbol - 4 : symbol - 10;
                distance = _last[symbol < 10 ? 0 : 1] + (near / 2 + 1) * (near % 2 == 1 ? 1 : -1);
                if (distance <= 0)
                {
                    throw new MistakeException();
                }
            }
            else if (symbol < 16 + direct)
            {
                distance = symbol - 15;
            }
            else
            {
                int rest = symbol - 16 - direct;
                int extra = 1 + (rest >> postfix + 1);
                int offset = (2 + (rest >> postfix & 1) << extra) - 4 + Read(extra);
                distance = (offset << postfix) + (rest & (1 << postfix) - 1) + direct + 1;
            }
            int farthest = Math.Min(_size, _window);
            if (distance > farthest)
            {
                Word(copy, distance - farthest - 1, end);
                continue;
            }
            if (symbol > 0)
            {
                Array.Copy(_last, 0, _last, 1, 3);
                _last[0] = distance;
            }
            if (copy > end - _size)
            {
                throw new MistakeException();
            }
            Reserve(copy);
            if (distance >= copy)
            {
                _out.AsSpan(_size - distance, copy).CopyTo(_out.AsSpan(_size));
            }
            else if (distance == 1)
            {
                _out.AsSpan(_size, copy).Fill(_out[_size - 1]);
            }
            else
            {
                for (int i = _size; i < _size + copy; i++)
                {
                    _out[i] = _out[i - distance];
                }
            }
            _size += copy;
        }
    }

    /// <summary>So many literals of one type, with the codes by context that are in <paramref name="map"/>.</summary>
    private void Literals(int run, int[][] codes, ReadOnlySpan<int> map, int mode)
    {
        bool same = map.IndexOfAnyExcept(map[0]) < 0;
        int[] code = codes[map[0]];
        if (same && code[0] == 0) // a code without bits
        {
            Reserve(run);
            _out.AsSpan(_size, run).Fill((byte)(code[1] >> 4));
            _size += run;
            return;
        }
        Spend(run);
        int one = _size > 0 ? _out[_size - 1] : 0;
        int two = _size > 1 ? _out[_size - 2] : 0;
        ReadOnlySpan<byte> tables = Shared.Data.AsSpan(Shared.Contexts);
        for (int i = 0; i < run; i++)
        {
            if (!same)
            {
                code = codes[map[mode switch
                {
                    0 => one & 63,
                    1 => one >> 2,
                    2 => tables[one] | tables[256 + two],
                    _ => tables[512 + one] << 3 | tables[512 + two],
                }]];
            }
            two = one;
            one = Symbol(code);
            if (_size == _out.Length)
            {
                Reserve(1);
            }
            _out[_size++] = (byte)one;
        }
    }
}
