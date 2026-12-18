package io.github.robertncl.pdflib;

import java.util.ArrayList;
import java.util.List;

/**
 * A Code 128 barcode (ISO/IEC 15417) of ASCII characters (0 to 127). The code sets are chosen to
 * make the symbol as short as possible: runs of digits go in pairs in code set C, and a lone
 * character of the other set is shifted rather than switched to.
 */
public final class Code128 extends Barcode {

    /**
     * The widths of the bars and spaces of each symbol value, alternately, starting with a bar
     * (ISO/IEC 15417, table 1): values 0-102, then Start A, Start B, Start C, and Stop.
     */
    static final String[] PATTERNS = {
        "212222", "222122", "222221", "121223", "121322", "131222", "122213", "122312", "132212", "221213",
        "221312", "231212", "112232", "122132", "122231", "113222", "123122", "123221", "223211", "221132",
        "221231", "213212", "223112", "312131", "311222", "321122", "321221", "312212", "322112", "322211",
        "212123", "212321", "232121", "111323", "131123", "131321", "112313", "132113", "132311", "211313",
        "231113", "231311", "112133", "112331", "132131", "113123", "113321", "133121", "313121", "211331",
        "231131", "213113", "213311", "213131", "311123", "311321", "331121", "312113", "312311", "332111",
        "314111", "221411", "431111", "111224", "111422", "121124", "121421", "141122", "141221", "112214",
        "112412", "122114", "122411", "142112", "142211", "241211", "221114", "413111", "241112", "134111",
        "111242", "121142", "121241", "114212", "124112", "124211", "411212", "421112", "421211", "212141",
        "214121", "412121", "111143", "111341", "131141", "114113", "114311", "411113", "411311", "113141",
        "114131", "311141", "411131", "211412", "211214", "211232", "2331112",
    };
    private static final int STOP = 106;
    private static final int SHIFT = 98;
    private static final int A = 2;
    private static final int B = 1;
    private static final int C = 0; // the sets, in the order ties are broken in
    private static final int[] START = {105, 104, 103};
    private static final int INF = 1 << 30;

    private final String text;
    private final int[] values;
    private final int[] widths;

    /** A Code 128 barcode of {@code data}. */
    public Code128(String data) {
        if (data == null) {
            throw new IllegalArgumentException("Code 128 data is a string");
        }
        if (data.isEmpty()) {
            throw new IllegalArgumentException("Code 128 needs at least one character");
        }
        if (data.length() > 10000) {
            throw new IllegalArgumentException("Code 128 data is limited to 10,000 characters");
        }
        int[] codes = new int[data.length()];
        for (int i = 0; i < codes.length; i++) {
            codes[i] = data.charAt(i);
            if (codes[i] > 127) {
                throw new IllegalArgumentException("Code 128 encodes ASCII characters only");
            }
        }
        text = data;
        values = encode(codes);
        List<Integer> w = new ArrayList<>();
        for (int value : values) {
            for (char c : PATTERNS[value].toCharArray()) {
                w.add(c - '0');
            }
        }
        widths = w.stream().mapToInt(Integer::intValue).toArray();
    }

    @Override
    public String getText() {
        return text;
    }

    /** The symbol values: start, data, check and stop. */
    public int[] getValues() {
        return values.clone();
    }

    /** The widths of the bars and spaces, alternately, from a bar, in modules. */
    public int[] getWidths() {
        return widths.clone();
    }

    @Override
    public int getColumns() {
        int sum = 0;
        for (int w : widths) {
            sum += w;
        }
        return sum;
    }

    @Override
    public int getRows() {
        return 1;
    }

    @Override
    List<int[]> runs() {
        List<int[]> runs = new ArrayList<>();
        int column = 0;
        for (int i = 0; i < widths.length; i++) {
            if (i % 2 == 0) {
                runs.add(new int[] {0, column, widths[i]});
            }
            column += widths[i];
        }
        return runs;
    }

    /** The value of the character {@code ch} in code set A or B, or -1 if the set lacks it. */
    private static int value(int set, int ch) {
        if (set == A) {
            if (ch >= 32 && ch <= 95) {
                return ch - 32;
            }
            return ch < 32 ? ch + 64 : -1;
        }
        return ch >= 32 && ch <= 127 ? ch - 32 : -1;
    }

    private static int switchTo(int from, int to) {
        if (to == C) {
            return 99;
        }
        if (to == B) {
            return 100;
        }
        return 101;
    }

    private static final int PAIR = 0;
    private static final int CHAR = 1;
    private static final int SHIFTED = 2;

    /** The symbol values with the fewest symbols, as the Python and .NET versions choose them. */
    private static int[] encode(int[] codes) {
        int n = codes.length;
        // For codes[i:] with code set s current: direct is the fewest symbols when the first one
        // encodes data (how says how), cost the fewest when it may switch sets first (to target).
        int[][] direct = new int[n + 1][3];
        int[][] cost = new int[n + 1][3];
        int[][] how = new int[n][3];
        int[][] target = new int[n][3];
        for (int i = n - 1; i >= 0; i--) {
            boolean pair = i + 1 < n && isDigit(codes[i]) && isDigit(codes[i + 1]);
            for (int s = 0; s < 3; s++) {
                int best = INF;
                int kind = -1;
                if (s == C) {
                    if (pair) {
                        best = 1 + cost[i + 2][C];
                        kind = PAIR;
                    }
                } else if (value(s, codes[i]) >= 0) {
                    best = 1 + cost[i + 1][s];
                    kind = CHAR;
                } else {
                    best = 2 + cost[i + 1][s];
                    kind = SHIFTED;
                }
                direct[i][s] = best;
                how[i][s] = kind;
            }
            for (int s = 0; s < 3; s++) {
                int best = direct[i][s];
                int to = -1;
                for (int t = 0; t < 3; t++) {
                    if (t != s && 1 + direct[i][t] < best) {
                        best = 1 + direct[i][t];
                        to = t;
                    }
                }
                cost[i][s] = best;
                target[i][s] = to;
            }
        }
        int current = C;
        for (int s = 1; s < 3; s++) {
            if (direct[0][s] < direct[0][current]) {
                current = s;
            }
        }
        List<Integer> values = new ArrayList<>();
        values.add(START[current]);
        int i = 0;
        while (i < n) {
            if (i > 0 && target[i][current] >= 0) {
                values.add(switchTo(current, target[i][current]));
                current = target[i][current];
            }
            switch (how[i][current]) {
                case PAIR -> {
                    values.add((codes[i] - 48) * 10 + codes[i + 1] - 48);
                    i += 2;
                }
                case CHAR -> {
                    values.add(value(current, codes[i]));
                    i++;
                }
                default -> {
                    values.add(SHIFT);
                    values.add(value(current == A ? B : A, codes[i]));
                    i++;
                }
            }
        }
        int check = values.get(0);
        for (int p = 1; p < values.size(); p++) {
            check += p * values.get(p);
        }
        values.add(check % 103);
        values.add(STOP);
        return values.stream().mapToInt(Integer::intValue).toArray();
    }

    private static boolean isDigit(int c) {
        return c >= 48 && c <= 57;
    }
}
