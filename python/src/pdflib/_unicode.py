"""Character properties for shaping text, and the bidirectional algorithm.

The properties come from tables made from one version of the Unicode Character
Database, so they do not depend on the version of Python.

:func:`levels` is the Unicode Bidirectional Algorithm (UAX #9): rules P2 to P3,
X1 to X10, W1 to W7, N0 to N2, I1 and I2. :func:`line_levels` is rule L1 and
:func:`visual_runs` rule L2. Each takes time proportional to the text's length.
"""

from __future__ import annotations

from bisect import bisect_right

from . import _unicode_tables as _tables

(L, R, AL, EN, ES, ET, AN, CS, NSM, BN, B, S, WS, ON,
 LRE, LRO, RLE, RLO, PDF, LRI, RLI, FSI, PDI) = range(23)

# Joining types.
NOT_JOINING, RIGHT, LEFT, DUAL, CAUSING, TRANSPARENT = range(6)

_MAX_DEPTH = 125
_MAX_BRACKETS = 63


class _Runs:
    """A property given as runs of characters with the same value."""

    def __init__(self, table: str) -> None:
        numbers = [int(n, 16) for n in table.split(" ")]
        self._starts: list[int] = []
        self._ends: list[int] = []
        self._values: list[int] = []
        at = 0
        for skip, more, value in zip(numbers[::3], numbers[1::3], numbers[2::3]):
            at += skip
            self._starts.append(at)
            at += more + 1
            self._ends.append(at)
            self._values.append(value)

    def of(self, c: int) -> int:
        k = bisect_right(self._starts, c) - 1
        return self._values[k] if k >= 0 and c < self._ends[k] else 0


_bidi = _Runs(_tables.BIDI)
_joining = _Runs(_tables.JOINING)
_combining = _Runs(_tables.COMBINING)
_scripts = _Runs(_tables.SCRIPTS)
_syllabic = _Runs(_tables.SYLLABIC)
_places = _Runs(_tables.PLACES)
_tags = _tables.SCRIPT_TAGS.split(",")
_mirrors: dict[int, int] = {}
_pairs = [int(n, 16) for n in _tables.MIRRORS.split(" ")]
for _a, _b in zip(_pairs[::2], _pairs[1::2]):
    _mirrors[_a], _mirrors[_b] = _b, _a
_opening = {int(n, 16) for n in _tables.OPENING.split(" ")}
_closing = {_mirrors[c] for c in _opening}
_parts = [int(n, 16) for n in _tables.COMPOSITIONS.split(" ")]
_composed = {(a, b): c for a, b, c in zip(_parts[::3], _parts[1::3], _parts[2::3])}
_decomposed = {c: pair for pair, c in _composed.items()}
_parts = [int(n, 16) for n in _tables.SPLITS.split(" ")]
_splits = {c: (a, b) for c, a, b in zip(_parts[::3], _parts[1::3], _parts[2::3])}

bidi_class = _bidi.of
joining_type = _joining.of
combining_class = _combining.of
#: What a character is in a syllable, for scripts written in them, and the side a sign goes on; see _syllables.
syllabic = _syllabic.of
side = _places.of


def script_tag(c: int) -> str:
    """The OpenType tag of a character's script; ``zyyy`` for common characters
    and ``zinh`` for those that take the script of the one before."""
    return _tags[_scripts.of(c)]


def mirror(c: int) -> int:
    """The character that mirrors ``c``, or ``c``."""
    return _mirrors.get(c, c)


def compose(letter: int, mark: int) -> int:
    """The character that is ``letter`` with ``mark``, or 0."""
    return _composed.get((letter, mark), 0)


def decompose(c: int) -> "tuple[int, int] | None":
    """The letter and the mark that make up ``c``, if it is made so."""
    return _decomposed.get(c)


def split(c: int) -> "tuple[int, int] | None":
    """The two signs that make up a vowel sign, or the letter and nukta of a letter that is always written so."""
    return _splits.get(c)


def is_ignorable(c: int) -> bool:
    """Whether ``c`` only controls the layout, and is never seen itself."""
    return (0x200B <= c <= 0x200F or 0x202A <= c <= 0x202E or 0x2060 <= c <= 0x206F or c == 0x034F or c == 0x061C
            or 0x180B <= c <= 0x180F or 0xFE00 <= c <= 0xFE0F or c == 0xFEFF or 0xE0100 <= c <= 0xE01EF)


