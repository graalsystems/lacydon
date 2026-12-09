# SPDX-License-Identifier: Apache-2.0
"""Les fonctions de l'étape DATA de la liste publiée (≈ 120). Une fonction absente lève Unsupported
avec son nom : jamais d'appel ignoré."""

import datetime as _dt
import math
import random
import re
import statistics

from . import formats as F
from . import values as V
from .errors import SasError, Unsupported
from .expr import Compiled, Node

DEFAULT_SCAN_DELIMS = " !$%&()*+,-./;<^|"


def num(x):
    if isinstance(x, float):
        return x
    if isinstance(x, str):
        return V.to_num(x)
    if x is None:
        return V.MISSING
    return float(x)


def chr_(x):
    if isinstance(x, str):
        return x
    return V.to_char(x, 12)


def chr_strip(x):
    if isinstance(x, str):
        return x
    return F.best(x, 32)


def _nonmissing(vals):
    out = []
    for v in vals:
        v = num(v)
        if v == v:
            out.append(v)
    return out


# --- numériques ------------------------------------------------------------------------------------

def _fuzz_round(x, unit=1.0):
    if x != x or unit != unit:
        return V.MISSING
    if unit == 0:
        return x
    q = x / unit
    r = math.floor(abs(q) + 0.5 + 1e-12 * max(1.0, abs(q)))
    return math.copysign(r, q) * unit if r != 0 else 0.0


def f_round(args):
    x = num(args[0])
    unit = num(args[1]) if len(args) > 1 else 1.0
    r = _fuzz_round(x, unit)
    if r == r and unit == unit and unit != 0 and abs(unit) < 1:
        dec = max(0, -int(math.floor(math.log10(abs(unit)) + 1e-12)))
        r = round(r, dec + 2)
    return r


def f_mod(args):
    a, b = num(args[0]), num(args[1])
    if a != a or b != b or b == 0:
        return V.MISSING
    r = math.fmod(a, b)
    if abs(r - b) < 1e-12 * max(1.0, abs(b)) or abs(r) < 1e-12 * max(1.0, abs(b)):
        r = 0.0
    return r


def _std(xs):
    return statistics.stdev(xs) if len(xs) >= 2 else V.MISSING


def _var(xs):
    return statistics.variance(xs) if len(xs) >= 2 else V.MISSING


def _median(xs):
    return statistics.median(xs) if xs else V.MISSING


def _sum(args):
    xs = _nonmissing(args)
    return math.fsum(xs) if xs else V.MISSING


def _mean(args):
    xs = _nonmissing(args)
    return math.fsum(xs) / len(xs) if xs else V.MISSING


def _int(x):
    x = num(x)
    return float(math.trunc(x)) if x == x else x


def _ceil(x):
    x = num(x)
    if x != x:
        return x
    r = round(x)
    if abs(x - r) < 1e-12 * max(1.0, abs(x)):
        return float(r)
    return float(math.ceil(x))


def _floor(x):
    x = num(x)
    if x != x:
        return x
    r = round(x)
    if abs(x - r) < 1e-12 * max(1.0, abs(x)):
        return float(r)
    return float(math.floor(x))


def _safe(f):
    def g(x):
        x = num(x)
        if x != x:
            return x
        try:
            return float(f(x))
        except (ValueError, OverflowError):
            return V.MISSING
    return g


def _largest(args, reverse=True):
    k = num(args[0])
    xs = sorted(_nonmissing(args[1:]), reverse=reverse)
    k = int(k) if k == k else 0
    return xs[k - 1] if 1 <= k <= len(xs) else V.MISSING


def _coalesce(args):
    for a in args:
        a = num(a)
        if a == a:
            return a
    return V.MISSING


def _coalescec(args):
    for a in args:
        if isinstance(a, str) and a.strip():
            return a
    return ""


_RNG = random.Random(0)


def f_streaminit(seed):
    _RNG.seed(int(num(seed)) if num(seed) == num(seed) else 0)


def f_rand(args):
    dist = chr_strip(args[0]).strip().upper()
    if dist in ("UNIFORM", "UNIF", "U"):
        if len(args) == 3:
            a, b = num(args[1]), num(args[2])
            return a + (b - a) * _RNG.random()
        return _RNG.random()
    if dist in ("NORMAL", "NORM", "N", "GAUSSIAN"):
        mu = num(args[1]) if len(args) > 1 else 0.0
        sd = num(args[2]) if len(args) > 2 else 1.0
        return _RNG.gauss(mu, sd)
    if dist in ("INTEGER",):
        if len(args) == 2:
            a, b = 1, int(num(args[1]))
        else:
            a, b = int(num(args[1])), int(num(args[2]))
        return float(_RNG.randint(a, b))
    if dist in ("BERNOULLI", "BERN"):
        return 1.0 if _RNG.random() < num(args[1]) else 0.0
    if dist in ("EXPONENTIAL", "EXPO"):
        return _RNG.expovariate(1.0)
    raise Unsupported(f"RAND('{dist}')")


def _probnorm(x):
    x = num(x)
    if x != x:
        return x
    return 0.5 * (1 + math.erf(x / math.sqrt(2)))


def _probit(p):
    p = num(p)
    if p != p or p <= 0 or p >= 1:
        return V.MISSING
    return statistics.NormalDist().inv_cdf(p)


# --- caractères ------------------------------------------------------------------------------------

def f_substr(args):
    s = chr_(args[0])
    pos = num(args[1])
    if pos != pos:
        return ""
    pos = int(pos)
    ln = num(args[2]) if len(args) > 2 else None
    if pos < 1 or pos > max(len(s), 1) + 0:
        if pos < 1 or pos > len(s.ljust(max(len(s), 1))):
            raise SasError(f"Argument 2 de SUBSTR invalide : {pos}")
    if ln is None or ln != ln:
        return s[pos - 1:]
    ln = int(ln)
    if ln < 0:
        raise SasError(f"Argument 3 de SUBSTR invalide : {ln}")
    return s[pos - 1:pos - 1 + ln]


