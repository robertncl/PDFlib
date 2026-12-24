"""Shaping the scripts of South and Southeast Asia that are written in syllables.

In these scripts a syllable is drawn as one group: consonants join or hang below
each other, and some vowel signs go before the consonants they are said after.
The glyphs of a syllable are put in the order they are drawn, and the font's
features are applied to those they are for, as the OpenType script development
specifications describe:

- Devanagari, Bengali, Gurmukhi, Gujarati, Oriya, Tamil, Telugu, Kannada,
  Malayalam and Sinhala, with the newer and the older script tags;
- Khmer; and Myanmar.

In Thai and Lao, only the sign for "am" is taken apart.
"""

from __future__ import annotations

from typing import TYPE_CHECKING, Callable

from . import _unicode as u

if TYPE_CHECKING:
    from ._shaping import Substitutions, _Glyph
    from .truetype import TrueTypeFont

# What a character is in a syllable: the values of the table.
(OTHER, CONSONANT, VOWEL, SIGN, NUKTA, VIRAMA, MODIFIER, CANTILLATION, MEDIAL, REPHA, PLACEHOLDER, JOINER, NON_JOINER,
 STACKER, ASAT, SHIFTER, THAI_VOWEL, TONE, AVAGRAHA, KILLER) = range(20)
_LEFT, _TOP, _RIGHT, _BOTTOM = 1, 2, 3, 4

# Places in an Indic syllable, in the order they are drawn.
(_REPH, _BEFORE_HALF, _HALF, _BASE, _AFTER_MAIN, _BEFORE_BELOW, _BELOW, _AFTER_BELOW, _BEFORE_POST, _POST, _AFTER_POST,
 _LAST) = range(1, 13)

# The glyphs a feature is applied to.
_REPH_BIT, _PREF_BIT, _BELOW_BIT, _HALF_BIT, _POST_BIT, _ABOVE_BIT, _INIT_BIT = 1, 2, 4, 8, 16, 32, 64

_CIRCLE = 0x25CC
_PRESENTATION = (b"pres", b"abvs", b"blws", b"psts", b"haln")
_GENERAL = (b"rlig", b"calt", b"rclt", b"clig")


class Indic:
    """How an Indic script is written: its letter ra (Assamese has its own), where ra goes when it is above the syllable
    (reph) and what asks for that, and the places of vowel signs above, right and below."""

    def __init__(self, tag: str, ra: tuple[int, ...], reph: int, explicit: bool, places: tuple[int, int, int], after_only: bool = False,
                 half_forms: bool = True) -> None:
        self.tag = tag  # the newer script tag
        self.ra = ra
        self.reph = reph
        self.explicit = explicit  # reph is asked for with a joiner
        self.places = places
        self.after_only = after_only  # below-base forms are only made after the base
        self.half_forms = half_forms

    def place(self, c: int, side: int) -> int:
        """The place of vowel sign ``c``."""
        if side == _LEFT:
            return _BEFORE_HALF
        if side == _RIGHT and (0x0C43 <= c <= 0x0C7F or 0x0CC3 <= c <= 0x0CD6):
            return _AFTER_BELOW
        return self.places[0 if side == _TOP else 1 if side == _RIGHT else 2]


