namespace PdfLib;

/// <summary>
/// An optional content group (ISO 32000-1, 8.11.2) of a document being made or edited: content
/// drawn in it with <see cref="Page.Layer"/> shows or hides with it. Make one with
/// <see cref="Document.AddLayer"/> or <see cref="Editor.AddLayer"/>.
/// </summary>
public sealed class Layer
{
    internal object Owner { get; }

    internal Layer(object owner, string name, bool visible, bool? printable, bool locked, Layer? parent)
    {
        if (string.IsNullOrEmpty(name))
        {
            throw new ArgumentException("a layer needs a name", nameof(name));
        }
        if (parent is not null && parent.Owner != owner)
        {
            throw new ArgumentException("a layer's parent must be a layer of the same document", nameof(parent));
        }
        Owner = owner;
        Name = name;
        Visible = visible;
        Printable = printable;
        Locked = locked;
        Parent = parent;
    }

    /// <summary>The name the viewer shows for it.</summary>
    public string Name { get; }

    /// <summary>Whether the viewer shows it when the document opens.</summary>
    public bool Visible { get; }

    /// <summary>Whether it is printed, whatever is shown; null if that follows what is shown.</summary>
    public bool? Printable { get; }

    /// <summary>Whether the user is stopped from showing or hiding it.</summary>
    public bool Locked { get; }

    /// <summary>The layer it is nested under in the viewer's list, or null.</summary>
    public Layer? Parent { get; }

    /// <inheritdoc/>
    public override string ToString() => $"Layer({Name})";
}

/// <summary>A layer (optional content group, ISO 32000-1 8.11) of a file, as <see cref="PdfReader.GetLayers"/> reads it.</summary>
/// <param name="Name">The name the viewer shows.</param>
/// <param name="Visible">Whether the viewer shows it when the document opens (by the default configuration).</param>
/// <param name="Locked">Whether the user is stopped from showing or hiding it.</param>
/// <param name="Printable">Whether it is printed (its Print usage), or null if the file does not say.</param>
/// <param name="Parent">
/// The index, in the list <see cref="PdfReader.GetLayers"/> returns, of the layer this one is nested
/// under in the viewer's list, or null.
/// </param>
public sealed record LayerInfo(string Name, bool Visible, bool Locked = false, bool? Printable = null, int? Parent = null);

/// <summary>What a configuration dictionary (ISO 32000-1, Table 101) says about <see cref="Groups"/>.</summary>
internal sealed class LayerSettings
{
    internal List<PdfObject> Groups { get; } = new();

    internal List<PdfObject> Order { get; } = new();

    internal List<PdfObject> Shown { get; } = new();

    internal List<PdfObject> Hidden { get; } = new();

    internal List<PdfObject> Locked { get; } = new();

    internal List<PdfObject> RadioGroups { get; } = new();

    /// <summary>Usage application dictionaries.</summary>
    internal List<PdfObject> Uses { get; } = new();

    /// <summary>Adds them to those of <paramref name="d"/>, whose values are read with <paramref name="resolve"/>.</summary>
    internal void AddTo(PdfDictionary d, Func<PdfObject?, PdfObject?> resolve)
    {
        void Extend(string key, List<PdfObject> items)
        {
            if (items.Count > 0)
            {
                d.Set(key, new PdfArray(resolve(d.Get(key)) is PdfArray old ? old.Concat(items) : items));
            }
        }
        if (new PdfName("OFF").Equals(resolve(d.Get("BaseState")))) // an existing file's layers start hidden
        {
            Extend("ON", Shown);
        }
        Extend("Order", Order);
        Extend("OFF", Hidden);
        Extend("Locked", Locked);
        Extend("RBGroups", RadioGroups);
        Extend("AS", Uses);
    }

