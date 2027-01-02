package io.github.robertncl.pdflib;

import java.util.Arrays;

/**
 * The box of a block of HTML that has an edge or a background: where it is on the page, and the style it has.
 * One that begins on a page and ends on another has a part on each.
 */
final class HtmlFrame {

    private static final double NEAR = 1e-6;
    private static final double ARC = 0.5522847498307936; // how far the control points of a quarter of a circle are
    private static final double[] NOT_AWAY = {0, 0, 0, 0};
    private static final double[][] WHOLE = {{0.0, 1.0}};
    private static final double[][] DOUBLE = {{0.0, 1.0 / 3}, {2.0 / 3, 1.0}};

    final Html.Style style;
    final double left;
    final double right;
    double gap; // while it waits for its place: the margin before it
    boolean collapses; // the margins of what is first in it come before it
    Page page;
    int at; // where in the content of the page it is painted: below what is in it
    double top;
    boolean first = true; // the part on this page is the first one
    double done; // how high its parts on other pages are

    HtmlFrame(Html.Style style, double left, double right, boolean collapses) {
        this.style = style;
        this.left = left;
        this.right = right;
        this.collapses = collapses;
    }

    /** Begin a part, at {@code top} of a page, over what it has now. */
    void begin(Page page, double top) {
        this.page = page;
        this.at = page.getContent().size();
        this.top = top;
    }

    /** Draw the part on this page, which ends at {@code low}. */
    void paint(double low, boolean last) {
        if (top - low <= NEAR || right - left <= NEAR) {
            return;
        }
        double[] widths = {first ? style.borderWidths[0] : 0.0, style.borderWidths[1],
            last ? style.borderWidths[2] : 0.0, style.borderWidths[3]};
        boolean any = style.background != null;
        for (int i = 0; i < 4; i++) {
            any |= widths[i] > 0 && style.borderColors[i] != Html.TRANSPARENT;
        }
        if (!any) {
            return;
        }
        for (int i = 0; i < 2; i++) { // borders do not reach out of the box
            double room = i == 0 ? top - low : right - left;
            if (widths[i] + widths[i + 2] > room) {
                double scale = room / (widths[i] + widths[i + 2]);
                widths[i] *= scale;
                widths[i + 2] *= scale;
            }
        }
        ContentBuilder c = new ContentBuilder();
        ContentBuilder content = page.replaceContent(c);
        boolean marked = Structure.begin(page, "Artifact");
        c.saveState();
        double[][] radii = corners(last, right - left, top - low);
        if (style.background != null) {
            c.setFillRgb(style.background.red(), style.background.green(), style.background.blue());
            outline(c, left, low, right, top, radii, NOT_AWAY);
            c.fill();
        }
        borders(c, low, widths, radii);
        c.restoreState();
        Structure.end(page, marked);
        page.replaceContent(content);
        content.insert(at, c.getData());
    }

    /** How far each corner reaches across and down. Where the box goes on on another page, corners are square. */
    private double[][] corners(boolean last, double width, double height) {
        double[][] radii = new double[4][];
        for (int i = 0; i < 4; i++) {
            Html.Radius radius = style.radii[i];
            double x = radius.ofWidth() ? width * radius.across() / 100 : radius.across();
            double y = radius.ofHeight() ? height * radius.down() / 100 : radius.down();
            radii[i] = x > 0 && y > 0 && (i < 2 ? first : last) ? new double[] {x, y} : new double[] {0.0, 0.0};
        }
        double scale = 1.0;
        double[][] sides = {{width, radii[0][0], radii[1][0]}, {width, radii[3][0], radii[2][0]},
            {height, radii[0][1], radii[3][1]}, {height, radii[1][1], radii[2][1]}};
        for (double[] side : sides) {
            if (side[1] + side[2] > side[0]) {
                scale = Math.min(scale, side[0] / (side[1] + side[2]));
            }
        }
        for (double[] radius : radii) {
            radius[0] *= scale;
            radius[1] *= scale;
        }
        return radii;
    }

