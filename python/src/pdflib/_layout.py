"""Ligatures and kerning from a font's OpenType layout tables.

Read as the OpenType specification describes them (GSUB, GPOS and the common
table formats), and the legacy ``kern`` table. Only what simple shaping needs:

- GSUB ``liga``: single substitution (lookup type 1) and ligature substitution
  (type 4), also through extension lookups (type 7);
- GPOS ``kern``: pair adjustment (type 2, both formats), also through extension
  lookups (type 9): the first glyph's advance adjustment;
- ``kern`` table format 0 subtables, horizontal and not cross-stream, used
  when the GPOS has no ``kern`` feature.

Lookups come from the default language system of every script, in lookup list
order. Lookup flags are not applied: a mark between two glyphs stops a
ligature or a kerning pair rather than being skipped. Contextual lookups,
mark positioning, complex scripts and right-to-left text are not handled.

Every read is bounds-checked. Coverage and class ranges must be sorted, and an
extension cannot lead to another extension, so a hostile table raises
:class:`FontFormatError` (the font then draws without shaping) rather than
looping or reading out of bounds.
"""

from __future__ import annotations

from bisect import bisect_right
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from .truetype import _Reader


def _error(message: str) -> Exception:
    from .truetype import FontFormatError
    return FontFormatError(message)


class _Coverage:
    """A Coverage table: glyph -> coverage index, or -1."""

    def __init__(self, r: "_Reader", at: int) -> None:
        self.format = r.u16(at)
        count = r.take(r.u16(at + 2))
        if self.format == 1:
            glyphs = [r.u16(at + 4 + 2 * i) for i in range(count)]
            if any(a >= b for a, b in zip(glyphs, glyphs[1:])):
                raise _error("a coverage table is not sorted")
            self._index = {g: i for i, g in enumerate(glyphs)}
        elif self.format == 2:
            self._ranges = [(r.u16(at + 4 + 6 * i), r.u16(at + 6 + 6 * i), r.u16(at + 8 + 6 * i))
                            for i in range(count)]
            _check_ranges(self._ranges)
            self._starts = [start for start, _, _ in self._ranges]
        else:
            raise _error(f"unknown coverage format {self.format}")

    def index(self, glyph: int) -> int:
        if self.format == 1:
            return self._index.get(glyph, -1)
        k = bisect_right(self._starts, glyph) - 1
        if k >= 0:
            start, end, first = self._ranges[k]
            if glyph <= end:
                return first + glyph - start
        return -1


class _ClassDef:
    """A ClassDef table: glyph -> class, 0 for glyphs it does not list."""

    def __init__(self, r: "_Reader", at: int) -> None:
        self.format = r.u16(at)
        if self.format == 1:
            self._start = r.u16(at + 2)
            self._classes = [r.u16(at + 6 + 2 * i) for i in range(r.take(r.u16(at + 4)))]
        elif self.format == 2:
            count = r.take(r.u16(at + 2))
            self._ranges = [(r.u16(at + 4 + 6 * i), r.u16(at + 6 + 6 * i), r.u16(at + 8 + 6 * i))
                            for i in range(count)]
            _check_ranges(self._ranges)
            self._starts = [start for start, _, _ in self._ranges]
        else:
            raise _error(f"unknown class definition format {self.format}")

    def of(self, glyph: int) -> int:
        if self.format == 1:
            i = glyph - self._start
            return self._classes[i] if 0 <= i < len(self._classes) else 0
        k = bisect_right(self._starts, glyph) - 1
        if k >= 0 and glyph <= self._ranges[k][1]:
            return self._ranges[k][2]
        return 0


def _check_ranges(ranges: list[tuple[int, int, int]]) -> None:
    previous_end = -1
    for start, end, _ in ranges:
        if start > end or start <= previous_end:
            raise _error("a coverage or class table's ranges are not sorted")
        previous_end = end


