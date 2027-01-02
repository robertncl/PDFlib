namespace PdfLib;

/// <summary>
/// The form fields that a signature locks: those whose values must stay as they were signed (the
/// FieldMDP transform, ISO 32000-1, 12.8.2.4, and signature field locks, 12.7.4.5). A name stands for
/// the fields below it too: <c>address</c> for <c>address.city</c>.
/// </summary>
public sealed class FieldLock : IEquatable<FieldLock>
{
    private const int MaxLocked = 100_000; // names read of a lock

    private readonly HashSet<string> _names;

    private FieldLock(string action, IReadOnlyList<string> fields)
    {
        Action = action;
        Fields = fields;
        _names = new HashSet<string>(fields, StringComparer.Ordinal);
    }

    /// <summary><c>"All"</c>, <c>"Include"</c> (only those of <see cref="Fields"/>) or <c>"Exclude"</c> (all but those).</summary>
    public string Action { get; }

    /// <summary>The full names of the fields that it names.</summary>
    public IReadOnlyList<string> Fields { get; }

    /// <summary>Locks every field.</summary>
    public static FieldLock All() => new("All", Array.Empty<string>());

    /// <summary>Locks the fields with these full names.</summary>
    public static FieldLock Only(IEnumerable<string> fields) => new("Include", Checked(fields));

    /// <summary>Locks every field but those with these full names.</summary>
    public static FieldLock AllBut(IEnumerable<string> fields) => new("Exclude", Checked(fields));

    private static IReadOnlyList<string> Checked(IEnumerable<string> fields)
    {
        ArgumentNullException.ThrowIfNull(fields);
        string[] names = fields.ToArray();
        if (names.Length == 0 || names.Any(string.IsNullOrEmpty))
        {
            throw new ArgumentException("a lock needs the names of fields", nameof(fields));
        }
        return Array.AsReadOnly(names);
    }

    /// <summary>Whether the field with the full name <paramref name="name"/> is locked.</summary>
    public bool Covers(string name)
    {
        ArgumentNullException.ThrowIfNull(name);
        if (Action == "All")
        {
            return true;
        }
        bool named = _names.Contains(name);
        for (int at = name.IndexOf('.'); !named && at >= 0; at = name.IndexOf('.', at + 1))
        {
            named = _names.Contains(name[..at]);
        }
        return named == (Action == "Include");
    }

    /// <summary>
    /// The lock that a dictionary with an Action and Fields describes, or null if it is none. An action
    /// that means nothing is taken as the strictest.
    /// </summary>
    internal static FieldLock? Read(PdfReader reader, PdfObject? obj)
    {
        if (obj is not PdfDictionary d)
        {
            return null;
        }
        if (reader.Resolve(d.Get("Action")) is not PdfName { Value: "Include" or "Exclude" } action)
        {
            return All();
        }
        var names = new List<string>();
        if (reader.Resolve(d.Get("Fields")) is PdfArray fields)
        {
            for (int i = 0; i < Math.Min(fields.Count, MaxLocked); i++)
            {
                if (reader.Resolve(fields[i]) is PdfString name)
                {
                    names.Add(name.ToText());
                }
            }
            if (fields.Count > MaxLocked && action.Value == "Include")
            {
                return All(); // more than are read
            }
        }
        return new FieldLock(action.Value, names.AsReadOnly());
    }

    internal PdfDictionary Dictionary(string type)
    {
        PdfDictionary d = new PdfDictionary().Set("Type", new PdfName(type)).Set("Action", new PdfName(Action));
        return Action == "All" ? d : d.Set("Fields", new PdfArray(Fields.Select(PdfString.Text)));
    }

    /// <inheritdoc/>
    public bool Equals(FieldLock? other) => other is not null && other.Action == Action && other.Fields.SequenceEqual(Fields);

    /// <inheritdoc/>
    public override bool Equals(object? obj) => Equals(obj as FieldLock);

    /// <inheritdoc/>
    public override int GetHashCode() => HashCode.Combine(Action, Fields.Count, Fields.Count > 0 ? Fields[0] : "");

    /// <inheritdoc/>
    public override string ToString() => $"FieldLock {{ {Action}: {string.Join(", ", Fields)} }}";
}
