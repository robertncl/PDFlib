using System.Globalization;
using System.Numerics;
using System.Text;

namespace PdfLib;

/// <summary>
/// A PDF417 symbol (ISO/IEC 15438): rows of bars that stand on each other, as on boarding passes and
/// identity cards. Text beyond ASCII is encoded as ISO 8859-1 if it can be, otherwise as UTF-8, and
/// the symbol says which.
/// </summary>
public sealed class PDF417 : Barcode
{
    private const int Modulus = 929; // there are as many codewords, and they are the numbers of a field
    private const int ToText = 900, ToBytes = 901, ToNumbers = 902, ToOneByte = 913, ToSixes = 924;
    private const int Pad = 900;
    private const int Eci = 927; // an extended channel interpretation follows: 3 is ISO 8859-1, 26 is UTF-8
    private const string Start = "81111113", Stop = "711311121";
    private const int Inf = 1 << 30;

    private readonly string _text;
    private readonly int _rows;
    private readonly int[] _codewords;

    /// <summary>
    /// A symbol of the text <paramref name="data"/>. <paramref name="level"/> is the error correction
    /// level, 0 to 8: about 2 to the power of <paramref name="level"/> damaged codewords can be
    /// corrected. By default it is the one the standard recommends for the amount of data, or lower if
    /// that is what it takes to fit. <paramref name="columns"/> is the number of codewords across, 1 to
    /// 30; by default the symbol is about twice as wide as tall.
    /// </summary>
    public PDF417(string data, int? level = null, int? columns = null)
        : this(data ?? throw new ArgumentException("PDF417 data is text or bytes", nameof(data)), Interpretation(data),
            (data.All(c => c < 256) ? Encoding.Latin1 : Encoding.UTF8).GetBytes(data), level, columns)
    {
    }

    /// <summary>A symbol of the bytes <paramref name="data"/>; the rest is as for text.</summary>
    public PDF417(byte[] data, int? level = null, int? columns = null)
        : this(Encoding.Latin1.GetString(data ?? throw new ArgumentException("PDF417 data is text or bytes", nameof(data))),
            Array.Empty<int>(), data, level, columns)
    {
    }

    private PDF417(string text, int[] prefix, byte[] raw, int? level, int? columns)
    {
        if (raw.Length == 0)
        {
            throw new ArgumentException("a PDF417 symbol needs at least one character", "data");
        }
        if (level is < 0 or > 8)
        {
            throw new ArgumentException("the error correction level is 0 to 8", nameof(level));
        }
        if (columns is < 1 or > 30)
        {
            throw new ArgumentException("a PDF417 symbol has 1 to 30 columns", nameof(columns));
        }
        if (raw.Length > 2710) // digits, 44 in 15 codewords, are the most that fit
        {
            throw new ArgumentException("too much data for a PDF417 symbol", "data");
        }
        var words = new List<int>(prefix);
        Shortest(raw, words);
        int count = words.Count + 1;
        int least = level ?? 0;
        int chosen = level ?? (count <= 40 ? 2 : count <= 160 ? 3 : count <= 320 ? 4 : 5);
        var size = Layout(count + (2 << chosen), columns);
        while (size is null && chosen > least)
        {
            chosen--;
            size = Layout(count + (2 << chosen), columns);
        }
        if (size is not { } found)
        {
            throw new ArgumentException("too much data for a PDF417 symbol" + (columns is null ? "" : " with that number of columns"), "data");
        }
        _text = text;
        Level = chosen;
        (DataColumns, _rows) = found;
        int correction = 2 << chosen;
        var all = new int[DataColumns * _rows - correction];
        Array.Fill(all, Pad);
        all[0] = all.Length;
        words.CopyTo(all, 1);
        _codewords = WithCorrection(all, correction);
    }

    private static int[] Interpretation(string data) =>
        data.All(c => c < 128) ? Array.Empty<int>() : data.All(c => c < 256) ? new[] { Eci, 3 } : new[] { Eci, 26 };

    /// <inheritdoc/>
    public override string Text => _text;

    /// <summary>The error correction level, 0 to 8.</summary>
    public int Level { get; }

    /// <summary>The codewords of data across the symbol.</summary>
    public int DataColumns { get; }

    /// <summary>All codewords: their number, the data and the error correction.</summary>
    public IReadOnlyList<int> Codewords => _codewords;

    /// <inheritdoc/>
    public override int Columns => 17 * DataColumns + 69;

    /// <summary>The rows of codewords. Each should be drawn at least three modules tall.</summary>
    public override int Rows => _rows;

    internal override double DefaultHeight(double width) => 3 * width * _rows / Columns;

