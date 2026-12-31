namespace PdfLib;

/// <summary>
/// Keeps the settings of the layers (optional content, ISO 32000-1:2008, 8.11) that copied pages use. The public API is
/// <see cref="Assembler"/> and <see cref="Editor.InsertPages"/>.
/// </summary>
/// <remarks>
/// The groups themselves are copied with the content, images and annotations that name them. Whether a group shows is not
/// said there but in the source's catalog: in the default configuration (8.11.4.3) of its OCProperties, without which every
/// group shows. So what it says about the groups that were copied goes into the configuration of the result: which are
/// hidden or locked, their places in the viewer's list with the groups and labels above them, the radio groups they are in,
/// and which of their usages apply when the document is shown, printed or exported.
/// </remarks>
internal static class LayerCopier
{
    /// <summary>
    /// What a configuration for <paramref name="intents"/> has to say about the groups that were copied, or null if there
    /// are none. The groups above them in the viewer's list are copied too.
    /// </summary>
    internal static LayerSettings? Copied(IEnumerable<PageCopier> copiers, IReadOnlyList<string> intents)
    {
        var settings = new LayerSettings();
        var uses = new SortedDictionary<int, List<PdfObject>>();
        foreach (PageCopier copier in copiers)
        {
            LayerTree tree = copier.Reader.LayerTree;
            HashSet<int> used = copier.Copied(tree.Groups.Keys);
            var arrays = new Dictionary<int, PdfArray>();
            foreach (int i in tree.Listed(used))
            {
                var (parent, group, _) = tree.Order[i];
                PdfObject copy;
                if (group is null)
                {
                    copy = arrays[i] = new PdfArray();
                    if (tree.Labels.TryGetValue(i, out PdfObject? label))
                    {
                        arrays[i].Add(copier.CopyObject(label));
                    }
                }
                else
                {
                    copy = copier.CopyObject(group);
                    if (copy is not PdfReference)
                    {
                        continue;
                    }
                    used.Add(group.Number);
                }
                if (parent < 0)
                {
                    settings.Order.Add(copy);
                }
                else
                {
                    arrays[parent].Add(copy);
                }
            }
            var radio = new SortedDictionary<int, List<PdfObject>>();
            foreach (int number in used.OrderBy(number => tree.Groups[number].Place))
            {
                LayerTree.Group group = tree.Groups[number];
                PdfReference copied = copier.CopyOf(number)!;
                settings.Groups.Add(copied);
                if (group.Locked)
                {
                    settings.Locked.Add(copied);
                }
                foreach (int i in group.Radio)
                {
                    AddTo(radio, i, copied);
                }
                (group.Visible || !group.Counts ? settings.Shown : settings.Hidden).Add(copied);
                if (!group.Counts)
                {
                    continue;
                }
                for (int use = 0; use < LayerTree.Events.Length * LayerTree.Categories.Length; use++)
                {
                    if ((group.Uses & (1 << use)) != 0)
                    {
                        AddTo(uses, use, copied);
                    }
                }
                if (intents.Count > 0 && !LayerTree.Counts(intents, group.Intents)) // it would always show in the result
                {
                    var changed = (PdfDictionary)copier.CopyObject(copier.Reader.Get(new PdfReference(number)));
                    copier.Write(copied, changed.Set("Intent",
                        new PdfArray(group.Intents.Append(intents[0]).Select(name => (object?)new PdfName(name)))));
                }
            }
            settings.RadioGroups.AddRange(radio.Values.Where(group => group.Count > 1).Select(group => new PdfArray(group)));
        }
        foreach (var (use, groups) in uses)
        {
            settings.Uses.Add(new PdfDictionary()
                .Set("Event", new PdfName(LayerTree.Events[use / LayerTree.Categories.Length])).Set("OCGs", new PdfArray(groups))
                .Set("Category", PdfArray.Of(new PdfName(LayerTree.Categories[use % LayerTree.Categories.Length]))));
        }
        return settings.Groups.Count == 0 ? null : settings;
    }

    private static void AddTo(SortedDictionary<int, List<PdfObject>> lists, int key, PdfObject item)
    {
        if (!lists.TryGetValue(key, out var list))
        {
            lists[key] = list = new List<PdfObject>();
        }
        list.Add(item);
    }
}

