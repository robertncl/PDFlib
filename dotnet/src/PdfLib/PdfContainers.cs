using System.Collections;
using System.Text;

namespace PdfLib;

/// <summary>An array object (7.3.6).</summary>
public sealed class PdfArray : PdfObject, IReadOnlyList<PdfObject>, IEquatable<PdfArray>
{
    private readonly List<PdfObject> _items = new();

    /// <summary>Makes an empty array.</summary>
    public PdfArray()
    {
    }

    /// <summary>Makes an array, converting each item with <see cref="PdfObject.From(object?)"/>.</summary>
    public PdfArray(IEnumerable<object?> items)
    {
        foreach (object? item in items)
        {
            Add(item);
        }
    }

    /// <summary>Makes an array, converting each item with <see cref="PdfObject.From(object?)"/>.</summary>
    public static PdfArray Of(params object?[] items) => new(items);

    /// <summary>The number of items.</summary>
    public int Count => _items.Count;

    /// <summary>Gets or sets an item.</summary>
    public PdfObject this[int index]
    {
        get => _items[index];
        set => _items[index] = value;
    }

    /// <summary>Adds an item, converting it with <see cref="PdfObject.From(object?)"/>.</summary>
    public PdfArray Add(object? item)
    {
        _items.Add(From(item));
        return this;
    }

    /// <summary>Removes the item at <paramref name="index"/>.</summary>
    public void RemoveAt(int index) => _items.RemoveAt(index);

    /// <inheritdoc/>
    public IEnumerator<PdfObject> GetEnumerator() => _items.GetEnumerator();

    IEnumerator IEnumerable.GetEnumerator() => GetEnumerator();

    /// <inheritdoc/>
    public override void WriteTo(Stream output)
    {
        output.WriteByte((byte)'[');
        for (int i = 0; i < _items.Count; i++)
        {
            if (i > 0)
            {
                output.WriteByte((byte)' ');
            }
            WriteDirect(_items[i], output);
        }
        output.WriteByte((byte)']');
    }

    /// <inheritdoc/>
    public bool Equals(PdfArray? other) => other is not null && other._items.SequenceEqual(_items);

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as PdfArray);

    /// <inheritdoc/>
    public override int GetHashCode()
    {
        var hash = new HashCode();
        foreach (PdfObject item in _items)
        {
            hash.Add(item);
        }
        return hash.ToHashCode();
    }

    /// <inheritdoc/>
    public override string ToString() => Encoding.Latin1.GetString(ToBytes());
}

/// <summary>
/// A dictionary object (7.3.7). Keys are names, given without the slash. Entries keep the
/// order they were added in. Setting a null value removes the entry, because the spec treats
/// a null value as an absent entry.
/// </summary>
public sealed class PdfDictionary : PdfObject, IEnumerable<KeyValuePair<string, PdfObject>>, IEquatable<PdfDictionary>
{
    // A list keeps insertion order, and is quick to search while it is short, as most dictionaries are. A longer
    // one gets an index, and then an entry that is removed leaves its place empty (a null key) until many are.
    private const int IndexedFrom = 16;
    private readonly List<KeyValuePair<string, PdfObject>> _entries = new();
    private Dictionary<string, int>? _index;
    private int _removed;

    /// <summary>Makes an empty dictionary.</summary>
    public PdfDictionary()
    {
    }

    /// <summary>
    /// Makes a dictionary whose keys are strings or <see cref="PdfName"/>s, converting each
    /// value with <see cref="PdfObject.From(object?)"/>.
    /// </summary>
    public PdfDictionary(IDictionary entries)
    {
        foreach (DictionaryEntry entry in entries)
        {
            Set(KeyOf(entry.Key), entry.Value);
        }
    }

    private static string KeyOf(object key) => key switch
    {
        PdfName name => name.Value,
        string text => text,
        _ => throw new ArgumentException($"dictionary keys are names, got {key.GetType().Name}"),
    };

    /// <summary>The number of entries.</summary>
    public int Count => _entries.Count - _removed;

    /// <summary>The keys, in order.</summary>
    public IEnumerable<string> Keys => _entries.Where(e => e.Key is not null).Select(e => e.Key);

    /// <summary>Gets an entry (null if absent) or sets one.</summary>
    public PdfObject? this[string key]
    {
        get => Get(key);
        set => Set(key, value);
    }

    /// <summary>Returns the entry for <paramref name="key"/>, or null if there is none.</summary>
    public PdfObject? Get(string key)
    {
        int index = IndexOf(key);
        return index < 0 ? null : _entries[index].Value;
    }