    internal override List<(int Row, int Column, int Length)> Runs()
    {
        var runs = new List<(int, int, int)>();
        int[] about = { (_rows - 1) / 3, 3 * Level + (_rows - 1) % 3, DataColumns - 1 }; // told at both ends of three rows
        for (int row = 0; row < _rows; row++)
        {
            int cluster = row % 3;
            var widths = new StringBuilder(Start);
            AddWidths(widths, cluster, 30 * (row / 3) + about[cluster]);
            for (int i = row * DataColumns; i < (row + 1) * DataColumns; i++)
            {
                AddWidths(widths, cluster, _codewords[i]);
            }
            AddWidths(widths, cluster, 30 * (row / 3) + about[(cluster + 2) % 3]);
            int column = 0, at = 0;
            foreach (char c in widths.Append(Stop).ToString())
            {
                if (at++ % 2 == 0)
                {
                    runs.Add((row, column, c - '0'));
                }
                column += c - '0';
            }
        }
        return runs;
    }

    /// <summary>The columns and rows for <paramref name="count"/> codewords (5.9), or null if there are too many.</summary>
    private static (int Across, int Rows)? Layout(int count, int? columns)
    {
        (int, int)? best = null;
        int bestOff = Inf;
        for (int c = columns ?? 1; c <= (columns ?? 30); c++)
        {
            int r = Math.Max(3, (count + c - 1) / c);
            int off = Math.Abs(17 * c + 69 - 2 * 3 * r);
            if (r <= 90 && c * r <= 928 && off < bestOff)
            {
                best = (c, r);
                bestOff = off;
            }
        }
        return best;
    }

    // -- Encodation (5.4) ----------------------------------------------------

    // The characters of the submodes of text compaction, in the order of their values: capital letters,
    // small letters, digits and signs, and punctuation (table 5). U+0080 stands for a value that is no character.
    private static readonly string[] Characters =
    {
        "ABCDEFGHIJKLMNOPQRSTUVWXYZ ", "abcdefghijklmnopqrstuvwxyz ", "0123456789&\r\t,:#-.$/+%*=^\u0080 ",
        ";<>@[\\]_`~!\r\t,:\n-.$/\"|*()?{}'",
    };
    private const int Alpha = 0, Lower = 1, Punctuation = 3;

    // The values that lead from one submode to another, for good.
    private static readonly int[][][] Latches =
    {
        new[] { new int[0], new[] { 27 }, new[] { 28 }, new[] { 28, 25 } },
        new[] { new[] { 28, 28 }, new int[0], new[] { 28 }, new[] { 28, 25 } },
        new[] { new[] { 28 }, new[] { 27 }, new int[0], new[] { 25 } },
        new[] { new[] { 29 }, new[] { 29, 27 }, new[] { 29, 28 }, new int[0] },
    };
    private const int ShiftPunctuation = 29; // for one character, from the other three
    private const int ShiftAlpha = 27; // for one character, from small letters

    // What to go on with.
    private const int TextMode = 0, Bytes = 1, Numbers = 2, One = 3;

    /// <summary>A step in text compaction: what it is, the submode it leaves behind, and the values it adds.</summary>
    private sealed record Step(int What, int To, int[] Values);

    /// <summary>How text compaction can write a character from a submode.</summary>
    private static List<Step> Spellings(int code, int submode)
    {
        var ways = new List<Step>();
        int punctuation = Characters[Punctuation].IndexOf((char)code), capital = Characters[Alpha].IndexOf((char)code);
        for (int to = 0; to < 4; to++)
        {
            int value = Characters[to].IndexOf((char)code);
            int[] latch = Latches[submode][to];
            if (value >= 0)
            {
                ways.Add(new Step(TextMode, to, latch.Append(value).ToArray()));
            }
            else if (to != Punctuation && punctuation >= 0)
            {
                ways.Add(new Step(TextMode, to, latch.Append(ShiftPunctuation).Append(punctuation).ToArray()));
            }
            else if (to == Lower && capital >= 0)
            {
                ways.Add(new Step(TextMode, to, latch.Append(ShiftAlpha).Append(capital).ToArray()));
            }
        }
        return ways;
    }

