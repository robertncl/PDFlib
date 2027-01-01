package io.github.robertncl.pdflib;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.zip.InflaterInputStream;

/**
 * Decoding of Brotli data (RFC 7932), for the BrotliDecode filter that the PDF Association adds to PDF 2.0.
 *
 * <p>Data are a series of meta-blocks, each with prefix codes of its own. A meta-block is commands: some literal
 * bytes, and then a copy of earlier bytes or a word of a dictionary that every decoder knows. The codes change
 * with the place in the data (block types) and with the bytes before (contexts).
 *
 * <p>{@code tools/gen_brotli.py} makes {@code brotli.bin}, with the dictionary and two tables.
 */
final class Brotli {

    private static final int ROOT = 8; // codes of more bits are in tables of their own
    private static final int MAX_CODE = 15;

    /** Words of 4 to 24 letters: how many there are, as a power of 2 (appendix A). */
    private static final int[] WORD_BITS = {
        0, 0, 0, 0, 10, 10, 11, 11, 10, 10, 10, 10, 10, 9, 9, 8, 7, 7, 8, 7, 7, 6, 6, 5, 5};

    // The first length of each code and its extra bits (sections 5 and 6).
    private static final int[] INSERT = {
        0, 1, 2, 3, 4, 5, 6, 8, 10, 14, 18, 26, 34, 50, 66, 98, 130, 194, 322, 578, 1090, 2114, 6210, 22594};
    private static final int[] INSERT_BITS = {
        0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24};
    private static final int[] COPY = {
        2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 14, 18, 22, 30, 38, 54, 70, 102, 134, 198, 326, 582, 1094, 2118};
    private static final int[] COPY_BITS = {
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24};
    private static final int[] COUNT = {
        1, 5, 9, 13, 17, 25, 33, 41, 49, 65, 81, 97, 113, 145, 177, 209, 241, 305, 369, 497, 753, 1265, 2289, 4337,
        8433, 16625};
    private static final int[] COUNT_BITS = {
        2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24};
    // The codes for the two lengths, by the upper bits of the command.
    private static final int[] FIRST_INSERT = {0, 0, 0, 0, 8, 8, 0, 16, 8, 16, 16};
    private static final int[] FIRST_COPY = {0, 8, 0, 8, 0, 8, 16, 0, 16, 8, 16};

    /** The order of the lengths of code lengths, and the code they are written in, by its next 4 bits. */
    private static final int[] LENGTH_ORDER = {1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15};
    private static final int[] LENGTHS = {0, 4, 3, 2, 0, 4, 3, 1, 0, 4, 3, 2, 0, 4, 3, 5};
    private static final int[] LENGTHS_BITS = {2, 2, 2, 3, 2, 2, 2, 4, 2, 2, 2, 3, 2, 2, 2, 4};

    /**
     * Steps that data may ask for beyond 32 for each of its bytes. A code may have no bits, so that a few bytes
     * could ask for hundreds of millions of steps. Encoders need fewer than 32 for a byte, and a few hundred more.
     */
    private static final int FREE_STEPS = 100_000;

    /** The data cannot go on like this, or end too early. */
    private static final class Mistake extends RuntimeException {
        private static final long serialVersionUID = 1;
        final boolean end;

        Mistake(boolean end) {
            super(null, null, false, false);
            this.end = end;
        }
    }

    /** What brotli.bin has: the dictionary, the transformations of its words, and tables for contexts. */
    private static final class Shared {
        static final byte[] DATA = read();
        static final byte[][] BEFORE = new byte[121][];
        static final int[] KIND = new int[121];
        static final byte[][] AFTER = new byte[121][];
        static final int CONTEXTS; // where the three tables are

        static {
            int at = 122784;
            for (int i = 0; i < 121; i++) {
                int end = zero(at);
                int last = zero(end + 2);
                BEFORE[i] = Arrays.copyOfRange(DATA, at, end);
                KIND[i] = DATA[end + 1];
                AFTER[i] = Arrays.copyOfRange(DATA, end + 2, last);
                at = last + 1;
            }
            CONTEXTS = at;
        }

