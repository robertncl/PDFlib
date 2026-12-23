namespace PdfLib;

/// <summary>
/// The adaptive binary arithmetic decoder of JBIG2 and JPEG 2000 (ITU-T T.88, annex E, and T.800, annex C).
/// </summary>
/// <remarks>
/// A context is a byte: the number of a row of the table of probabilities, times 2, plus the more
/// probable symbol. Past the end of the data there are 1 bits, as the standards say. An encoder leaves out
/// only a few bytes, though, so much more means damage: a few bytes must not cost the work of a large image.
/// </remarks>
internal sealed class Mq
{
    /// <summary>The most bytes to go on for past the end of the data.</summary>
    private const int MostPast = 64;

    // T.88, table E.1: the probability, the next row after a more and a less probable symbol, and whether
    // the latter also switches which symbol is the more probable.
    private static readonly int[] Rows =
    {
        0x5601, 1, 1, 1, 0x3401, 2, 6, 0, 0x1801, 3, 9, 0, 0x0AC1, 4, 12, 0, 0x0521, 5, 29, 0, 0x0221, 38, 33, 0,
        0x5601, 7, 6, 1, 0x5401, 8, 14, 0, 0x4801, 9, 14, 0, 0x3801, 10, 14, 0, 0x3001, 11, 17, 0,
        0x2401, 12, 18, 0, 0x1C01, 13, 20, 0, 0x1601, 29, 21, 0, 0x5601, 15, 14, 1, 0x5401, 16, 14, 0,
        0x5101, 17, 15, 0, 0x4801, 18, 16, 0, 0x3801, 19, 17, 0, 0x3401, 20, 18, 0, 0x3001, 21, 19, 0,
        0x2801, 22, 19, 0, 0x2401, 23, 20, 0, 0x2201, 24, 21, 0, 0x1C01, 25, 22, 0, 0x1801, 26, 23, 0,
        0x1601, 27, 24, 0, 0x1401, 28, 25, 0, 0x1201, 29, 26, 0, 0x1101, 30, 27, 0, 0x0AC1, 31, 28, 0,
        0x09C1, 32, 29, 0, 0x08A1, 33, 30, 0, 0x0521, 34, 31, 0, 0x0441, 35, 32, 0, 0x02A1, 36, 33, 0,
        0x0221, 37, 34, 0, 0x0141, 38, 35, 0, 0x0111, 39, 36, 0, 0x0085, 40, 37, 0, 0x0049, 41, 38, 0,
        0x0025, 42, 39, 0, 0x0015, 43, 40, 0, 0x0009, 44, 41, 0, 0x0005, 45, 42, 0, 0x0001, 45, 43, 0,
        0x5601, 46, 46, 0,
    };

    // By context: the probability, and the context after a more and a less probable symbol.
    private static readonly uint[] Qe = Enumerable.Range(0, Rows.Length / 2).Select(i => (uint)Rows[i / 2 * 4]).ToArray();
    private static readonly byte[] More =
        Enumerable.Range(0, Rows.Length / 2).Select(i => (byte)(2 * Rows[i / 2 * 4 + 1] + i % 2)).ToArray();
    private static readonly byte[] Less = Enumerable.Range(0, Rows.Length / 2)
        .Select(i => (byte)(2 * Rows[i / 2 * 4 + 2] + (i % 2 ^ Rows[i / 2 * 4 + 3]))).ToArray();

    private readonly byte[] _data;
    private readonly int _end;
    private int _position;
    private uint _a;
    private uint _c;
    private int _left;
    private int _past;

    internal Mq(byte[] data, int start, int end)
    {
        _data = data;
        _end = end;
        _position = start;
        _c = At(_position) << 16;
        Fill();
        _c <<= 7;
        _left -= 7;
        _a = 0x8000;
    }

    private uint At(int i) => i < _end ? _data[i] : 0xFFu;

    private void Fill()
    {
        uint after = At(_position + 1);
        if (At(_position) != 0xFF)
        {
            _position++;
            _c += after << 8;
            _left = 8;
        }
        else if (after > 0x8F) // a marker: the end
        {
            if (++_past > MostPast)
            {
                throw new PdfSyntaxException("the arithmetic-coded data is cut off");
            }
            _c += 0xFF00;
            _left = 8;
        }
        else
        {
            _position++;
            _c += after << 9;
            _left = 7;
        }
    }

    internal int Bit(byte[] contexts, int i)
    {
        int context = contexts[i];
        uint q = Qe[context];
        _a -= q;
        bool likely;
        if (_c >> 16 < q)
        {
            likely = _a < q;
            _a = q;
        }
        else
        {
            _c -= q << 16;
            if ((_a & 0x8000) != 0)
            {
                return context & 1;
            }
            likely = _a >= q;
        }
        contexts[i] = likely ? More[context] : Less[context];
        do
        {
            if (_left == 0)
            {
                Fill();
            }
            _a <<= 1;
            _c <<= 1;
            _left--;
        }
        while ((_a & 0x8000) == 0);
        return likely ? context & 1 : context & 1 ^ 1;
    }
}