/// <summary>
/// The groups of a document and its default configuration, read once however many documents its pages go to. What cannot be
/// read is taken as missing, as viewers do: the pages can still be copied.
/// </summary>
internal sealed class LayerTree
{
    /// <summary>The intent that a group or configuration has if it names none (Tables 98 and 101).</summary>
    internal static readonly string[] View = { "View" };

    private const int MaxNames = 32; // read of an array of names

    /// <summary>What a usage application dictionary (Table 103) can be for.</summary>
    internal static readonly string[] Events = { "View", "Print", "Export" };

    /// <summary>What it can say to look at.</summary>
    internal static readonly string[] Categories =
        { "CreatorInfo", "Language", "Export", "Zoom", "Print", "View", "User", "PageElement" };

    private readonly PdfReader _reader;
    private readonly HashSet<int> _unreadable = new(); // objects: tried only once

    internal LayerTree(PdfReader reader)
    {
        _reader = reader;
        if (Read(reader.Catalog.Get("OCProperties")) is not PdfDictionary properties
            || Read(properties.Get("OCGs")) is not PdfArray listed)
        {
            return;
        }
        PdfDictionary config = Read(properties.Get("D")) as PdfDictionary ?? new PdfDictionary();
        bool shown = !new PdfName("OFF").Equals(Read(config.Get("BaseState")));
        ConfigIntents = Intents(config);
        foreach (PdfObject item in listed)
        {
            if (item is PdfReference reference && !Groups.ContainsKey(reference.Number)
                && Read(reference) is PdfDictionary group)
            {
                IReadOnlyList<string> own = Intents(group);
                Groups[reference.Number] = new Group(Groups.Count, own, Counts(ConfigIntents, own)) { Visible = shown };
            }
        }
        foreach (Group group in Members(config.Get("ON")))
        {
            group.Visible = true;
        }
        foreach (Group group in Members(config.Get("OFF")))
        {
            group.Visible = false;
        }
        foreach (Group group in Members(config.Get("Locked")))
        {
            group.Locked = true;
        }
        ReadRadioGroups(Read(config.Get("RBGroups")));
        ReadUses(Read(config.Get("AS")));
        ReadOrder(config.Get("Order"));
    }

    /// <summary>What the default configuration says about a group.</summary>
    internal sealed class Group
    {
        internal Group(int place, IReadOnlyList<string> intents, bool counts)
        {
            Place = place;
            Intents = intents;
            Counts = counts;
        }

        /// <summary>Its place in the list of all groups.</summary>
        internal int Place { get; }

        internal IReadOnlyList<string> Intents { get; }

        /// <summary>Whether the configuration is for one of its intents: otherwise it always shows.</summary>
        internal bool Counts { get; }

        internal bool Visible { get; set; }

        internal bool Locked { get; set; }

        /// <summary>A bit for each event and category: the index of the one, times 8, and of the other.</summary>
        internal int Uses { get; set; }

        /// <summary>The radio groups it is in.</summary>
        internal List<int> Radio { get; } = new();

        /// <summary>Its places in the viewer's list.</summary>
        internal List<int> Items { get; } = new();
    }

    /// <summary>The groups that the document lists, by object number.</summary>
    internal Dictionary<int, Group> Groups { get; } = new();

    /// <summary>
    /// The viewer's list: for each item the index of the array it is in (-1 for the outermost), the reference to its group
    /// (null for an array), and for an array the index of the group that it is under (or -1).
    /// </summary>
    internal List<(int Parent, PdfReference? Group, int Above)> Order { get; } = new();

    /// <summary>The labels of the arrays that have one.</summary>
    internal Dictionary<int, PdfObject> Labels { get; } = new();

    /// <summary>The intents that the configuration is for.</summary>
    internal IReadOnlyList<string> ConfigIntents { get; } = View;

    private PdfObject Read(PdfObject? value)
    {
        if (value is not PdfReference reference)
        {
            return _reader.Resolve(value);
        }
        if (_unreadable.Contains(reference.Number))
        {
            return PdfNull.Instance;
        }
        try
        {
            return _reader.Resolve(reference);
        }
        catch (PdfException)
        {
            _unreadable.Add(reference.Number);
            return PdfNull.Instance;
        }
    }

    /// <summary>
    /// Whether a configuration for <paramref name="intents"/> says something about a group with its
    /// <paramref name="own"/> (8.11.2.3).
    /// </summary>
    internal static bool Counts(IReadOnlyList<string> intents, IReadOnlyList<string> own) =>
        intents.Contains("All") || own.Any(intents.Contains);