def f_substrn(args):
    s = chr_(args[0])
    pos = int(num(args[1]))
    ln = int(num(args[2])) if len(args) > 2 else len(s) - pos + 1
    start = pos - 1
    end = start + ln
    start = max(start, 0)
    end = min(end, len(s))
    return s[start:end] if end > start else ""


def _delims_from(args, i):
    if len(args) > i:
        d = chr_(args[i])
        return d if d else " "
    return DEFAULT_SCAN_DELIMS


def _modifier_chars(mod):
    import string
    chars = ""
    m = (mod or "")
    if "a" in m.lower():
        chars += string.ascii_letters
    if "d" in m.lower():
        chars += string.digits
    if "s" in m.lower():
        chars += " \t\r\n\f\v"
    if "p" in m.lower():
        chars += string.punctuation
    if "u" in m:
        chars += string.ascii_uppercase
    if "l" in m:
        chars += string.ascii_lowercase
    if "n" in m.lower():
        chars += string.ascii_letters + string.digits + "_"
    if "c" in m.lower():
        chars += "".join(chr(i) for i in range(32))
    if "t" in m.lower():
        pass
    return chars


def _words(s, delims, mod=""):
    if "m" in (mod or "").lower():
        return re.split("[" + re.escape(delims) + "]", s) if delims else [s]
    return [w for w in re.split("[" + re.escape(delims) + "]+", s) if w != ""] if delims else ([s] if s else [])


def f_scan(args):
    s = chr_(args[0]).rstrip(" ")
    n = num(args[1])
    mod = chr_(args[3]) if len(args) > 3 else ""
    delims = _delims_from(args, 2) + _modifier_chars(mod)
    words = _words(s, delims, mod)
    if n != n:
        return ""
    n = int(n)
    if n < 0:
        n = len(words) + n + 1
    return words[n - 1] if 1 <= n <= len(words) else ""


def f_countw(args):
    s = chr_(args[0]).rstrip(" ")
    mod = chr_(args[2]) if len(args) > 2 else ""
    delims = _delims_from(args, 1) + _modifier_chars(mod)
    return float(len(_words(s, delims, mod)))


def f_compress(args):
    s = chr_(args[0])
    chars = chr_(args[1]) if len(args) > 1 else None
    mod = chr_(args[2]) if len(args) > 2 else ""
    if chars is None and not mod:
        return s.replace(" ", "")
    chars = (chars or "") + _modifier_chars(mod)
    if "i" in mod.lower():
        chars = chars + chars.upper() + chars.lower()
    if "k" in mod.lower():
        return "".join(c for c in s if c in chars)
    return "".join(c for c in s if c not in chars)


def f_compbl(args):
    return re.sub(r" {2,}", " ", chr_(args[0]))


def f_index(args):
    s, t = chr_(args[0]), chr_(args[1])
    if t == "":
        return 0.0
    return float(s.find(t) + 1)


def f_indexc(args):
    s = chr_(args[0])
    chars = "".join(chr_(a) for a in args[1:])
    for i, c in enumerate(s):
        if c in chars:
            return float(i + 1)
    return 0.0


def f_indexw(args):
    s = chr_(args[0])
    w = chr_(args[1]).strip()
    delims = chr_(args[2]) if len(args) > 2 else " "
    pos = 0
    for m in re.finditer(r"[^" + re.escape(delims) + r"]+", s):
        if m.group(0) == w:
            return float(m.start() + 1)
    return float(pos)


def f_find(args):
    s, t = chr_(args[0]), chr_(args[1])
    mod = ""
    start = 1
    for a in args[2:]:
        if isinstance(a, str):
            mod = a
        else:
            start = int(num(a))
    if "t" in mod.lower():
        s, t = s.rstrip(), t.rstrip()
    if "i" in mod.lower():
        s, t = s.lower(), t.lower()
    if start < 0:
        idx = s.rfind(t, 0, -start)
    else:
        idx = s.find(t, start - 1)
    return float(idx + 1)


def f_findc(args):
    s = chr_(args[0])
    chars = chr_(args[1]) if len(args) > 1 else ""
    mod = chr_(args[2]) if len(args) > 2 and isinstance(args[2], str) else ""
    chars += _modifier_chars(mod)
    if "i" in mod.lower():
        chars = chars.lower() + chars.upper()
    keep = "k" in mod.lower()
    for i, c in enumerate(s):
        if (c in chars) != keep:
            return float(i + 1)
    return 0.0


def f_tranwrd(args):
    s, a, b = chr_(args[0]), chr_(args[1]), chr_(args[2])
    if a == "":
        return s
    return s.replace(a, b)


def f_transtrn(args):
    return f_tranwrd(args)


def f_translate(args):
    s = chr_(args[0])
    pairs = args[1:]
    table = {}
    for i in range(0, len(pairs) - 1, 2):
        to, frm = chr_(pairs[i]), chr_(pairs[i + 1])
        for j, c in enumerate(frm):
            table.setdefault(c, to[j] if j < len(to) else " ")
    return "".join(table.get(c, c) for c in s)


def f_propcase(args):
    s = chr_(args[0])
    delims = chr_(args[1]) if len(args) > 1 else " -/\\(.\t"
    out = []
    prev_delim = True
    for c in s:
        if prev_delim:
            out.append(c.upper())
        else:
            out.append(c.lower())
        prev_delim = c in delims
    return "".join(out)


def f_cat(args):
    return "".join((a if isinstance(a, str) else F.best(a, 12).rjust(12)) for a in args)


def f_cats(args):
    return "".join((a.strip() if isinstance(a, str) else ("" if V.num_missing(a) and F.OPTIONS["missing"] == " " else F.best(a, 32))) for a in args)


def f_catt(args):
    return "".join((a.rstrip() if isinstance(a, str) else F.best(a, 32)) for a in args)