        private static int zero(int at) {
            while (DATA[at] != 0) {
                at++;
            }
            return at;
        }

        private static byte[] read() {
            try (InputStream in = new InflaterInputStream(Brotli.class.getResourceAsStream("brotli.bin"))) {
                return in.readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private final byte[] data;
    private final int maxSize;
    private byte[] out = new byte[256];
    private int size; // of out
    private long steps; // that are left
    private int window;
    private final int[] last = {4, 11, 15, 16}; // distances, from the last
    private int pos; // the next byte to take
    private long held; // bits, the lowest of each byte first
    private int count; // of the bits held

    private Brotli(byte[] data, int maxSize) {
        this.data = data;
        this.maxSize = maxSize;
        steps = FREE_STEPS + 32L * data.length;
    }

    /**
     * The bytes that Brotli data stand for, at most {@code maxSize}. Of data that are cut off, or that have a
     * mistake in them, it is what comes before.
     *
     * @throws PdfSyntaxException if there is nothing before a mistake
     */
    static byte[] decode(byte[] data, int maxSize) {
        if (data.length == 0) {
            return data;
        }
        Brotli decoder = new Brotli(data, maxSize);
        try {
            decoder.run();
        } catch (Mistake e) {
            if (!e.end && decoder.size == 0) {
                throw new PdfSyntaxException("corrupt BrotliDecode data");
            }
        }
        return Arrays.copyOf(decoder.out, decoder.size);
    }

    private static Mistake mistake() {
        return new Mistake(false);
    }

    private void spend(long number) {
        steps -= number;
        if (steps < 0) {
            throw new PdfSyntaxException("BrotliDecode data that ask for too many steps");
        }
    }

    // -- Bits: what comes after the data reads as zeros until check()

    private void fill() {
        while (count <= 24) {
            if (pos < data.length) {
                held |= (data[pos] & 0xFFL) << count;
            }
            pos++;
            count += 8;
        }
    }

    private void check() {
        if (pos > data.length && 8L * (pos - data.length) > count) {
            throw new Mistake(true);
        }
    }

    /** Up to 24 bits. */
    private int read(int bits) {
        fill();
        int value = (int) held & (1 << bits) - 1;
        held >>>= bits;
        count -= bits;
        check();
        return value;
    }

    private int symbol(int[] code) {
        fill();
        int entry = entry(code, (int) held);
        held >>>= entry & 15;
        count -= entry & 15;
        check();
        return entry >> 4;
    }

    /** Skips to the next byte; the bits before it must be zeros. */
    private void align() {
        if (read(count & 7) != 0) {
            throw mistake();
        }
        pos -= count / 8;
        held = 0;
        count = 0;
    }

    // -- Prefix codes. A code is a table: first the mask for the bits to look up; then, for these bits, the symbol
    // times 16 plus the number of bits; or for longer codes, as a negative number, where their table is, times 16,
    // plus how many of the next bits it is for.

    private static int entry(int[] code, int bits) {
        int entry = code[1 + (bits & code[0])];
        if (entry < 0) {
            entry = code[(-entry >> 4) + ((bits >>> ROOT) & (1 << (-entry & 15)) - 1)];
        }
        return entry;
    }

    private static int[] single(int symbol) {
        return new int[] {0, symbol << 4};
    }

    /** The canonical code (section 3.2) with these lengths, by symbol; 0 is for none. */
    private static int[] code(int[] lengths, int symbols) {
        int[] next = new int[MAX_CODE + 2]; // first how many codes there are of each length
        for (int i = 0; i < symbols; i++) {
            next[lengths[i] + 1]++;
        }
        next[1] = 0;
        int longest = 0;
        for (int length = 1; length <= MAX_CODE; length++) {
            if (next[length + 1] > 0) {
                longest = length;
            }
        }
        int code = 0;
        for (int length = 1; length <= MAX_CODE; length++) {
            int number = next[length + 1];
            next[length] = code;
            code = code + number << 1;
        }
        int root = Math.min(longest, ROOT);
        int[] mirrored = new int[symbols];
        int[] most = longest > ROOT ? new int[1 << ROOT] : null; // the longest code after each beginning
        for (int i = 0; i < symbols; i++) {
            int length = lengths[i];
            if (length > 0) {
                mirrored[i] = Integer.reverse(next[length]++) >>> 32 - length; // a code starts with its highest bit
                if (length > ROOT) {
                    int begin = mirrored[i] & (1 << ROOT) - 1;
                    most[begin] = Math.max(most[begin], length);
                }
            }
        }
        int total = 1 + (1 << root);
        int[] first = new int[1 << root];
        if (most != null) {
            for (int i = 0; i < most.length; i++) {
                first[i] = total;
                total += most[i] > 0 ? 1 << most[i] - ROOT : 0;
            }
        }
        int[] table = new int[total];
        table[0] = (1 << root) - 1;
        if (most != null) {
            for (int i = 0; i < most.length; i++) {
                if (most[i] > 0) {
                    table[1 + i] = -(first[i] << 4 | most[i] - ROOT);
                }
            }
        }
        for (int i = 0; i < symbols; i++) {
            int length = lengths[i];
            if (length == 0) {
                continue;
            }
            int entry = i << 4 | length;
            if (length <= root) {
                for (int k = mirrored[i]; k < 1 << root; k += 1 << length) {
                    table[1 + k] = entry;
                }
            } else {
                int begin = mirrored[i] & (1 << ROOT) - 1;
                for (int k = mirrored[i] >> ROOT; k < 1 << most[begin] - ROOT; k += 1 << length - ROOT) {
                    table[first[begin] + k] = entry;
                }
            }
        }
        return table;
    }

    /** Reads a prefix code of {@code number} symbols (sections 3.4 and 3.5). */
    private int[] readCode(int number) {
        int skip = read(2);
        int[] found = new int[number];
        if (skip == 1) {
            int[] symbols = new int[read(2) + 1];
            for (int i = 0; i < symbols.length; i++) {
                symbols[i] = read(32 - Integer.numberOfLeadingZeros(number - 1));
                if (symbols[i] >= number) {
                    throw mistake();
                }
                for (int k = 0; k < i; k++) {
                    if (symbols[k] == symbols[i]) {
                        throw mistake();
                    }
                }
            }
            spend(symbols.length);
            if (symbols.length == 1) {
                return single(symbols[0]);
            }
            int[] lengths = symbols.length == 2 ? new int[] {1, 1} : symbols.length == 3 ? new int[] {1, 2, 2}
                    : read(1) == 1 ? new int[] {1, 2, 3, 3} : new int[] {2, 2, 2, 2};
            for (int i = 0; i < symbols.length; i++) {
                found[symbols[i]] = lengths[i];
            }
            return code(found, number);
        }
        // The lengths are written in a code of their own, of which these are the lengths.
        int[] own = new int[18];
        int used = 0;
        int only = 0;
        int room = 32;
        for (int i = skip; i < 18; i++) {
            fill();
            int bits = (int) held & 15;
            read(LENGTHS_BITS[bits]);
            int length = LENGTHS[bits];
            if (length > 0) {
                own[LENGTH_ORDER[i]] = length;
                only = LENGTH_ORDER[i];
                used++;
                room -= 32 >> length;
                if (room <= 0) {
                    break;
                }
            }
        }
        if (room < 0 || room > 0 && used != 1) {
            throw mistake();
        }
        int[] code = used == 1 ? single(only) : code(own, 18);
        room = 1 << MAX_CODE;
        int before = 8;
        int repeated = 0;
        int repeat = 0;
        int at = 0;
        int present = 0;
        while (room > 0 && at < number) {
            int symbol = symbol(code);
            if (symbol < 16) {
                found[at++] = symbol;
                if (symbol > 0) {
                    before = symbol;
                    present++;
                    room -= 1 << MAX_CODE >> symbol;
                }
            } else { // the length before once more, or none, several times
                if (repeated != symbol) {
                    repeat = 0;
                }
                int extra = symbol - 14;
                int more = (repeat > 0 ? repeat - 2 << extra : 0) + 3 + read(extra) - repeat;
                repeat += more;
                if (at + more > number) {
                    throw mistake();
                }
                if (symbol == 16) {
                    Arrays.fill(found, at, at + more, before);
                    present += more;
                    room -= more << MAX_CODE - before;
                }
                at += more;
            }
            repeated = symbol;
        }
        if (room != 0) {
            throw mistake();
        }
        spend(present);
        return code(found, number);
    }

    /** A number from 1 to 256: of block types or of codes (section 9.2). */
    private int readCount() {
        if (read(1) == 0) {
            return 1;
        }
        int extra = read(3);
        return (1 << extra) + 1 + read(extra);
    }

    /** The code for each context (section 7.3); how many codes there are comes first. */
    private int[] readContextMap(int contexts) {
        int[] map = new int[1 + contexts];
        map[0] = readCount();
        if (map[0] == 1) {
            return map;
        }
        int most = read(1) == 1 ? read(4) + 1 : 0;
        int[] code = readCode(map[0] + most);
        int found = 0;
        int runs = 0;
        while (found < contexts) {
            int symbol = symbol(code);
            runs++;
            if (symbol > most) {
                map[1 + found++] = symbol - most;
            } else {
                found += (1 << symbol) + read(symbol);
            }
        }
        if (found > contexts) {
            throw mistake();
        }
        spend(contexts / 4 + runs);
        if (read(1) == 1) { // each is a place in the list of those used last
            int[] front = new int[256];
            for (int i = 0; i < 256; i++) {
                front[i] = i;
            }
            for (int i = 1; i <= contexts; i++) {
                int place = map[i];
                int value = front[place];
                System.arraycopy(front, 0, front, 1, place);
                front[0] = value;
                map[i] = value;
            }
        }
        return map;
    }

    /** The types and lengths of the blocks of literals, commands or distances (section 6). */
    private final class Blocks {
        final int types;
        int type;
        int left = 1 << 30; // longer than any meta-block
        private int before = 1;
        private int[] typeCode;
        private int[] countCode;

        Blocks() {
            types = readCount();
            if (types > 1) {
                typeCode = readCode(types + 2);
                countCode = readCode(26);
                left = length();
            }
        }

        private int length() {
            int symbol = symbol(countCode);
            return COUNT[symbol] + read(COUNT_BITS[symbol]);
        }

        /** The next block starts. */
        void change() {
            if (types == 1) {
                throw mistake();
            }
            int symbol = symbol(typeCode);
            int next = symbol == 0 ? before : symbol == 1 ? (type + 1) % types : symbol - 2;
            before = type;
            type = next;
            left = length();
        }
    }

    // -- The output

    private void reserve(int more) {
        if (size + more > out.length) { // at most maxSize, so this does not overflow before memory is full
            out = Arrays.copyOf(out, (int) Math.min(Math.max(2L * out.length, size + more), Integer.MAX_VALUE - 8));
        }
    }

    private void write(byte[] bytes, int from, int length) {
        reserve(length);
        System.arraycopy(bytes, from, out, size, length);
        size += length;
    }

    private void run() {
        int bits = 16;
        if (read(1) == 1) {
            bits = 17 + read(3);
            if (bits == 17) {
                bits = read(3);
                if (bits == 1) {
                    throw mistake();
                }
                bits = bits == 0 ? 17 : 8 + bits;
            }
        }
        window = (1 << bits) - 16;
        boolean finished = false;
        while (!finished) {
            spend(1);
            finished = read(1) == 1;
            if (finished && read(1) == 1) {
                return;
            }
            int nibbles = 4 + read(2);
            if (nibbles == 7) { // no data, but what is not for the decoder
                if (read(1) == 1) {
                    throw mistake();
                }
                int bytes = read(2);
                int length = bytes > 0 ? read(8 * bytes) + 1 : 0;
                if (bytes > 1 && length - 1 >> 8 * (bytes - 1) == 0) {
                    throw mistake();
                }
                align();
                if (length > data.length - pos) {
                    throw new Mistake(true);
                }
                pos += length;
                continue;
            }
            int length = read(16);
            length |= read(4 * nibbles - 16) << 16;
            if (nibbles > 4 && length >> 4 * nibbles - 4 == 0) {
                throw mistake();
            }
            length++;
            if ((long) size + length > maxSize) {
                throw new PdfSyntaxException("decoded stream data exceeds " + maxSize + " bytes");
            }
            if (!finished && read(1) == 1) {
                align();
                int there = Math.min(length, data.length - pos);
                write(data, pos, there);
                pos += there;
                if (there < length) {
                    throw new Mistake(true);
                }
                continue;
            }
            commands(size + length);
        }
    }

    /** A word of the dictionary, transformed (section 8), at the end of the output before {@code end}. */
    private void word(int length, int number, int end) {
        if (length < 4 || length > 24) {
            throw mistake();
        }
        int bits = WORD_BITS[length];
        int transform = number >> bits;
        if (transform >= 121) {
            throw mistake();
        }
        int start = length * (number & (1 << bits) - 1);
        for (int n = 4; n < length; n++) {
            start += n << WORD_BITS[n];
        }
        int kind = Shared.KIND[transform];
        int from = kind >= 3 && kind <= 11 ? Math.min(kind - 2, length) : 0;
        int to = kind >= 12 ? Math.max(0, length - (kind - 11)) : length;
        byte[] before = Shared.BEFORE[transform];
        byte[] after = Shared.AFTER[transform];
        if (before.length + to - from + after.length > end - size) {
            throw mistake();
        }
        write(before, 0, before.length);
        int at = size;
        write(Shared.DATA, start + from, to - from);
        if (kind == 1 || kind == 2) { // capitals, as far as UTF-8 lets this be guessed
            int i = at;
            while (i < size && (i == at || kind == 2)) {
                int c = out[i] & 0xFF;
                if (c < 192) {
                    if (c >= 'a' && c <= 'z') {
                        out[i] ^= 32;
                    }
                    i++;
                } else if (c < 224) {
                    if (i + 1 < size) {
                        out[i + 1] ^= 32;
                    }
                    i += 2;
                } else {
                    if (i + 2 < size) {
                        out[i + 2] ^= 5;
                    }
                    i += 3;
                }
            }
        }
        write(after, 0, after.length);
    }

    /** A compressed meta-block, until there are {@code end} bytes (section 9.3). */
    private void commands(int end) {
        Blocks literals = new Blocks();
        Blocks inserts = new Blocks();
        Blocks distances = new Blocks();
        int postfix = read(2);
        int direct = read(4) << postfix;
        int[] modes = new int[literals.types];
        for (int i = 0; i < modes.length; i++) {
            modes[i] = read(2);
        }
        int[] literalMap = readContextMap(64 * literals.types);
        int[] distanceMap = readContextMap(4 * distances.types);
        int[][] literalCodes = readCodes(literalMap[0], 256);
        int[][] insertCodes = readCodes(inserts.types, 704);
        int[][] distanceCodes = readCodes(distanceMap[0], 16 + direct + (48 << postfix));
        while (size < end) {
            spend(4);
            if (inserts.left == 0) {
                inserts.change();
            }
            inserts.left--;
            int command = symbol(insertCodes[inserts.type]);
            int code = FIRST_INSERT[command >> 6] + (command >> 3 & 7);
            int insert = INSERT[code] + read(INSERT_BITS[code]);
            code = FIRST_COPY[command >> 6] + (command & 7);
            int copy = COPY[code] + read(COPY_BITS[code]);
            if (insert > end - size) {
                throw mistake();
            }
            while (insert > 0) {
                if (literals.left == 0) {
                    literals.change();
                }
                int run = Math.min(insert, literals.left);
                insert -= run;
                literals.left -= run;
                literals(run, literalCodes, literalMap, 1 + 64 * literals.type, modes[literals.type]);
            }
            if (size >= end) {
                break;
            }
            int symbol = 0;
            if (command >= 128) {
                if (distances.left == 0) {
                    distances.change();
                }
                distances.left--;
                symbol = symbol(distanceCodes[distanceMap[1 + 4 * distances.type + Math.min(copy, 5) - 2]]);
            }
            int distance;
            if (symbol < 4) {
                distance = last[symbol];
            } else if (symbol < 16) {
                int near = symbol < 10 ? symbol - 4 : symbol - 10;
                distance = last[symbol < 10 ? 0 : 1] + (near / 2 + 1) * (near % 2 == 1 ? 1 : -1);
                if (distance <= 0) {
                    throw mistake();
                }
            } else if (symbol < 16 + direct) {
                distance = symbol - 15;
            } else {
                int rest = symbol - 16 - direct;
                int extra = 1 + (rest >> postfix + 1);
                int offset = (2 + (rest >> postfix & 1) << extra) - 4 + read(extra);
                distance = (offset << postfix) + (rest & (1 << postfix) - 1) + direct + 1;
            }
            int farthest = Math.min(size, window);
            if (distance > farthest) {
                word(copy, distance - farthest - 1, end);
                continue;
            }
            if (symbol > 0) {
                System.arraycopy(last, 0, last, 1, 3);
                last[0] = distance;
            }
            if (copy > end - size) {
                throw mistake();
            }
            reserve(copy);
            if (distance >= copy) {
                System.arraycopy(out, size - distance, out, size, copy);
            } else if (distance == 1) {
                Arrays.fill(out, size, size + copy, out[size - 1]);
            } else {
                for (int i = size; i < size + copy; i++) {
                    out[i] = out[i - distance];
                }
            }
            size += copy;
        }
    }

    private int[][] readCodes(int number, int symbols) {
        int[][] codes = new int[number][];
        for (int i = 0; i < number; i++) {
            codes[i] = readCode(symbols);
        }
        return codes;
    }

    /** So many literals of one type, whose codes by context are in the map from {@code place} on. */
    private void literals(int run, int[][] codes, int[] map, int place, int mode) {
        boolean same = true;
        for (int i = 1; i < 64 && same; i++) {
            same = map[place + i] == map[place];
        }
        int[] code = codes[map[place]];
        if (same && code[0] == 0) { // a code without bits
            reserve(run);
            Arrays.fill(out, size, size + run, (byte) (code[1] >> 4));
            size += run;
            return;
        }
        spend(run);
        int one = size > 0 ? out[size - 1] & 0xFF : 0;
        int two = size > 1 ? out[size - 2] & 0xFF : 0;
        byte[] tables = Shared.DATA;
        int text = Shared.CONTEXTS;
        for (int i = 0; i < run; i++) {
            if (!same) {
                int context = switch (mode) {
                    case 0 -> one & 63;
                    case 1 -> one >> 2;
                    case 2 -> tables[text + one] | tables[text + 256 + two];
                    default -> tables[text + 512 + one] << 3 | tables[text + 512 + two];
                };
                code = codes[map[place + context]];
            }
            two = one;
            one = symbol(code);
            if (size == out.length) {
                reserve(1);
            }
            out[size++] = (byte) one;
        }
    }
}
