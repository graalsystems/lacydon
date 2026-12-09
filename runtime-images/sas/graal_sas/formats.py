# SPDX-License-Identifier: Apache-2.0
"""Formats (écriture) et informats (lecture) de la liste publiée, et les formats utilisateur de
PROC FORMAT. Une spécification inconnue lève Unsupported : jamais de repli silencieux sur BEST."""

import datetime as _dt
import math
import re
from dataclasses import dataclass

from . import values as V
from .errors import SasError, Unsupported

FMT_RE = re.compile(r"^(\$?[A-Za-z_][A-Za-z0-9_]*?|\$)?(\d*)\.(\d*)$")


@dataclass(frozen=True)
class FormatSpec:
    name: str          # en majuscules, avec le $ éventuel ; "" pour w.d
    w: int | None
    d: int | None

    @property
    def is_char(self):
        return self.name.startswith("$")

    def text(self):
        return f"{self.name}{self.w or ''}.{self.d if self.d is not None else ''}"


def parse_spec(text):
    if isinstance(text, FormatSpec):
        return text
    t = text.strip()
    if not t.endswith(".") and "." not in t:
        t = t + "."
    m = FMT_RE.match(t)
    if not m:
        raise SasError(f"Format ou informat invalide : {text}")
    name = (m.group(1) or "").upper()
    w = int(m.group(2)) if m.group(2) else None
    d = int(m.group(3)) if m.group(3) else None
    return FormatSpec(name, w, d)


# --- registre des formats utilisateur (PROC FORMAT) ----------------------------------------------

class UserFormat:
    """VALUE nom ... : des plages (bornes, inclusions) ou des valeurs, et OTHER."""

    def __init__(self, name, ranges, other=None, default_w=None, is_informat=False):
        self.name = name.upper()
        self.ranges = ranges  # [(low, high, low_excl, high_excl, label)] ; low/high peuvent valoir "LOW"/"HIGH"
        self.other = other
        self.is_char = self.name.startswith("$")
        labels = [r[4] for r in ranges] + ([other] if other is not None else [])
        self.default_w = default_w or max([(format_width(x[1]) if isinstance(x, tuple) else len(str(x)))
                                           for x in labels] + [1])
        self.is_informat = is_informat

    def lookup(self, v):
        for low, high, lex, hex_, label in self.ranges:
            if self._in(v, low, high, lex, hex_):
                return label
        return self.other

    def _in(self, v, low, high, lex, hex_):
        if self.is_char:
            s = (v or "").rstrip()
            if low == "OTHER":
                return False
            lo_ok = low == "LOW" or (s > low if lex else s >= low)
            hi_ok = high == "HIGH" or (s < high if hex_ else s <= high)
            return lo_ok and hi_ok
        if V.num_missing(v):
            # LOW n'inclut pas le manquant (comme SAS) ; seule une plage « . » le prend.
            return (isinstance(low, float) and math.isnan(low))
        lo_ok = low == "LOW" or (not (isinstance(low, float) and math.isnan(low)) and (v > low if lex else v >= low))
        hi_ok = high == "HIGH" or (not (isinstance(high, float) and math.isnan(high)) and (v < high if hex_ else v <= high))
        return lo_ok and hi_ok


class FormatCatalog:
    def __init__(self):
        self.formats = {}
        self.informats = {}

    def add(self, fmt):
        (self.informats if fmt.is_informat else self.formats)[fmt.name] = fmt

    def get(self, name):
        return self.formats.get(name.upper())

    def get_informat(self, name):
        return self.informats.get(name.upper())


CATALOG = FormatCatalog()
OPTIONS = {"missing": ".", "yearcutoff": 1940}


# --- nombres ---------------------------------------------------------------------------------------