def _lookups(r: "_Reader", features: set[bytes], extension: int) -> list[list[tuple[int, int]]]:
    """The lookups of ``features`` in a GSUB or GPOS table, in lookup list
    order: each a list of (lookup type, subtable offset)."""
    if r.u16(0) != 1:
        return []  # an unknown major version, or a stand-in of zeros
    script_list, feature_list, lookup_list = r.u16(4), r.u16(6), r.u16(8)
    feature_count = r.u16(feature_list)
    chosen: set[int] = set()
    seen: set[int] = set()  # features: each is read once, as each script table is
    for script in sorted({script_list + r.u16(script_list + 2 + 6 * i + 4) for i in range(r.u16(script_list))}):
        default = r.u16(script)
        if default == 0:
            continue
        lang_sys = script + default
        indexes = [r.u16(lang_sys + 6 + 2 * k) for k in range(r.take(r.u16(lang_sys + 4)))]
        required = r.u16(lang_sys + 2)
        if required != 0xFFFF:
            indexes.append(required)
        for f in indexes:
            if f in seen:
                continue
            seen.add(f)
            if f < feature_count and r.bytes(feature_list + 2 + 6 * f, 4) in features:
                feature = feature_list + r.u16(feature_list + 2 + 6 * f + 4)
                chosen.update(r.u16(feature + 4 + 2 * k) for k in range(r.take(r.u16(feature + 2))))
    lookup_count = r.u16(lookup_list)
    out = []
    for index in sorted(chosen):
        if index >= lookup_count:
            continue
        at = lookup_list + r.u16(lookup_list + 2 + 2 * index)
        kind = r.u16(at)
        subtables = []
        for k in range(r.take(r.u16(at + 4))):
            sub = at + r.u16(at + 6 + 2 * k)
            sub_kind = kind
            if kind == extension:
                if r.u16(sub) != 1:
                    raise _error("unknown extension subtable format")
                sub_kind = r.u16(sub + 2)
                sub += r.u32(sub + 4)
                if sub_kind == extension:
                    raise _error("an extension subtable leads to another extension")
            subtables.append((sub_kind, sub))
        out.append(subtables)
    return out


class Substitutions:
    """The GSUB ``liga`` feature: single and ligature substitutions."""

    def __init__(self, r: "_Reader | None", num_glyphs: int) -> None:
        self._num_glyphs = num_glyphs
        # Each lookup: subtables of ("delta", coverage, delta), ("array", coverage,
        # substitutes) or ("ligature", coverage, [[(ligature glyph, components)]]).
        self.lookups: list[list[tuple]] = []
        if r is None:
            return
        for subtables in _lookups(r, {b"liga"}, 7):
            parsed: list[tuple] = []
            for kind, at in subtables:
                fmt = r.u16(at)
                if kind == 1 and fmt == 1:
                    parsed.append(("delta", _Coverage(r, at + r.u16(at + 2)), r.i16(at + 4)))
                elif kind == 1 and fmt == 2:
                    parsed.append(("array", _Coverage(r, at + r.u16(at + 2)),
                                   [r.u16(at + 6 + 2 * i) for i in range(r.take(r.u16(at + 4)))]))
                elif kind == 4 and fmt == 1:
                    sets = []
                    for i in range(r.take(r.u16(at + 4))):
                        lig_set = at + r.u16(at + 6 + 2 * i)
                        ligatures = []
                        for k in range(r.take(r.u16(lig_set))):
                            lig = lig_set + r.u16(lig_set + 2 + 2 * k)
                            components = r.take(r.u16(lig + 2))
                            ligatures.append((r.u16(lig), tuple(r.u16(lig + 4 + 2 * c)
                                                                for c in range(components - 1))))
                        sets.append(ligatures)
                    parsed.append(("ligature", _Coverage(r, at + r.u16(at + 2)), sets))
            self.lookups.append(parsed)

    def apply(self, run: list[tuple[int, str]]) -> list[tuple[int, str]]:
        """Substitute in a run of (glyph, text) pairs; a ligature's text is its
        components' texts joined."""
        for lookup in self.lookups:
            out: list[tuple[int, str]] = []
            i = 0
            while i < len(run):
                glyph, text = run[i]
                step = 1
                for kind, coverage, data in lookup:
                    index = coverage.index(glyph)
                    if index < 0:
                        continue
                    if kind == "delta":
                        new = (glyph + data) & 0xFFFF
                    elif kind == "array":
                        if index >= len(data):
                            continue
                        new = data[index]
                    else:
                        new = -1
                        if index < len(data):
                            for ligature, components in data[index]:
                                n = len(components)
                                if tuple(g for g, _ in run[i + 1:i + 1 + n]) == components:
                                    new, step = ligature, n + 1
                                    text = "".join(t for _, t in run[i:i + step])
                                    break
                        if new < 0:
                            continue
                    if new < self._num_glyphs:
                        glyph = new
                        break
                    step = 1  # a glyph the font does not have: no substitution
                    text = run[i][1]
                out.append((glyph, text))
                i += step
            run = out
        return run