INDIC = {
    "deva": Indic("dev2", (0x0930,), _BEFORE_POST, False, (_AFTER_BELOW, _AFTER_BELOW, _AFTER_BELOW)),
    "beng": Indic("bng2", (0x09B0, 0x09F0), _AFTER_BELOW, False, (_AFTER_BELOW, _AFTER_POST, _AFTER_BELOW)),
    "guru": Indic("gur2", (0x0A30,), _BEFORE_BELOW, False, (_AFTER_POST, _AFTER_POST, _AFTER_POST)),
    "gujr": Indic("gjr2", (0x0AB0,), _BEFORE_POST, False, (_AFTER_BELOW, _AFTER_POST, _AFTER_POST)),
    "orya": Indic("ory2", (0x0B30,), _AFTER_MAIN, False, (_AFTER_MAIN, _AFTER_POST, _AFTER_BELOW)),
    "taml": Indic("tml2", (0x0BB0,), _AFTER_POST, False, (_AFTER_BELOW, _AFTER_POST, _AFTER_POST), half_forms=False),
    "telu": Indic("tel2", (0x0C30,), _AFTER_POST, True, (_BEFORE_BELOW, _BEFORE_BELOW, _BEFORE_BELOW), after_only=True),
    "knda": Indic("knd2", (0x0CB0,), _AFTER_POST, False, (_BEFORE_BELOW, _BEFORE_BELOW, _BEFORE_BELOW), after_only=True),
    "mlym": Indic("mlm2", (0x0D30,), _AFTER_MAIN, False, (_AFTER_POST, _AFTER_POST, _AFTER_POST), half_forms=False),
    "sinh": Indic("sinh", (0x0DBB,), _AFTER_POST, True, (_AFTER_BELOW, _AFTER_BELOW, _AFTER_BELOW)),
}
SCRIPTS = {*INDIC, "khmr", "mymr", "thai", "lao "}

#: Bengali letters that are drawn as they are, though they decompose, by the letter without the nukta.
_NUKTAS = {0x09A1: 0x09DC, 0x09A2: 0x09DD, 0x09AF: 0x09DF}
_WHOLE = set(_NUKTAS.values())
_KHMER_RO = 0x179A
_ROBAT = 0x17CC
#: Khmer vowel signs with a part before the consonant, which is the sign for "e".
_KHMER_SPLIT = {0x17BE, 0x17BF, 0x17C0, 0x17C4, 0x17C5}


def new_tag(script: str) -> str:
    """The newer script tag, for a script that has one."""
    return INDIC[script].tag if script in INDIC else "mym2" if script == "mymr" else script


def is_syllabic(script: str) -> bool:
    return script in SCRIPTS


# -- where syllables are

def _kinds(chars: list[int]) -> list[int]:
    return [*(u.syllabic(c) for c in chars), OTHER]  # with something to stop at


def _tail(k: list[int], i: int) -> int:
    """After the modifiers and accents at ``i``."""
    j = i + 1 if k[i] in (JOINER, NON_JOINER) else i
    if k[j] == MODIFIER:
        i = j + 1
        while k[i] == MODIFIER:
            i += 1
        if k[i] == NON_JOINER and k[i + 1] == CANTILLATION:
            i += 1
    while k[i] == CANTILLATION:
        i += 1
    return i


def _indic_end(chars: list[int], k: list[int], i: int, ra: tuple[int, ...]) -> tuple[int, bool]:
    """The end of the syllable at ``i``, and whether it has a consonant or something in its place."""
    start = i
    if k[i] == REPHA:
        i += 1
    elif chars[i] in ra and k[i + 1] == VIRAMA and k[i + 2] in (VOWEL, PLACEHOLDER):
        i += 2
    whole = True
    if k[i] in (CONSONANT, VOWEL, PLACEHOLDER, AVAGRAHA):
        i += 1
        while k[i] == NUKTA:
            i += 1
        if k[i - 1] == VOWEL and k[i] == JOINER and k[i + 1] != VIRAMA:
            i += 1
    elif k[i] in (SIGN, KILLER, NUKTA, VIRAMA, MODIFIER, CANTILLATION, MEDIAL) or i > start:
        whole = False
        while k[i] == NUKTA:
            i += 1
    else:
        return i + 1, True
    while True:
        j = i + 1 if k[i] in (JOINER, NON_JOINER) else i
        if k[j] != VIRAMA:
            break
        j += 1
        if k[j] == NON_JOINER:  # the virama shows, and what follows is a syllable of its own
            return _tail(k, j + 1), whole
        after = j + 1 if k[j] == JOINER else j
        if k[after] != CONSONANT:
            return _tail(k, after), whole
        i = after + 1
        while k[i] == NUKTA:
            i += 1
    if k[i] == MEDIAL:
        i += 1
    while True:
        j = i
        while k[j] in (JOINER, NON_JOINER):
            j += 1
        if k[j] not in (SIGN, KILLER):
            break
        i = j + 1
        while k[i] == NUKTA:
            i += 1
        if k[i] == VIRAMA:
            i += 1
    return _tail(k, i), whole