def is_complex(text: str) -> bool:
    """Whether drawing ``text`` takes more than one glyph after another, left to
    right: it has letters written right to left, joined or in syllables, or combining marks."""
    for char in text:
        c = ord(char)
        if c < 0x300:
            continue
        if _bidi.of(c) in (R, AL, AN, RLE, RLO, RLI) or RIGHT <= _joining.of(c) <= DUAL or _combining.of(c) \
                or 0x900 <= c < 0x2000 and _syllabic.of(c):
            return True
    return False


def _paragraph_level(types: list[int], start: int, end: int, stop_at_pdi: bool = False) -> int:
    """Rules P2 and P3: 1 if the first strong character is right to left; -1 without one."""
    depth = 0
    for i in range(start, end):
        t = types[i]
        if t in (LRI, RLI, FSI):
            depth += 1
        elif t == PDI:
            if depth == 0 and stop_at_pdi:
                break
            depth = max(depth - 1, 0)
        elif depth == 0 and t in (L, R, AL):
            return 0 if t == L else 1
    return -1


def direction(text: str) -> int:
    """1 if the first letter of ``text`` is written right to left, 0 if left to right, -1 without letters."""
    for char in text:
        t = _bidi.of(ord(char))
        if t in (L, R, AL):
            return 0 if t == L else 1
    return -1


def levels(chars: list[int], base: int = -1) -> tuple[list[int], int]:
    """The embedding level of each character of a paragraph, and the paragraph's
    level: ``base``, or from its first strong character when that is -1."""
    original = [_bidi.of(c) for c in chars]
    n = len(chars)
    if base < 0:
        base = max(_paragraph_level(original, 0, n), 0)
    types = list(original)
    result = [base] * n
    removed = [False] * n

    # First strong direction inside each FSI, up to its PDI, from the end in one pass.
    first_strong: dict[int, int] = {}
    if FSI in original:
        stack = [-1]  # the first strong direction from here on, at each depth of isolates
        for i in range(n - 1, -1, -1):
            t = original[i]
            if t == PDI:
                stack.append(-1)
            elif t in (LRI, RLI, FSI):
                if len(stack) > 1:
                    first_strong[i] = stack.pop()
                else:  # an isolate that is not closed goes to the end
                    first_strong[i] = stack[0]
                    stack[0] = -1
            elif t in (L, R, AL):
                stack[-1] = 0 if t == L else 1

    # X1 to X8: (level, override, isolate)
    states: list[tuple[int, int, bool]] = [(base, -1, False)]
    overflow_isolates = overflow_embeddings = valid_isolates = 0
    partner: dict[int, int] = {}  # isolate initiator -> its PDI
    initiators: list[int] = []
    for i in range(n):
        t = original[i]
        level, override, _ = states[-1]
        if t in (RLE, LRE, RLO, LRO):
            result[i] = level
            removed[i] = True
            new = (level + 1) | 1 if t in (RLE, RLO) else (level + 2) & ~1
            if new <= _MAX_DEPTH and not overflow_isolates and not overflow_embeddings:
                states.append((new, R if t == RLO else L if t == LRO else -1, False))
            elif not overflow_isolates:
                overflow_embeddings += 1
        elif t in (RLI, LRI, FSI):
            result[i] = level
            if override >= 0:
                types[i] = override
            right = t == RLI or t == FSI and first_strong[i] == 1
            new = (level + 1) | 1 if right else (level + 2) & ~1
            if new <= _MAX_DEPTH and not overflow_isolates and not overflow_embeddings:
                valid_isolates += 1
                states.append((new, -1, True))
                initiators.append(i)
            else:
                overflow_isolates += 1
        elif t == PDI:
            if overflow_isolates:
                overflow_isolates -= 1
            elif valid_isolates:
                overflow_embeddings = 0
                while not states[-1][2]:
                    states.pop()
                states.pop()
                valid_isolates -= 1
                partner[initiators.pop()] = i
            level, override, _ = states[-1]
            result[i] = level
            if override >= 0:
                types[i] = override
        elif t == PDF:
            result[i] = level
            removed[i] = True
            if overflow_isolates:
                pass
            elif overflow_embeddings:
                overflow_embeddings -= 1
            elif not states[-1][2] and len(states) > 1:
                states.pop()
        elif t == B:
            result[i] = base
        elif t == BN:
            result[i] = level
            removed[i] = True
        else:
            result[i] = level
            if override >= 0:
                types[i] = override

    # X10: level runs, joined into isolating run sequences.
    kept = [i for i in range(n) if not removed[i]]
    runs: list[list[int]] = []
    for i in kept:
        if runs and result[runs[-1][-1]] == result[i]:
            runs[-1].append(i)
        else:
            runs.append([i])
    run_at = {run[0]: k for k, run in enumerate(runs)}
    follows = set(partner.values())
    explicit = list(result)
    for k, run in enumerate(runs):
        if run[0] in follows:
            continue  # it continues a sequence that started before
        sequence = list(run)
        last = k
        while sequence[-1] in partner:
            pdi = partner[sequence[-1]]
            if pdi not in run_at:
                break
            last = run_at[pdi]
            sequence += runs[last]
        level = explicit[run[0]]
        before = explicit[runs[k - 1][-1]] if k else base
        if original[sequence[-1]] in (LRI, RLI, FSI) or last + 1 == len(runs):
            after = base
        else:
            after = explicit[runs[last + 1][0]]
        _resolve(chars, original, types, result, sequence, level,
                 R if max(level, before) & 1 else L, R if max(level, after) & 1 else L)

    # Characters X9 removes take the level of the one before.
    for i in range(n):
        if removed[i]:
            result[i] = result[i - 1] if i else base
    return result, base