def best(x, w=12):
    """BESTw. : la meilleure représentation en au plus w caractères, sans blancs."""
    if V.num_missing(x):
        return OPTIONS["missing"]
    w = w or 12
    x = float(x)
    if x == 0:
        return "0"
    ax = abs(x)
    sign = 1 if x < 0 else 0
    if x.is_integer() and ax < 1e16:
        s = str(int(x))
        if len(s) <= w:
            return s
    elif ax >= 1:
        intlen = len(str(int(ax))) + sign
        if intlen <= w:
            dec = w - intlen - 1
            s = f"{x:.{max(dec, 0)}f}"
            if "." in s:
                s = s.rstrip("0").rstrip(".")
            if len(s) <= w:
                return s
    else:
        dec = w - 2 - sign
        if dec > 0:
            s = f"{x:.{dec}f}".rstrip("0").rstrip(".")
            if s not in ("0", "-0", "") and float(s) != 0 and abs(float(s) - x) <= ax * 0.05:
                return s
    # notation scientifique
    for dec in range(max(w - 6, 0), -1, -1):
        s = f"{x:.{dec}E}"
        mant, exp = s.split("E")
        if "." in mant:
            mant = mant.rstrip("0").rstrip(".")
        e = int(exp)
        s = f"{mant}E{'-' if e < 0 else ''}{abs(e)}"
        if len(s) <= w:
            return s
    return "*" * w


def _round_half_away(x, d):
    q = 10 ** d
    v = abs(x) * q
    r = math.floor(v + 0.5 + 1e-9 * max(1.0, v) * 1e-6)
    return math.copysign(r / q, x)


def fixed(x, w, d):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 1)
    d = d or 0
    s = f"{_round_half_away(x, d):.{d}f}"
    if s.startswith("-") and float(s) == 0:
        s = s[1:]
    if w and len(s) > w:
        b = best(x, w)
        return b.rjust(w)
    return s.rjust(w) if w else s


def _group(int_part, sep):
    s = int_part
    out = []
    while len(s) > 3:
        out.insert(0, s[-3:])
        s = s[:-3]
    out.insert(0, s)
    return sep.join(out)


def comma(x, w, d, thousands=",", decimal=".", prefix="", suffix=""):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 1)
    d = d or 0
    neg = x < 0
    s = f"{_round_half_away(abs(x), d):.{d}f}"
    ip, _, fp = s.partition(".")
    body = _group(ip, thousands) + (decimal + fp if d else "")
    body = prefix + body + suffix
    if neg:
        body = "-" + body
    if w and len(body) > w:
        return fixed(x, w, d)
    return body.rjust(w) if w else body


def percent(x, w, d):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 1)
    d = d or 0
    v = _round_half_away(abs(x) * 100, d)
    s = f"{v:.{d}f}%"
    if x < 0:
        s = f"({s[:-1]}%)"
    return s.rjust(w) if w else s


def zfmt(x, w, d):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 1)
    d = d or 0
    s = f"{_round_half_away(abs(x), d):.{d}f}"
    width = (w or len(s)) - (1 if x < 0 else 0)
    s = s.zfill(width)
    return ("-" + s) if x < 0 else s


def efmt(x, w, d):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 1)
    w = w or 12
    dec = d if d is not None else max(w - 7, 0)
    s = f"{x:.{dec}E}"
    mant, exp = s.split("E")
    s = f"{mant}E{exp[0]}{exp[1:].zfill(3)}"
    return s.rjust(w)


# --- dates -------------------------------------------------------------------------------------------

def _date(x):
    return V.date_from_sas(x)


def date_fmt(x, w):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 9)
    d = _date(x)
    w = w or 7
    mon = V.MONTHS[d.month - 1]
    if w >= 11:
        s = f"{d.day:02d}-{mon}-{d.year:04d}"
    elif w >= 9:
        s = f"{d.day:02d}{mon}{d.year:04d}"
    elif w >= 7:
        s = f"{d.day:02d}{mon}{d.year % 100:02d}"
    else:
        s = f"{d.day:02d}{mon}"
    return s.rjust(w)


def _dmy(x, w, order, sep, default_w):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or default_w)
    d = _date(x)
    w = w or default_w
    long_year = w >= (8 if sep == "" else 10)
    y = f"{d.year:04d}" if long_year else f"{d.year % 100:02d}"
    parts = {"d": f"{d.day:02d}", "m": f"{d.month:02d}", "y": y}
    s = sep.join(parts[c] for c in order)
    return s.rjust(w)


_SEPS = {"B": " ", "C": ":", "D": "-", "N": "", "P": ".", "S": "/"}


def monyy(x, w):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 5)
    d = _date(x)
    w = w or 5
    s = V.MONTHS[d.month - 1] + (f"{d.year:04d}" if w >= 7 else f"{d.year % 100:02d}")
    return s.rjust(w)


