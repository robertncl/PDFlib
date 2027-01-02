namespace PdfLib;

/// <summary>
/// The box of a block of HTML that has an edge or a background: where it is on the page, and the style it has.
/// One that begins on a page and ends on another has a part on each.
/// </summary>
internal sealed class HtmlFrame
{
    private const double Near = 1e-6;
    private const double Arc = 0.5522847498307936; // how far the control points of a quarter of a circle are
    private static readonly double[] NotAway = { 0, 0, 0, 0 };
    private static readonly (double From, double To)[] Whole = { (0.0, 1.0) };
    private static readonly (double From, double To)[] Double = { (0.0, 1.0 / 3), (2.0 / 3, 1.0) };

    private readonly double _left;
    private readonly double _right;
    private Page? _page;
    private int _at; // where in the content of the page it is painted: below what is in it

    internal HtmlFrame(Html.Style style, double left, double right, bool collapses)
    {
        Style = style;
        _left = left;
        _right = right;
        Collapses = collapses;
    }

    internal Html.Style Style { get; }

    /// <summary>While it waits for its place: the margin before it.</summary>
    internal double Gap { get; set; }

    /// <summary>The margins of what is first in it come before it.</summary>
    internal bool Collapses { get; set; }

    internal double Top { get; private set; }

    /// <summary>The part on this page is the first one.</summary>
    internal bool First { get; set; } = true;

    /// <summary>How high its parts on other pages are.</summary>
    internal double Done { get; set; }

    /// <summary>Begin a part, at <paramref name="top"/> of a page, over what it has now.</summary>
    internal void Begin(Page page, double top)
    {
        _page = page;
        _at = page.Content.Size;
        Top = top;
    }

    /// <summary>Draw the part on this page, which ends at <paramref name="low"/>.</summary>
    internal void Paint(double low, bool last)
    {
        if (_page is null || Top - low <= Near || _right - _left <= Near)
        {
            return;
        }
        double[] widths =
        {
            First ? Style.BorderWidths[0] : 0.0, Style.BorderWidths[1], last ? Style.BorderWidths[2] : 0.0,
            Style.BorderWidths[3],
        };
        bool any = Style.Background is not null;
        for (int i = 0; i < 4; i++)
        {
            any |= widths[i] > 0 && !ReferenceEquals(Style.BorderColors[i], Html.Transparent);
        }
        if (!any)
        {
            return;
        }
        for (int i = 0; i < 2; i++) // borders do not reach out of the box
        {
            double room = i == 0 ? Top - low : _right - _left;
            if (widths[i] + widths[i + 2] > room)
            {
                double scale = room / (widths[i] + widths[i + 2]);
                widths[i] *= scale;
                widths[i + 2] *= scale;
            }
        }
        var c = new ContentBuilder();
        ContentBuilder content = _page.Content;
        _page.Content = c;
        bool marked = Structure.Begin(_page, "Artifact");
        c.SaveState();
        double[][] radii = Corners(last, _right - _left, Top - low);
        if (Style.Background is { } background)
        {
            c.SetFillRgb(background.Red, background.Green, background.Blue);
            Outline(c, _left, low, _right, Top, radii, NotAway);
            c.Fill();
        }
        Borders(c, low, widths, radii);
        c.RestoreState();
        Structure.End(_page, marked);
        _page.Content = content;
        content.Insert(_at, c.Data);
    }

    /// <summary>How far each corner reaches across and down. Where the box goes on on another page, corners are square.</summary>
    private double[][] Corners(bool last, double width, double height)
    {
        var radii = new double[4][];
        for (int i = 0; i < 4; i++)
        {
            Html.Radius radius = Style.Radii[i];
            double x = radius.OfWidth ? width * radius.Across / 100 : radius.Across;
            double y = radius.OfHeight ? height * radius.Down / 100 : radius.Down;
            radii[i] = x > 0 && y > 0 && (i < 2 ? First : last) ? new[] { x, y } : new[] { 0.0, 0.0 };
        }
        double scale = 1.0;
        (double Side, double A, double B)[] sides =
        {
            (width, radii[0][0], radii[1][0]), (width, radii[3][0], radii[2][0]),
            (height, radii[0][1], radii[3][1]), (height, radii[1][1], radii[2][1]),
        };
        foreach (var (side, a, b) in sides)
        {
            if (a + b > side)
            {
                scale = Math.Min(scale, side / (a + b));
            }
        }
        foreach (double[] radius in radii)
        {
            radius[0] *= scale;
            radius[1] *= scale;
        }
        return radii;
    }