def _khmer_end(chars: list[int], k: list[int], i: int) -> tuple[int, bool]:
    whole = k[i] in (CONSONANT, VOWEL, PLACEHOLDER)
    if whole:
        i += 1
    elif not _khmer_mark(k[i]):
        return i + 1, True
    while True:
        j = i + 1 if k[i] in (JOINER, NON_JOINER) else i
        if k[j] == STACKER and k[j + 1] in (CONSONANT, VOWEL):
            i = j + 2
        elif _khmer_mark(k[j]):
            i = j + 1
        else:
            return i, whole


def _khmer_mark(kind: int) -> bool:
    return kind in (SIGN, STACKER, MODIFIER, SHIFTER, KILLER, REPHA, CANTILLATION, NUKTA, VIRAMA, MEDIAL)


def _is_kinzi(chars: list[int], i: int) -> bool:
    return chars[i] in (0x1004, 0x101B, 0x105A) and chars[i + 1:i + 3] == [0x103A, 0x1039]


def _myanmar_end(chars: list[int], k: list[int], i: int) -> tuple[int, bool]:
    if _is_kinzi(chars, i):
        i += 3
    whole = k[i] in (CONSONANT, VOWEL, PLACEHOLDER)
    if whole:
        i += 1
    elif not _myanmar_mark(k[i]):
        return i + 1, True
    while True:
        if k[i] == STACKER and k[i + 1] in (CONSONANT, VOWEL):
            i += 2
        elif _myanmar_mark(k[i]) or k[i] in (JOINER, NON_JOINER):
            i += 1
        else:
            return i, whole


def _myanmar_mark(kind: int) -> bool:
    return kind in (SIGN, STACKER, MODIFIER, MEDIAL, ASAT, TONE, KILLER, NUKTA, VIRAMA, CANTILLATION)


def syllables(chars: list[int], script: str) -> list[tuple[int, int, bool]]:
    """The syllables of text in one script: start, end, and whether it has a consonant or
    something in its place, and not only signs."""
    if script not in INDIC and script not in ("khmr", "mymr"):
        return []
    k = _kinds(chars) + [OTHER] * 3
    out = []
    i = 0
    while i < len(chars):
        if script == "khmr":
            end, whole = _khmer_end(chars, k, i)
        elif script == "mymr":
            end, whole = _myanmar_end(chars, k, i)
        else:
            end, whole = _indic_end(chars, k, i, INDIC[script].ra)
        end = min(end, len(chars))
        out.append((i, end, whole))
        i = end
    return out


def joined(before: int, c: int) -> bool:
    """Whether Thai or Lao letters stay on one line: a vowel sign, and the letter it is written before or after."""
    return u.side(before) == _LEFT or u.syllabic(c) == SIGN and u.side(c) == _RIGHT


# -- characters