class Kerning:
    """Pair kerning: the GPOS ``kern`` feature, else the legacy kern table."""

    def __init__(self, gpos: "_Reader | None", kern: "_Reader | None") -> None:
        self._r = gpos
        # Each lookup: subtables of ("pairs", coverage, (x advance offset, record
        # size), pair set offsets, cache) or ("classes", coverage, class defs,
        # counts, (x advance offset, record size), records offset).
        self.lookups: list[list[tuple]] = []
        self._legacy: list[tuple[dict[tuple[int, int], int], bool]] = []
        if gpos is not None:
            r = gpos
            for subtables in _lookups(r, {b"kern"}, 9):
                parsed: list[tuple] = []
                for kind, at in subtables:
                    if kind != 2:
                        continue
                    fmt, format1, format2 = r.u16(at), r.u16(at + 4), r.u16(at + 6)
                    size1, size2 = 2 * bin(format1 & 0xFF).count("1"), 2 * bin(format2 & 0xFF).count("1")
                    x_advance = 2 * bin(format1 & 0x3).count("1") if format1 & 0x4 else -1
                    coverage = _Coverage(r, at + r.u16(at + 2))
                    if fmt == 1:
                        sets = [at + r.u16(at + 10 + 2 * i) for i in range(r.take(r.u16(at + 8)))]
                        parsed.append(("pairs", coverage, (x_advance, 2 + size1 + size2), sets, {}))
                    elif fmt == 2:
                        class1, class2 = _ClassDef(r, at + r.u16(at + 8)), _ClassDef(r, at + r.u16(at + 10))
                        counts = (r.u16(at + 12), r.u16(at + 14))
                        if counts[0] * counts[1] and size1 + size2:
                            r.bytes(at + 16, counts[0] * counts[1] * (size1 + size2))  # the records are all there
                        parsed.append(("classes", coverage, (class1, class2), counts, (x_advance, size1 + size2),
                                       at + 16))
                self.lookups.append(parsed)
        if not self.lookups and kern is not None:
            self._read_kern_table(kern)

    @property
    def empty(self) -> bool:
        return not self.lookups and not self._legacy

    def _read_kern_table(self, r: "_Reader") -> None:
        if r.u16(0) != 0:
            return  # Apple's version 1 table is not read
        at = 4
        for _ in range(r.u16(2)):
            length, coverage = r.u16(at + 2), r.u16(at + 4)
            if coverage >> 8 == 0 and coverage & 0x7 == 0x1:  # format 0, horizontal, not minimum or cross-stream
                pairs: dict[tuple[int, int], int] = {}
                count = r.take(r.u16(at + 6))
                for k in range(count):
                    p = at + 14 + 6 * k
                    pairs.setdefault((r.u16(p), r.u16(p + 2)), r.i16(p + 4))
                self._legacy.append((pairs, bool(coverage & 0x8)))
                at += 14 + 6 * count
            else:
                if length < 6:
                    raise _error("a kern subtable's length is too short")
                at += length

    def _pair_set(self, at: int, x_advance: int, size: int) -> dict[int, int]:
        """A PairSet: second glyph -> advance adjustment. Read when first needed;
        a damaged one has no pairs."""
        from .truetype import FontFormatError
        r = self._r
        assert r is not None
        values: dict[int, int] = {}
        try:
            for k in range(r.take(r.u16(at))):
                record = at + 2 + size * k
                values.setdefault(r.u16(record), r.i16(record + 2 + x_advance) if x_advance >= 0 else 0)
        except FontFormatError:
            return {}
        return values

    def pair(self, left: int, right: int) -> int:
        """The adjustment to the advance of ``left`` when ``right`` follows, in font units."""
        total = 0
        r = self._r
        assert r is not None or not self.lookups
        for lookup in self.lookups:
            for sub in lookup:
                index = sub[1].index(left)
                if index < 0:
                    continue
                if sub[0] == "pairs":
                    _, _, (x_advance, size), sets, cache = sub
                    if index >= len(sets):
                        continue
                    values = cache.get(index)
                    if values is None:
                        values = cache[index] = self._pair_set(sets[index], x_advance, size)
                    if right not in values:
                        continue
                    total += values[right]
                else:
                    _, _, (class1, class2), (count1, count2), (x_advance, size), records = sub
                    c1, c2 = class1.of(left), class2.of(right)
                    if c1 >= count1 or c2 >= count2:
                        continue
                    if x_advance >= 0:
                        total += r.i16(records + size * (c1 * count2 + c2) + x_advance)
                break  # the first subtable that applies is the lookup's only one
        for pairs, override in self._legacy:
            value = pairs.get((left, right))
            if value is not None:
                total = value if override else total + value
        return total