def datetime_fmt(x, w, d):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 16)
    w = w or 16
    dt = V.datetime_from_sas(x)
    mon = V.MONTHS[dt.month - 1]
    year = f"{dt.year:04d}" if w >= 18 else f"{dt.year % 100:02d}"
    s = f"{dt.day:02d}{mon}{year}:{dt.hour:02d}:{dt.minute:02d}:{dt.second:02d}"
    if d:
        frac = (x - math.floor(x))
        s += f"{frac:.{d}f}"[1:]
    return s.rjust(w)


def time_fmt(x, w, d, hhmm=False):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 8)
    w = w or (5 if hhmm else 8)
    neg = x < 0
    t = abs(x)
    h = int(t // 3600)
    m = int((t % 3600) // 60)
    s = t % 60
    if hhmm:
        m = int(round((t % 3600) / 60.0))
        if m == 60:
            h, m = h + 1, 0
        out = f"{h}:{m:02d}"
    else:
        sec = f"{s:0{3 + d}.{d}f}" if d else f"{int(s):02d}"
        out = f"{h}:{m:02d}:{sec}"
    if neg:
        out = "-" + out
    return out.rjust(w)


def iso_date(x, w):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 10)
    d = _date(x)
    return d.isoformat().rjust(w or 10)


def iso_datetime(x, w):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 19)
    dt = V.datetime_from_sas(x)
    return dt.strftime("%Y-%m-%dT%H:%M:%S").rjust(w or 19)


def worddate(x, w):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 18)
    d = _date(x)
    return f"{V.MONTH_NAMES[d.month - 1]} {d.day}, {d.year}".rjust(w or 18)


def weekdate(x, w):
    if V.num_missing(x):
        return OPTIONS["missing"].rjust(w or 29)
    d = _date(x)
    dn = V.DAY_NAMES[(d.weekday() + 1) % 7]
    return f"{dn}, {V.MONTH_NAMES[d.month - 1]} {d.day}, {d.year}".rjust(w or 29)


def _sas_weekday(d):
    return (d.weekday() + 1) % 7 + 1  # 1 = dimanche