def characters(chars: list[int], script: str, font: "TrueTypeFont") -> list[tuple[int, int, int]]:
    """The characters to shape, each with the range of ``chars`` it stands for: signs with several
    parts taken apart, and letters with a nukta too, unless they are letters of their own."""
    out: list[tuple[int, int, int]] = []
    for i, c in enumerate(chars):
        if script in ("thai", "lao "):
            if c in (0x0E33, 0x0EB3):  # am: its ring goes under the tone marks before it
                at = len(out)
                while at and _is_tone(out[at - 1][0]):
                    at -= 1
                start = out[at][1] if at < len(out) else i
                out[at:] = [(c + 0x1A, start, i + 1), *((t, start, i + 1) for t, _, _ in out[at:]), (c - 1, start, i + 1)]
            else:
                out.append((c, i, i + 1))
            continue
        if c in _KHMER_SPLIT:
            out += [(0x17C1, i, i + 1), (c, i, i + 1)]
            continue
        if c == 0x1037 and out and out[-1][0] == 0x103A:  # the canonical order: a dot below, then an asat
            out.insert(-1, (c, i, i + 1))
            continue
        parts = [c]
        while not (c in _WHOLE and font.glyph(c)):
            two = u.split(parts[0]) or (u.decompose(parts[0]) if not font.glyph(parts[0]) else None)
            if two is None:
                break
            parts[:1] = two
        if out and u.syllabic(c) == NUKTA:
            before, start, _ = out[-1]
            if u.syllabic(before) == VIRAMA:  # the nukta belongs to the letter
                out[-1:] = [(c, i, i + 1), (before, start, start + 1)]
                continue
            whole = _NUKTAS.get(before) or u.compose(before, c)
            if whole and font.glyph(whole):
                out[-1] = whole, start, i + 1
                continue
        out += [(p, i, i + 1) for p in parts]
    return out


def _is_tone(c: int) -> bool:
    return 0x0E47 <= c <= 0x0E4E or 0x0E34 <= c <= 0x0E37 or c == 0x0E31 \
        or 0x0EC8 <= c <= 0x0ECE or 0x0EB4 <= c <= 0x0EB7 or c in (0x0EB1, 0x0EBB)


# -- shaping

def shape(run: "list[_Glyph]", chars: list[int], script: str, gsub: "Substitutions", ligatures: bool,
          circle: "Callable[[int], _Glyph | None]") -> "list[_Glyph]":
    """Put the glyphs of a run in the order they are drawn, and replace them as the font says.
    ``chars`` are the characters the glyphs are of; ``circle`` makes the glyph that stands in
    for a missing consonant, which gets the place it is given."""
    kind = _Khmer(gsub) if script == "khmr" else _Myanmar(gsub) if script == "mymr" else _Indic(gsub, INDIC[script])
    out: list[_Glyph] = []
    for number, (start, end, whole) in enumerate(syllables(chars, script)):
        for g, c in zip(run[start:end], chars[start:end]):
            g.kind_of, g.char, g.syllable = u.syllabic(c), c, number
        if not whole:
            made = circle(run[start].start)
            if made is not None:
                made.kind_of, made.char, made.syllable = PLACEHOLDER, _CIRCLE, number
                out += kind.placeholder(run[start:end], made)
                continue
        out += run[start:end]
    gsub.begin(out)
    gsub.stage([(b"locl", 0), (b"ccmp", 0)], False)
    _each(out, kind.prepare)
    for tag, bit in kind.features:
        gsub.stage([(tag, bit)], True)
    _each(out, kind.finish)
    general = [t for t in _GENERAL if ligatures or t != b"clig"]
    last = [(t, 0) for t in kind.presentation]
    gsub.stage([(b"init", _INIT_BIT), *last], script != "mymr", [(t, 0) for t in general])
    return gsub.end()


def _each(run: "list[_Glyph]", change: "Callable[[list[_Glyph], _Glyph | None], list[_Glyph]]") -> None:
    """Change every syllable; ``change`` is given it and the glyph before it, and keeps their number."""
    start = 0
    for i in range(1, len(run) + 1):
        if i == len(run) or run[i].syllable != run[start].syllable:
            run[start:i] = change(run[start:i], run[start - 1] if start else None)
            start = i


class _Script:
    presentation: tuple[bytes, ...] = _PRESENTATION
    features: tuple[tuple[bytes, int], ...] = ()

    def __init__(self, gsub: "Substitutions") -> None:
        self.gsub = gsub

    def placeholder(self, syllable: "list[_Glyph]", made: "_Glyph") -> "list[_Glyph]":
        return [made, *syllable]

    def prepare(self, s: "list[_Glyph]", before: "_Glyph | None") -> "list[_Glyph]":
        return s

    def finish(self, s: "list[_Glyph]", before: "_Glyph | None") -> "list[_Glyph]":
        return s