    /// <summary>The catalog's OCProperties for a document that has no other groups.</summary>
    internal PdfDictionary Properties()
    {
        var d = new PdfDictionary().Set("Name", PdfString.Text("Layers"));
        AddTo(d, o => o);
        return new PdfDictionary().Set("OCGs", new PdfArray(Groups)).Set("D", d);
    }
}

/// <summary>
/// Layers: optional content (ISO 32000-1, 8.11) that a viewer can show or hide, and print or not;
/// writing them for <see cref="Document"/> and <see cref="Editor"/>, reading them for
/// <see cref="PdfReader"/>.
/// </summary>
/// <remarks>
/// Each layer is an optional content group (8.11.2). The catalog's OCProperties (8.11.4.3) lists
/// them with one configuration: its Order array nests a layer under its parent in the viewer's
/// list, OFF lists the hidden layers, Locked those the user cannot show or hide, and RBGroups the
/// radio groups, of which at most one layer shows at a time. A layer with a printable setting has a
/// Print usage (8.11.4.4) and the configuration an AS entry that applies it when printing. PDF/A
/// forbids AS (ISO 19005-2, 6.9), so that setting cannot be used there. Untrusted files: at most
/// <see cref="MaxLayers"/> groups are read, and of the Order array at most
/// <see cref="MaxOrderItems"/> items, <see cref="MaxOrderDepth"/> levels deep.
/// </remarks>
internal static class OptionalContent
{
    internal const int MaxLayers = 10_000;
    internal const int MaxOrderDepth = 32;
    internal const int MaxOrderItems = 4 * MaxLayers; // items of the Order arrays looked at, in all

    internal static List<Layer> CheckRadioGroup(IEnumerable<Layer> layers, object owner)
    {
        var group = layers.ToList();
        if (group.Count < 2)
        {
            throw new ArgumentException("a radio group needs at least two layers", nameof(layers));
        }
        var seen = new HashSet<Layer>(ReferenceEqualityComparer.Instance);
        foreach (Layer layer in group)
        {
            if (layer is null || layer.Owner != owner)
            {
                throw new ArgumentException("a radio group's layers must be layers of this document", nameof(layers));
            }
            if (!seen.Add(layer))
            {
                throw new ArgumentException("a layer is in the radio group twice", nameof(layers));
            }
        }
        if (group.Count(layer => layer.Visible) > 1)
        {
            throw new ArgumentException("at most one layer of a radio group can be visible", nameof(layers));
        }
        return group;
    }

    /// <summary>Writes each layer's group, in the order they were made; their references by layer.</summary>
    internal static Dictionary<Layer, PdfReference> WriteGroups(Func<PdfObject, PdfReference> add, IEnumerable<Layer> layers)
    {
        var refs = new Dictionary<Layer, PdfReference>(ReferenceEqualityComparer.Instance);
        foreach (Layer layer in layers)
        {
            var group = new PdfDictionary().Set("Type", new PdfName("OCG")).Set("Name", PdfString.Text(layer.Name));
            if (layer.Printable is bool printable)
            {
                group.Set("Usage", new PdfDictionary().Set("Print", new PdfDictionary()
                    .Set("PrintState", new PdfName(printable ? "ON" : "OFF"))));
            }
            refs[layer] = add(group);
        }
        return refs;
    }

    /// <summary>The Order array (Table 101): each layer, followed by an array of the layers under it.</summary>
    private static List<PdfObject> Order(List<Layer> layers, Dictionary<Layer, PdfReference> refs)
    {
        var children = new Dictionary<Layer, List<Layer>>(ReferenceEqualityComparer.Instance);
        var top = new List<Layer>();
        foreach (Layer layer in layers)
        {
            if (layer.Parent is null)
            {
                top.Add(layer);
            }
            else
            {
                if (!children.TryGetValue(layer.Parent, out var list))
                {
                    children[layer.Parent] = list = new List<Layer>();
                }
                list.Add(layer);
            }
        }
        List<PdfObject> Items(List<Layer> items)
        {
            var output = new List<PdfObject>();
            foreach (Layer layer in items)
            {
                output.Add(refs[layer]);
                if (children.TryGetValue(layer, out var under))
                {
                    output.Add(new PdfArray(Items(under)));
                }
            }
            return output;
        }
        return Items(top);
    }

