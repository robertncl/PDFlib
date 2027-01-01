using System.Globalization;
using System.Text;

namespace PdfLib;

/// <summary>
/// The scripts of a text field or combo box: how it shows a number, what may be typed in it, and a value worked out
/// from other fields (ISO 32000-1:2008, 12.6.3 and Table 196). Each is null or the code of one. Make them from code,
/// or with the functions here; <see cref="Plus"/> joins two.
/// </summary>
/// <example>
/// <code>
/// FieldScripts price = FieldScripts.Number(2, currency: "$");
/// page.AddTextField("price", 72, 700, 90, 20, options: new FieldOptions { Scripts = price });
/// page.AddTextField("postage", 72, 670, 90, 20, options: new FieldOptions { Scripts = price });
/// page.AddTextField("total", 72, 640, 90, 20, options: new FieldOptions
/// {
///     ReadOnly = true,
///     Scripts = price.Plus(FieldScripts.Calculation("sum", new[] { "price", "postage" })),
/// });
/// </code>
/// </example>
/// <remarks>
/// The library writes scripts and never runs them: a viewer does, when a person fills in the form. The ready-made ones
/// call functions with names that start with <c>AF</c>. They are not part of the standard, but viewers that run scripts
/// have them: Acrobat Reader, Firefox, Chrome and Edge among others. Other viewers leave the fields as they are.
/// </remarks>
public sealed class FieldScripts
{
    private static readonly string[] Styles = { "1,234.56", "1234.56", "1.234,56", "1234,56", "1'234.56" };
    private static readonly string[] Functions = { "sum", "product", "average", "minimum", "maximum" };
    private static readonly string[] FunctionNames = { "SUM", "PRD", "AVG", "MIN", "MAX" };

    /// <summary>Scripts from their code, at least one.</summary>
    public FieldScripts(string? keystroke = null, string? format = null, string? validate = null, string? calculate = null)
    {
        if (keystroke == "" || format == "" || validate == "" || calculate == "")
        {
            throw new ArgumentException("a script needs code");
        }
        if (keystroke is null && format is null && validate is null && calculate is null)
        {
            throw new ArgumentException("give at least one script");
        }
        Keystroke = keystroke;
        Format = format;
        Validate = validate;
        Calculate = calculate;
    }

    /// <summary>Runs when something is typed or chosen.</summary>
    public string? Keystroke { get; }

    /// <summary>Runs before the value is shown.</summary>
    public string? Format { get; }

    /// <summary>Runs when the value has changed.</summary>
    public string? Validate { get; }

    /// <summary>Runs when the value of any field has changed.</summary>
    public string? Calculate { get; }

    /// <summary>
    /// Takes numbers only, and shows them with <paramref name="decimals"/> decimals and <paramref name="currency"/>.
    /// <paramref name="style"/> shows what is between the digits: <c>"1,234.56"</c>, <c>"1234.56"</c>,
    /// <c>"1.234,56"</c>, <c>"1234,56"</c> or <c>"1'234.56"</c>.
    /// </summary>
    public static FieldScripts Number(int decimals = 2, string style = "1,234.56", string currency = "",
        bool currencyAfter = false)
    {
        ArgumentNullException.ThrowIfNull(currency);
        string arguments = string.Create(CultureInfo.InvariantCulture,
            $"({CheckDecimals(decimals)}, {StyleNumber(style)}, 0, 0, {Quoted(currency)}, {(currencyAfter ? "false" : "true")});");
        return new FieldScripts("AFNumber_Keystroke" + arguments, "AFNumber_Format" + arguments);
    }

    /// <summary>
    /// Takes numbers only, and shows them as a percentage: 0.25 as 25%. The rest is as for <see cref="Number"/>.
    /// </summary>
    public static FieldScripts Percent(int decimals = 2, string style = "1,234.56")
    {
        string arguments = string.Create(CultureInfo.InvariantCulture,
            $"({CheckDecimals(decimals)}, {StyleNumber(style)});");
        return new FieldScripts("AFPercent_Keystroke" + arguments, "AFPercent_Format" + arguments);
    }

    /// <summary>
    /// Takes dates only, and shows them as <paramref name="pattern"/> says: <c>yyyy</c>, <c>mm</c> and <c>dd</c> are
    /// the year, month and day, <c>mmm</c> the month's short name, <c>HH</c> and <c>MM</c> the hour and minute.
    /// </summary>
    public static FieldScripts Date(string pattern = "yyyy-mm-dd")
    {
        if (string.IsNullOrEmpty(pattern))
        {
            throw new ArgumentException("a date needs a pattern", nameof(pattern));
        }
        return new FieldScripts($"AFDate_KeystrokeEx({Quoted(pattern)});", $"AFDate_FormatEx({Quoted(pattern)});");
    }