class _Khmer(_Script):
    features = ((b"pref", _PREF_BIT), (b"blwf", _BELOW_BIT), (b"abvf", _ABOVE_BIT), (b"pstf", _POST_BIT))

    def prepare(self, s: "list[_Glyph]", before: "_Glyph | None") -> "list[_Glyph]":
        """Signs on the left, and ro under the consonant, whose form is on the left, go first."""
        left: list[_Glyph] = []
        ro: list[_Glyph] = []
        rest: list[_Glyph] = []
        i = 0
        while i < len(s):
            g = s[i]
            g.mask = _BELOW_BIT | _ABOVE_BIT | _POST_BIT if i else 0
            if g.kind_of == STACKER and i + 1 < len(s) and s[i + 1].char == _KHMER_RO:
                g.mask = s[i + 1].mask = _PREF_BIT
                ro = s[i:i + 2] + ro
                i += 2
                continue
            (left if g.kind_of == SIGN and u.side(g.char) == _LEFT else rest).append(g)
            i += 1
        return left + ro + rest


class _Myanmar(_Script):
    features = ((b"rphf", 0), (b"pref", 0), (b"blwf", 0), (b"pstf", 0))

    def placeholder(self, syllable: "list[_Glyph]", made: "_Glyph") -> "list[_Glyph]":
        at = 3 if _is_kinzi([g.char for g in syllable], 0) else 0
        return [*syllable[:at], made, *syllable[at:]]

    def prepare(self, s: "list[_Glyph]", before: "_Glyph | None") -> "list[_Glyph]":
        """Signs on the left go first, then the medial ra, the base and the kinzi over it."""
        kinzi = 3 if _is_kinzi([g.char for g in s], 0) else 0
        left = [g for g in s if g.kind_of == SIGN and u.side(g.char) == _LEFT]
        ra = [g for g in s if g.char == 0x103C]
        rest = [g for g in s[kinzi + 1:] if not (g.kind_of == SIGN and u.side(g.char) == _LEFT) and g.char != 0x103C]
        ordered: list[_Glyph] = []
        for g in rest:  # an anusvara goes before the signs below that it follows
            at = len(ordered)
            if g.char in (0x1032, 0x1036):
                while at and ordered[at - 1].kind_of == SIGN and u.side(ordered[at - 1].char) == _BOTTOM:
                    at -= 1
            ordered.insert(at, g)
        base = [g for g in s[kinzi:kinzi + 1] if g not in left and g not in ra]
        return left[::-1] + ra + base + s[:kinzi] + ordered