    /// <summary>A change to an existing layer: its group, whether locking (or else showing), and the value.</summary>
    internal sealed record StateChange(PdfReference Group, bool Locked, bool Value);

    /// <summary>
    /// An existing file's configuration dictionary with <paramref name="changes"/> made in order.
    /// Showing a layer of a radio group hides the others in it.
    /// </summary>
    internal static PdfDictionary ChangeStates(PdfDictionary config, List<StateChange> changes,
        Func<PdfObject?, PdfObject?> resolve)
    {
        var d = new PdfDictionary();
        foreach (var (key, value) in config)
        {
            d.Set(key, value);
        }

        List<PdfObject> Members(string key) =>
            resolve(d.Get(key)) is PdfArray found ? found.Take(MaxOrderItems).ToList() : new List<PdfObject>();

        static bool Same(PdfObject item, PdfReference group) => item is PdfReference r && r.Number == group.Number;

        void Put(string key, PdfReference group, bool present)
        {
            List<PdfObject> items = Members(key);
            List<PdfObject> kept = items.Where(item => !Same(item, group)).ToList();
            if (present)
            {
                kept.Add(group);
            }
            if (kept.SequenceEqual(items))
            {
                return;
            }
            if (kept.Count > 0)
            {
                d.Set(key, new PdfArray(kept));
            }
            else
            {
                d.Remove(key);
            }
        }

        void Show(PdfReference group, bool visible)
        {
            bool baseOff = new PdfName("OFF").Equals(resolve(d.Get("BaseState")));
            if (visible)
            {
                Put("OFF", group, false);
                if (baseOff)
                {
                    Put("ON", group, true);
                }
            }
            else
            {
                Put("ON", group, false);
                if (!baseOff)
                {
                    Put("OFF", group, true);
                }
            }
        }

        foreach (StateChange change in changes)
        {
            if (change.Locked)
            {
                Put("Locked", change.Group, change.Value);
                continue;
            }
            Show(change.Group, change.Value);
            if (change.Value)
            {
                foreach (PdfObject item in Members("RBGroups"))
                {
                    if (resolve(item) is PdfArray group && group.Any(member => Same(member, change.Group)))
                    {
                        foreach (PdfObject member in group.Take(MaxLayers))
                        {
                            if (member is PdfReference r && !Same(member, change.Group))
                            {
                                Show(r, false);
                            }
                        }
                    }
                }
            }
        }
        return d;
    }

    /// <summary>
    /// The default configuration dictionary (Table 101) for <paramref name="layers"/>, added to
    /// <paramref name="baseConfig"/> (an existing file's, which is kept, its values read with
    /// <paramref name="resolve"/>) if not null.
    /// </summary>
    internal static PdfDictionary Configuration(List<Layer> layers, List<List<Layer>> radioGroups,
        Dictionary<Layer, PdfReference> refs, bool pdfa, PdfDictionary? baseConfig, Func<PdfObject?, PdfObject?> resolve)
    {
        if (pdfa && layers.Any(layer => layer.Printable is not null))
        {
            throw new InvalidOperationException("PDF/A does not allow a layer's printing to differ from its showing (no AS entry)");
        }
        var d = new PdfDictionary();
        if (baseConfig is not null)
        {
            foreach (var (key, value) in baseConfig)
            {
                d.Set(key, value);
            }
        }
        else
        {
            d.Set("Name", PdfString.Text("Layers"));
        }
        var settings = new LayerSettings();
        settings.Order.AddRange(Order(layers, refs));
        settings.Shown.AddRange(layers.Where(l => l.Visible).Select(l => refs[l]));
        settings.Hidden.AddRange(layers.Where(l => !l.Visible).Select(l => refs[l]));
        settings.Locked.AddRange(layers.Where(l => l.Locked).Select(l => refs[l]));
        settings.RadioGroups.AddRange(radioGroups.Select(g => new PdfArray(g.Select(l => refs[l]))));
        var printed = layers.Where(l => l.Printable is not null).Select(l => refs[l]).ToList();
        if (printed.Count > 0)
        {
            settings.Uses.Add(new PdfDictionary().Set("Event", new PdfName("Print")).Set("OCGs", new PdfArray(printed))
                .Set("Category", PdfArray.Of(new PdfName("Print"))));
        }
        settings.AddTo(d, resolve);
        return d;
    }