def _resolve(chars: list[int], original: list[int], types: list[int], result: list[int], at: list[int], level: int,
             sos: int, eos: int) -> None:
    """Rules W1 to I2 for one isolating run sequence, the characters ``at``."""
    seq = [types[i] for i in at]
    n = len(seq)
    # W1 to W3
    previous, strong = sos, sos
    for i in range(n):
        t = seq[i]
        if t == NSM:
            t = ON if previous in (LRI, RLI, FSI, PDI) else previous
        previous = t
        if t in (L, R, AL):
            strong = t
        elif t == EN and strong == AL:
            t = AN
        seq[i] = t
    # W1 looks at the types before W2: what follows sees the changed ones.
    for i in range(n):
        if seq[i] == AL:
            seq[i] = R
    # W4
    for i in range(1, n - 1):
        if seq[i] in (ES, CS) and seq[i - 1] == seq[i + 1]:
            if seq[i - 1] == EN or seq[i] == CS and seq[i - 1] == AN:
                seq[i] = seq[i - 1]
    # W5 to W7
    i = 0
    while i < n:
        if seq[i] != ET:
            i += 1
            continue
        end = i
        while end < n and seq[end] == ET:
            end += 1
        number = i > 0 and seq[i - 1] == EN or end < n and seq[end] == EN
        seq[i:end] = [EN if number else ON] * (end - i)
        i = end
    strong = sos
    for i in range(n):
        t = seq[i]
        if t in (ES, CS):
            seq[i] = ON
        elif t in (L, R):
            strong = t
        elif t == EN and strong == L:
            seq[i] = L
    direction = R if level & 1 else L
    _brackets(chars, original, seq, at, direction, sos)
    # N1 and N2
    i = 0
    before = sos
    while i < n:
        t = seq[i]
        if t in (L, R, EN, AN):
            before = L if t == L else R
            i += 1
            continue
        end = i
        while end < n and seq[end] not in (L, R, EN, AN):
            end += 1
        after = eos if end == n else L if seq[end] == L else R
        seq[i:end] = [before if before == after else direction] * (end - i)
        i = end
    # I1 and I2
    for i, t in zip(at, seq):
        if level & 1:
            result[i] = level + (t != R)
        else:
            result[i] = level + (0 if t == L else 1 if t == R else 2)


def _brackets(chars: list[int], original: list[int], seq: list[int], at: list[int], direction: int, sos: int) -> None:
    """Rule N0: paired brackets take the direction of what is in or before them."""
    stack: list[tuple[int, int]] = []
    pairs: list[tuple[int, int]] = []
    for i, k in enumerate(at):
        if seq[i] != ON:
            continue
        c = chars[k]
        if c in _opening:
            if len(stack) == _MAX_BRACKETS:
                pairs = []  # too deep: no brackets are paired
                break
            stack.append((_same(_mirrors[c]), i))
        elif c in _closing:
            c = _same(c)
            for depth in range(len(stack) - 1, -1, -1):
                if stack[depth][0] == c:
                    pairs.append((stack[depth][1], i))
                    del stack[depth:]
                    break
    pairs.sort()
    before, seen = sos, 0
    for start, end in pairs:
        while seen < start:  # the last strong type before the bracket; what is there does not change any more
            if seq[seen] in (L, R, EN, AN):
                before = L if seq[seen] == L else R
            seen += 1
        found = -1
        for i in range(start + 1, end):
            t = seq[i]
            if t in (L, R, EN, AN):
                found = L if t == L else R
                if found == direction:
                    break
        if found < 0:
            continue
        if found != direction:
            found = before if before != direction else direction
        for bracket in (start, end):
            seq[bracket] = found
            i = bracket + 1  # marks on a bracket go with it
            while i < len(at) and original[at[i]] == NSM:
                seq[i] = found
                i += 1