    /// <summary>Adds the codewords of the data, as few as the compaction modes allow.</summary>
    private static void Shortest(byte[] raw, List<int> words)
    {
        int n = raw.Length;
        var spell = Enumerable.Range(0, 128).Select(c => Enumerable.Range(0, 4).Select(s => Spellings(c, s)).ToArray()).ToArray();
        // The fewest codewords for raw[i..], backwards. textCost[i, s, h] is for text compaction in
        // submode s, with half a codeword open if h is 1; textStep[i, s, h] is what to do there.
        // byteCost[i][p] is for byte compaction after p bytes of a group of six, numberCost[i][p] for
        // numeric compaction after p digits of a group of 44; byteNext and numberNext say whether to
        // stay in it.
        var textCost = new int[n + 1, 4, 2];
        var textStep = new Step[n, 4, 2];
        var byteCost = new int[n + 1][];
        var byteNext = new int[n][];
        var numberCost = new int[n + 1][];
        var numberNext = new int[n][];
        byteCost[n] = new int[6];
        numberCost[n] = new int[44];
        for (int i = n - 1; i >= 0; i--)
        {
            int code = raw[i];
            byteCost[i] = new int[6];
            for (int p = 0; p < 6; p++)
            {
                byteCost[i][p] = (p < 5 ? 1 : 0) + byteCost[i + 1][(p + 1) % 6];
            }
            bool digit = code is >= '0' and <= '9';
            numberCost[i] = new int[44];
            for (int p = 0; p < 44; p++)
            {
                numberCost[i][p] = digit ? (p == 0 || p % 3 == 2 ? 1 : 0) + numberCost[i + 1][(p + 1) % 44] : Inf;
            }
            int toBytes = 1 + byteCost[i][0], toNumbers = 1 + numberCost[i][0];
            for (int s = 0; s < 4; s++)
            {
                for (int half = 0; half < 2; half++)
                {
                    int best = Inf;
                    Step? step = null;
                    if (code < 128)
                    {
                        foreach (Step way in spell[code][s])
                        {
                            int count = half + way.Values.Length;
                            int cost = (count + 1) / 2 - half + textCost[i + 1, way.To, count % 2];
                            if (cost < best)
                            {
                                best = cost;
                                step = way;
                            }
                        }
                    }
                    // What closes an open codeword leads from punctuation to capital letters.
                    int after = half == 1 && s == Punctuation ? Alpha : s;
                    if (2 + textCost[i + 1, after, 0] < best)
                    {
                        best = 2 + textCost[i + 1, after, 0];
                        step = new Step(One, after, Array.Empty<int>());
                    }
                    if (toBytes < best)
                    {
                        best = toBytes;
                        step = new Step(Bytes, Alpha, Array.Empty<int>());
                    }
                    if (toNumbers < best)
                    {
                        best = toNumbers;
                        step = new Step(Numbers, Alpha, Array.Empty<int>());
                    }
                    textCost[i, s, half] = best;
                    textStep[i, s, half] = step!;
                }
            }
            int toText = 1 + textCost[i, Alpha, 0];
            byteNext[i] = Choose(byteCost[i], Bytes, toNumbers, Numbers, toText);
            numberNext[i] = Choose(numberCost[i], Numbers, toBytes, Bytes, toText);
        }

        int at = 0, mode = TextMode, submode = Alpha;
        int pending = -1; // the first half of an open codeword
        while (at < n)
        {
            if (mode == TextMode)
            {
                Step step = textStep[at, submode, pending >= 0 ? 1 : 0];
                submode = step.To;
                foreach (int value in step.What != TextMode && pending >= 0 ? new[] { ShiftPunctuation } : step.Values)
                {
                    if (pending < 0)
                    {
                        pending = value;
                    }
                    else
                    {
                        words.Add(30 * pending + value);
                        pending = -1;
                    }
                }
                if (step.What == One)
                {
                    words.Add(ToOneByte);
                    words.Add(raw[at]);
                }
                else if (step.What != TextMode)
                {
                    mode = step.What;
                    continue;
                }
                at++;
                continue;
            }
            int start = at;
            int[][] next = mode == Bytes ? byteNext : numberNext;
            int group = mode == Bytes ? 6 : 44;
            at++;
            while (at < n && next[at][(at - start) % group] == mode)
            {
                at++;
            }
            if (mode == Bytes)
            {
                AddBytes(raw.AsSpan(start, at - start), words);
            }
            else
            {
                AddNumbers(raw.AsSpan(start, at - start), words);
            }
            if (at < n)
            {
                mode = next[at][(at - start) % group];
                if (mode == TextMode)
                {
                    words.Add(ToText);
                    submode = Alpha;
                }
            }
        }
        if (pending >= 0)
        {
            words.Add(30 * pending + ShiftPunctuation);
        }
    }

    /// <summary>
    /// Whether to stay in a compaction mode, for each position in its group: only if leaving costs
    /// more. Lowers the costs to those of leaving.
    /// </summary>
    private static int[] Choose(int[] cost, int mode, int toOther, int other, int toText)
    {
        int leave = Math.Min(toOther, toText);
        int[] next = cost.Select(c => c <= leave ? mode : toOther < toText ? other : TextMode).ToArray();
        for (int p = 0; p < cost.Length; p++)
        {
            cost[p] = Math.Min(cost[p], leave);
        }
        return next;
    }