    private static bool Round(double[][] radii) => radii.Any(r => r[0] != 0 || r[1] != 0);

    /// <summary>Add a rectangle with rounded corners to the path. Its sides, between the corners, can be
    /// <paramref name="away"/> from where they belong.</summary>
    private static void Outline(ContentBuilder c, double x0, double y0, double x1, double y1, double[][] radii, double[] away)
    {
        if (!Round(radii) && away.All(a => a == 0))
        {
            c.Rectangle(x0, y0, x1 - x0, y1 - y0);
            return;
        }
        double ax = radii[0][0], ay = radii[0][1];
        double bx = radii[1][0], by = radii[1][1];
        double cx = radii[2][0], cy = radii[2][1];
        double dx = radii[3][0], dy = radii[3][1];
        double k = 1 - Arc;
        c.MoveTo(x0 + ax, y1);
        if (away[0] > 0)
        {
            c.LineTo(x0 + ax, y1 + away[0]).LineTo(x1 - bx, y1 + away[0]);
        }
        c.LineTo(x1 - bx, y1);
        if (bx > 0)
        {
            c.CurveTo(x1 - bx * k, y1, x1, y1 - by * k, x1, y1 - by);
        }
        if (away[1] > 0)
        {
            c.LineTo(x1 + away[1], y1 - by).LineTo(x1 + away[1], y0 + cy);
        }
        c.LineTo(x1, y0 + cy);
        if (cx > 0)
        {
            c.CurveTo(x1, y0 + cy * k, x1 - cx * k, y0, x1 - cx, y0);
        }
        if (away[2] > 0)
        {
            c.LineTo(x1 - cx, y0 - away[2]).LineTo(x0 + dx, y0 - away[2]);
        }
        c.LineTo(x0 + dx, y0);
        if (dx > 0)
        {
            c.CurveTo(x0 + dx * k, y0, x0, y0 + dy * k, x0, y0 + dy);
        }
        if (away[3] > 0)
        {
            c.LineTo(x0 - away[3], y0 + dy).LineTo(x0 - away[3], y1 - ay);
        }
        c.LineTo(x0, y1 - ay);
        if (ax > 0)
        {
            c.CurveTo(x0, y1 - ay * k, x0 + ax * k, y1, x0 + ax, y1);
        }
        c.ClosePath();
    }

    /// <summary>Add the outline that is <paramref name="part"/> of the way through the border to the path.</summary>
    private void Inset(ContentBuilder c, double low, double[] widths, double part, double[][] radii, double[] away)
    {
        double up = widths[0] * part;
        double after = widths[1] * part;
        double down = widths[2] * part;
        double before = widths[3] * part;
        if (_right - after - (_left + before) <= Near || Top - up - (low + down) <= Near)
        {
            return;
        }
        var inner = new double[4][];
        for (int i = 0; i < 4; i++)
        {
            double across = i is 0 or 3 ? before : after;
            double deep = i < 2 ? up : down;
            inner[i] = radii[i][0] > across && radii[i][1] > deep
                ? new[] { radii[i][0] - across, radii[i][1] - deep } : new[] { 0.0, 0.0 };
        }
        Outline(c, _left + before, low + down, _right - after, Top - up, inner, away);
    }