def f_catx(args):
    sep = chr_(args[0])
    parts = []
    for a in args[1:]:
        if isinstance(a, str):
            t = a.strip()
            if t:
                parts.append(t)
        else:
            if not V.num_missing(a):
                parts.append(F.best(a, 32))
            elif F.OPTIONS["missing"].strip():
                parts.append(F.OPTIONS["missing"])
    return sep.join(parts)


def f_length(args):
    s = chr_(args[0]).rstrip(" ")
    return float(len(s)) if s else 1.0


def f_lengthn(args):
    return float(len(chr_(args[0]).rstrip(" ")))


def f_repeat(args):
    s = chr_(args[0])
    n = int(num(args[1]))
    return s * (n + 1)


def f_quote(args):
    s = chr_(args[0]).rstrip()
    q = chr_(args[1]) if len(args) > 1 else '"'
    return q + s.replace(q, q + q) + q


def f_dequote(args):
    s = chr_(args[0]).strip()
    if len(s) >= 2 and s[0] in "'\"" and s[-1] == s[0]:
        q = s[0]
        return s[1:-1].replace(q + q, q)
    return s


def f_verify(args):
    s = chr_(args[0]).rstrip()
    chars = "".join(chr_(a) for a in args[1:])
    for i, c in enumerate(s):
        if c not in chars:
            return float(i + 1)
    return 0.0


def _any(pred, negate=False):
    def f(args):
        s = chr_(args[0])
        start = int(num(args[1])) if len(args) > 1 else 1
        rng = range(start - 1, len(s)) if start > 0 else range(-start - 1, -1, -1)
        for i in rng:
            if 0 <= i < len(s) and bool(pred(s[i])) != negate:
                return float(i + 1)
        return 0.0
    return f


def f_char(args):
    s = chr_(args[0])
    p = int(num(args[1]))
    return s[p - 1] if 1 <= p <= len(s) else ""


def f_byte(args):
    return chr(int(num(args[0])))


def f_rank(args):
    s = chr_(args[0])
    return float(ord(s[0])) if s else 32.0


def f_reverse(args):
    return chr_(args[0])[::-1]


def f_left(args):
    s = chr_(args[0])
    st = s.lstrip(" ")
    return st


def f_right(args, ln):
    s = chr_(args[0]).rstrip(" ")
    return s.rjust(ln)


_PRX_CACHE = {}


def _prx(pattern):
    p = chr_(pattern).strip()
    if p in _PRX_CACHE:
        return _PRX_CACHE[p]
    m = re.match(r"^(s?)/(.*)/([a-z]*)$", p, re.S)
    if not m:
        raise SasError(f"Expression régulière Perl invalide : {p}")
    if m.group(1) == "s":
        body = m.group(2)
        parts = re.split(r"(?<!\\)/", body)
        if len(parts) != 2:
            raise SasError(f"Substitution PRX invalide : {p}")
        pat, repl = parts
        repl = re.sub(r"\$(\d+)", r"\\\1", repl)
    else:
        pat, repl = m.group(2), None
    flags = 0
    if "i" in m.group(3):
        flags |= re.I
    if "s" in m.group(3):
        flags |= re.S
    if "x" in m.group(3):
        flags |= re.X
    if "m" in m.group(3):
        flags |= re.M
    rx = (re.compile(pat, flags), repl)
    _PRX_CACHE[p] = rx
    return rx


def f_prxmatch(args):
    rx, _ = _prx(args[0])
    s = chr_(args[1]).rstrip(" ")
    m = rx.search(s)
    return float(m.start() + 1) if m else 0.0


def f_prxchange(args):
    rx, repl = _prx(args[0])
    if repl is None:
        raise SasError("PRXCHANGE exige une expression s/…/…/")
    times = int(num(args[1]))
    s = chr_(args[2]).rstrip(" ")
    return rx.sub(repl, s, count=0 if times < 0 else times)


# --- dates ---------------------------------------------------------------------------------------

def _d(x):
    x = num(x)
    return None if x != x else V.date_from_sas(x)


def f_today(args):
    return V.sas_from_date(_dt.date.today())


def f_datetime(args):
    now = _dt.datetime.now().replace(microsecond=0)
    return V.sas_from_datetime(now)


def f_time(args):
    now = _dt.datetime.now()
    return now.hour * 3600.0 + now.minute * 60 + now.second


def f_mdy(args):
    m, d, y = (num(a) for a in args)
    if m != m or d != d or y != y:
        return V.MISSING
    y = V.year_cutoff(int(y), F.OPTIONS["yearcutoff"]) if y < 100 else y
    return V.mdy(m, d, y)


def _part(fn):
    def f(args):
        d = _d(args[0])
        return V.MISSING if d is None else float(fn(d))
    return f


def f_weekday(args):
    d = _d(args[0])
    return V.MISSING if d is None else float((d.weekday() + 1) % 7 + 1)


def f_datepart(args):
    x = num(args[0])
    return V.MISSING if x != x else float(math.floor(x / 86400.0))


def f_timepart(args):
    x = num(args[0])
    return V.MISSING if x != x else x - math.floor(x / 86400.0) * 86400.0


def f_dhms(args):
    d, h, m, s = (num(a) for a in args)
    if any(v != v for v in (d, h, m, s)):
        return V.MISSING
    return d * 86400.0 + h * 3600.0 + m * 60.0 + s


def f_hms(args):
    h, m, s = (num(a) for a in args)
    if any(v != v for v in (h, m, s)):
        return V.MISSING
    return h * 3600.0 + m * 60.0 + s