    private static void AddBytes(ReadOnlySpan<byte> run, List<int> words)
    {
        words.Add(run.Length % 6 == 0 ? ToSixes : ToBytes);
        for (; run.Length >= 6; run = run[6..])
        {
            AddInBase900(new BigInteger(run[..6], isUnsigned: true, isBigEndian: true), 5, words);
        }
        foreach (byte b in run)
        {
            words.Add(b);
        }
    }

    private static void AddNumbers(ReadOnlySpan<byte> run, List<int> words)
    {
        words.Add(ToNumbers);
        while (!run.IsEmpty)
        {
            int length = Math.Min(44, run.Length);
            string digits = "1" + Encoding.ASCII.GetString(run[..length]);
            AddInBase900(BigInteger.Parse(digits, NumberStyles.None, CultureInfo.InvariantCulture), length / 3 + 1, words);
            run = run[length..];
        }
    }

    private static void AddInBase900(BigInteger number, int count, List<int> words)
    {
        int at = words.Count;
        for (int i = 0; i < count; i++)
        {
            number = BigInteger.DivRem(number, 900, out BigInteger digit);
            words.Insert(at, (int)digit);
        }
    }

    // -- Error correction (5.10) ---------------------------------------------

    /// <summary><paramref name="words"/> and their <paramref name="count"/> error correction codewords.</summary>
    private static int[] WithCorrection(int[] words, int count)
    {
        static int Reduced(int value)
        {
            int rest = value % Modulus;
            return rest < 0 ? rest + Modulus : rest;
        }

        var generator = new int[count + 1]; // the highest power first
        generator[0] = 1;
        int root = 1;
        for (int i = 1; i <= count; i++) // times (x - 3^i)
        {
            root = root * 3 % Modulus;
            for (int k = i; k > 0; k--)
            {
                generator[k] = Reduced(generator[k] - root * generator[k - 1]);
            }
        }
        var rest = new int[count + 1];
        foreach (int word in words)
        {
            int factor = (word + rest[0]) % Modulus;
            for (int k = 0; k < count; k++)
            {
                rest[k] = Reduced(rest[k + 1] - factor * generator[k + 1]);
            }
        }
        return words.Concat(rest.Take(count).Select(r => (Modulus - r) % Modulus)).ToArray();
    }

    // -- Bars (annex A) ------------------------------------------------------