class _Indic(_Script):
    def __init__(self, gsub: "Substitutions", script: Indic) -> None:
        super().__init__(gsub)
        self.script = script
        self.old = gsub.has_old_tag(script.tag)
        self.virama = -1  # its glyph
        self.features = ((b"nukt", 0), (b"akhn", 0), (b"rphf", _REPH_BIT), (b"rkrf", 0), (b"pref", _PREF_BIT),
                         (b"blwf", _BELOW_BIT), (b"abvf", _ABOVE_BIT), (b"half", _HALF_BIT), (b"pstf", _POST_BIT),
                         (b"vatu", 0), (b"cjct", 0))

    def placeholder(self, syllable: "list[_Glyph]", made: "_Glyph") -> "list[_Glyph]":
        at = 1 if syllable[0].kind_of == REPHA else 0
        return [*syllable[:at], made, *syllable[at:]]

    def _form(self, tag: bytes, virama: "_Glyph", letter: "_Glyph") -> bool:
        return self.gsub.makes(tag, [virama.glyph, letter.glyph]) or self.gsub.makes(tag, [letter.glyph, virama.glyph])

    def _consonant_place(self, virama: "_Glyph", letter: "_Glyph") -> int:
        if self._form(b"blwf", virama, letter) or self._form(b"vatu", virama, letter):
            return _BELOW
        if self._form(b"pstf", virama, letter) or self._form(b"pref", virama, letter):
            return _POST
        return _BASE

    def prepare(self, s: "list[_Glyph]", before: "_Glyph | None") -> "list[_Glyph]":
        script = self.script
        n = len(s)
        if not any(g.kind_of in (CONSONANT, VOWEL, PLACEHOLDER) for g in s):
            return s
        if script.tag == "knd2" and n >= 3 and s[0].char in script.ra and s[1].kind_of == VIRAMA \
                and s[2].kind_of == JOINER:  # the older way to ask for a ra that is not above
            s[1:3] = s[2], s[1]
        virama = next((g for g in s if g.kind_of == VIRAMA), None)
        if virama is not None:
            self.virama = virama.glyph
        for g in s:
            if g.kind_of == CONSONANT:
                g.place = self._consonant_place(virama, g) if virama is not None else _BASE
            elif g.kind_of in (VOWEL, PLACEHOLDER, AVAGRAHA):
                g.place = _BASE
            elif g.kind_of in (SIGN, KILLER):
                g.place = script.place(g.char, u.side(g.char))
            elif g.kind_of in (MODIFIER, CANTILLATION):
                g.place = _BEFORE_BELOW if g.char == 0x0B01 else _LAST
            else:
                g.place = 0
        # The base: the last consonant that has no form below or after another.
        first = 0
        reph = 0  # how many glyphs become the reph
        if s[0].kind_of == REPHA:
            first = reph = 1
        elif n >= 3 and s[0].char in script.ra and s[1].kind_of == VIRAMA:
            if script.explicit:
                if s[2].kind_of == JOINER and n > 3 and self.gsub.makes(b"rphf", [s[0].glyph, s[1].glyph]) \
                        | self.gsub.makes(b"rphf", [g.glyph for g in s[:3]]):
                    first = reph = 3
            elif s[2].kind_of not in (JOINER, NON_JOINER) and self.gsub.makes(b"rphf", [s[0].glyph, s[1].glyph]):
                first = reph = 2
        base = n
        below = False
        for i in range(n - 1, first - 1, -1):
            g = s[i]
            if g.kind_of in (CONSONANT, VOWEL, PLACEHOLDER, AVAGRAHA):
                base = i
                if g.place != _BELOW and (g.place != _POST or below):
                    break
                below = below or g.place == _BELOW
            elif g.kind_of == JOINER and i > first and s[i - 1].kind_of == VIRAMA:
                break  # it asks for the half form of what is before
        if base == n:  # nothing but the ra
            base = first = reph = 0
        for i in range(base):
            if s[i].kind_of in (CONSONANT, VOWEL, PLACEHOLDER):
                s[i].place = _HALF
        s[base].place = _BASE
        for g in s[:reph]:
            g.place = _REPH
        if self.old:  # in older fonts a virama comes after the letter that is below or after the base
            self._move_virama(s, base)
        self._attach(s, base, n)
        main = s[base]
        s = sorted(s, key=lambda g: g.place)
        lefts = [i for i, g in enumerate(s) if g.place == _BEFORE_HALF and g.kind_of == SIGN]
        if len(lefts) > 1:  # each goes before those it follows, with the marks that are its own
            block = s[lefts[0]:lefts[-1] + 1]
            end = lefts[-1] + 1
            while end < len(s) and s[end].place == _BEFORE_HALF:
                block.append(s[end])
                end += 1
            groups: list[list[_Glyph]] = []
            for g in block:
                if g.kind_of == SIGN:
                    groups.append([])
                groups[-1].append(g)
            s[lefts[0]:end] = [g for group in reversed(groups) for g in group]
        base = s.index(main)
        # What each feature is for.
        for i, g in enumerate(s):
            if g.place == _REPH:
                g.mask = _REPH_BIT
            elif i < base:
                g.mask = _HALF_BIT | (0 if script.after_only or self.old else _BELOW_BIT)
            elif i > base:
                g.mask = _BELOW_BIT | _ABOVE_BIT | _POST_BIT
            else:
                g.mask = 0
        if self.old and script.tag == "dev2":  # ra and a joiner make an eyelash, not a form below
            for i in range(base - 1):
                if s[i].char in script.ra and s[i + 1].kind_of == VIRAMA \
                        and (i + 2 == base or s[i + 2].kind_of != JOINER):
                    s[i].mask |= _BELOW_BIT
                    s[i + 1].mask |= _BELOW_BIT
        for i in range(base + 1, len(s) - 1):  # a ra that goes before the base
            if self.gsub.makes(b"pref", [s[i].glyph, s[i + 1].glyph]):
                s[i].mask |= _PREF_BIT
                s[i + 1].mask |= _PREF_BIT
                break
        for i, g in enumerate(s):
            if g.kind_of == NON_JOINER:  # no half form before it
                j = i - 1
                while j >= 0:
                    s[j].mask &= ~_HALF_BIT
                    if s[j].kind_of == CONSONANT:
                        break
                    j -= 1
        return s

    def _move_virama(self, s: "list[_Glyph]", base: int) -> None:
        for i in range(base + 1, len(s)):
            if s[i].kind_of != VIRAMA:
                continue
            last = len(s) - 1
            while last > i and s[last].kind_of != CONSONANT \
                    and not (s[last].kind_of == VIRAMA and self.script.tag == "knd2"):
                last -= 1
            if last > i and s[last].kind_of != VIRAMA:
                s[i:last + 1] = [*s[i + 1:last + 1], s[i]]
            break

    def _attach(self, s: "list[_Glyph]", base: int, n: int) -> None:
        """Marks have the place of what they are on, and a virama that of the letter it goes with."""
        last = _REPH
        for i, g in enumerate(s):
            if g.kind_of in (JOINER, NON_JOINER, NUKTA, VIRAMA, MEDIAL):
                g.place = last
                if g.kind_of == VIRAMA and last == _BEFORE_HALF:  # it is not the sign's
                    for j in range(i - 1, -1, -1):
                        if s[j].place != _BEFORE_HALF:
                            g.place = s[j].place
                            break
            elif g.place != _LAST:
                last = g.place
        at = base
        for i in range(base + 1, n):
            if s[i].kind_of == CONSONANT:
                for j in range(at + 1, i):
                    if s[j].place < _LAST:
                        s[j].place = s[i].place
                at = i
            elif s[i].kind_of in (SIGN, KILLER):
                at = i

    def finish(self, s: "list[_Glyph]", before: "_Glyph | None") -> "list[_Glyph]":
        script = self.script
        n = len(s)
        for g in s:
            if g.ligated and g.multiplied and g.glyph == self.virama:  # a ligature the font took apart again
                g.kind_of, g.ligated, g.multiplied = VIRAMA, False, False
        base = next((i for i, g in enumerate(s) if g.place >= _BASE), n)
        pref = next((i for i in range(base + 1, n) if s[i].mask & _PREF_BIT), 0)
        if pref and not (s[pref].ligated and not s[pref].multiplied):  # it was not made: that letter is the base
            base = pref
            while base < n and _is_virama(s[base]):
                base += 1
            if base < n:
                s[base].place = _BASE
        if script.tag == "mlm2":  # letters that did not take their form below
            i = base + 1
            while i < n:
                while i < n and s[i].kind_of in (JOINER, NON_JOINER):
                    i += 1
                if i == n or not _is_virama(s[i]):
                    break
                i += 1
                while i < n and s[i].kind_of in (JOINER, NON_JOINER):
                    i += 1
                if i < n and s[i].kind_of == CONSONANT and not s[i].ligated and s[i].place == _BELOW:
                    base = i
                    s[i].place = _BASE
                i += 1
        if 0 < base < n and s[base].place > _BASE:
            base -= 1
        if base == n and base and s[base - 1].kind_of == JOINER:
            base -= 1
        while 0 < base < n and (s[base].kind_of == NUKTA or _is_virama(s[base])):
            base -= 1

        # Signs on the left go right after the last virama that shows, or before the base.
        if n > 1 and base > 0:
            to = max(base - 2, 0) if base == n else base - 1
            if script.half_forms:
                while True:
                    while to > 0 and not (s[to].kind_of in (SIGN, KILLER) or _is_virama(s[to])):
                        to -= 1
                    if _is_virama(s[to]) and s[to].place != _BEFORE_HALF:
                        if to + 1 < n and s[to + 1].kind_of == JOINER and to > 0 \
                                and script.tag != "sinh":  # a half form that was asked for
                            to -= 1
                            continue
                        if to + 1 < n and s[to + 1].kind_of == NON_JOINER:
                            to += 1
                    else:
                        to = 0
                    break
            if to > 0 and s[to].place != _BEFORE_HALF:
                for i in range(to, 0, -1):
                    if s[i - 1].place == _BEFORE_HALF:
                        g = s.pop(i - 1)
                        s.insert(to, g)
                        if i - 1 < base <= to:
                            base -= 1
                        to -= 1

        if n > 1 and s[0].place == _REPH and (s[0].kind_of == REPHA) != (s[0].ligated and not s[0].multiplied):
            to = self._reph_target(s, base)
            s.insert(to, s.pop(0))
            if 0 < base <= to:
                base -= 1

        pref = next((i for i in range(base + 1, n) if s[i].mask & _PREF_BIT), 0)
        if pref and s[pref].ligated and not s[pref].multiplied:
            to = base
            if script.half_forms:
                while to > 0 and not (s[to - 1].kind_of in (SIGN, KILLER) or _is_virama(s[to - 1])):
                    to -= 1
            if to > 0 and _is_virama(s[to - 1]) and s[to].kind_of in (JOINER, NON_JOINER):
                to += 1
            s.insert(to, s.pop(pref))

        if s[0].place == _BEFORE_HALF and (before is None or not _is_letter(before)):
            s[0].mask |= _INIT_BIT  # a sign at the start of a word
        return s

    def _reph_target(self, s: "list[_Glyph]", base: int) -> int:
        reph, n = self.script.reph, len(s)

        def shown() -> int:
            """After the first virama that shows, before the base."""
            i = 1
            while i < base and not _is_virama(s[i]):
                i += 1
            if i < base:
                return i + 1 if i + 1 < base and s[i + 1].kind_of in (JOINER, NON_JOINER) else i
            return -1

        if reph != _AFTER_POST:
            to = shown()
            if to >= 0:
                return to
            if reph == _AFTER_MAIN:
                to = base
                while to + 1 < n and s[to + 1].place <= _AFTER_MAIN:
                    to += 1
                if to < n:
                    return to
            if reph == _AFTER_BELOW:
                to = base
                while to + 1 < n and s[to + 1].place not in (_POST, _AFTER_POST, _LAST):
                    to += 1
                if to < n:
                    return to
        to = shown()
        if to >= 0:
            return to
        to = n - 1
        while to > 0 and s[to].place == _LAST:
            to -= 1
        if _is_virama(s[to]):  # not after the virama of a sign
            for i in range(base + 1, to):
                if s[i].kind_of in (SIGN, KILLER):
                    return to - 1
        return to


def _is_virama(g: "_Glyph") -> bool:
    return g.kind_of == VIRAMA and not g.ligated


def _is_letter(g: "_Glyph") -> bool:
    return g.kind_of not in (OTHER, PLACEHOLDER) or u.bidi_class(g.char) == u.L or u.combining_class(g.char) != 0