def _tpart(div, mod):
    def f(args):
        x = num(args[0])
        if x != x:
            return x
        return float(int(x // div) % mod) if mod else float(int(x // div))
    return f


def f_second(args):
    x = num(args[0])
    return x if x != x else x % 60.0


_INTERVALS = {"DAY": 1, "WEEK": 7, "MONTH": "M", "QTR": "Q", "SEMIYEAR": "S", "YEAR": "Y", "WEEKDAY": "WD"}


def _interval(name):
    s = chr_strip(name).strip().upper()
    m = re.fullmatch(r"(DT)?([A-Z]+?)(\d*)(\.\d+)?", s)
    if not m:
        raise SasError(f"Intervalle de date invalide : {s}")
    dt, base, mult, shift = m.groups()
    if shift:
        raise Unsupported(f"L'intervalle décalé {s}")
    mult = int(mult) if mult else 1
    if base in ("HOUR", "MINUTE", "SECOND"):
        return ("T", {"HOUR": 3600, "MINUTE": 60, "SECOND": 1}[base] * mult, False)
    if base not in _INTERVALS:
        raise Unsupported(f"L'intervalle {s}")
    return (base, mult, bool(dt))


def _period_index(d, base):
    if base == "DAY":
        return d.toordinal()
    if base == "WEEK":
        return (V.sas_from_date(d) + 5) // 7
    if base == "MONTH":
        return d.year * 12 + d.month - 1
    if base == "QTR":
        return d.year * 4 + (d.month - 1) // 3
    if base == "SEMIYEAR":
        return d.year * 2 + (d.month - 1) // 6
    if base == "YEAR":
        return d.year
    raise Unsupported(f"L'intervalle {base}")


def _period_start(idx, base):
    if base == "DAY":
        return _dt.date.fromordinal(idx)
    if base == "WEEK":
        return V.date_from_sas(idx * 7 - 5)
    if base == "MONTH":
        return _dt.date(idx // 12, idx % 12 + 1, 1)
    if base == "QTR":
        return _dt.date(idx // 4, (idx % 4) * 3 + 1, 1)
    if base == "SEMIYEAR":
        return _dt.date(idx // 2, (idx % 2) * 6 + 1, 1)
    if base == "YEAR":
        return _dt.date(idx, 1, 1)
    raise Unsupported(f"L'intervalle {base}")


def _period_end(idx, base):
    return _period_start(idx + 1, base) - _dt.timedelta(days=1)


def f_intck(args):
    base, mult, is_dt = _interval(args[0])
    a, b = num(args[1]), num(args[2])
    if a != a or b != b:
        return V.MISSING
    method = chr_strip(args[3]).strip().upper()[:1] if len(args) > 3 else "D"
    if base == "T":
        if method == "C":
            return float(int((b - a) / mult))
        return float(math.floor(b / mult) - math.floor(a / mult))
    if is_dt:
        a, b = math.floor(a / 86400), math.floor(b / 86400)
    da, db = V.date_from_sas(a), V.date_from_sas(b)
    if base == "WEEKDAY":
        step = 1 if db >= da else -1
        n = 0
        cur = da
        while cur != db:
            cur += _dt.timedelta(days=step)
            if cur.weekday() < 5:
                n += step
        return float(n)
    if method == "C":
        n = 0
        if db >= da:
            while _intnx_date(da, base, (n + 1) * mult, "S") <= db:
                n += 1
            return float(n)
        while _intnx_date(da, base, -(n + 1) * mult, "S") >= db:
            n += 1
        return float(-n)
    ia, ib = _period_index(da, base), _period_index(db, base)
    return float((ib - ia) // mult if mult > 1 else ib - ia)


def _intnx_date(d, base, n, align):
    if base == "WEEKDAY":
        step = 1 if n >= 0 else -1
        cur = d
        k = abs(n)
        while cur.weekday() >= 5:
            cur += _dt.timedelta(days=1 if step > 0 else -1)
        while k:
            cur += _dt.timedelta(days=step)
            if cur.weekday() < 5:
                k -= 1
        return cur
    idx = _period_index(d, base) + n
    if align == "B":
        return _period_start(idx, base)
    if align == "E":
        return _period_end(idx, base)
    if align == "M":
        s, e = _period_start(idx, base), _period_end(idx, base)
        return s + _dt.timedelta(days=(e - s).days // 2)
    # S : même jour, borné à la fin de la période
    if base in ("MONTH", "QTR", "SEMIYEAR", "YEAR"):
        months = {"MONTH": 1, "QTR": 3, "SEMIYEAR": 6, "YEAR": 12}[base] * n
        y, m = divmod(d.month - 1 + months, 12)
        y += d.year
        m += 1
        last = (_dt.date(y + (m // 12), m % 12 + 1, 1) - _dt.timedelta(days=1)).day
        return _dt.date(y, m, min(d.day, last))
    if base == "WEEK":
        return d + _dt.timedelta(days=7 * n)
    return d + _dt.timedelta(days=n)


def f_intnx(args):
    base, mult, is_dt = _interval(args[0])
    x = num(args[1])
    n = num(args[2])
    if x != x or n != n:
        return V.MISSING
    n = int(n) * mult
    align = chr_strip(args[3]).strip().upper()[:1] if len(args) > 3 else "B"
    if align not in ("B", "M", "E", "S"):
        raise SasError(f"Alignement INTNX invalide : {args[3]}")
    if base == "T":
        if align == "B":
            return (math.floor(x / mult) + n) * mult
        if align == "E":
            return (math.floor(x / mult) + n + 1) * mult - 1
        return x + n * mult
    if is_dt:
        day = math.floor(x / 86400)
        tod = x - day * 86400
        r = _intnx_date(V.date_from_sas(day), base, n, align)
        res = V.sas_from_date(r) * 86400.0
        if align == "E":
            return res + 86399.0
        if align == "S":
            return res + tod
        return res
    return V.sas_from_date(_intnx_date(V.date_from_sas(x), base, n, align))


def f_yrdif(args):
    a, b = num(args[0]), num(args[1])
    if a != a or b != b:
        return V.MISSING
    basis = chr_strip(args[2]).strip().upper() if len(args) > 2 else "30/360"
    da, db = V.date_from_sas(a), V.date_from_sas(b)
    if basis == "AGE":
        years = db.year - da.year
        anniv = _safe_date(db.year, da.month, da.day)
        if db < anniv:
            years -= 1
            anniv = _safe_date(db.year - 1, da.month, da.day)
        nxt = _safe_date(anniv.year + 1, da.month, da.day)
        return years + (db - anniv).days / (nxt - anniv).days
    if basis == "ACT/ACT" or basis == "ACTUAL":
        if da.year == db.year:
            return (db - da).days / (366 if _leap(da.year) else 365)
        r = ((_dt.date(da.year + 1, 1, 1) - da).days / (366 if _leap(da.year) else 365)
             + (db - _dt.date(db.year, 1, 1)).days / (366 if _leap(db.year) else 365)
             + (db.year - da.year - 1))
        return r
    if basis == "ACT/360":
        return (db - da).days / 360.0
    if basis == "ACT/365":
        return (db - da).days / 365.0
    if basis == "30/360":
        d1 = min(da.day, 30)
        d2 = min(db.day, 30) if d1 == 30 or db.day < 31 else db.day
        return ((db.year - da.year) * 360 + (db.month - da.month) * 30 + (d2 - d1)) / 360.0
    raise SasError(f"Base YRDIF invalide : {basis}")


def f_datdif(args):
    a, b = num(args[0]), num(args[1])
    if a != a or b != b:
        return V.MISSING
    return b - a


def _leap(y):
    return y % 4 == 0 and (y % 100 != 0 or y % 400 == 0)


def _safe_date(y, m, d):
    try:
        return _dt.date(y, m, d)
    except ValueError:
        return _dt.date(y, m, 28)


# --- registre --------------------------------------------------------------------------------------

def _n(args):
    return float(len(_nonmissing(args)))


def _nmiss(args):
    return float(sum(1 for a in args if num(a) != num(a)))


def _cmiss(args):
    return float(sum(1 for a in args if V.is_missing(a)))


def _min(args):
    xs = _nonmissing(args)
    return min(xs) if xs else V.MISSING


def _max(args):
    xs = _nonmissing(args)
    return max(xs) if xs else V.MISSING


def _range(args):
    xs = _nonmissing(args)
    return max(xs) - min(xs) if xs else V.MISSING


def _css(args):
    xs = _nonmissing(args)
    if not xs:
        return V.MISSING
    m = math.fsum(xs) / len(xs)
    return math.fsum((x - m) ** 2 for x in xs)


def _uss(args):
    xs = _nonmissing(args)
    return math.fsum(x * x for x in xs) if xs else V.MISSING


def _cv(args):
    xs = _nonmissing(args)
    if len(xs) < 2:
        return V.MISSING
    m = math.fsum(xs) / len(xs)
    return statistics.stdev(xs) / m * 100 if m else V.MISSING


def _ifn(args):
    c = args[0]
    t, f = args[1], args[2]
    miss = args[3] if len(args) > 3 else None
    if num(c) != num(c) and miss is not None:
        return num(miss)
    return num(t) if V.truth(c) else num(f)


def _ifc(args):
    c = args[0]
    miss = args[3] if len(args) > 3 else None
    if num(c) != num(c) and miss is not None:
        return chr_(miss)
    return chr_(args[1]) if V.truth(c) else chr_(args[2])


def _fact(args):
    n = num(args[0])
    return float(math.factorial(int(n))) if n == n and n >= 0 else V.MISSING


def _comb(args):
    n, r = num(args[0]), num(args[1])
    return float(math.comb(int(n), int(r))) if n == n and r == r else V.MISSING


def _perm(args):
    n = num(args[0])
    r = num(args[1]) if len(args) > 1 else n
    return float(math.perm(int(n), int(r))) if n == n and r == r else V.MISSING


def _ranuni(args):
    return _RNG.random()


def _rannor(args):
    return _RNG.gauss(0, 1)


def _missing_fn(args):
    return 1.0 if V.is_missing(args[0]) else 0.0


# nom -> (fonction(args), type de retour, longueur, min arg, max arg)
#   longueur : entier, "arg0" (longueur du 1er argument) ou "fmt"
REGISTRY = {
    "ABS": (lambda a: abs(num(a[0])), "N", 8, 1, 1),
    "CEIL": (lambda a: _ceil(a[0]), "N", 8, 1, 1),
    "CEILZ": (lambda a: _safe(math.ceil)(a[0]), "N", 8, 1, 1),
    "FLOOR": (lambda a: _floor(a[0]), "N", 8, 1, 1),
    "FLOORZ": (lambda a: _safe(math.floor)(a[0]), "N", 8, 1, 1),
    "INT": (lambda a: _int(a[0]), "N", 8, 1, 1),
    "INTZ": (lambda a: _int(a[0]), "N", 8, 1, 1),
    "ROUND": (f_round, "N", 8, 1, 2),
    "ROUNDZ": (f_round, "N", 8, 1, 2),
    "MOD": (f_mod, "N", 8, 2, 2),
    "MODZ": (f_mod, "N", 8, 2, 2),
    "SQRT": (lambda a: _safe(math.sqrt)(a[0]), "N", 8, 1, 1),
    "EXP": (lambda a: _safe(math.exp)(a[0]), "N", 8, 1, 1),
    "LOG": (lambda a: _safe(math.log)(a[0]), "N", 8, 1, 1),
    "LOG10": (lambda a: _safe(math.log10)(a[0]), "N", 8, 1, 1),
    "LOG2": (lambda a: _safe(math.log2)(a[0]), "N", 8, 1, 1),
    "SIGN": (lambda a: (lambda x: x if x != x else float((x > 0) - (x < 0)))(num(a[0])), "N", 8, 1, 1),
    "SUM": (_sum, "N", 8, 1, 10000),
    "MEAN": (_mean, "N", 8, 1, 10000),
    "MEDIAN": (lambda a: _median(_nonmissing(a)), "N", 8, 1, 10000),
    "STD": (lambda a: _std(_nonmissing(a)), "N", 8, 2, 10000),
    "VAR": (lambda a: _var(_nonmissing(a)), "N", 8, 2, 10000),
    "N": (_n, "N", 8, 1, 10000),
    "NMISS": (_nmiss, "N", 8, 1, 10000),
    "CMISS": (_cmiss, "N", 8, 1, 10000),
    "MIN": (_min, "N", 8, 1, 10000),
    "MAX": (_max, "N", 8, 1, 10000),
    "RANGE": (_range, "N", 8, 1, 10000),
    "CSS": (_css, "N", 8, 1, 10000),
    "USS": (_uss, "N", 8, 1, 10000),
    "CV": (_cv, "N", 8, 2, 10000),
    "LARGEST": (lambda a: _largest(a, True), "N", 8, 2, 10000),
    "SMALLEST": (lambda a: _largest(a, False), "N", 8, 2, 10000),
    "COALESCE": (_coalesce, "N", 8, 1, 10000),
    "COALESCEC": (_coalescec, "C", 200, 1, 10000),
    "IFN": (_ifn, "N", 8, 3, 4),
    "IFC": (_ifc, "C", 200, 3, 4),
    "FACT": (_fact, "N", 8, 1, 1),
    "COMB": (_comb, "N", 8, 2, 2),
    "PERM": (_perm, "N", 8, 1, 2),
    "RANUNI": (_ranuni, "N", 8, 1, 1),
    "RANNOR": (_rannor, "N", 8, 1, 1),
    "RAND": (f_rand, "N", 8, 1, 3),
    "PROBNORM": (lambda a: _probnorm(a[0]), "N", 8, 1, 1),
    "PROBIT": (lambda a: _probit(a[0]), "N", 8, 1, 1),
    "MISSING": (_missing_fn, "N", 8, 1, 1),
    # caractères
    "SUBSTR": (f_substr, "C", "arg0", 2, 3),
    "SUBSTRN": (f_substrn, "C", "arg0", 2, 3),
    "UPCASE": (lambda a: chr_(a[0]).upper(), "C", "arg0", 1, 1),
    "LOWCASE": (lambda a: chr_(a[0]).lower(), "C", "arg0", 1, 1),
    "PROPCASE": (f_propcase, "C", "arg0", 1, 2),
    "TRIM": (lambda a: chr_(a[0]).rstrip(" ") or "", "C", "arg0", 1, 1),
    "TRIMN": (lambda a: chr_(a[0]).rstrip(" "), "C", "arg0", 1, 1),
    "STRIP": (lambda a: chr_(a[0]).strip(" "), "C", "arg0", 1, 1),
    "LEFT": (f_left, "C", "arg0", 1, 1),
    "COMPRESS": (f_compress, "C", "arg0", 1, 3),
    "COMPBL": (f_compbl, "C", "arg0", 1, 1),
    "INDEX": (f_index, "N", 8, 2, 2),
    "INDEXC": (f_indexc, "N", 8, 2, 100),
    "INDEXW": (f_indexw, "N", 8, 2, 3),
    "FIND": (f_find, "N", 8, 2, 4),
    "FINDC": (f_findc, "N", 8, 1, 4),
    "SCAN": (f_scan, "C", 200, 2, 4),
    "COUNTW": (f_countw, "N", 8, 1, 3),
    "COUNT": (lambda a: float(chr_(a[0]).lower().count(chr_(a[1]).lower()) if len(a) > 2 and "i" in chr_(a[2]).lower() else chr_(a[0]).count(chr_(a[1]))), "N", 8, 2, 3),
    "COUNTC": (lambda a: float(sum(1 for c in chr_(a[0]) if c in chr_(a[1]))), "N", 8, 2, 3),
    "TRANWRD": (f_tranwrd, "C", 200, 3, 3),
    "TRANSTRN": (f_transtrn, "C", 200, 3, 3),
    "TRANSLATE": (f_translate, "C", "arg0", 3, 101),
    "CAT": (f_cat, "C", 200, 1, 10000),
    "CATS": (f_cats, "C", 200, 1, 10000),
    "CATT": (f_catt, "C", 200, 1, 10000),
    "CATX": (f_catx, "C", 200, 2, 10000),
    "LENGTH": (f_length, "N", 8, 1, 1),
    "LENGTHN": (f_lengthn, "N", 8, 1, 1),
    "LENGTHM": (lambda a: float(len(chr_(a[0]))), "N", 8, 1, 1),
    "REPEAT": (f_repeat, "C", 200, 2, 2),
    "REVERSE": (f_reverse, "C", "arg0", 1, 1),
    "QUOTE": (f_quote, "C", 200, 1, 2),
    "DEQUOTE": (f_dequote, "C", "arg0", 1, 1),
    "VERIFY": (f_verify, "N", 8, 2, 100),
    "CHAR": (f_char, "C", 1, 2, 2),
    "FIRST": (lambda a: chr_(a[0])[:1], "C", 1, 1, 1),
    "BYTE": (f_byte, "C", 1, 1, 1),
    "RANK": (f_rank, "N", 8, 1, 1),
    "ANYALPHA": (_any(str.isalpha), "N", 8, 1, 2),
    "ANYDIGIT": (_any(str.isdigit), "N", 8, 1, 2),
    "ANYALNUM": (_any(str.isalnum), "N", 8, 1, 2),
    "ANYSPACE": (_any(str.isspace), "N", 8, 1, 2),
    "ANYUPPER": (_any(str.isupper), "N", 8, 1, 2),
    "ANYLOWER": (_any(str.islower), "N", 8, 1, 2),
    "ANYPUNCT": (_any(lambda c: (not c.isalnum()) and (not c.isspace()) and c.isprintable()), "N", 8, 1, 2),
    "NOTALPHA": (_any(str.isalpha, True), "N", 8, 1, 2),
    "NOTDIGIT": (_any(str.isdigit, True), "N", 8, 1, 2),
    "NOTALNUM": (_any(str.isalnum, True), "N", 8, 1, 2),
    "NOTSPACE": (_any(str.isspace, True), "N", 8, 1, 2),
    "NOTUPPER": (_any(str.isupper, True), "N", 8, 1, 2),
    "NOTLOWER": (_any(str.islower, True), "N", 8, 1, 2),
    "PRXMATCH": (f_prxmatch, "N", 8, 2, 2),
    "PRXCHANGE": (f_prxchange, "C", 200, 3, 3),
    # dates
    "TODAY": (f_today, "N", 8, 0, 0),
    "DATE": (f_today, "N", 8, 0, 0),
    "DATETIME": (f_datetime, "N", 8, 0, 0),
    "TIME": (f_time, "N", 8, 0, 0),
    "MDY": (f_mdy, "N", 8, 3, 3),
    "YEAR": (_part(lambda d: d.year), "N", 8, 1, 1),
    "MONTH": (_part(lambda d: d.month), "N", 8, 1, 1),
    "DAY": (_part(lambda d: d.day), "N", 8, 1, 1),
    "QTR": (_part(lambda d: (d.month - 1) // 3 + 1), "N", 8, 1, 1),
    "WEEKDAY": (f_weekday, "N", 8, 1, 1),
    "DATEPART": (f_datepart, "N", 8, 1, 1),
    "TIMEPART": (f_timepart, "N", 8, 1, 1),
    "DHMS": (f_dhms, "N", 8, 4, 4),
    "HMS": (f_hms, "N", 8, 3, 3),
    "HOUR": (_tpart(3600, 24), "N", 8, 1, 1),
    "MINUTE": (_tpart(60, 60), "N", 8, 1, 1),
    "SECOND": (f_second, "N", 8, 1, 1),
    "INTCK": (f_intck, "N", 8, 3, 4),
    "INTNX": (f_intnx, "N", 8, 3, 4),
    "YRDIF": (f_yrdif, "N", 8, 2, 3),
    "DATDIF": (f_datdif, "N", 8, 2, 3),
}

UNSUPPORTED_FUNCTIONS = {"PUTN", "PUTC", "INPUTN", "INPUTC"}  # voir compile_call : prises en charge à part


def call_by_name(name, args):
    """Appel direct (pour %SYSFUNC) : valeurs Python déjà converties."""
    spec = REGISTRY.get(name.upper())
    if spec is None:
        raise Unsupported(f"La fonction {name.upper()}")
    fn, rtype, rlen, nmin, nmax = spec
    if not (nmin <= len(args) <= nmax):
        raise SasError(f"Nombre d'arguments invalide pour {name.upper()} ({len(args)})")
    try:
        return fn(list(args)), rtype
    except (IndexError, TypeError, ValueError, OverflowError) as e:
        raise SasError(f"Arguments invalides pour la fonction {name.upper()} ({e})")


# --- compilation des appels --------------------------------------------------------------------

def _flatten_args(compiler, node):
    out = []
    for a in node.b:
        if a.kind == "of":
            for kind, item in a.a:
                if kind == "ARRAY":
                    arr = compiler.env.array(item)
                    if arr is None:
                        raise SasError(f"Tableau {item} non défini", node.line)
                    for s in arr.slots:
                        out.append(Compiled((lambda i: lambda pdv: pdv[i])(s), arr.type, arr.length))
                else:
                    for var in compiler.env.of_list([item]):
                        out.append(Compiled((lambda i: lambda pdv: pdv[i])(var.slot), var.type, var.length,
                                            Node("var", var.name)))
        else:
            out.append(compiler.compile(a))
    return out


def _fmt_arg(node, compiler, what):
    if node.kind == "fmt":
        return node.a
    if node.kind == "var":
        return node.a + "."
    if node.kind == "str":
        return node.a
    if node.kind == "num":
        v = node.a
        return (str(int(v)) if float(v).is_integer() else str(v)) + "."
    raise SasError(f"{what} : un nom de format est attendu", node.line)


def compile_call(compiler, node):
    name = node.a
    env = compiler.env
    raw_args = node.b
    if re.fullmatch(r"(LAG|DIF)(\d*)", name):
        m = re.fullmatch(r"(LAG|DIF)(\d*)", name)
        k = int(m.group(2) or 1)
        if len(raw_args) != 1:
            raise SasError(f"{name} prend un argument", node.line)
        arg = compiler.compile(raw_args[0])
        f = arg.fn
        is_char = arg.is_char
        queue = [("" if is_char else V.MISSING)] * k
        state = {"q": queue}
        env.register_lag(state, k, is_char)

        if m.group(1) == "LAG":
            def lag(pdv):
                q = state["q"]
                v = f(pdv)
                out = q.pop(0)
                q.append(v)
                return out
            return Compiled(lag, arg.type, arg.length, node)

        def dif(pdv):
            q = state["q"]
            v = num(f(pdv))
            out = q.pop(0)
            q.append(v)
            return v - out if (v == v and out == out) else V.MISSING
        return Compiled(dif, "N", 8, node)
    if name in ("PUT", "PUTN", "PUTC"):
        if len(raw_args) != 2:
            raise SasError(f"{name} prend deux arguments", node.line)
        arg = compiler.compile(raw_args[0])
        a1 = raw_args[1]
        f = arg.fn
        if a1.kind == "fmt" or name == "PUT":
            spec = F.check_format(_fmt_arg(a1, compiler, name), node.line)
            if arg.is_char and not spec.is_char and not F.CATALOG.get(spec.name):
                raise SasError(f"Le format {spec.text()} est numérique, la valeur est caractère", node.line)
            if not arg.is_char and spec.is_char:
                raise SasError(f"Le format {spec.text()} est caractère, la valeur est numérique", node.line)
            width = F.format_width(spec) if (not spec.is_char or spec.w) else (arg.length or 8)
            return Compiled(lambda pdv: F.format_value(f(pdv), spec).rstrip(" "), "C", width, node)
        fa = compiler.compile(a1).fn
        return Compiled(lambda pdv: F.format_value(f(pdv), F.check_format(chr_(fa(pdv)).strip())).rstrip(" "),
                        "C", 200, node)
    if name in ("INPUT", "INPUTN", "INPUTC"):
        if len(raw_args) != 2:
            raise SasError(f"{name} prend deux arguments", node.line)
        arg = compiler.compile(raw_args[0])
        spec = F.parse_spec(_fmt_arg(raw_args[1], compiler, name))
        if not F.known_informat(spec):
            raise Unsupported(f"L'informat {spec.text()}", node.line)
        f = arg.fn
        notes = env.data_notes
        if spec.is_char:
            w = spec.w or 8
            return Compiled(lambda pdv: F.informat_value(chr_(f(pdv)), spec, notes)[: w], "C", w, node)
        def inp(pdv):
            v = f(pdv)
            s = chr_(v) if not isinstance(v, str) else v
            if spec.w and len(s.strip()) > 0:
                s = s.strip()[: spec.w] if len(s.strip()) > spec.w else s
            return F.informat_value(s, spec, notes)
        return Compiled(inp, "N", 8, node)
    if name in ("DIM", "HBOUND", "LBOUND"):
        if not raw_args or raw_args[0].kind not in ("var", "arrall"):
            raise SasError(f"{name} attend un nom de tableau", node.line)
        arr = env.array(raw_args[0].a)
        if arr is None:
            raise SasError(f"Tableau {raw_args[0].a} non défini", node.line)
        d = 1
        if len(raw_args) > 1:
            d = int(raw_args[1].a)
        lo = arr.lows[d - 1]
        size = arr.dims[d - 1]
        v = float({"DIM": size, "LBOUND": lo, "HBOUND": lo + size - 1}[name])
        return Compiled(lambda pdv: v, "N", 8, node)
    if name == "ENVLEN":
        # longueur d'une variable d'environnement, -1 si elle n'existe pas (idiome : tester avant SYSGET)
        import os
        arg = compiler.compile(raw_args[0]).fn

        def envlen(pdv):
            v = os.environ.get(chr_(arg(pdv)).strip())
            return -1.0 if v is None else float(len(v))
        return Compiled(envlen, "N", 8, node)
    if name == "SYSGET":
        # variable d'environnement du run (variables du job dans graal) ; absente : chaîne vide et une note
        import os
        arg = compiler.compile(raw_args[0]).fn

        def sysget(pdv):
            k = chr_(arg(pdv)).strip()
            v = os.environ.get(k)
            if v is None:
                env.runtime_note(f"SYSGET : la variable d'environnement {k} n'existe pas.")
                return ""
            return v
        return Compiled(sysget, "C", 200, node)
    if name == "SYMGET":
        arg = compiler.compile(raw_args[0]).fn
        sess = env.session

        def symget(pdv):
            from .macro import unmask
            v = sess.macro.lookup(chr_(arg(pdv)).strip())
            if v is None:
                env.runtime_note(f"SYMGET : variable macro {chr_(arg(pdv)).strip()} introuvable.")
                return ""
            return unmask(v)
        return Compiled(symget, "C", 200, node)
    if name in ("VNAME",):
        if raw_args[0].kind != "var" and raw_args[0].kind != "arr":
            raise SasError("VNAME attend une variable", node.line)
        if raw_args[0].kind == "var":
            v = env.var(raw_args[0].a).name
            return Compiled(lambda pdv: v, "C", 32, node)
        arr = env.array(raw_args[0].a)
        idx = compiler.compile(raw_args[0].b[0]).fn
        names = arr.names
        lo = arr.lows[0]
        return Compiled(lambda pdv: names[int(idx(pdv)) - lo], "C", 32, node)
    if name == "RIGHT":
        a = compiler.compile(raw_args[0])
        f = a.fn
        ln = a.length
        return Compiled(lambda pdv: f_right([f(pdv)], ln), "C", ln, node)
    if name == "LENGTHC":
        a = compiler.compile(raw_args[0])
        f = a.fn
        if a.node is not None and a.node.kind in ("var", "arr") and a.is_char:
            ln = float(a.length)
            return Compiled(lambda pdv: ln, "N", 8, node)
        return Compiled(lambda pdv: float(len(chr_(f(pdv)))), "N", 8, node)
    if name == "MISSING" and len(raw_args) == 1:
        a = compiler.compile(raw_args[0])
        f = a.fn
        if a.is_char:
            return Compiled(lambda pdv: 1.0 if not (f(pdv) or "").strip() else 0.0, "N", 8, node)
        return Compiled(lambda pdv: 1.0 if (lambda v: v != v)(num(f(pdv))) else 0.0, "N", 8, node)
    spec = REGISTRY.get(name)
    if spec is None:
        raise Unsupported(f"La fonction {name}", node.line)
    fn, rtype, rlen, nmin, nmax = spec
    args = _flatten_args(compiler, node)
    if not (nmin <= len(args) <= nmax):
        raise SasError(f"Nombre d'arguments invalide pour la fonction {name} ({len(args)})", node.line)
    if rlen == "arg0":
        rlen = args[0].length if args and args[0].is_char else 200
        if name == "SUBSTR" and len(raw_args) == 3 and raw_args[2].kind == "num" and raw_args[2].a == raw_args[2].a:
            rlen = min(rlen, max(int(raw_args[2].a), 1))
    fs = [a.fn for a in args]
    n = len(fs)
    raw_fn = fn

    def fn(vals, _f=raw_fn, _name=name):
        try:
            return _f(vals)
        except SasError:
            raise
        except (IndexError, TypeError, ValueError, OverflowError, ZeroDivisionError) as e:
            raise SasError(f"Arguments invalides pour la fonction {_name} ({e})")
    if n == 0:
        return Compiled(lambda pdv: fn([]), rtype, rlen, node)
    if n == 1:
        f0 = fs[0]
        return Compiled(lambda pdv: fn([f0(pdv)]), rtype, rlen, node)
    if n == 2:
        f0, f1 = fs
        return Compiled(lambda pdv: fn([f0(pdv), f1(pdv)]), rtype, rlen, node)
    return Compiled(lambda pdv: fn([f(pdv) for f in fs]), rtype, rlen, node)
