"""PDF417 barcodes (ISO/IEC 15438)."""

from __future__ import annotations

from .barcodes import Barcode

_MODULUS = 929  # there are as many codewords, and they are the numbers of a field
_TO_TEXT, _TO_BYTES, _TO_NUMBERS, _TO_ONE_BYTE, _TO_SIXES = 900, 901, 902, 913, 924
_PAD = 900
_ECI = 927  # an extended channel interpretation follows: 3 is ISO 8859-1, 26 is UTF-8
_START, _STOP = "81111113", "711311121"
_INF = 1 << 30


class PDF417(Barcode):
    """A PDF417 symbol of ``data``, text or bytes: rows of bars that stand on each
    other, as on boarding passes and identity cards.

    ``level`` is the error correction level, 0 to 8: about 2 to the power of
    ``level`` damaged codewords can be corrected. By default it is the one the
    standard recommends for the amount of data, or lower if that is what it
    takes to fit. ``columns`` is the number of codewords across, 1 to 30; by
    default the symbol is about twice as wide as tall. Text beyond ASCII is
    encoded as ISO 8859-1 if it can be, otherwise as UTF-8, and the symbol says
    which."""

    def __init__(self, data: str | bytes, *, level: int | None = None, columns: int | None = None) -> None:
        words: list[int] = []
        if isinstance(data, str):
            self.text = data
            try:
                raw = data.encode("latin-1")
                if any(c > 127 for c in raw):
                    words = [_ECI, 3]
            except UnicodeEncodeError:
                raw = data.encode("utf-8")
                words = [_ECI, 26]
        elif isinstance(data, (bytes, bytearray)):
            self.text = data.decode("latin-1")
            raw = bytes(data)
        else:
            raise TypeError("PDF417 data is text or bytes")
        if not raw:
            raise ValueError("a PDF417 symbol needs at least one character")
        if level is not None and (not isinstance(level, int) or isinstance(level, bool) or not 0 <= level <= 8):
            raise ValueError("the error correction level is 0 to 8")
        if columns is not None and (not isinstance(columns, int) or isinstance(columns, bool) or not 1 <= columns <= 30):
            raise ValueError("a PDF417 symbol has 1 to 30 columns")
        if len(raw) > 2710:  # digits, 44 in 15 codewords, are the most that fit
            raise ValueError("too much data for a PDF417 symbol")
        words += _shortest(raw)
        count = len(words) + 1
        least = 0 if level is None else level
        if level is None:
            level = 2 if count <= 40 else 3 if count <= 160 else 4 if count <= 320 else 5
        size = _layout(count + (2 << level), columns)
        while size is None and level > least:
            level -= 1
            size = _layout(count + (2 << level), columns)
        if size is None:
            raise ValueError("too much data for a PDF417 symbol" + (" with that number of columns" if columns else ""))
        self.level = level
        correction = 2 << level
        self.data_columns, self._row_count = size
        total = self.data_columns * self._row_count
        words.insert(0, total - correction)
        words += [_PAD] * (total - correction - len(words))
        self.codewords = words + _correction(words, correction)

    @property
    def columns(self) -> int:
        return 17 * self.data_columns + 69

    @property
    def rows(self) -> int:
        """The rows of codewords. Each should be drawn at least three modules tall."""
        return self._row_count

    def _default_height(self, width: float) -> float:
        return 3 * width * self.rows / self.columns

    def _runs(self) -> list[tuple[int, int, int]]:
        runs = []
        across, rows = self.data_columns, self.rows
        for row in range(rows):
            cluster = row % 3
            about = ((rows - 1) // 3, 3 * self.level + (rows - 1) % 3, across - 1)  # told at both ends of three rows
            words = [30 * (row // 3) + about[cluster], *self.codewords[row * across:(row + 1) * across],
                     30 * (row // 3) + about[cluster - 1]]
            widths = _START + "".join(_widths(cluster, word) for word in words) + _STOP
            column = 0
            for i, w in enumerate(map(int, widths)):
                if i % 2 == 0:
                    runs.append((row, column, w))
                column += w
        return runs


def _layout(count: int, columns: int | None) -> tuple[int, int] | None:
    """The columns and rows for ``count`` codewords (5.9), or None if there are too many."""
    best = None
    for across in range(1, 31) if columns is None else (columns,):
        rows = max(3, -(-count // across))
        if rows <= 90 and across * rows <= 928:
            off = abs(17 * across + 69 - 2 * 3 * rows)
            if best is None or off < best[0]:
                best = (off, across, rows)
    return best and best[1:]


# -- Encodation (5.4) ----------------------------------------------------------

# The characters of the submodes of text compaction, in the order of their values: capital letters,
# small letters, digits and signs, and punctuation (table 5). "\x80" stands for a value that is no character.
_CHARACTERS = (
    "ABCDEFGHIJKLMNOPQRSTUVWXYZ ", "abcdefghijklmnopqrstuvwxyz ", "0123456789&\r\t,:#-.$/+%*=^\x80 ",
    ";<>@[\\]_`~!\r\t,:\n-.$/\"|*()?{}'",
)
_ALPHA, _LOWER, _MIXED, _PUNCTUATION = range(4)
# The values that lead from one submode to another, for good.
_LATCHES = (
    ((), (27,), (28,), (28, 25)),
    ((28, 28), (), (28,), (28, 25)),
    ((28,), (27,), (), (25,)),
    ((29,), (29, 27), (29, 28), ()),
)
_SHIFT_PUNCTUATION = 29  # for one character, from the other three
_SHIFT_ALPHA = 27  # for one character, from small letters


def _spellings(code: int) -> list[list[tuple[int, tuple[int, ...]]]]:
    """How text compaction can write a character from each submode: the submode
    it leaves behind, and the values."""
    ways: list[list[tuple[int, tuple[int, ...]]]] = [[], [], [], []]
    if code > 127:
        return ways
    values = [characters.find(chr(code)) for characters in _CHARACTERS]
    for submode in range(4):
        for to in range(4):
            latch = _LATCHES[submode][to]
            if values[to] >= 0:
                ways[submode].append((to, latch + (values[to],)))
            elif to != _PUNCTUATION and values[_PUNCTUATION] >= 0:
                ways[submode].append((to, latch + (_SHIFT_PUNCTUATION, values[_PUNCTUATION])))
            elif to == _LOWER and values[_ALPHA] >= 0:
                ways[submode].append((to, latch + (_SHIFT_ALPHA, values[_ALPHA])))
    return ways


_TEXT, _BYTES, _NUMBERS, _ONE = range(4)  # what to go on with


def _shortest(raw: bytes) -> list[int]:
    """The codewords of the data, as few as the compaction modes allow."""
    n = len(raw)
    spell = {c: _spellings(c) for c in set(raw)}
    # The fewest codewords for raw[i:], backwards. text_cost[i][s][h] is for text compaction in submode s,
    # with half a codeword open if h is 1; text_step[i][s][h] is what to do there. byte_cost[i][p] is for
    # byte compaction after p bytes of a group of six, number_cost[i][p] for numeric compaction after p
    # digits of a group of 44; byte_next and number_next say whether to stay in it.
    text_cost = [[[0, 0] for _ in range(4)] for _ in range(n + 1)]
    text_step: list[list[list[tuple[int, int, tuple[int, ...]]]]] = []
    byte_cost = [[0] * 6 for _ in range(n + 1)]
    byte_next: list[list[int]] = []
    number_cost = [[0] * 44 for _ in range(n + 1)]
    number_next: list[list[int]] = []
    for i in range(n - 1, -1, -1):
        following = byte_cost[i + 1]
        as_bytes = [(1 if p < 5 else 0) + following[(p + 1) % 6] for p in range(6)]
        if 48 <= raw[i] <= 57:
            following = number_cost[i + 1]
            as_numbers = [(1 if p == 0 or p % 3 == 2 else 0) + following[(p + 1) % 44] for p in range(44)]
        else:
            as_numbers = [_INF] * 44
        to_bytes, to_numbers = 1 + as_bytes[0], 1 + as_numbers[0]
        steps = []
        for submode in range(4):
            pair = []
            for half in range(2):
                best, step = _INF, (_TEXT, _ALPHA, ())
                for to, values in spell[raw[i]][submode]:
                    count = half + len(values)
                    cost = (count + 1) // 2 - half + text_cost[i + 1][to][count % 2]
                    if cost < best:
                        best, step = cost, (_TEXT, to, values)  # type: ignore[assignment]
                # What closes an open codeword leads from punctuation to capital letters.
                after = _ALPHA if half and submode == _PUNCTUATION else submode
                if 2 + text_cost[i + 1][after][0] < best:
                    best, step = 2 + text_cost[i + 1][after][0], (_ONE, after, ())
                if to_bytes < best:
                    best, step = to_bytes, (_BYTES, _ALPHA, ())
                if to_numbers < best:
                    best, step = to_numbers, (_NUMBERS, _ALPHA, ())
                text_cost[i][submode][half] = best
                pair.append(step)
            steps.append(pair)
        text_step.append(steps)
        to_text = 1 + text_cost[i][_ALPHA][0]
        leave, where = (to_numbers, _NUMBERS) if to_numbers < to_text else (to_text, _TEXT)
        byte_cost[i] = [min(c, leave) for c in as_bytes]
        byte_next.append([_BYTES if c <= leave else where for c in as_bytes])
        leave, where = (to_bytes, _BYTES) if to_bytes < to_text else (to_text, _TEXT)
        number_cost[i] = [min(c, leave) for c in as_numbers]
        number_next.append([_NUMBERS if c <= leave else where for c in as_numbers])
    text_step.reverse()
    byte_next.reverse()
    number_next.reverse()

    words: list[int] = []
    i, mode, submode, pending = 0, _TEXT, _ALPHA, -1  # pending: the first half of an open codeword
    while i < n:
        if mode == _TEXT:
            what, submode, values = text_step[i][submode][1 if pending >= 0 else 0]
            if what != _TEXT and pending >= 0:
                values = (_SHIFT_PUNCTUATION,)
            for value in values:
                if pending < 0:
                    pending = value
                else:
                    words.append(30 * pending + value)
                    pending = -1
            if what == _ONE:
                words += [_TO_ONE_BYTE, raw[i]]
            elif what != _TEXT:
                mode = what
                continue
            i += 1
            continue
        start = i
        stay, group = (byte_next, 6) if mode == _BYTES else (number_next, 44)
        i += 1
        while i < n and stay[i][(i - start) % group] == mode:
            i += 1
        run = raw[start:i]
        if mode == _BYTES:
            words.append(_TO_SIXES if len(run) % 6 == 0 else _TO_BYTES)
            whole = len(run) // 6 * 6
            for k in range(0, whole, 6):
                words += _in_base_900(int.from_bytes(run[k:k + 6], "big"), 5)
            words += run[whole:]
        else:
            words.append(_TO_NUMBERS)
            for k in range(0, len(run), 44):
                part = run[k:k + 44]
                words += _in_base_900(int(b"1" + part), len(part) // 3 + 1)
        if i < n:
            mode = stay[i][(i - start) % group]
            if mode == _TEXT:
                words.append(_TO_TEXT)
                submode = _ALPHA
    if pending >= 0:
        words.append(30 * pending + _SHIFT_PUNCTUATION)
    return words


def _in_base_900(number: int, count: int) -> list[int]:
    digits = []
    for _ in range(count):
        number, digit = divmod(number, 900)
        digits.append(digit)
    return digits[::-1]


# -- Error correction (5.10) ---------------------------------------------------

def _correction(words: list[int], count: int) -> list[int]:
    """The ``count`` error correction codewords of ``words``."""
    generator = [1]
    root = 1
    for _ in range(count):  # times (x - 3^i); the highest power first
        root = root * 3 % _MODULUS
        generator = [(a - root * b) % _MODULUS for a, b in zip(generator + [0], [0] + generator)]
    rest = [0] * count
    for word in words:
        factor = (word + rest[0]) % _MODULUS
        rest = [(a - factor * b) % _MODULUS for a, b in zip(rest[1:] + [0], generator[1:])]
    return [-r % _MODULUS for r in rest]


# -- Bars (annex A) ------------------------------------------------------------

# The bars and spaces of each codeword, for each third row: 17 modules, of which the first is always dark
# and the last light. The 15 between them are three characters of five bits, "0" to "9" and "A" to "V".
_BARS = (
    (
     "QN0TBOULUQJGT9SUKVL30QHOL1GA10L0OA0GLN0QROTDULJGQPSTCVB30LHOB1GBN0LROQTUBJGLPSQSVBHOLOUBROLTUBPSLSVBTUUNTQBG"
     "T5SUIVKJ0Q9OT4UKHGQ8S910KGOQ8E90GKGC908KRGQDST6V9J0KPOQCU9HGKOSQCF9GOKOE9RGKTSQEV9POKSU9OSKSF9TSKUV9SU9SFKB0"
     "Q5OT2UK9GQ4ST2F8H0K8OQ4E8GGK8C8G88G48R0KDOQ6U8PGKCSQ6F8OOKCE8OC8O68TOKEU8SSKEF8SE8UUK5GQ2ST1F890K4OQ2E88GK4C"
     "Q27888K46884K438DGK6SQ3F8COK6E8CCK678C68C3K7F8E7850K2OQ1E84GK2CQ17848K26844K2384286O86C86682GQ0NK16K13821PBG"
     "SLSUAVIJ0P9OSKUIHGP8SSKF510IGO50GIRGPDSSMV5J0IPOPCU5HGIOS5GO5GC5RGITSPEV5POISU5OS5OE5TSIUV5SU5UVRB0TLOUQUR9G"
     "TKSUQFMH0R8OTKEMGGR8CTK7MG8R86IB0P5OSIUMR0I9GP4SSIFMPGRCSTMFDH04GGI8CP47DGGMOCDG84R0IDOP6UDR04PGICSP6FDPGMSS"
     "REFDOO4OCDOC4TOIEUDTO4SSIEFDSSMUFDSE4UUDUU4UFDUFR5GTISUPFM90R4OTIEM8GR4CTI7M88R46M84M82I5GP2SSHFMDGI4OP2ECP0"
     "48GR6EP27COG488I46CO8MC6I434824DGI6SP3FCTG4COI6ECSOMEEI67CSC4C64C34ESI7FCUS4EECUE4E7CU7CVFM50R2OTHEM4GR2CTH7"
     "M48R26M44R23M42M41450I2OP1ECD044GI2CP17CCGM6CR37CC8444I23CC4M63CC246OI3ECEO46CI37CECM77CE6463CE3CFECF7M2GR1C"
     "TGNM28R16M24R13M22M2142GI1CP0NC6G428I16C68M36I13C64422C6242143CC7CC76C73R0MR0JM11I0M414C34C32C31HB0OLOSAUH9G"
     "OKS2H0H8OOKE2GGH8C2G82G42R0HDOOMU2PGHCSOMF2OOHCE2OC2O62TOHEU2SSHEF2SE2UU2UFPLGSQSUDFJ90PKOSQEJ8GPKCSQ7J88PK6"
     "J84PK3H5GOISS9FJDGH4OOIE6P028GPMEOI76OGJCCH466O82846O42DGH6SOJF6TG2COPNF6SOJEEH676SC2C66S62ESH7F6US2EE6UE2E7"
     "2FF6VFRL0TQOUTERKGTQCUT7RK8TQ6RK4TQ3RK2J50PIOSPEND0J4GTRESP7NCGRMCTR7NC8J44PI3NC4RM3J41250H2OOHE6D024GH2COH7"
     "ET06CGJ6CPJ7ESGNECRN7H23ES86C4J63ES424126OH3E6EO26CH37EUO6ECJ77EUCNF72636E327E6FE277EVE6F7RIGTPCUSNRI8TP6RI4"
     "TP3RI2RI1J2GPHCSONN6GJ28TPNN68RJ6PH3N64J22N62J21N6122GH1COGN66G228H16EEG668J36H13EE8N76222EE466222166123CH1N"
     "67C236EFC676233EF667323NEFNRH8TOMRH4TOJRH2RH1J18PGMN38J14PGJN34RHJN32J11N31218H0M638214H0JE78634J1JE74N3J211"
     "E72631E7163ME7ME7JTOBRGHPGBJ0IJ0H20K61KE3K20H61HGLG190GKO18GGKCOA7188GK6184GK31DGGMSOBF1COGME1CCGM71C61C31ES"
     "GNF1EE1E71FFHL0OQOSDEHKGOQCHK8OQ6HK4OQ3HK2150GIOO9E3D014GOREO973CGHMCOR73C8144GI33C4HM314116OGJE3EO16CGJ73EC"
     "HN73E616317E3FE1773F7PQGSTCUENPQ8ST6PQ4ST3PQ2PQ1HIGOPCJMGHI8OP6JM8PR6OP3JM4HI2JM2HI1JM112GGHC36G128OPN7EG368"
     "HJ6GH37E8JN61227E436212136113CGHN37C1367FC3761337F637313N37N7FNTT8UUMTT4UUJTT2TT1PP8SSMRR8TTMSSJRR4TTJRR2PP1"
     "RR1HH8OOMJJ8HH4OOJNN8JJ4PPJNN4RRJHH1NN2JJ1NN1118GGM338114GGJ778334HHJFF8774JJJ111FF4NNJ331FF211M33M11J77M33J"
     "FFM77JFFJTSKUUBTSITSHPOKSSBRPKTSRRPIPOHRPHHGKOOBJHKHGINJKJHIHGHNJIJHHNJH10KGGB31KHGR73K31I10HF7K73I31HF7I73H"
     "F7H31RF7RTS9ROQROPJGQNHQNHP30Q71QF3QF3P0L00KGGAC0K80K40K20MO0MC0M60M30NE0N7GQGGQ8OD6GQ4OD3GQ2GQ10IGG9C1MGGRC"
     "G961M8GR61M4GR31M20I11M10JCG9N1NCGRN1N60J31N30JN1NNOT8OT4OT2OT1GP8HR8OTMOCJHR4OTJHR2GP1HR10H81J80H4G8J3N81J4"
     "0H23N41J20H13N21J10HM1JM0HJ3NM1JJ3NJSUKSUISUHOSKPTKSURPTIOSHPTHGOKOCBHPKOSRJRKHPIGOHJRIHPHJRH0GKG8B1HKGOR3JK"
     "1HI0GH7NK3JI1HH7NI3JH0GR1HR3JR7NRUVAUV9SUATUQSU9TUPOSAPSQOS9RTQPSPRTPGOAHOQGO9JPQHOPNRQ"),
    (
     "ULGVAST90UKOVAET8GUKCVA7T88UK6T84UK3T82TDGUMSVBFQP0TCOUMEQOGTCCUM7QO8TC6QO4TC3QO2QTGTESUNFLP0QSOTEELOGQSCTE7"
     "LO8QS6LO4QS3LO2LTGQUSTFFBP0LSOQUEBOGLSCQU7BO8LS6BO4LS3BTGLUSQVFBSOLUEBSCLU7BS6BUSLVFBUEBU7T50UIOV9ET4GUICV97"
     "T48UI6T44UI3T42T41QD0T6OUJEQCGT6CUJ7QC8T66QC4T63QC2QC1KT0QEOT7EKSGQECT77KS8QE6KS4QE3KS2KS19T0KUOQFE9SGKUCQF7"
     "9S8KU69S4KU39S29UOKVE9UCKV79U69U39VE9V7T2GUHCV8NT28UH6T24UH3T22T21Q6GT3CUHNQ68T36Q64T33Q62Q61KEGQ7CT3NKE8Q76"
     "KE4Q73KE2KE18UGKFCQ7N8U8KF68U4KF38U28U18VCKFN8V68V38VNT18UGMT14UGJT12T11Q38T1MQ34T1JQ32Q31K78Q3MK74Q3JK72K71"
     "8F8K7M8F4K7J8F28F18FM8FJT0KUGBT0IT0HQ1KT0RQ1IQ1HK3KQ1RK3IK3H87KK3R87I87HT0AT09Q0QQ0PK1QK1PSL0UAOV5ESKGUACV57"
     "SK8UA6SK4UA3SK2SK1PD0SMOUBEPCGSMCUB7PC8SM6PC4SM3PC2PC1IT0PEOSNEISGPECSN7IS8PE6IS4PE3IS2IS15T0IUOPFE5SGIUCPF7"
     "5S8IU65S4IU35S25UOIVE5UCIV75U65U35VE5V7UQGVDCDFOUQ8VD6D7SUQ4VD3D3UUQ2UQ1SIGU9CV4NTMGSI8VDNTM8UR6U93TM4SI2TM2"
     "SI1TM1P6GSJCU9NREGP68SJ6RE8TN6SJ3RE4P62RE2P61RE1IEGP7CSJNMUGIE8P76MU8RF6P73MU4IE2MU2IE1MU14UGIFCP7NDUG4U8IF6"
     "DU8MV6IF3DU44U2DU24U14VCIFNDVC4V6DV64V3DV34VNUP8VCMCNSUP4VCJCJUUP2CHVUP1SH8U8MTJ8SH4U8JTJ4UPJTJ2SH1TJ1P38SHM"
     "R78P34SHJR74TJJR72P31R71I78P3MMF8I74P3JMF4R7JMF2I71MF14F8I7MCV84F4I7JCV4MFJCV24F1CV14FMCVM4FJCVJUOKVCBCBUUOI"
     "C9VUOHSGKU8BTHKUORTHISGHTHHP1KSGRR3KP1IR3IP1HR3HI3KP1RM7KR3RM7II3HM7H47KI3RCFK47ICFI47HCFH47RCFRUOAC5VUO9SGA"
     "TGQSG9TGPP0QR1QP0PR1PI1QM3QI1PM3P43QC7Q43PC7PUO5SG5TGDP0DR0TI0TM1TSAGU5CV2NSA8U56SA4U53SA2SA1OMGSBCU5NOM8SB6"
     "OM4SB3OM2OM1HEGONCSBNHE8ON6HE4ON3HE2HE12UGHFCONN2U8HF62U4HF32U22U12VCHFN2V62V32VNUD8V6M6NSUD4V6J6JUUD26HVUD1"
     "S98U4MSR8S94U4JSR4UDJSR2S91SR1OJ8S9MPN8OJ4S9JPN4SRJPN2OJ1PN1H78OJMJF8H74OJJJF4PNJJF2H71JF12F8H7M6V82F4H7J6V4"
     "JFJ6V22F16V12FM6VM2FJ6VJVEKENONBUVEIEJSN9VVEHEHUEGVUCKV6B6BUUTKVERERU69VUTIUCHEPVUTHS8KU4BSPKS8ITRKUTRS8HTRI"
     "SPHTRHOHKS8RPJKOHIRNKPJIOHHRNIPJHRNHH3KOHRJ7KH3INFKJ7IH3HNFIJ7HNFH27KH3R6FK27IEVK6FI27HEVI6FHEVH27R6FRVEAEBS"
     "N5VVE9E9UE8VUCA65VUSQUC9EDVUSPS8ASOQS89TPQSOPTPPOGQPHQOGPRJQPHPRJPH1QJ3QH1PN7QJ3PN7P23Q67Q23PEFQ67PEFPVE5E5U"
     "E4VUC5USDS85SODTOTOGDPGTRHTH0TJ1TN3T21T63TE7TE2VS58U2MS54U2JS52S51OB8S5MOB4S5JOB2OB1GN8OBMGN4OBJGN2GN11F8GNM"
     "1F4GNJ1F21F11FM1FJU6KV3B3BUU6I39VU6HS4KU2BSDKS4ISDIS4HSDHO9KS4RORKO9IORIO9HORHGJKO9RHNKGJIHNIGJHHNH17KGJR3FK"
     "17I3FI17H3FH17R3FRV7A7BSJLVV7979U78VU6A35VUEQU697DVUEPS4ASCQS49STQSCPSTPO8QOPQO8PPRQOPPPRPGHQHJQGHPJNQHJPJNP"
     "13Q37Q13P7FQ37P7FPFBONLUF9SNKVF8UF8FV7575UVFDFDU74VFCVU65UEDUUTS45SCDSSTTTTO8DOOTPPTRRTGGTHHTJJTNNT11T33T77T"
     "F5SNIVF4UF4F72VF6VF2UF2FF1FS2KS2IS2HO5KS2RO5IO5HGBKO5RGBIGBH0NKGBR0NI0NH0NRU3A1LVU39S2AS6QS29S6PO4QODQO4PODP"
     "G9QGRQG9PGRP0JQ1NQ0JP1NPV3L3LU3KVU35U7DS25S6DSETO4DOCTOTTG8TGPTHRT0HT1JT3NT7LSJQV7KU7KF3IV7MVFLONQUFKSNQFFKE"
     "FK77IUFMU7IFFMFFISNPFFIEFI77HFFJFFHEFH7FGNO2QO2PG5QG5P0BQ0BPS3DO2DO6TG4TGDT09T0RT1QV3QU3QF7QSJTF7QE7Q73PF7RF"
     "FQONTEFQCNT7FQ6FQ37PEFRE7P7FR7FPCNSNFP6FP37ONFPNFOMFOJ1TF3TE3T77TCJUN7T67T33SN7TN7SM7SJ"),
    (
     "LFGQNSAF0L7OQJUA7GL3SQHVA3OL1UA1SVB8BFGLNSVB4B7OLJUVB2B3SLHVVB1B1UUN8VBMBNSUN4VBJBJUUN2BHVUN1TF8UNMTF4UNJTF2"
     "TF1QV8TFMQV4TFJQV2QV1LV8QVMLV4QVJLV29F0KNOQBU97GKJSQ9V93OKHU91SKGV90UV9K9NOKRUV9I9JSKPVV9H9HU9GVUJKV9R9RUUJI"
     "9PVUJHT7KUJRT7IT7HQFKT7RQFIQFHKVKQFRKVIKVH8NGKBSQ5V8JOK9U8HSK8V8GU8GFV8Q8RSKDVV8P8PU8OVUHQ8TVUHPT3QT3PQ7QQ7P"
     "KFQKFP8BOK5U89SK4V88U88FV8D8DU8CVUGTT1TQ3T85SK2V84U84F86V82U82F5F0INOPBU57GIJSP9V53OIHU51SIGV50UV5K5NOIRUV5I"
     "5JSIPVV5H5HU5GVUBKV5R5RUUBI5PVUBHSNKUBRSNISNHPFKSNRPFIPFHIVKPFRIVIIVHMNGRBSTLVD70MJOR9UD3GMHSR8VD1OMGUD0SMGF"
     "D0E4NGIBSP5VDNG4JOI9UDJOMPUI8VDHS4GUDGU4GFDGFV4Q4RSIDVVDQV4PDRS4PUVDPDPU4OVDOVU9Q4TVURQU9PDTVURPSJQTNQSJPTNP"
     "P7QRFQP7PRFPIFQIFPCN0MBOR5UCJGM9SR4VCHOM8UCGSM8FCGECG74BOI5UCRO49SI4VCPSMCVCOU48FCOFV4D4DUVCTCTU4CVCSVU8TUPT"
     "SHTTJTP3TR7TI7TCBGM5SR2VC9OM4UC8SM4FC8EC8745SI2VCDS44UCCU44FCCF46VCEVC5OM2UC4SM2FC4EC4742UC6U42FC6FC2SM1FC2E"
     "C2741FC3FC1EC172NGHBSOLV2JOH9U2HSH8V2GU2GFV2Q2RSHDVV2P2PU2OVU5Q2TVU5PSBQSBPONQONPHFQHFP6N0JBOPLU6JGJ9SPKV6HO"
     "J8U6GSJ8F6GE6G72BOH5U6RO29SH4V6PSJCV6OU28F6OFV2D2DUV6T6TU2CV6SVU4TUDTS9TSRTOJTPNTH7TNBGRLSTQVEJ0N9ORKUEHGN8S"
     "RKFEGON8EEGCN87EG66BGJ5SPIVERG69OJ4UEPONCUJ4FEOS68EEOE687EO725SH2V6DS24UETS6CU24FESU6CFESF26V6EVEUVEB0N5ORIU"
     "E9GN4SRIFE8ON4EE8CN47E86E8365OJ2UEDO64SJ2FECSN6FECE647EC722U66U22FEEU66FEEFE5GN2SRHFE4ON2EE4CN27E46E4362SJ1F"
     "E6S62EE6E627E6721F63FE7FE2ON1EE2CN17E26E2361EE3E617E37E1CN0NE16E1360NE1NE0ME0J1BOGLU19SGKV18U18F1DU1CVU2TS5T"
     "OBTGNT3BGHLSOQV39OHKU38SHKF38E38715SGIV3DS14U3CU14F3CF16V3EV7B0JLOPQU79GJKSPQF78OJKE78CJK778678335OHIU7DO34S"
     "HIF7CS34E7CE3477C712U36U12F7EU36F7EFNLGRQSTTFF90NKORQEF8GNKCRQ7F88NK6F84NK3F8275GJISPPFFDG74OJIEFCONMEJI7FCC"
     "746FC6743FC332SHHF76S32EFES76E327FEE767FE711F33F77FFFFF50NIORPEF4GNICRP7F48NI6F44NI3F42F4172OJHEF6O72CJH7F6C"
     "NJ7F66723F6331E73E317F7E737F77F2GNHCRONF28NH6F24NH3F22F2171CJGNF3C716F36713F3330N71NF3NF18NGMF14NGJF12F1170M"
     "F1M70JF1JF0KNGBF0IF0H70BF0R0LSGAV0KU0KF0MV1LOGQU1KSGQF1KE1K70IU1MU0IF1MF3LGHQSOTF3KOHQE3KCHQ73K63K31ISGPF3MS"
     "1IE3ME1I73M70HF1JF3NF7L0JQOPTE7KGJQCPT77K8JQ67K4JQ37K27K13IOHPE7MO3ICHP77MCJR77M63I37M31HE3JE1H77NE3J77N7NQG"
     "RTCTUNNQ8RT6NQ4RT3NQ2NQ17IGJPCPSNFMG7I8JP6FM8NR6JP3FM47I2FM27I1FM13HCHON7JC3H6FNC7J63H3FN67J3FN31GN3HN7JNFNN"
     "NP8RSMNP4RSJNP2NP17H8JOMFJ87H4JOJFJ4NPJFJ27H1FJ13GM7HM3GJFJM7HJFJJNOKRSBNOINOH7GKJOBFHK7GIFHI7GHFHH3GB7GRFHR"
     "NOANO97GAFGQ7G9FGP0AU0AF0QSGDF0QE0Q709F0RF1QOGTE1QCGT71Q61Q30PE1RE0P71R73QGHTCOUN3Q8HT63Q4HT33Q23Q11PCGSN3RC"
     "HTN3R61P33R30ON1PN3RNJT8PUMJT4PUJJT2JT13P8HSM7R8JTMHSJ7R43P27R23P17R11OM3PM1OJ7RM3PJ7RJRUKTVBRUIRUHJSKPUBNTK"
     "JSINTIJSHNTH3OKHSB7PK3OIFRK7PI3OHFRI7PHFRH1OB3OR7PRFRRRUARU9JSANSQJS9NSP3OA7OQ3O9FPQ7OPFPPRU5JS5NSD3O57ODFOT"
     "0DE0D70TCGEN0T60T30CN0TN1T8GUM1T4GUJ1T21T10SM1TM0SJ1TJHUKOVBHUIHUH1SKGUB3TKHUR3TI1SH3TH0SB1SR3TRPVAPV9HUAJUQ"
     "HU9JUP1SA3SQ1S97TQ3SP7TPPV5HU5JUD1S53SD7ST0EM0EJ0UKGFB0UI0UH0EB0URGVAGV90UA1UQ0U91UPOVL"),
)


def _widths(cluster: int, word: int) -> str:
    """The widths of the four bars and four spaces of a codeword, from a bar."""
    bits = 1 << 16 | int(_BARS[cluster][3 * word:3 * word + 3], 32) << 1
    widths = []
    count = 1
    for i in range(15, -1, -1):
        if bits >> i & 1 == bits >> i + 1 & 1:
            count += 1
        else:
            widths.append(count)
            count = 1
    return "".join(map(str, [*widths, count]))