    /// <summary>The groups, and the catalog's OCProperties for a new document.</summary>
    internal static (Dictionary<Layer, PdfReference> Refs, PdfDictionary Properties) WriteProperties(
        Func<PdfObject, PdfReference> add, List<Layer> layers, List<List<Layer>> radioGroups, bool pdfa)
    {
        var refs = WriteGroups(add, layers);
        var groups = new PdfArray(layers.Select(l => (object?)refs[l]));
        return (refs, new PdfDictionary().Set("OCGs", groups).Set("D", Configuration(layers, radioGroups, refs, pdfa, null, o => o)));
    }

    /// <summary>A page's Properties resources: resource name -> group.</summary>
    internal static PdfDictionary PropertiesResources(IEnumerable<KeyValuePair<string, Layer>> properties,
        Dictionary<Layer, PdfReference> refs)
    {
        var d = new PdfDictionary();
        foreach (var (name, layer) in properties)
        {
            d.Set(name, refs[layer]);
        }
        return d;
    }

    // -- reading ------------------------------------------------------------------

    private sealed class Info
    {
        internal Info(string name, bool? printable)
        {
            Name = name;
            Printable = printable;
        }

        internal string Name { get; }
        internal bool Visible { get; set; } = true;
        internal bool Locked { get; set; }
        internal bool? Printable { get; }
        internal int? Parent { get; set; }
    }

    /// <summary>
    /// The groups of OCProperties' OCGs without repeats, in the order <see cref="Read"/> lists them,
    /// each as the array has it: a reference, or a direct dictionary.
    /// </summary>
    internal static List<PdfObject> Groups(PdfReader reader)
    {
        var output = new List<PdfObject>();
        if (reader.Resolve(reader.Catalog.Get("OCProperties")) is not PdfDictionary properties
            || reader.Resolve(properties.Get("OCGs")) is not PdfArray groups)
        {
            return output;
        }
        var numbers = new HashSet<int>();
        var direct = new HashSet<PdfObject>(ReferenceEqualityComparer.Instance);
        foreach (PdfObject item in groups.Take(MaxLayers))
        {
            if (reader.Resolve(item) is not PdfDictionary group)
            {
                continue;
            }
            if (item is PdfReference r ? !numbers.Add(r.Number) : !direct.Add(group))
            {
                continue;
            }
            output.Add(item);
        }
        return output;
    }