NUM_FORMATS = {
    "": lambda x, w, d: fixed(x, w, d),
    "F": lambda x, w, d: fixed(x, w, d),
    "BEST": lambda x, w, d: best(x, w or 12).rjust(w or 12),
    "BESTD": lambda x, w, d: best(x, w or 12).rjust(w or 12),
    "COMMA": lambda x, w, d: comma(x, w or 6, d),
    "COMMAX": lambda x, w, d: comma(x, w or 6, d, ".", ","),
    "NUMX": lambda x, w, d: (fixed(x, w, d).replace(".", ",")),
    "DOLLAR": lambda x, w, d: comma(x, w or 6, d, prefix="$"),
    "EURO": lambda x, w, d: comma(x, w or 6, d, prefix="E"),
    "EUROX": lambda x, w, d: comma(x, w or 6, d, ".", ",", prefix="E"),
    "PERCENT": lambda x, w, d: percent(x, w or 6, d),
    "Z": lambda x, w, d: zfmt(x, w or 1, d),
    "E": lambda x, w, d: efmt(x, w, d),
    "DATE": lambda x, w, d: date_fmt(x, w or 7),
    "DDMMYY": lambda x, w, d: _dmy(x, w, "dmy", "/", 8),
    "MMDDYY": lambda x, w, d: _dmy(x, w, "mdy", "/", 8),
    "YYMMDD": lambda x, w, d: _dmy(x, w, "ymd", "-", 8),
    "MONYY": lambda x, w, d: monyy(x, w),
    "MONNAME": lambda x, w, d: ("" if V.num_missing(x) else V.MONTH_NAMES[_date(x).month - 1][: (w or 9)]).rjust(w or 9),
    "DOWNAME": lambda x, w, d: ("" if V.num_missing(x) else V.DAY_NAMES[_sas_weekday(_date(x)) - 1][: (w or 9)]).rjust(w or 9),
    "WEEKDAY": lambda x, w, d: (OPTIONS["missing"] if V.num_missing(x) else str(_sas_weekday(_date(x)))).rjust(w or 1),
    "YEAR": lambda x, w, d: (OPTIONS["missing"] if V.num_missing(x) else (f"{_date(x).year:04d}" if (w or 4) >= 4 else f"{_date(x).year % 100:02d}")).rjust(w or 4),
    "MONTH": lambda x, w, d: (OPTIONS["missing"] if V.num_missing(x) else str(_date(x).month)).rjust(w or 2),
    "DAY": lambda x, w, d: (OPTIONS["missing"] if V.num_missing(x) else str(_date(x).day)).rjust(w or 2),
    "QTR": lambda x, w, d: (OPTIONS["missing"] if V.num_missing(x) else str((_date(x).month - 1) // 3 + 1)).rjust(w or 1),
    "YYQ": lambda x, w, d: (OPTIONS["missing"] if V.num_missing(x) else f"{_date(x).year}Q{(_date(x).month - 1) // 3 + 1}").rjust(w or 6),
    "YYMM": lambda x, w, d: (OPTIONS["missing"] if V.num_missing(x) else f"{_date(x).year}M{_date(x).month:02d}").rjust(w or 7),
    "WORDDATE": lambda x, w, d: worddate(x, w),
    "WEEKDATE": lambda x, w, d: weekdate(x, w),
    "DATETIME": lambda x, w, d: datetime_fmt(x, w, d),
    "TIME": lambda x, w, d: time_fmt(x, w, d or 0),
    "HHMM": lambda x, w, d: time_fmt(x, w, 0, hhmm=True),
    "TOD": lambda x, w, d: time_fmt(x % 86400 if not V.num_missing(x) else x, w, d or 0),
    "E8601DA": lambda x, w, d: iso_date(x, w),
    "IS8601DA": lambda x, w, d: iso_date(x, w),
    "YYMMDDD": lambda x, w, d: _dmy(x, w or 10, "ymd", "-", 10),
    "E8601DT": lambda x, w, d: iso_datetime(x, w),
    "IS8601DT": lambda x, w, d: iso_datetime(x, w),
}
for _base, _order in (("DDMMYY", "dmy"), ("MMDDYY", "mdy"), ("YYMMDD", "ymd")):
    for _k, _sep in _SEPS.items():
        NUM_FORMATS[_base + _k] = (lambda o, s: lambda x, w, d: _dmy(x, w, o, s, 10 if s else 8))(_order, _sep)

DATE_FORMATS = {"DATE", "DDMMYY", "MMDDYY", "YYMMDD", "MONYY", "MONNAME", "DOWNAME", "WEEKDAY", "YEAR",
                "MONTH", "DAY", "QTR", "YYQ", "YYMM", "WORDDATE", "WEEKDATE", "E8601DA", "IS8601DA",
                "YYMMDDD"} | {b + k for b in ("DDMMYY", "MMDDYY", "YYMMDD") for k in _SEPS}
DATETIME_FORMATS = {"DATETIME", "E8601DT", "IS8601DT"}
TIME_FORMATS = {"TIME", "HHMM", "TOD"}
DEFAULT_W = {"DATE": 7, "DATETIME": 16, "TIME": 8, "BEST": 12, "": 8, "F": 8, "COMMA": 6, "DOLLAR": 6,
             "PERCENT": 6, "DDMMYY": 8, "MMDDYY": 8, "YYMMDD": 8, "MONYY": 5, "YEAR": 4, "E8601DA": 10,
             "IS8601DA": 10, "E8601DT": 19, "IS8601DT": 19, "WORDDATE": 18, "WEEKDATE": 29, "HHMM": 5}


def known_format(spec):
    spec = parse_spec(spec)
    if CATALOG.get(spec.name):
        return True
    if spec.is_char:
        return spec.name in ("$", "$CHAR", "$UPCASE", "$QUOTE", "$F")
    return spec.name in NUM_FORMATS


def check_format(spec, line=None):
    spec = parse_spec(spec)
    if not known_format(spec):
        raise Unsupported(f"Le format {spec.text()}", line)
    return spec


def format_value(v, spec, align=True):
    """La valeur écrite par un format. ``align=False`` : sans les blancs d'alignement (PUT en liste)."""
    spec = parse_spec(spec) if not isinstance(spec, FormatSpec) else spec
    uf = CATALOG.get(spec.name)
    if uf is not None:
        label = uf.lookup(v)
        w = spec.w or uf.default_w
        if label is None:
            if uf.is_char:
                s = (v if isinstance(v, str) else V.to_char(v).strip())[:w]
                return s if not align else s.ljust(w)
            s = (best(v, w) if not isinstance(v, str) else v)[:w]
            return s if not align else s.rjust(w)
        if isinstance(label, tuple) and label[0] == "FMT":
            inner = parse_spec(label[1])
            s = format_value(v, inner, align=False)
            w = spec.w or format_width(inner)
            return s[:w] if not align else s[:w].ljust(w)
        s = str(label)[:w]
        # un libellé de format VALUE est cadré à gauche, numérique ou caractère
        return s if not align else s.ljust(w)
    if spec.is_char:
        s = v if isinstance(v, str) else V.to_char(v).strip()
        if spec.name == "$UPCASE":
            s = s.upper()
        if spec.name == "$QUOTE":
            s = '"' + s.replace('"', '""') + '"'
        if spec.w:
            s = s[: spec.w]
            return s.ljust(spec.w) if align else s.rstrip()
        return s
    if isinstance(v, str):
        v = V.to_num(v)
    fn = NUM_FORMATS.get(spec.name)
    if fn is None:
        raise Unsupported(f"Le format {spec.text()}")
    s = fn(v, spec.w, spec.d)
    return s if align else s.strip()


def default_display(v, fmt=None, width=None):
    if fmt:
        return format_value(v, fmt, align=False)
    if isinstance(v, str):
        return v
    return best(v, width or 12)


def format_width(spec):
    spec = parse_spec(spec)
    if spec.w:
        return spec.w
    uf = CATALOG.get(spec.name)
    if uf:
        return uf.default_w
    return DEFAULT_W.get(spec.name, 8 if not spec.is_char else 8)


# --- informats --------------------------------------------------------------------------------------

_MON = {m: i + 1 for i, m in enumerate(V.MONTHS)}


def _parse_date_text(s, order):
    s = s.strip()
    digits = re.sub(r"[^0-9]", "", s)
    m = re.match(r"^(\d{1,4})[-/. :]?(\d{1,2})[-/. :]?(\d{1,4})$", s)
    if not m and len(digits) in (6, 8) and digits == s:
        if order == "ymd":
            parts = (digits[:-4], digits[-4:-2], digits[-2:])
        else:
            parts = (digits[:2], digits[2:4], digits[4:])
    elif m:
        parts = m.groups()
    else:
        return V.MISSING
    vals = dict(zip(order, parts))
    try:
        y = V.year_cutoff(int(vals["y"]), OPTIONS["yearcutoff"]) if len(vals["y"]) <= 2 else int(vals["y"])
        return V.sas_from_date(_dt.date(y, int(vals["m"]), int(vals["d"])))
    except (ValueError, KeyError):
        return V.MISSING


def _parse_date9(s):
    s = s.strip().upper()
    m = re.match(r"^(\d{1,2})[- /]?([A-Z]{3})[- /]?(\d{2,4})$", s)
    if not m:
        return V.MISSING
    day, mon, yr = m.groups()
    if mon not in _MON:
        return V.MISSING
    y = V.year_cutoff(int(yr), OPTIONS["yearcutoff"]) if len(yr) == 2 else int(yr)
    try:
        return V.sas_from_date(_dt.date(y, _MON[mon], int(day)))
    except ValueError:
        return V.MISSING


def _parse_time(s):
    s = s.strip()
    m = re.match(r"^(\d{1,2}):(\d{1,2})(?::(\d{1,2}(?:\.\d*)?))?\s*(AM|PM)?$", s, re.I)
    if not m:
        return V.MISSING
    h, mi, sec, ampm = m.groups()
    h = int(h)
    if ampm:
        if ampm.upper() == "PM" and h < 12:
            h += 12
        if ampm.upper() == "AM" and h == 12:
            h = 0
    return h * 3600.0 + int(mi) * 60 + (float(sec) if sec else 0.0)


def _parse_datetime(s):
    s = s.strip().upper()
    m = re.match(r"^(\d{1,2}[A-Z]{3}\d{2,4})[: T](\d{1,2}:\d{2}(?::\d{2}(?:\.\d*)?)?)$", s)
    if m:
        d = _parse_date9(m.group(1))
        t = _parse_time(m.group(2))
        if V.num_missing(d) or V.num_missing(t):
            return V.MISSING
        return d * 86400.0 + t
    m = re.match(r"^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2}(?::\d{2}(?:\.\d*)?)?)", s)
    if m:
        d = _parse_date_text(m.group(1), "ymd")
        t = _parse_time(m.group(2))
        if V.num_missing(d) or V.num_missing(t):
            return V.MISSING
        return d * 86400.0 + t
    return V.MISSING


def _parse_anydate(s):
    s = s.strip()
    for fn in (_parse_date9, lambda x: _parse_date_text(x, "ymd") if re.match(r"^\d{4}", x) else V.MISSING,
               lambda x: _parse_date_text(x, "dmy")):
        v = fn(s)
        if not V.num_missing(v):
            return v
    return V.MISSING


def _num_informat(s, d):
    s = s.strip()
    if s in ("", "."):
        return V.MISSING
    try:
        v = float(s)
    except ValueError:
        return None
    if d and "." not in s and "e" not in s.lower():
        v = v / (10 ** d)
    return v


def informat_value(text, spec, notes=None):
    """La valeur lue par un informat. Une donnée invalide rend manquant et une NOTE (comme SAS)."""
    spec = parse_spec(spec)
    uf = CATALOG.get_informat(spec.name)
    if uf is not None:
        r = uf.lookup(text.strip() if uf.is_char else text)
        return r if r is not None else (text.strip() if uf.is_char else V.to_num(text))
    name = spec.name
    if spec.is_char:
        if name == "$CHAR":
            return text.rstrip(" ")
        if name in ("$", "$F"):
            return text.strip()
        if name == "$UPCASE":
            return text.strip().upper()
        raise Unsupported(f"L'informat {spec.text()}")
    s = text
    if name in ("", "F", "BEST", "BESTD", "D"):
        v = _num_informat(s, spec.d)
    elif name in ("COMMA", "DOLLAR", "COMMAX", "NLNUM"):
        t = s.strip()
        if name == "COMMAX":
            t = t.replace(".", "").replace(",", ".")
        neg = t.startswith("(") and t.endswith(")")
        t = re.sub(r"[,$%()\s]|EUR", "", t)
        v = _num_informat(t, spec.d)
        if v is not None and neg:
            v = -v
    elif name == "PERCENT":
        t = s.strip().replace("%", "").replace(",", "")
        v = _num_informat(t, None)
        if v is not None:
            v = v / 100.0
    elif name == "DATE":
        v = _parse_date9(s)
    elif name in ("DDMMYY", "MMDDYY", "YYMMDD", "YYMMDDN", "DDMMYYN", "MMDDYYN"):
        v = _parse_date_text(s, {"DDMMYY": "dmy", "MMDDYY": "mdy", "YYMMDD": "ymd"}[name[:6]])
    elif name in ("E8601DA", "IS8601DA", "B8601DA"):
        v = _parse_date_text(s, "ymd")
    elif name in ("ANYDTDTE",):
        v = _parse_anydate(s)
    elif name in ("DATETIME", "E8601DT", "IS8601DT", "ANYDTDTM"):
        v = _parse_datetime(s)
    elif name in ("TIME", "ANYDTTME", "E8601TM"):
        v = _parse_time(s)
    elif name == "MONYY":
        m = re.match(r"^\s*([A-Za-z]{3})[- ]?(\d{2,4})\s*$", s)
        v = V.MISSING
        if m and m.group(1).upper() in _MON:
            yr = m.group(2)
            y = V.year_cutoff(int(yr), OPTIONS["yearcutoff"]) if len(yr) == 2 else int(yr)
            v = V.sas_from_date(_dt.date(y, _MON[m.group(1).upper()], 1))
    else:
        raise Unsupported(f"L'informat {spec.text()}")
    if v is None or (V.num_missing(v) and s.strip() not in ("", ".")):
        if notes is not None:
            notes.append(f"Donnée invalide pour l'informat {spec.text()} : « {s.strip()} »")
        return V.MISSING
    return v


def known_informat(spec):
    spec = parse_spec(spec)
    if CATALOG.get_informat(spec.name):
        return True
    if spec.is_char:
        return spec.name in ("$", "$CHAR", "$F", "$UPCASE")
    return spec.name in ("", "F", "BEST", "BESTD", "D", "COMMA", "DOLLAR", "COMMAX", "NLNUM", "PERCENT", "DATE",
                         "DDMMYY", "MMDDYY", "YYMMDD", "YYMMDDN", "DDMMYYN", "MMDDYYN", "E8601DA", "IS8601DA",
                         "B8601DA", "ANYDTDTE", "DATETIME", "E8601DT", "IS8601DT", "ANYDTDTM", "TIME",
                         "ANYDTTME", "E8601TM", "MONYY")