    /// <summary>
    /// Takes numbers from <paramref name="minimum"/> to <paramref name="maximum"/> only; null sets no limit.
    /// </summary>
    public static FieldScripts Range(double? minimum = null, double? maximum = null)
    {
        if (minimum is null && maximum is null)
        {
            throw new ArgumentException("a range needs a minimum or a maximum");
        }
        if (minimum > maximum)
        {
            throw new ArgumentException("the minimum is more than the maximum");
        }
        return new FieldScripts(validate: $"AFRange_Validate({Limit(minimum)}, {Limit(maximum)});");
    }

    /// <summary>
    /// Works out the value from other fields, by their full names: their <c>"sum"</c>, <c>"product"</c>,
    /// <c>"average"</c>, <c>"minimum"</c> or <c>"maximum"</c>. Fields are calculated in the order that they are added,
    /// so add one after those that it needs. The library does not calculate: give the field its first value.
    /// </summary>
    public static FieldScripts Calculation(string function, IEnumerable<string> fields)
    {
        int index = Array.IndexOf(Functions, function);
        if (index < 0)
        {
            throw new ArgumentException($"a calculation is one of {string.Join(", ", Functions)}, got '{function}'",
                nameof(function));
        }
        string[] names = fields.ToArray();
        if (names.Length == 0 || names.Any(string.IsNullOrEmpty))
        {
            throw new ArgumentException("a calculation needs the names of fields", nameof(fields));
        }
        return new FieldScripts(
            calculate: $"AFSimple_Calculate(\"{FunctionNames[index]}\", [{string.Join(", ", names.Select(Quoted))}]);");
    }

    /// <summary>These scripts and <paramref name="other"/>'s, which are for other events.</summary>
    public FieldScripts Plus(FieldScripts other)
    {
        ArgumentNullException.ThrowIfNull(other);
        return new FieldScripts(Either(Keystroke, other.Keystroke), Either(Format, other.Format),
            Either(Validate, other.Validate), Either(Calculate, other.Calculate));
    }

    private static string? Either(string? a, string? b) => a is null || b is null ? a ?? b
        : throw new ArgumentException("both have a script for the same event");

    /// <summary>The additional actions (AA) of the field.</summary>
    internal PdfDictionary ToDictionary()
    {
        var d = new PdfDictionary();
        foreach (var (key, code) in new[] { ("K", Keystroke), ("F", Format), ("V", Validate), ("C", Calculate) })
        {
            if (code is not null)
            {
                d.Set(key, new PdfDictionary().Set("S", new PdfName("JavaScript")).Set("JS", PdfString.Text(code)));
            }
        }
        return d;
    }

    private static int CheckDecimals(int decimals) => decimals is >= 0 and <= 10 ? decimals
        : throw new ArgumentOutOfRangeException(nameof(decimals), "a number has from 0 to 10 decimals");

    private static int StyleNumber(string style)
    {
        int index = Array.IndexOf(Styles, style);
        return index >= 0 ? index : throw new ArgumentException(
            $"the style of a number is one of {string.Join(" ", Styles)}, got '{style}'", nameof(style));
    }

    /// <summary>Whether there is a limit, and the limit.</summary>
    private static string Limit(double? value)
    {
        if (value is not double number)
        {
            return "false, 0";
        }
        string text = double.IsFinite(number) ? PdfReal.Format(number) : "";
        if (text.Length == 0 || double.Parse(text, CultureInfo.InvariantCulture) != number)
        {
            throw new ArgumentException("a limit is a number with few decimals");
        }
        return $"true, {text}";
    }

    /// <summary><paramref name="text"/> as a string in a script, in ASCII.</summary>
    private static string Quoted(string text)
    {
        var output = new StringBuilder("\"");
        foreach (char c in text)
        {
            if (c is '"' or '\\')
            {
                output.Append('\\').Append(c);
            }
            else if (c is >= ' ' and < '\x7F')
            {
                output.Append(c);
            }
            else
            {
                output.Append("\\u").Append(((int)c).ToString("x4", CultureInfo.InvariantCulture));
            }
        }
        return output.Append('"').ToString();
    }
}