    internal static List<LayerInfo> Read(PdfReader reader)
    {
        List<PdfObject> groups = Groups(reader);
        if (groups.Count == 0)
        {
            return new List<LayerInfo>();
        }
        var properties = (PdfDictionary)reader.Resolve(reader.Catalog.Get("OCProperties"))!;
        var index = new Dictionary<int, int>(); // object number -> index
        var infos = new List<Info>();
        foreach (PdfObject item in groups)
        {
            var group = (PdfDictionary)reader.Resolve(item)!;
            bool? printable = null;
            if (reader.Resolve(group.Get("Usage")) is PdfDictionary usage
                && reader.Resolve(usage.Get("Print")) is PdfDictionary printing
                && reader.Resolve(printing.Get("PrintState")) is PdfName state && state.Value is "ON" or "OFF")
            {
                printable = state.Value == "ON";
            }
            if (item is PdfReference reference)
            {
                index[reference.Number] = infos.Count;
            }
            infos.Add(new Info(reader.Resolve(group.Get("Name")) is PdfString s ? s.ToText() : "", printable));
        }
        if (reader.Resolve(properties.Get("D")) is PdfDictionary config)
        {
            if (new PdfName("OFF").Equals(reader.Resolve(config.Get("BaseState"))))
            {
                infos.ForEach(info => info.Visible = false);
            }
            foreach (int position in Members(reader, config, "ON", index))
            {
                infos[position].Visible = true;
            }
            foreach (int position in Members(reader, config, "OFF", index))
            {
                infos[position].Visible = false;
            }
            foreach (int position in Members(reader, config, "Locked", index))
            {
                infos[position].Locked = true;
            }
            ReadOrder(reader, reader.Resolve(config.Get("Order")), index, infos);
        }
        return infos.Select(i => new LayerInfo(i.Name, i.Visible, i.Locked, i.Printable, i.Parent)).ToList();
    }

    private static int? Position(PdfObject item, Dictionary<int, int> index) =>
        item is PdfReference r && index.TryGetValue(r.Number, out int position) ? position : null;

    private static List<int> Members(PdfReader reader, PdfDictionary config, string key, Dictionary<int, int> index)
    {
        var output = new List<int>();
        if (reader.Resolve(config.Get(key)) is PdfArray found)
        {
            foreach (PdfObject item in found.Take(MaxLayers))
            {
                if (Position(item, index) is int position)
                {
                    output.Add(position);
                }
            }
        }
        return output;
    }

    /// <summary>
    /// Whether <paramref name="layer"/> is <paramref name="start"/> or above it, so that nesting it
    /// under <paramref name="start"/> would make a loop (a chain too long to follow counts as one).
    /// </summary>
    private static bool Above(List<Info> infos, int layer, int start)
    {
        int? position = start;
        for (int i = 0; i < MaxOrderDepth * 2; i++)
        {
            if (position is null)
            {
                return false;
            }
            if (position == layer)
            {
                return true;
            }
            position = infos[position.Value].Parent;
        }
        return true;
    }

    /// <summary>
    /// Finds each layer's parent: in the Order array, a group followed by an array has the groups in
    /// that array under it (a label string first makes the array a plain heading).
    /// </summary>
    private static void ReadOrder(PdfReader reader, PdfObject order, Dictionary<int, int> index, List<Info> infos)
    {
        var stack = new Stack<(PdfObject Array, int? Parent, int Depth)>();
        stack.Push((order, null, 0));
        var seen = new HashSet<int>();
        int budget = MaxOrderItems; // items looked at, in all the arrays together
        while (stack.Count > 0 && budget > 0)
        {
            var (array, parent, depth) = stack.Pop();
            if (array is PdfReference r)
            {
                if (!seen.Add(r.Number))
                {
                    continue;
                }
                array = reader.Resolve(r);
            }
            if (array is not PdfArray items || depth > MaxOrderDepth)
            {
                continue;
            }
            budget--;
            int? previous = null;
            var nested = new List<(PdfObject, int?, int)>();
            foreach (PdfObject item in items.Take(budget))
            {
                budget--;
                if (Position(item, index) is int position)
                {
                    if (parent is int p && infos[position].Parent is null && !Above(infos, position, p))
                    {
                        infos[position].Parent = p;
                    }
                    previous = position;
                    continue;
                }
                PdfObject resolved = item is PdfReference ? reader.Resolve(item) : item;
                if (resolved is PdfArray inner)
                {
                    bool label = inner.Count > 0 && reader.Resolve(inner[0]) is PdfString;
                    nested.Add((item, label ? parent : previous, depth + 1));
                }
                previous = null;
            }
            for (int i = nested.Count - 1; i >= 0; i--)
            {
                stack.Push(nested[i]);
            }
        }
    }
}
