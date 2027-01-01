namespace PdfLib;

/// <summary>Counts the entries that an edit copies of the file's arrays and dictionaries.</summary>
internal sealed class Copies
{
    /// <summary>
    /// The most entries of the file's arrays and dictionaries that an edit may copy: each changed page gets its own
    /// annotations, resources and contents, though the file can have one list of them for all.
    /// </summary>
    internal const int Max = 10_000_000;

    private readonly string _what;
    private long _total;

    internal Copies(string what = "the edit copies") => _what = what;

    internal void Count(PdfObject obj) => Count(obj, 0);

    /// <summary>
    /// Counts a copy of <paramref name="obj"/>, with the arrays and dictionaries in it, and 100 bytes of a string or
    /// name as an entry; and <paramref name="more"/>.
    /// </summary>
    internal void Count(PdfObject obj, long more)
    {
        _total += more;
        var stack = new Stack<PdfObject>();
        stack.Push(obj);
        while (stack.TryPop(out PdfObject? item))
        {
            switch (item)
            {
                case PdfArray array:
                    _total += array.Count;
                    foreach (PdfObject value in array)
                    {
                        Push(stack, value);
                    }
                    break;
                case PdfDictionary d:
                    _total += d.Count;
                    foreach (var (key, value) in d)
                    {
                        _total += Hundreds(key);
                        Push(stack, value);
                    }
                    break;
                case PdfString text:
                    _total += text.Value.Length / 100;
                    break;
                case PdfName name:
                    _total += Hundreds(name.Value);
                    break;
            }
            if (_total > Max)
            {
                throw new PdfSyntaxException($"{_what} more than {Max} entries of the file's arrays and dictionaries");
            }
        }
    }

    private static void Push(Stack<PdfObject> stack, PdfObject value)
    {
        if (value is PdfArray or PdfDictionary or PdfString or PdfName)
        {
            stack.Push(value);
        }
    }

    private static int Hundreds(string name) => name.Length >= 25 ? PdfName.Encode(name).Length / 100 : 0;
}