    // The bars and spaces of each codeword, for each third row: 17 modules, of which the first is always
    // dark and the last light. The 15 between them are three characters of five bits, "0" to "9" and "A" to "V".
    private static readonly string[] Bars =
    {
        "QN0TBOULUQJGT9SUKVL30QHOL1GA10L0OA0GLN0QROTDULJGQPSTCVB30LHOB1GBN0LROQTUBJGLPSQSVBHOLOUBROLTUBPSLSVB"
        + "TUUNTQBGT5SUIVKJ0Q9OT4UKHGQ8S910KGOQ8E90GKGC908KRGQDST6V9J0KPOQCU9HGKOSQCF9GOKOE9RGKTSQEV9POKSU9OSKS"
        + "F9TSKUV9SU9SFKB0Q5OT2UK9GQ4ST2F8H0K8OQ4E8GGK8C8G88G48R0KDOQ6U8PGKCSQ6F8OOKCE8OC8O68TOKEU8SSKEF8SE8UU"
        + "K5GQ2ST1F890K4OQ2E88GK4CQ27888K46884K438DGK6SQ3F8COK6E8CCK678C68C3K7F8E7850K2OQ1E84GK2CQ17848K26844K"
        + "2384286O86C86682GQ0NK16K13821PBGSLSUAVIJ0P9OSKUIHGP8SSKF510IGO50GIRGPDSSMV5J0IPOPCU5HGIOS5GO5GC5RGIT"
        + "SPEV5POISU5OS5OE5TSIUV5SU5UVRB0TLOUQUR9GTKSUQFMH0R8OTKEMGGR8CTK7MG8R86IB0P5OSIUMR0I9GP4SSIFMPGRCSTMF"
        + "DH04GGI8CP47DGGMOCDG84R0IDOP6UDR04PGICSP6FDPGMSSREFDOO4OCDOC4TOIEUDTO4SSIEFDSSMUFDSE4UUDUU4UFDUFR5GT"
        + "ISUPFM90R4OTIEM8GR4CTI7M88R46M84M82I5GP2SSHFMDGI4OP2ECP048GR6EP27COG488I46CO8MC6I434824DGI6SP3FCTG4C"
        + "OI6ECSOMEEI67CSC4C64C34ESI7FCUS4EECUE4E7CU7CVFM50R2OTHEM4GR2CTH7M48R26M44R23M42M41450I2OP1ECD044GI2C"
        + "P17CCGM6CR37CC8444I23CC4M63CC246OI3ECEO46CI37CECM77CE6463CE3CFECF7M2GR1CTGNM28R16M24R13M22M2142GI1CP"
        + "0NC6G428I16C68M36I13C64422C6242143CC7CC76C73R0MR0JM11I0M414C34C32C31HB0OLOSAUH9GOKS2H0H8OOKE2GGH8C2G"
        + "82G42R0HDOOMU2PGHCSOMF2OOHCE2OC2O62TOHEU2SSHEF2SE2UU2UFPLGSQSUDFJ90PKOSQEJ8GPKCSQ7J88PK6J84PK3H5GOIS"
        + "S9FJDGH4OOIE6P028GPMEOI76OGJCCH466O82846O42DGH6SOJF6TG2COPNF6SOJEEH676SC2C66S62ESH7F6US2EE6UE2E72FF6"
        + "VFRL0TQOUTERKGTQCUT7RK8TQ6RK4TQ3RK2J50PIOSPEND0J4GTRESP7NCGRMCTR7NC8J44PI3NC4RM3J41250H2OOHE6D024GH2"
        + "COH7ET06CGJ6CPJ7ESGNECRN7H23ES86C4J63ES424126OH3E6EO26CH37EUO6ECJ77EUCNF72636E327E6FE277EVE6F7RIGTPC"
        + "USNRI8TP6RI4TP3RI2RI1J2GPHCSONN6GJ28TPNN68RJ6PH3N64J22N62J21N6122GH1COGN66G228H16EEG668J36H13EE8N762"
        + "22EE466222166123CH1N67C236EFC676233EF667323NEFNRH8TOMRH4TOJRH2RH1J18PGMN38J14PGJN34RHJN32J11N31218H0"
        + "M638214H0JE78634J1JE74N3J211E72631E7163ME7ME7JTOBRGHPGBJ0IJ0H20K61KE3K20H61HGLG190GKO18GGKCOA7188GK6"
        + "184GK31DGGMSOBF1COGME1CCGM71C61C31ESGNF1EE1E71FFHL0OQOSDEHKGOQCHK8OQ6HK4OQ3HK2150GIOO9E3D014GOREO973"
        + "CGHMCOR73C8144GI33C4HM314116OGJE3EO16CGJ73ECHN73E616317E3FE1773F7PQGSTCUENPQ8ST6PQ4ST3PQ2PQ1HIGOPCJM"
        + "GHI8OP6JM8PR6OP3JM4HI2JM2HI1JM112GGHC36G128OPN7EG368HJ6GH37E8JN61227E436212136113CGHN37C1367FC376133"
        + "7F637313N37N7FNTT8UUMTT4UUJTT2TT1PP8SSMRR8TTMSSJRR4TTJRR2PP1RR1HH8OOMJJ8HH4OOJNN8JJ4PPJNN4RRJHH1NN2J"
        + "J1NN1118GGM338114GGJ778334HHJFF8774JJJ111FF4NNJ331FF211M33M11J77M33JFFM77JFFJTSKUUBTSITSHPOKSSBRPKTS"
        + "RRPIPOHRPHHGKOOBJHKHGINJKJHIHGHNJIJHHNJH10KGGB31KHGR73K31I10HF7K73I31HF7I73HF7H31RF7RTS9ROQROPJGQNHQ"
        + "NHP30Q71QF3QF3P0L00KGGAC0K80K40K20MO0MC0M60M30NE0N7GQGGQ8OD6GQ4OD3GQ2GQ10IGG9C1MGGRCG961M8GR61M4GR31"
        + "M20I11M10JCG9N1NCGRN1N60J31N30JN1NNOT8OT4OT2OT1GP8HR8OTMOCJHR4OTJHR2GP1HR10H81J80H4G8J3N81J40H23N41J"
        + "20H13N21J10HM1JM0HJ3NM1JJ3NJSUKSUISUHOSKPTKSURPTIOSHPTHGOKOCBHPKOSRJRKHPIGOHJRIHPHJRH0GKG8B1HKGOR3JK"
        + "1HI0GH7NK3JI1HH7NI3JH0GR1HR3JR7NRUVAUV9SUATUQSU9TUPOSAPSQOS9RTQPSPRTPGOAHOQGO9JPQHOPNRQ",
        "ULGVAST90UKOVAET8GUKCVA7T88UK6T84UK3T82TDGUMSVBFQP0TCOUMEQOGTCCUM7QO8TC6QO4TC3QO2QTGTESUNFLP0QSOTEEL"
        + "OGQSCTE7LO8QS6LO4QS3LO2LTGQUSTFFBP0LSOQUEBOGLSCQU7BO8LS6BO4LS3BTGLUSQVFBSOLUEBSCLU7BS6BUSLVFBUEBU7T5"
        + "0UIOV9ET4GUICV97T48UI6T44UI3T42T41QD0T6OUJEQCGT6CUJ7QC8T66QC4T63QC2QC1KT0QEOT7EKSGQECT77KS8QE6KS4QE3"
        + "KS2KS19T0KUOQFE9SGKUCQF79S8KU69S4KU39S29UOKVE9UCKV79U69U39VE9V7T2GUHCV8NT28UH6T24UH3T22T21Q6GT3CUHNQ"
        + "68T36Q64T33Q62Q61KEGQ7CT3NKE8Q76KE4Q73KE2KE18UGKFCQ7N8U8KF68U4KF38U28U18VCKFN8V68V38VNT18UGMT14UGJT1"
        + "2T11Q38T1MQ34T1JQ32Q31K78Q3MK74Q3JK72K718F8K7M8F4K7J8F28F18FM8FJT0KUGBT0IT0HQ1KT0RQ1IQ1HK3KQ1RK3IK3H"
        + "87KK3R87I87HT0AT09Q0QQ0PK1QK1PSL0UAOV5ESKGUACV57SK8UA6SK4UA3SK2SK1PD0SMOUBEPCGSMCUB7PC8SM6PC4SM3PC2P"
        + "C1IT0PEOSNEISGPECSN7IS8PE6IS4PE3IS2IS15T0IUOPFE5SGIUCPF75S8IU65S4IU35S25UOIVE5UCIV75U65U35VE5V7UQGVD"
        + "CDFOUQ8VD6D7SUQ4VD3D3UUQ2UQ1SIGU9CV4NTMGSI8VDNTM8UR6U93TM4SI2TM2SI1TM1P6GSJCU9NREGP68SJ6RE8TN6SJ3RE4"
        + "P62RE2P61RE1IEGP7CSJNMUGIE8P76MU8RF6P73MU4IE2MU2IE1MU14UGIFCP7NDUG4U8IF6DU8MV6IF3DU44U2DU24U14VCIFND"
        + "VC4V6DV64V3DV34VNUP8VCMCNSUP4VCJCJUUP2CHVUP1SH8U8MTJ8SH4U8JTJ4UPJTJ2SH1TJ1P38SHMR78P34SHJR74TJJR72P3"
        + "1R71I78P3MMF8I74P3JMF4R7JMF2I71MF14F8I7MCV84F4I7JCV4MFJCV24F1CV14FMCVM4FJCVJUOKVCBCBUUOIC9VUOHSGKU8B"
        + "THKUORTHISGHTHHP1KSGRR3KP1IR3IP1HR3HI3KP1RM7KR3RM7II3HM7H47KI3RCFK47ICFI47HCFH47RCFRUOAC5VUO9SGATGQS"
        + "G9TGPP0QR1QP0PR1PI1QM3QI1PM3P43QC7Q43PC7PUO5SG5TGDP0DR0TI0TM1TSAGU5CV2NSA8U56SA4U53SA2SA1OMGSBCU5NOM"
        + "8SB6OM4SB3OM2OM1HEGONCSBNHE8ON6HE4ON3HE2HE12UGHFCONN2U8HF62U4HF32U22U12VCHFN2V62V32VNUD8V6M6NSUD4V6J"
        + "6JUUD26HVUD1S98U4MSR8S94U4JSR4UDJSR2S91SR1OJ8S9MPN8OJ4S9JPN4SRJPN2OJ1PN1H78OJMJF8H74OJJJF4PNJJF2H71J"
        + "F12F8H7M6V82F4H7J6V4JFJ6V22F16V12FM6VM2FJ6VJVEKENONBUVEIEJSN9VVEHEHUEGVUCKV6B6BUUTKVERERU69VUTIUCHEP"
        + "VUTHS8KU4BSPKS8ITRKUTRS8HTRISPHTRHOHKS8RPJKOHIRNKPJIOHHRNIPJHRNHH3KOHRJ7KH3INFKJ7IH3HNFIJ7HNFH27KH3R"
        + "6FK27IEVK6FI27HEVI6FHEVH27R6FRVEAEBSN5VVE9E9UE8VUCA65VUSQUC9EDVUSPS8ASOQS89TPQSOPTPPOGQPHQOGPRJQPHPR"
        + "JPH1QJ3QH1PN7QJ3PN7P23Q67Q23PEFQ67PEFPVE5E5UE4VUC5USDS85SODTOTOGDPGTRHTH0TJ1TN3T21T63TE7TE2VS58U2MS5"
        + "4U2JS52S51OB8S5MOB4S5JOB2OB1GN8OBMGN4OBJGN2GN11F8GNM1F4GNJ1F21F11FM1FJU6KV3B3BUU6I39VU6HS4KU2BSDKS4I"
        + "SDIS4HSDHO9KS4RORKO9IORIO9HORHGJKO9RHNKGJIHNIGJHHNH17KGJR3FK17I3FI17H3FH17R3FRV7A7BSJLVV7979U78VU6A3"
        + "5VUEQU697DVUEPS4ASCQS49STQSCPSTPO8QOPQO8PPRQOPPPRPGHQHJQGHPJNQHJPJNP13Q37Q13P7FQ37P7FPFBONLUF9SNKVF8"
        + "UF8FV7575UVFDFDU74VFCVU65UEDUUTS45SCDSSTTTTO8DOOTPPTRRTGGTHHTJJTNNT11T33T77TF5SNIVF4UF4F72VF6VF2UF2F"
        + "F1FS2KS2IS2HO5KS2RO5IO5HGBKO5RGBIGBH0NKGBR0NI0NH0NRU3A1LVU39S2AS6QS29S6PO4QODQO4PODPG9QGRQG9PGRP0JQ1"
        + "NQ0JP1NPV3L3LU3KVU35U7DS25S6DSETO4DOCTOTTG8TGPTHRT0HT1JT3NT7LSJQV7KU7KF3IV7MVFLONQUFKSNQFFKEFK77IUFM"
        + "U7IFFMFFISNPFFIEFI77HFFJFFHEFH7FGNO2QO2PG5QG5P0BQ0BPS3DO2DO6TG4TGDT09T0RT1QV3QU3QF7QSJTF7QE7Q73PF7RF"
        + "FQONTEFQCNT7FQ6FQ37PEFRE7P7FR7FPCNSNFP6FP37ONFPNFOMFOJ1TF3TE3T77TCJUN7T67T33SN7TN7SM7SJ",
        "LFGQNSAF0L7OQJUA7GL3SQHVA3OL1UA1SVB8BFGLNSVB4B7OLJUVB2B3SLHVVB1B1UUN8VBMBNSUN4VBJBJUUN2BHVUN1TF8UNMT"
        + "F4UNJTF2TF1QV8TFMQV4TFJQV2QV1LV8QVMLV4QVJLV29F0KNOQBU97GKJSQ9V93OKHU91SKGV90UV9K9NOKRUV9I9JSKPVV9H9H"
        + "U9GVUJKV9R9RUUJI9PVUJHT7KUJRT7IT7HQFKT7RQFIQFHKVKQFRKVIKVH8NGKBSQ5V8JOK9U8HSK8V8GU8GFV8Q8RSKDVV8P8PU"
        + "8OVUHQ8TVUHPT3QT3PQ7QQ7PKFQKFP8BOK5U89SK4V88U88FV8D8DU8CVUGTT1TQ3T85SK2V84U84F86V82U82F5F0INOPBU57GI"
        + "JSP9V53OIHU51SIGV50UV5K5NOIRUV5I5JSIPVV5H5HU5GVUBKV5R5RUUBI5PVUBHSNKUBRSNISNHPFKSNRPFIPFHIVKPFRIVIIV"
        + "HMNGRBSTLVD70MJOR9UD3GMHSR8VD1OMGUD0SMGFD0E4NGIBSP5VDNG4JOI9UDJOMPUI8VDHS4GUDGU4GFDGFV4Q4RSIDVVDQV4P"
        + "DRS4PUVDPDPU4OVDOVU9Q4TVURQU9PDTVURPSJQTNQSJPTNPP7QRFQP7PRFPIFQIFPCN0MBOR5UCJGM9SR4VCHOM8UCGSM8FCGEC"
        + "G74BOI5UCRO49SI4VCPSMCVCOU48FCOFV4D4DUVCTCTU4CVCSVU8TUPTSHTTJTP3TR7TI7TCBGM5SR2VC9OM4UC8SM4FC8EC8745"
        + "SI2VCDS44UCCU44FCCF46VCEVC5OM2UC4SM2FC4EC4742UC6U42FC6FC2SM1FC2EC2741FC3FC1EC172NGHBSOLV2JOH9U2HSH8V"
        + "2GU2GFV2Q2RSHDVV2P2PU2OVU5Q2TVU5PSBQSBPONQONPHFQHFP6N0JBOPLU6JGJ9SPKV6HOJ8U6GSJ8F6GE6G72BOH5U6RO29SH"
        + "4V6PSJCV6OU28F6OFV2D2DUV6T6TU2CV6SVU4TUDTS9TSRTOJTPNTH7TNBGRLSTQVEJ0N9ORKUEHGN8SRKFEGON8EEGCN87EG66B"
        + "GJ5SPIVERG69OJ4UEPONCUJ4FEOS68EEOE687EO725SH2V6DS24UETS6CU24FESU6CFESF26V6EVEUVEB0N5ORIUE9GN4SRIFE8O"
        + "N4EE8CN47E86E8365OJ2UEDO64SJ2FECSN6FECE647EC722U66U22FEEU66FEEFE5GN2SRHFE4ON2EE4CN27E46E4362SJ1FE6S6"
        + "2EE6E627E6721F63FE7FE2ON1EE2CN17E26E2361EE3E617E37E1CN0NE16E1360NE1NE0ME0J1BOGLU19SGKV18U18F1DU1CVU2"
        + "TS5TOBTGNT3BGHLSOQV39OHKU38SHKF38E38715SGIV3DS14U3CU14F3CF16V3EV7B0JLOPQU79GJKSPQF78OJKE78CJK7786783"
        + "35OHIU7DO34SHIF7CS34E7CE3477C712U36U12F7EU36F7EFNLGRQSTTFF90NKORQEF8GNKCRQ7F88NK6F84NK3F8275GJISPPFF"
        + "DG74OJIEFCONMEJI7FCC746FC6743FC332SHHF76S32EFES76E327FEE767FE711F33F77FFFFF50NIORPEF4GNICRP7F48NI6F4"
        + "4NI3F42F4172OJHEF6O72CJH7F6CNJ7F66723F6331E73E317F7E737F77F2GNHCRONF28NH6F24NH3F22F2171CJGNF3C716F36"
        + "713F3330N71NF3NF18NGMF14NGJF12F1170MF1M70JF1JF0KNGBF0IF0H70BF0R0LSGAV0KU0KF0MV1LOGQU1KSGQF1KE1K70IU1"
        + "MU0IF1MF3LGHQSOTF3KOHQE3KCHQ73K63K31ISGPF3MS1IE3ME1I73M70HF1JF3NF7L0JQOPTE7KGJQCPT77K8JQ67K4JQ37K27K"
        + "13IOHPE7MO3ICHP77MCJR77M63I37M31HE3JE1H77NE3J77N7NQGRTCTUNNQ8RT6NQ4RT3NQ2NQ17IGJPCPSNFMG7I8JP6FM8NR6"
        + "JP3FM47I2FM27I1FM13HCHON7JC3H6FNC7J63H3FN67J3FN31GN3HN7JNFNNNP8RSMNP4RSJNP2NP17H8JOMFJ87H4JOJFJ4NPJF"
        + "J27H1FJ13GM7HM3GJFJM7HJFJJNOKRSBNOINOH7GKJOBFHK7GIFHI7GHFHH3GB7GRFHRNOANO97GAFGQ7G9FGP0AU0AF0QSGDF0Q"
        + "E0Q709F0RF1QOGTE1QCGT71Q61Q30PE1RE0P71R73QGHTCOUN3Q8HT63Q4HT33Q23Q11PCGSN3RCHTN3R61P33R30ON1PN3RNJT8"
        + "PUMJT4PUJJT2JT13P8HSM7R8JTMHSJ7R43P27R23P17R11OM3PM1OJ7RM3PJ7RJRUKTVBRUIRUHJSKPUBNTKJSINTIJSHNTH3OKH"
        + "SB7PK3OIFRK7PI3OHFRI7PHFRH1OB3OR7PRFRRRUARU9JSANSQJS9NSP3OA7OQ3O9FPQ7OPFPPRU5JS5NSD3O57ODFOT0DE0D70T"
        + "CGEN0T60T30CN0TN1T8GUM1T4GUJ1T21T10SM1TM0SJ1TJHUKOVBHUIHUH1SKGUB3TKHUR3TI1SH3TH0SB1SR3TRPVAPV9HUAJUQ"
        + "HU9JUP1SA3SQ1S97TQ3SP7TPPV5HU5JUD1S53SD7ST0EM0EJ0UKGFB0UI0UH0EB0URGVAGV90UA1UQ0U91UPOVL",
    };

    private static int FiveBits(char c) => c <= '9' ? c - '0' : c - 'A' + 10;

    /// <summary>Adds the widths of the four bars and four spaces of a codeword, from a bar.</summary>
    private static void AddWidths(StringBuilder widths, int cluster, int word)
    {
        string bars = Bars[cluster];
        int middle = FiveBits(bars[3 * word]) << 10 | FiveBits(bars[3 * word + 1]) << 5 | FiveBits(bars[3 * word + 2]);
        int bits = 1 << 16 | middle << 1;
        int count = 1;
        for (int i = 15; i >= 0; i--)
        {
            if ((bits >> i & 1) == (bits >> i + 1 & 1))
            {
                count++;
            }
            else
            {
                widths.Append((char)('0' + count));
                count = 1;
            }
        }
        widths.Append((char)('0' + count));
    }
}