    /// <summary>Sets an entry, converting the value with <see cref="PdfObject.From(object?)"/>.</summary>
    public PdfDictionary Set(string key, object? value)
    {
        PdfObject converted = From(value);
        int index = IndexOf(key);
        if (converted is PdfNull)
        {
            if (index >= 0)
            {
                RemoveAt(index);
            }
        }
        else if (index >= 0)
        {
            _entries[index] = new(key, converted);
        }
        else
        {
            _entries.Add(new(key, converted));
            if (_index is not null)
            {
                _index[key] = _entries.Count - 1;
            }
            else if (_entries.Count > IndexedFrom)
            {
                MakeIndex();
            }
        }
        return this;
    }

    /// <summary>Whether the dictionary has an entry for <paramref name="key"/>.</summary>
    public bool ContainsKey(string key) => IndexOf(key) >= 0;

    /// <summary>Removes an entry. Returns whether there was one.</summary>
    public bool Remove(string key)
    {
        int index = IndexOf(key);
        if (index < 0)
        {
            return false;
        }
        RemoveAt(index);
        return true;
    }

    private int IndexOf(string key)
    {
        if (_index is not null)
        {
            return key is not null && _index.TryGetValue(key, out int found) ? found : -1;
        }
        for (int i = 0; i < _entries.Count; i++)
        {
            if (_entries[i].Key == key)
            {
                return i;
            }
        }
        return -1;
    }

    private void RemoveAt(int index)
    {
        if (_index is null)
        {
            _entries.RemoveAt(index);
            return;
        }
        _index.Remove(_entries[index].Key);
        _entries[index] = default;
        if (2 * ++_removed > _entries.Count)
        {
            _entries.RemoveAll(e => e.Key is null);
            _removed = 0;
            MakeIndex();
        }
    }

    private void MakeIndex()
    {
        _index = new Dictionary<string, int>(_entries.Count);
        for (int i = 0; i < _entries.Count; i++)
        {
            _index[_entries[i].Key] = i;
        }
    }

    /// <inheritdoc/>
    public IEnumerator<KeyValuePair<string, PdfObject>> GetEnumerator() =>
        (_removed == 0 ? _entries : _entries.Where(e => e.Key is not null)).GetEnumerator();

    IEnumerator IEnumerable.GetEnumerator() => GetEnumerator();

    /// <inheritdoc/>
    public override void WriteTo(Stream output)
    {
        WriteAscii(output, "<<");
        foreach (var (key, value) in this)
        {
            output.WriteByte((byte)' ');
            new PdfName(key).WriteTo(output);
            output.WriteByte((byte)' ');
            WriteDirect(value, output);
        }
        WriteAscii(output, " >>");
    }

    /// <summary>Dictionaries are equal when they hold the same entries, in any order.</summary>
    public bool Equals(PdfDictionary? other) =>
        other is not null
        && other.Count == Count
        && this.All(e => other.Get(e.Key) is { } value && value.Equals(e.Value));

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as PdfDictionary);

    /// <inheritdoc/>
    public override int GetHashCode()
    {
        int hash = 0;
        foreach (var (key, value) in this)
        {
            hash ^= HashCode.Combine(key, value);
        }
        return hash;
    }

    /// <inheritdoc/>
    public override string ToString() => Encoding.Latin1.GetString(ToBytes());
}

/// <summary>
/// A stream object (7.3.8): a dictionary followed by raw bytes. The <c>Length</c> entry is
/// filled in when the stream is written. The data is written exactly as given; this class
/// applies no filters.
/// </summary>
public sealed class PdfStream : PdfObject
{
    internal const string MustBeIndirect =
        "a stream must be an indirect object: add it to the writer and use its reference";

    private byte[] _data;

    /// <summary>Makes a stream.</summary>
    public PdfStream(byte[] data, PdfDictionary? dictionary = null)
    {
        _data = (byte[])data.Clone();
        Dictionary = dictionary ?? new PdfDictionary();
    }

    /// <summary>The stream dictionary.</summary>
    public PdfDictionary Dictionary { get; }

    /// <summary>The stream data.</summary>
    public byte[] Data
    {
        get => (byte[])_data.Clone();
        set => _data = (byte[])value.Clone();
    }

    /// <summary>The data itself, not a copy.</summary>
    internal byte[] Raw => _data;

    /// <summary>Always throws: a stream can only be written as an indirect object.</summary>
    public override void WriteTo(Stream output) => throw new InvalidOperationException(MustBeIndirect);

    /// <summary>Writes the stream as the body of an indirect object.</summary>
    public void WriteIndirect(Stream output)
    {
        Dictionary.Set("Length", _data.Length);
        Dictionary.WriteTo(output);
        WriteAscii(output, "\nstream\n");
        output.Write(_data);
        WriteAscii(output, "\nendstream");
    }

    /// <inheritdoc/>
    public override string ToString() => $"PdfStream({_data.Length} bytes, {Dictionary})";
}
