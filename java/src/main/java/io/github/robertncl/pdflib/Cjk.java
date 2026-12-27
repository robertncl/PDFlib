package io.github.robertncl.pdflib;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.InflaterInputStream;

/**
 * What readers have to know for Chinese, Japanese and Korean fonts (ISO 32000-1:2008): which
 * characters (CIDs) the codes of the predefined CMaps stand for (9.7.5.2, Table 118), and the text
 * of the characters in Adobe's character collections (9.7.3 and 9.10.2).
 *
 * <p>Both come from Adobe's files. {@code tools/gen_cjk.py} makes {@code cjk.bin} of them, and says
 * how that is built. A table is read when a font first needs it, then kept.
 */
final class Cjk {

    private static final Map<String, Collection> COLLECTIONS = new HashMap<>();
    private static final Map<String, Table> TABLES = new HashMap<>();
    private static byte[] file;
    private static int start; // of the tables
    private static final Map<String, String[]> ENTRIES = new HashMap<>(); // the words of the directory, by the first two

    private Cjk() {
    }

    private static String[] entry(String kind, String name) {
        if (file == null) {
            try (InputStream in = Cjk.class.getResourceAsStream("cjk.bin")) {
                byte[] data = in.readAllBytes();
                start = 4 + ByteBuffer.wrap(data).getInt();
                for (String line : new String(inflate(data, 4, start - 4), StandardCharsets.US_ASCII).split("\n")) {
                    String[] words = line.split(" ");
                    ENTRIES.put(words[0] + " " + words[1], words);
                }
                file = data;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return ENTRIES.get(kind + " " + name);
    }

    private static byte[] inflate(byte[] data, int from, int length) throws IOException {
        try (InputStream in = new InflaterInputStream(new ByteArrayInputStream(data, from, length))) {
            return in.readAllBytes();
        }
    }

    private static long[] numbers(String[] entry) {
        byte[] data;
        try {
            data = inflate(file, start + Integer.parseInt(entry[entry.length - 2]), Integer.parseInt(entry[entry.length - 1]));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        long[] numbers = new long[data.length / 4];
        for (int i = 0; i < data.length; i++) {
            numbers[i % numbers.length] |= (data[i] & 0xFFL) << 8 * (i / numbers.length);
        }
        return numbers;
    }

    /** A number that is written as an unsigned one, less the 1 that tells it from 0 for none. */
    private static int signed(long number) {
        return (int) (number - 1 >> 1 ^ -(number - 1 & 1));
    }

    /** The text of the characters in a character collection. */
    static final class Collection {
        private final int[] characters;
        private final String[] texts; // those of more than one character

        private Collection(long[] numbers) {
            characters = new int[(int) numbers[0]];
            int following = 0;
            for (int cid = 0; cid < characters.length; cid++) {
                if (numbers[cid + 1] != 0) {
                    characters[cid] = following + signed(numbers[cid + 1]);
                    if (characters[cid] < 0x110000) {
                        following = characters[cid] + 1;
                    }
                }
            }
            StringBuilder all = new StringBuilder();
            for (int i = characters.length + 1; i < numbers.length; i++) {
                all.appendCodePoint((int) numbers[i]);
            }
            texts = all.toString().split("\0");
        }

        /** The text of a character, or "" if it is not known. */
        String text(long cid) {
            int character = cid >= 0 && cid < characters.length ? characters[(int) cid] : 0;
            return character >= 0x110000 ? texts[character - 0x110000] : character != 0 ? Character.toString(character) : "";
        }
    }

    /** The CIDs of the codes in a predefined CMap. */
    static final class Table {
        /** The name of the collection. */
        final String collection;
        /** Its code space ranges: each the first and last code, with a hyphen between them. */
        final String[] spaces;
        /** The CMap that this one is based on, or null. */
        final Table base;
        private final int undefined;
        private final long[] starts;
        private final long[] ends;
        private final int[] cids;

        private Table(String[] entry, Table base, long[] numbers) {
            collection = entry[2];
            spaces = entry[3].split(",");
            undefined = entry[4].equals("-") ? -1 : Integer.parseInt(entry[4]);
            this.base = base;
            int count = numbers.length / 3;
            starts = new long[count];
            ends = new long[count];
            cids = new int[count];
            long code = 0;
            int following = 0;
            for (int i = 0; i < count; i++) {
                starts[i] = code + numbers[i];
                ends[i] = starts[i] + numbers[count + i];
                code = ends[i] + 1;
                cids[i] = -1;
                if (numbers[2 * count + i] != 0) {
                    cids[i] = following + signed(numbers[2 * count + i]);
                    following = cids[i] + (int) numbers[count + i] + 1;
                }
            }
        }

        /** The CID of a code, or -1 if it has none. */
        long cid(long code) {
            for (Table table = this; table != null; table = table.base) {
                int i = Arrays.binarySearch(table.starts, code);
                if (i < 0) {
                    i = -i - 2;
                }
                if (i >= 0 && code <= table.ends[i]) {
                    if (table.cids[i] < 0) {
                        break;
                    }
                    return table.cids[i] + code - table.starts[i];
                }
            }
            return code < 32 ? undefined : -1;
        }
    }

    /** The character collection with this name (its {@code Ordering}), or null if it is not known. */
    static synchronized Collection collection(String name) {
        Collection collection = COLLECTIONS.get(name);
        String[] entry = collection == null ? entry("text", name) : null;
        if (entry != null) {
            collection = new Collection(numbers(entry));
            COLLECTIONS.put(name, collection);
        }
        return collection;
    }

    /** The table of the predefined CMap with this name, or null if there is none. */
    static synchronized Table table(String name) {
        Table table = TABLES.get(name);
        String[] entry = table == null ? entry("cmap", name) : null;
        if (entry != null) {
            table = new Table(entry, entry[5].equals("-") ? null : table(entry[5]), numbers(entry));
            TABLES.put(name, table);
        }
        return table;
    }
}