    /// <summary>Draw the borders, which are <paramref name="widths"/> wide.</summary>
    private void Borders(ContentBuilder c, double low, double[] widths, double[][] radii)
    {
        int one = Array.FindIndex(widths, w => w > 0);
        if (one < 0)
        {
            return;
        }
        int count = widths.Count(w => w > 0);
        double[] text = Style.Color is { } color ? new[] { color.Red, color.Green, color.Blue } : new[] { 0.0, 0.0, 0.0 };
        double[][] colors = Style.BorderColors.Select(own => own ?? text).ToArray();
        bool alike = true;
        for (int i = 0; i < 4; i++)
        {
            alike &= widths[i] <= 0
                || (colors[i].SequenceEqual(colors[one]) && Style.BorderStyles[i] == Style.BorderStyles[one]);
        }
        if (alike && ReferenceEquals(colors[one], Html.Transparent))
        {
            return;
        }
        bool broken = Style.BorderStyles[one] is "dashed" or "dotted";
        bool rounded = Round(radii);
        if (alike && !broken && count == 4)
        {
            c.SetFillRgb(colors[one][0], colors[one][1], colors[one][2]);
            foreach (var (from, to) in Style.BorderStyles[one] == "double" ? Double : Whole)
            {
                Inset(c, low, widths, from, radii, NotAway);
                Inset(c, low, widths, to, radii, NotAway);
                c.FillEvenOdd();
            }
            return;
        }
        if (alike && rounded && count == 4 && widths.All(w => w == widths[0]))
        {
            double width = widths[0];
            c.SetStrokeRgb(colors[one][0], colors[one][1], colors[one][2]).SetLineWidth(width);
            if (Style.BorderStyles[one] == "dotted")
            {
                c.SetLineCap(1).SetDash(new[] { 0.0, 2 * width }, 0);
            }
            else
            {
                c.SetDash(new[] { 2 * width, width }, 0);
            }
            Inset(c, low, widths, 0.5, radii, NotAway);
            c.Stroke();
            return;
        }
        // How many times as wide the borders can be until they meet.
        double across = widths[3] + widths[1];
        double down = widths[0] + widths[2];
        double reach = Math.Min(across > 0 ? (_right - _left) / across : double.PositiveInfinity,
            down > 0 ? (Top - low) / down : double.PositiveInfinity);
        for (int i = 0; i < 4; i++)
        {
            if (widths[i] <= 0 || ReferenceEquals(colors[i], Html.Transparent))
            {
                continue;
            }
            string kind = Style.BorderStyles[i];
            if (kind is "dashed" or "dotted")
            {
                Line(c, low, i, widths[i], colors[i], kind == "dotted");
                continue;
            }
            var rings = kind == "double" ? Double : Whole;
            if (rounded) // all that is nearer to this side than to the others, where the border is
            {
                // Two outlines at the same place would leave a thin line: where there is no border, they are outside.
                double[] away = widths.Select(w => w == 0 ? 3.0 : 0.0).ToArray();
                double[][] corners = radii.Select((r, j) => away[j] > 0 && away[(j + 3) % 4] > 0 ? new[] { 0.0, 0.0 } : r)
                    .ToArray();
                c.SaveState();
                Outline(c, _left, low, _right, Top, radii, NotAway);
                c.Clip().EndPath();
                foreach (var (from, to) in rings)
                {
                    Inset(c, low, widths, from, corners, away);
                    Inset(c, low, widths, to, corners, away);
                }
                c.Clip(true).EndPath();
                rings = new[] { (0.0, reach) };
            }
            c.SetFillRgb(colors[i][0], colors[i][1], colors[i][2]);
            foreach (var (from, to) in rings)
            {
                int j = (i + 1) % 4;
                var a = Corner(low, widths, from, i);
                var b = Corner(low, widths, from, j);
                var d = Corner(low, widths, to, j);
                var e = Corner(low, widths, to, i);
                c.MoveTo(a.X, a.Y).LineTo(b.X, b.Y).LineTo(d.X, d.Y).LineTo(e.X, e.Y);
                c.ClosePath().Fill();
            }
            if (rounded)
            {
                c.RestoreState();
            }
        }
    }

    /// <summary>A corner of the outline that is <paramref name="part"/> of the way through the border, without rounding.</summary>
    private (double X, double Y) Corner(double low, double[] widths, double part, int i) =>
        (i is 0 or 3 ? _left + widths[3] * part : _right - widths[1] * part,
            i < 2 ? Top - widths[0] * part : low + widths[2] * part);

    /// <summary>Draw a dashed or dotted side, from one corner to the other.</summary>
    private void Line(ContentBuilder c, double low, int side, double width, double[] color, bool dotted)
    {
        double half = width / 2;
        double length = side % 2 == 1 ? Top - low : _right - _left;
        c.SaveState().SetStrokeRgb(color[0], color[1], color[2]).SetLineWidth(width);
        double start = 0.0;
        if (dotted) // round dots
        {
            start = Math.Min(half, length / 2);
            double count = Math.Max(2.0, Math.Floor(length / (2 * width) + 0.5));
            c.SetLineCap(1).SetDash(new[] { 0.0, Math.Max((length - 2 * start) / (count - 1), 0.01) }, 0);
        }
        else // a dash at each end
        {
            double dash = width * (width >= 2.25 ? 2 : 3);
            double count = Math.Floor((length + dash / 2) / (1.5 * dash) + 0.5);
            if (count >= 2)
            {
                c.SetDash(new[] { dash, Math.Max((length - count * dash) / (count - 1), 0.01) }, 0);
            }
        }
        if (side % 2 == 1)
        {
            double x = side == 1 ? _right - half : _left + half;
            c.MoveTo(x, Top - start).LineTo(x, low + start);
        }
        else
        {
            double y = side == 2 ? low + half : Top - half;
            c.MoveTo(_left + start, y).LineTo(_right - start, y);
        }
        c.Stroke().RestoreState();
    }
}