    private static boolean round(double[][] radii) {
        for (double[] radius : radii) {
            if (radius[0] != 0 || radius[1] != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Add a rectangle with rounded corners to the path. Its sides, between the corners, can be {@code away}
     * from where they belong.
     */
    private static void outline(ContentBuilder c, double x0, double y0, double x1, double y1, double[][] radii,
            double[] away) {
        if (!round(radii) && Arrays.stream(away).allMatch(a -> a == 0)) {
            c.rectangle(x0, y0, x1 - x0, y1 - y0);
            return;
        }
        double ax = radii[0][0];
        double ay = radii[0][1];
        double bx = radii[1][0];
        double by = radii[1][1];
        double cx = radii[2][0];
        double cy = radii[2][1];
        double dx = radii[3][0];
        double dy = radii[3][1];
        double k = 1 - ARC;
        c.moveTo(x0 + ax, y1);
        if (away[0] > 0) {
            c.lineTo(x0 + ax, y1 + away[0]).lineTo(x1 - bx, y1 + away[0]);
        }
        c.lineTo(x1 - bx, y1);
        if (bx > 0) {
            c.curveTo(x1 - bx * k, y1, x1, y1 - by * k, x1, y1 - by);
        }
        if (away[1] > 0) {
            c.lineTo(x1 + away[1], y1 - by).lineTo(x1 + away[1], y0 + cy);
        }
        c.lineTo(x1, y0 + cy);
        if (cx > 0) {
            c.curveTo(x1, y0 + cy * k, x1 - cx * k, y0, x1 - cx, y0);
        }
        if (away[2] > 0) {
            c.lineTo(x1 - cx, y0 - away[2]).lineTo(x0 + dx, y0 - away[2]);
        }
        c.lineTo(x0 + dx, y0);
        if (dx > 0) {
            c.curveTo(x0 + dx * k, y0, x0, y0 + dy * k, x0, y0 + dy);
        }
        if (away[3] > 0) {
            c.lineTo(x0 - away[3], y0 + dy).lineTo(x0 - away[3], y1 - ay);
        }
        c.lineTo(x0, y1 - ay);
        if (ax > 0) {
            c.curveTo(x0, y1 - ay * k, x0 + ax * k, y1, x0 + ax, y1);
        }
        c.closePath();
    }

    /** Add the outline that is {@code part} of the way through the border to the path. */
    private void inset(ContentBuilder c, double low, double[] widths, double part, double[][] radii, double[] away) {
        double up = widths[0] * part;
        double after = widths[1] * part;
        double down = widths[2] * part;
        double before = widths[3] * part;
        if (right - after - (left + before) <= NEAR || top - up - (low + down) <= NEAR) {
            return;
        }
        double[][] inner = new double[4][];
        for (int i = 0; i < 4; i++) {
            double across = i == 0 || i == 3 ? before : after;
            double deep = i < 2 ? up : down;
            inner[i] = radii[i][0] > across && radii[i][1] > deep
                    ? new double[] {radii[i][0] - across, radii[i][1] - deep} : new double[] {0.0, 0.0};
        }
        outline(c, left + before, low + down, right - after, top - up, inner, away);
    }

    /** Draw the borders, which are {@code widths} wide. */
    private void borders(ContentBuilder c, double low, double[] widths, double[][] radii) {
        double[][] colors = new double[4][];
        int count = 0;
        int one = -1;
        for (int i = 0; i < 4; i++) {
            colors[i] = style.borderColors[i] != null ? style.borderColors[i]
                    : style.color == null ? new double[] {0, 0, 0} : style.color.components();
            if (widths[i] > 0) {
                count++;
                one = one < 0 ? i : one;
            }
        }
        if (count == 0) {
            return;
        }
        boolean alike = true;
        boolean even = true;
        for (int i = 0; i < 4; i++) {
            alike &= widths[i] <= 0 || (Arrays.equals(colors[i], colors[one])
                    && style.borderStyles[i].equals(style.borderStyles[one]));
            even &= widths[i] == widths[0];
        }
        if (alike && colors[one] == Html.TRANSPARENT) {
            return;
        }
        boolean broken = style.borderStyles[one].equals("dashed") || style.borderStyles[one].equals("dotted");
        boolean rounded = round(radii);
        if (alike && !broken && count == 4) {
            c.setFillRgb(colors[one][0], colors[one][1], colors[one][2]);
            for (double[] ring : style.borderStyles[one].equals("double") ? DOUBLE : WHOLE) {
                inset(c, low, widths, ring[0], radii, NOT_AWAY);
                inset(c, low, widths, ring[1], radii, NOT_AWAY);
                c.fillEvenOdd();
            }
            return;
        }
        if (alike && rounded && count == 4 && even) {
            double width = widths[0];
            c.setStrokeRgb(colors[one][0], colors[one][1], colors[one][2]).setLineWidth(width);
            if (style.borderStyles[one].equals("dotted")) {
                c.setLineCap(1).setDash(new double[] {0.0, 2 * width}, 0);
            } else {
                c.setDash(new double[] {2 * width, width}, 0);
            }
            inset(c, low, widths, 0.5, radii, NOT_AWAY);
            c.stroke();
            return;
        }
        // How many times as wide the borders can be until they meet.
        double across = widths[3] + widths[1];
        double down = widths[0] + widths[2];
        double reach = Math.min(across > 0 ? (right - left) / across : Double.POSITIVE_INFINITY,
                down > 0 ? (top - low) / down : Double.POSITIVE_INFINITY);
        for (int i = 0; i < 4; i++) {
            if (widths[i] <= 0 || colors[i] == Html.TRANSPARENT) {
                continue;
            }
            String kind = style.borderStyles[i];
            if (kind.equals("dashed") || kind.equals("dotted")) {
                line(c, low, i, widths[i], colors[i], kind.equals("dotted"));
                continue;
            }
            double[][] rings = kind.equals("double") ? DOUBLE : WHOLE;
            if (rounded) { // all that is nearer to this side than to the others, where the border is
                // Two outlines at the same place would leave a thin line: where there is no border, they are outside.
                double[] away = new double[4];
                for (int j = 0; j < 4; j++) {
                    away[j] = widths[j] == 0 ? 3.0 : 0.0;
                }
                double[][] corners = new double[4][];
                for (int j = 0; j < 4; j++) {
                    corners[j] = away[j] > 0 && away[(j + 3) % 4] > 0 ? new double[] {0.0, 0.0} : radii[j];
                }
                c.saveState();
                outline(c, left, low, right, top, radii, NOT_AWAY);
                c.clip(false).endPath();
                for (double[] ring : rings) {
                    inset(c, low, widths, ring[0], corners, away);
                    inset(c, low, widths, ring[1], corners, away);
                }
                c.clip(true).endPath();
                rings = new double[][] {{0.0, reach}};
            }
            c.setFillRgb(colors[i][0], colors[i][1], colors[i][2]);
            for (double[] ring : rings) {
                int j = (i + 1) % 4;
                double[] a = corner(low, widths, ring[0], i);
                double[] b = corner(low, widths, ring[0], j);
                double[] d = corner(low, widths, ring[1], j);
                double[] e = corner(low, widths, ring[1], i);
                c.moveTo(a[0], a[1]).lineTo(b[0], b[1]).lineTo(d[0], d[1]).lineTo(e[0], e[1]);
                c.closePath().fill();
            }
            if (rounded) {
                c.restoreState();
            }
        }
    }

    /** A corner of the outline that is {@code part} of the way through the border, without rounding. */
    private double[] corner(double low, double[] widths, double part, int i) {
        return new double[] {i == 0 || i == 3 ? left + widths[3] * part : right - widths[1] * part,
            i < 2 ? top - widths[0] * part : low + widths[2] * part};
    }

    /** Draw a dashed or dotted side, from one corner to the other. */
    private void line(ContentBuilder c, double low, int side, double width, double[] color, boolean dotted) {
        double half = width / 2;
        double length = side % 2 == 1 ? top - low : right - left;
        c.saveState().setStrokeRgb(color[0], color[1], color[2]).setLineWidth(width);
        double start = 0.0;
        if (dotted) { // round dots
            start = Math.min(half, length / 2);
            double count = Math.max(2.0, Math.floor(length / (2 * width) + 0.5));
            c.setLineCap(1).setDash(new double[] {0.0, Math.max((length - 2 * start) / (count - 1), 0.01)}, 0);
        } else { // a dash at each end
            double dash = width * (width >= 2.25 ? 2 : 3);
            double count = Math.floor((length + dash / 2) / (1.5 * dash) + 0.5);
            if (count >= 2) {
                c.setDash(new double[] {dash, Math.max((length - count * dash) / (count - 1), 0.01)}, 0);
            }
        }
        if (side % 2 == 1) {
            double x = side == 1 ? right - half : left + half;
            c.moveTo(x, top - start).lineTo(x, low + start);
        } else {
            double y = side == 2 ? low + half : top - half;
            c.moveTo(left + start, y).lineTo(right - start, y);
        }
        c.stroke().restoreState();
    }
}