    /// <summary>The names in the Intent of a group or configuration (Tables 98 and 101).</summary>
    private IReadOnlyList<string> Intents(PdfDictionary d) => d.ContainsKey("Intent") ? Names(d.Get("Intent")) : View;

    private List<string> Names(PdfObject? value)
    {
        PdfObject resolved = Read(value);
        IEnumerable<PdfObject> items = resolved is PdfArray array ? array.Take(MaxNames).Select(item => Read(item))
            : new[] { resolved };
        return items.OfType<PdfName>().Select(name => name.Value).ToList();
    }

    private IEnumerable<Group> Members(PdfObject? value)
    {
        if (Read(value) is PdfArray items)
        {
            foreach (PdfObject item in items)
            {
                if (item is PdfReference reference && Groups.TryGetValue(reference.Number, out Group? group))
                {
                    yield return group;
                }
            }
        }
    }

    private void ReadRadioGroups(PdfObject listed)
    {
        var seen = new HashSet<int>();
        for (int i = 0; listed is PdfArray items && i < items.Count; i++)
        {
            if (items[i] is PdfReference reference && !seen.Add(reference.Number))
            {
                continue;
            }
            foreach (Group group in Members(items[i]))
            {
                if (group.Radio.Count == 0 || group.Radio[^1] != i)
                {
                    group.Radio.Add(i);
                }
            }
        }
    }

    private void ReadUses(PdfObject listed)
    {
        var done = new Dictionary<int, int>(); // the uses read of each array of groups
        var seen = new HashSet<int>();
        foreach (PdfObject item in listed as PdfArray ?? new PdfArray())
        {
            if ((item is PdfReference reference && !seen.Add(reference.Number)) || Read(item) is not PdfDictionary d
                || Read(d.Get("Event")) is not PdfName name || Array.IndexOf(Events, name.Value) is not (>= 0 and var at))
            {
                continue;
            }
            int uses = Names(d.Get("Category")).Select(category => Array.IndexOf(Categories, category)).Where(i => i >= 0)
                .Aggregate(0, (all, i) => all | (1 << ((at * Categories.Length) + i)));
            if (d.Get("OCGs") is PdfReference groups)
            {
                int before = done.GetValueOrDefault(groups.Number);
                done[groups.Number] = before | uses;
                uses &= ~before;
            }
            if (uses != 0)
            {
                foreach (Group group in Members(d.Get("OCGs")))
                {
                    group.Uses |= uses;
                }
            }
        }
    }

    private void ReadOrder(PdfObject? outermost)
    {
        var stack = new Stack<(PdfObject? Array, int Index, int Depth)>();
        stack.Push((outermost, -1, 0));
        var seen = new HashSet<int>();
        int budget = OptionalContent.MaxOrderItems; // items looked at, in all the arrays together
        while (stack.Count > 0 && budget > 0)
        {
            var (next, index, depth) = stack.Pop();
            if ((next is PdfReference self && !seen.Add(self.Number)) || Read(next) is not PdfArray array)
            {
                continue;
            }
            int above = -1;
            int count = Math.Min(array.Count, budget);
            for (int i = 0; i < count; i++)
            {
                PdfObject item = array[i];
                if (item is PdfReference reference && Groups.TryGetValue(reference.Number, out Group? group))
                {
                    above = Order.Count;
                    group.Items.Add(above);
                    Order.Add((index, reference, -1));
                    continue;
                }
                PdfObject value = Read(item);
                if (value is PdfArray && depth < OptionalContent.MaxOrderDepth)
                {
                    stack.Push((item, Order.Count, depth + 1));
                    Order.Add((index, null, above));
                }
                else if (value is PdfString && i == 0 && index >= 0)
                {
                    Labels[index] = item;
                }
                above = -1;
            }
            budget -= count;
        }
    }

    /// <summary>
    /// The items of the viewer's list that these groups have, and what they are in: the arrays, and the group before an
    /// array without a label, as the groups in the array are under it.
    /// </summary>
    internal SortedSet<int> Listed(IEnumerable<int> numbers)
    {
        var kept = new SortedSet<int>();
        foreach (int number in numbers)
        {
            foreach (int item in Groups[number].Items)
            {
                for (int i = item; i >= 0 && kept.Add(i); i = Order[i].Parent)
                {
                    if (Order[i].Above >= 0 && !Labels.ContainsKey(i))
                    {
                        kept.Add(Order[i].Above);
                    }
                }
            }
        }
        return kept;
    }
}