def _same(c: int) -> int:
    """The angle brackets that are canonically equivalent, as one."""
    return 0x3009 if c == 0x232A else c


def line_levels(chars: list[int], levels: list[int], base: int) -> list[int]:
    """Rule L1: separators, and spaces before them or at the end of the line,
    have the paragraph's level."""
    out = list(levels)
    reset = True
    for i in range(len(chars) - 1, -1, -1):
        t = _bidi.of(chars[i])
        if t in (B, S):
            reset = True
        elif not (t in (WS, BN) or LRE <= t <= PDI):
            reset = False
        if reset:
            out[i] = base
    return out


def visual_runs(levels: list[int]) -> list[tuple[int, int, int]]:
    """Rule L2: runs of one level as (start, end, level), from left to right."""
    runs: list[tuple[int, int, int]] = []
    start = 0
    for i in range(1, len(levels) + 1):
        if i == len(levels) or levels[i] != levels[start]:
            runs.append((start, i, levels[start]))
            start = i
    return reorder(runs)


def is_rtl(text: str) -> bool:
    """Whether ``text`` has letters written right to left."""
    return any(c >= "\u0590" and _bidi.of(ord(c)) in (R, AL) for c in text)


def is_marks(text: str) -> bool:
    """Whether ``text`` has only marks, which are drawn over a letter; those of scripts
    written in syllables may take room of their own."""
    return all(c >= "\u0300" and _bidi.of(ord(c)) == NSM and not _syllabic.of(ord(c)) for c in text)


def is_sign(c: int) -> bool:
    """Whether ``c`` follows a letter in a script written in syllables, so that no word starts with it."""
    return 3 <= _syllabic.of(c) <= 8 and _places.of(c) != 1 or _syllabic.of(c) in (13, 14, 15, 17, 19)


def to_visual(text: str) -> str:
    """``text``, in the order it is read, as it is seen from left to right."""
    if not is_rtl(text):
        return text
    chars = [ord(c) for c in text]
    found, base = levels(chars)
    return _turned(chars, line_levels(chars, found, base))


def to_logical(text: str) -> str:
    """A line of ``text`` as seen from left to right, in the order it is read:
    undoes :func:`to_visual`, but for rare mixtures of directions. The line has
    the direction that most of its letters have."""
    if not is_rtl(text):
        return text
    chars = [ord(c) for c in text]
    balance = 0
    for c in chars:
        t = _bidi.of(c)
        balance += 1 if t in (R, AL) else -1 if t == L else 0
    if balance <= 0:
        # Marks are seen before the letter they are on, so they go by that letter here.
        letters = list(chars)
        for i in range(len(letters) - 2, -1, -1):
            if _bidi.of(letters[i]) == NSM and _bidi.of(letters[i + 1]) in (R, AL):
                letters[i] = letters[i + 1]
        found, base = levels(letters, 0)
        return _turned(chars, line_levels(letters, found, base))
    # From right to left everything is in order except numbers and left-to-right words.
    chars = [mirror(c) for c in reversed(chars)]
    found, base = levels(chars, 1)
    return _turned(chars, [level - 1 for level in line_levels(chars, found, base)])


def _turned(chars: list[int], levels: list[int]) -> str:
    out: list[str] = []
    for start, end, level in visual_runs(levels):
        part = chars[start:end]
        out += [chr(mirror(c)) for c in reversed(part)] if level & 1 else [chr(c) for c in part]
    return "".join(out)


def reorder(runs: list) -> list:
    """Reorder runs, tuples that end with their level, from logical to visual order (rule L2)."""
    # Nested reversals, done with a stack: a run at a level is reversed inside each run below it.
    if not runs:
        return []
    top = max(r[-1] for r in runs)
    odd = min((r[-1] for r in runs if r[-1] & 1), default=top + 1)
    out = list(runs)
    for level in range(top, odd - 1, -1):
        i = 0
        while i < len(out):
            if out[i][-1] < level:
                i += 1
                continue
            end = i
            while end < len(out) and out[end][-1] >= level:
                end += 1
            out[i:end] = out[i:end][::-1]
            i = end
    return out
