# SPDX-License-Identifier: Apache-2.0
"""PROC SQL, exécuté par DuckDB (MIT) après traduction du dialecte SAS.

Traduction (en deux temps) :
1. sur les jetons : chaînes "…" → '…', littéraux de date, EQ/NE/GT…, CALCULATED, CONTAINS, IS MISSING,
   valeur manquante « . », modificateurs de colonne (FORMAT=, LABEL=, LENGTH=, INFORMAT=), INTO :var,
   fonctions SAS (vers des fonctions Python déclarées dans DuckDB, ou un équivalent natif vérifié), et
   OUTER UNION CORR ;
2. sur l'arbre (sqlglot, MIT) : tables ``lib.membre`` → tables de la session, comparaisons avec la
   sémantique SAS de la valeur manquante (le manquant est la plus petite valeur, deux manquants sont
   égaux, y compris dans les jointures), expressions sans nom → _TEMA001…, et la REFUSION (« remerge »)
   SAS d'un agrégat avec des colonnes non groupées.

Une fonction, une clause ou une instruction hors liste lève Unsupported : jamais de repli silencieux sur
le sens que DuckDB donnerait au même mot."""

import math
import re

import pandas as pd

from .. import formats as F
from .. import functions as FN
from .. import values as V
from ..errors import SasError, Unsupported
from ..macro import unmask
from ..table import Column, Table
from .base import Proc, render_table

# --- jetons ----------------------------------------------------------------------------------------

TOKEN_RE = re.compile(r"""
    (?P<ws>\s+)
  | (?P<str>'(?:[^']|'')*'|"(?:[^"]|"")*")(?P<suffix>dt|d|t|n|x)?(?![A-Za-z0-9_])
  | (?P<name>[A-Za-z_][A-Za-z0-9_]*(?:\.(?:[A-Za-z_][A-Za-z0-9_]*|\*))?)
  | (?P<num>(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)
  | (?P<miss>\.[A-Za-z_]?(?![A-Za-z0-9_]))
  | (?P<op>\^=|~=|¬=|<>|<=|>=|\|\||\*\*|!=|[=<>+\-*/(),:;^~¬?|&!])
""", re.X | re.S)
FMT_AT = re.compile(r"\s*(\$?[A-Za-z_][A-Za-z0-9_]*?\d*\.\d*|\$?\d+\.\d*)(?![A-Za-z0-9_])")


class Tok:
    __slots__ = ("k", "v", "s")

    def __init__(self, k, v, s=""):
        self.k, self.v, self.s = k, v, s

    def up(self):
        return self.v.upper() if isinstance(self.v, str) else self.v

    def __repr__(self):
        return f"{self.k}:{self.v}"


def tokenize(text):
    toks = []
    i = 0
    n = len(text)
    depth_ctx = []   # [(nom de fonction, nb de virgules)]
    while i < n:
        # format attendu ? (FORMAT=, INFORMAT=, 2e argument de PUT/INPUT)
        want_fmt = False
        if len(toks) >= 2 and toks[-1].k == "op" and toks[-1].v == "=" and toks[-2].k == "name" and \
                toks[-2].up() in ("FORMAT", "INFORMAT"):
            want_fmt = True
        if depth_ctx and depth_ctx[-1][0] in ("PUT", "INPUT") and depth_ctx[-1][1] == 1 and toks and \
                toks[-1].k == "op" and toks[-1].v == ",":
            want_fmt = True
        if want_fmt:
            m = FMT_AT.match(text, i)
            if m:
                toks.append(Tok("fmt", m.group(1)))
                i = m.end()
                continue
        m = TOKEN_RE.match(text, i)
        if not m:
            raise SasError(f"PROC SQL : caractère inattendu « {text[i]} »")
        i = m.end()
        kind = m.lastgroup if m.lastgroup != "suffix" else "str"
        if m.group("ws"):
            continue
        if m.group("str") is not None:
            raw = m.group("str")
            q = raw[0]
            val = raw[1:-1].replace(q + q, q)
            toks.append(Tok("str", val, (m.group("suffix") or "").lower()))
            continue
        if m.group("name") is not None:
            toks.append(Tok("name", m.group("name")))
            continue
        if m.group("num") is not None:
            toks.append(Tok("num", m.group("num")))
            continue
        if m.group("miss") is not None:
            toks.append(Tok("miss", m.group("miss")))
            continue
        op = m.group("op")
        if op == "(":
            prev = toks[-1] if toks else None
            depth_ctx.append(((prev.up() if prev is not None and prev.k == "name" else ""), 0))
        elif op == ")":
            if depth_ctx:
                depth_ctx.pop()
        elif op == "," and depth_ctx:
            name, c = depth_ctx[-1]
            depth_ctx[-1] = (name, c + 1)
        toks.append(Tok("op", op))
    return toks


def sq(s):
    return "'" + s.replace("'", "''") + "'"


# --- signatures des fonctions SAS en SQL ---------------------------------------------------------
# « R:ARGS » : R = type rendu (N/C) ; ARGS = types attendus (N, C, ? = optionnel derrière, * = répété)

SQL_SIG = {
    "UPCASE": "C:C", "LOWCASE": "C:C", "PROPCASE": "C:C", "STRIP": "C:C", "TRIM": "C:C", "TRIMN": "C:C",
    "LEFT": "C:C", "COMPBL": "C:C", "REVERSE": "C:C", "DEQUOTE": "C:C",
    "SUBSTR": "C:CNN?", "SUBSTRN": "C:CNN?", "SCAN": "C:CNC?C?", "COMPRESS": "C:CC?C?", "TRANWRD": "C:CCC",
    "TRANSTRN": "C:CCC", "TRANSLATE": "C:CCC", "INDEX": "N:CC", "INDEXC": "N:CC", "INDEXW": "N:CCC?",
    "FIND": "N:CCC?", "COUNTW": "N:CC?C?", "COUNT": "N:CCC?", "COUNTC": "N:CC", "LENGTH": "N:C", "LENGTHN": "N:C",
    "LENGTHM": "N:C", "CATX": "C:C*", "CATS": "C:*", "CATT": "C:*", "CAT": "C:*", "REPEAT": "C:CN",
    "QUOTE": "C:CC?", "PRXMATCH": "N:CC", "PRXCHANGE": "C:CNC", "COALESCEC": "C:C*", "IFC": "C:NCC",
    "IFN": "N:NNN", "INTCK": "N:CNNC?", "INTNX": "N:CNNC?", "MDY": "N:NNN", "TODAY": "N:", "DATE": "N:",
    "DATETIME": "N:", "TIME": "N:", "YEAR": "N:N", "MONTH": "N:N", "DAY": "N:N", "QTR": "N:N",
    "WEEKDAY": "N:N", "DATEPART": "N:N", "TIMEPART": "N:N", "DHMS": "N:NNNN", "HMS": "N:NNN", "HOUR": "N:N",
    "MINUTE": "N:N", "SECOND": "N:N", "YRDIF": "N:NNC?", "DATDIF": "N:NNC?", "ROUND": "N:NN?", "INT": "N:N",
    "MOD": "N:NN", "ABS": "N:N", "SQRT": "N:N", "EXP": "N:N", "LOG": "N:N", "LOG10": "N:N", "LOG2": "N:N",
    "CEIL": "N:N", "FLOOR": "N:N", "SIGN": "N:N", "FACT": "N:N", "ANYDIGIT": "N:C", "ANYALPHA": "N:C",
    "NOTDIGIT": "N:C", "NOTALPHA": "N:C", "VERIFY": "N:CC",
}
ROW_OR_AGG = {"SUM", "MEAN", "AVG", "MIN", "MAX", "N", "NMISS", "STD", "VAR", "RANGE", "MEDIAN", "CSS", "USS", "CV",
              "STDERR", "FREQ"}
NATIVE = {"COUNT", "COALESCE", "UPPER", "LOWER", "NULLIF", "ROW_NUMBER"}
KEYWORDS_NOT_FUNC = {"IN", "EXISTS", "AND", "OR", "NOT", "AS", "ON", "WHEN", "THEN", "ELSE", "SELECT", "FROM",
                     "WHERE", "VALUES", "INTO", "USING", "OVER", "CASE", "ANY", "ALL", "SOME", "DISTINCT", "BY",
                     "JOIN", "HAVING", "SET", "TABLE", "UNION", "EXCEPT", "INTERSECT", "LIKE", "BETWEEN", "IS"}


def _expand_sig(sig, nargs):
    ret, _, args = sig.partition(":")
    out = []
    i = 0
    toks = re.findall(r"[NC*]\??", args)
    for t in toks:
        if t == "*":
            out.extend(["*"] * (nargs - len(out)))
            break
        if t.endswith("?") and len(out) >= nargs:
            break
        out.append(t[0])
    if len(out) != nargs:
        return ret, None
    return ret, out


# --- traduction sur les jetons -------------------------------------------------------------------

class Translated:
    def __init__(self):
        self.sql = ""
        self.into = None          # [(noms, séparé par, trimmed)]
        self.modifiers = {}       # index de colonne du SELECT -> {format, label, length, informat}
        self.udfs = set()         # (nom SAS, arité, types)


def _split_args(toks, start):
    """Les arguments d'un appel dont la parenthèse ouvrante est à ``start`` : [(i0, i1)] et la fin."""
    depth = 0
    args = []
    a0 = start + 1
    i = start
    while i < len(toks):
        t = toks[i]
        if t.k == "op" and t.v == "(":
            depth += 1
        elif t.k == "op" and t.v == ")":
            depth -= 1
            if depth == 0:
                if i > a0 or args:
                    args.append((a0, i))
                return args, i
        elif t.k == "op" and t.v == "," and depth == 1:
            args.append((a0, i))
            a0 = i + 1
        i += 1
    raise SasError("PROC SQL : parenthèse non fermée")


def translate_tokens(toks, tr, top=True):
    """Rend le texte DuckDB d'une suite de jetons (récursif sur les appels de fonction)."""
    out = []
    i = 0
    n = len(toks)
    select_depth = None
    col_index = 0
    paren = 0
    while i < n:
        t = toks[i]
        u = t.up() if t.k == "name" else None
        if t.k == "str":
            if t.s == "d":
                v = F._parse_date9(t.v)
                if V.num_missing(v):
                    raise SasError(f"Littéral de date invalide '{t.v}'d")
                out.append(repr(float(v)))
            elif t.s == "dt":
                out.append(repr(float(F._parse_datetime(t.v))))
            elif t.s == "t":
                out.append(repr(float(F._parse_time(t.v))))
            elif t.s == "n":
                out.append('"' + t.v.replace('"', '""') + '"')
            elif t.s == "x":
                out.append(sq(bytes.fromhex(t.v).decode("latin-1")))
            else:
                out.append(sq(t.v))
            i += 1
            continue
        if t.k == "miss":
            out.append("NULL")
            i += 1
            continue
        if t.k == "num":
            out.append(t.v)
            i += 1
            continue
        if t.k == "fmt":
            out.append(sq(t.v))
            i += 1
            continue
        if t.k == "op":
            v = t.v
            if v in ("^=", "~=", "¬=", "!="):
                out.append("<>")
            elif v in ("^", "~", "¬"):
                out.append("NOT")
            elif v == "?":
                i = _contains(toks, i, out)
                continue
            elif v == "(":
                paren += 1
                out.append("(")
            elif v == ")":
                paren -= 1
                out.append(")")
            elif v == ",":
                if select_depth is not None and paren == select_depth:
                    col_index += 1
                out.append(",")
            else:
                out.append(v)
            i += 1
            continue
        # noms
        if u in ("EQ", "NE", "GT", "LT", "GE", "LE"):
            out.append({"EQ": "=", "NE": "<>", "GT": ">", "LT": "<", "GE": ">=", "LE": "<="}[u])
            i += 1
            continue
        if u == "CALCULATED":
            i += 1
            continue
        if u == "CONTAINS":
            i = _contains(toks, i, out)
            continue
        if u == "IS" and i + 1 < n and toks[i + 1].k == "name" and toks[i + 1].up() in ("MISSING", "NULL", "NOT"):
            if toks[i + 1].up() == "NOT":
                out.append("IS NOT NULL")
                i += 3
            else:
                out.append("IS NULL")
                i += 2
            continue
        if u == "SELECT":
            select_depth = paren
            col_index = 0
            out.append("SELECT")
            i += 1
            continue
        if u == "FROM" and select_depth == paren:
            select_depth = None
            out.append("FROM")
            i += 1
            continue
        if u == "INTO" and select_depth is not None and paren == select_depth and top and i + 1 < n and \
                toks[i + 1].k == "op" and toks[i + 1].v == ":":
            i = _into(toks, i, tr)
            continue
        if u in ("FORMAT", "INFORMAT", "LABEL", "LENGTH") and i + 1 < n and toks[i + 1].k == "op" and \
                toks[i + 1].v == "=" and select_depth is not None and paren == select_depth:
            val = toks[i + 2] if i + 2 < n else None
            if val is None:
                raise SasError(f"PROC SQL : {u}= sans valeur")
            mods = tr.modifiers.setdefault(col_index, {})
            if u in ("FORMAT", "INFORMAT"):
                spec = F.parse_spec(val.v)
                if u == "FORMAT":
                    F.check_format(spec)
                mods[u.lower()] = spec.text()
            elif u == "LABEL":
                mods["label"] = val.v
            else:
                mods["length"] = int(float(val.v))
            i += 3
            continue
        if u == "OUTER" and i + 1 < n and toks[i + 1].up() == "UNION":
            if i + 2 < n and toks[i + 2].up() == "CORR":
                out.append("UNION ALL BY NAME")
                i += 3
                continue
            raise Unsupported("OUTER UNION sans CORR")
        if u in ("UNION", "EXCEPT", "INTERSECT") and i + 1 < n and toks[i + 1].up() in ("CORR", "CORRESPONDING"):
            raise Unsupported(f"{u} CORR")
        if u in ("UNION", "EXCEPT", "INTERSECT") and i + 1 < n and toks[i + 1].up() == "ALL" and i + 2 < n and \
                toks[i + 2].up() in ("CORR", "CORRESPONDING"):
            raise Unsupported(f"{u} ALL CORR")
        if i + 1 < n and toks[i + 1].k == "op" and toks[i + 1].v == "(" and "." not in t.v and \
                u not in KEYWORDS_NOT_FUNC:
            i = _call(toks, i, out, tr)
            continue
        out.append(t.v)
        i += 1
    return " ".join(out)


def _contains(toks, i, out):
    nxt = toks[i + 1] if i + 1 < len(toks) else None
    if nxt is None or nxt.k != "str" or nxt.s:
        raise Unsupported("CONTAINS avec un opérande non littéral")
    pat = nxt.v.rstrip(" ").replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    out.append(f"LIKE {sq('%' + pat + '%')} ESCAPE '\\'")
    return i + 2


def _into(toks, i, tr):
    """INTO :a, :b | :a SEPARATED BY ',' | :a1 - :a5 [TRIMMED|NOTRIM]."""
    i += 1
    specs = []
    while i < len(toks):
        if not (toks[i].k == "op" and toks[i].v == ":"):
            break
        name = toks[i + 1].v
        i += 2
        rng = None
        if i < len(toks) and toks[i].k == "op" and toks[i].v == "-":
            if i + 1 < len(toks) and toks[i + 1].v == ":":
                rng = toks[i + 2].v
                i += 3
            else:
                rng = "*"      # :a1 - (série ouverte, autant de variables que de lignes)
                i += 1
        sep = None
        trimmed = None
        while i < len(toks) and toks[i].k == "name" and toks[i].up() in ("SEPARATED", "TRIMMED", "NOTRIM"):
            w = toks[i].up()
            if w == "SEPARATED":
                if toks[i + 1].up() != "BY":
                    raise SasError("INTO … SEPARATED BY attendu")
                sep = toks[i + 2].v
                i += 3
                continue
            trimmed = w == "TRIMMED"
            i += 1
        specs.append((name, rng, sep, trimmed))
        if i < len(toks) and toks[i].k == "op" and toks[i].v == ",":
            i += 1
            continue
        break
    tr.into = specs
    return i


def _call(toks, i, out, tr):
    name = toks[i].v
    u = name.upper()
    args, end = _split_args(toks, i + 1)
    arg_toks = [toks[a:b] for a, b in args]
    nargs = len(arg_toks)

    def sub(ts):
        return translate_tokens(ts, tr, top=False)
    if u in ("PUT", "INPUT"):
        if nargs != 2 or not arg_toks[1] or arg_toks[1][0].k not in ("fmt", "str"):
            raise SasError(f"PROC SQL : {u}(valeur, format.) attendu")
        fmt = arg_toks[1][0].v
        spec = F.parse_spec(fmt)
        if u == "PUT":
            F.check_format(spec)
            fn = "sas_putc" if spec.is_char else "sas_putn"
            wrap = "sas_str" if spec.is_char else "sas_num"
        else:
            if not F.known_informat(spec):
                raise Unsupported(f"L'informat {spec.text()}")
            fn = "sas_inputc" if spec.is_char else "sas_inputn"
            wrap = "sas_str"
        tr.udfs.add((fn, 2, None))
        out.append(f"{fn}({wrap}({sub(arg_toks[0])}), {sq(spec.text())})")
        return end + 1
    if u == "MISSING" and nargs == 1:
        out.append(f"sas_miss({sub(arg_toks[0])})")
        return end + 1
    if u == "MONOTONIC" and nargs == 0:
        out.append("row_number() OVER ()")
        return end + 1
    if u in NATIVE:
        out.append(f"{u}(" + ", ".join(sub(a) for a in arg_toks) + ")")
        return end + 1
    if u in ROW_OR_AGG:
        if nargs == 1 and not (arg_toks[0] and arg_toks[0][0].up() == "OF"):
            a = sub(arg_toks[0])
            distinct = ""
            if arg_toks[0] and arg_toks[0][0].up() == "DISTINCT":
                distinct = "DISTINCT "
                a = sub(arg_toks[0][1:])
            agg = {"SUM": f"sum({distinct}{a})", "MEAN": f"avg({distinct}{a})", "AVG": f"avg({distinct}{a})",
                   "MIN": f"min({a})", "MAX": f"max({a})", "N": f"count({distinct}{a})", "FREQ": f"count({a})",
                   "NMISS": f"(count(*) - count({a}))", "STD": f"stddev_samp({a})", "VAR": f"var_samp({a})",
                   "RANGE": f"(max({a}) - min({a}))", "MEDIAN": f"median({a})",
                   "CSS": f"(var_samp({a}) * (count({a}) - 1))", "USS": f"sum(({a}) * ({a}))",
                   "CV": f"(stddev_samp({a}) / avg({a}) * 100)",
                   "STDERR": f"(stddev_samp({a}) / sqrt(count({a})))"}[u]
            out.append(agg)
            return end + 1
        if u in ("AVG", "FREQ", "STDERR"):
            raise Unsupported(f"La fonction {u} à plusieurs arguments en SQL")
        fn = f"sas_{u.lower()}_{nargs}"
        tr.udfs.add((u, nargs, "N:" + "N" * nargs))
        out.append(f"{fn}(" + ", ".join(f"sas_num({sub(a)})" for a in arg_toks) + ")")
        return end + 1
    sig = SQL_SIG.get(u)
    if sig is None:
        raise Unsupported(f"La fonction {u} dans PROC SQL")
    ret, types = _expand_sig(sig, nargs)
    if types is None:
        raise SasError(f"PROC SQL : nombre d'arguments invalide pour {u} ({nargs})")
    tr.udfs.add((u, nargs, ret + ":" + "".join(types)))
    parts = []
    for a, ty in zip(arg_toks, types):
        w = "sas_num" if ty == "N" else "sas_str"
        parts.append(f"{w}({sub(a)})")
    out.append(f"sas_{u.lower()}_{nargs}(" + ", ".join(parts) + ")")
    return end + 1


_BOOL_MACROS = {"SAS_LT", "SAS_LE", "SAS_MISS"}


def _is_boolean(node):
    from sqlglot import exp
    if isinstance(node, (exp.Predicate, exp.Connector, exp.Not)):
        return True
    return isinstance(node, exp.Anonymous) and str(node.this).upper() in _BOOL_MACROS


def _booleans_as_numbers(tree):
    """En SAS, une condition est un NOMBRE (1 vrai, 0 faux) : ``mean(x in (…))``, ``sum(a > b)``,
    ``(a = b) * 10`` ou ``select a > b as drapeau``. DuckDB la tient pour un BOOLEAN, que ses agrégats et
    son arithmétique refusent : on la convertit en DOUBLE partout où elle sert de valeur, jamais là où elle
    sert de condition (WHERE, HAVING, ON, WHEN, opérandes de AND/OR/NOT)."""
    from sqlglot import exp
    arith = (exp.Add, exp.Sub, exp.Mul, exp.Div, exp.Mod, exp.Neg, exp.Pow, exp.IntDiv)

    def value_context(node):
        child, p = node, node.parent
        while isinstance(p, exp.Paren):
            child, p = p, p.parent
        if p is None or isinstance(p, (exp.Predicate, exp.Connector, exp.Not, exp.Where, exp.Having, exp.Join,
                                       exp.If, exp.Case)):
            return False
        if isinstance(p, exp.Anonymous) and str(p.this).upper() in _BOOL_MACROS:
            return False
        if isinstance(p, (exp.AggFunc, exp.Alias) + arith):
            return True
        if isinstance(p, exp.Select):
            return child in p.expressions
        return isinstance(p, exp.Func)

    def conv(node):
        if _is_boolean(node) and value_context(node):
            # une condition SAS n'est jamais manquante : x IN (…) avec x manquant vaut 0, pas NULL
            return exp.Cast(this=exp.Coalesce(this=node.copy(), expressions=[exp.false()]),
                            to=exp.DataType.build("DOUBLE"))
        return node
    return tree.transform(conv, copy=False)


def _fixed_arity(f, n):
    """DuckDB lit l'arité d'une fonction Python dans sa signature : pas de *args."""
    table = {
        0: lambda: f(),
        1: lambda a: f(a),
        2: lambda a, b: f(a, b),
        3: lambda a, b, c: f(a, b, c),
        4: lambda a, b, c, d: f(a, b, c, d),
        5: lambda a, b, c, d, e: f(a, b, c, d, e),
        6: lambda a, b, c, d, e, g: f(a, b, c, d, e, g),
        7: lambda a, b, c, d, e, g, h: f(a, b, c, d, e, g, h),
        8: lambda a, b, c, d, e, g, h, i: f(a, b, c, d, e, g, h, i),
    }
    if n not in table:
        raise Unsupported(f"Un appel de fonction à {n} arguments dans PROC SQL (8 au plus)")
    return table[n]


# --- exécution -------------------------------------------------------------------------------------

class ProcSql(Proc):
    name = "SQL"
    interactive = True
    header_flags = {"NOPRINT", "PRINT", "NUMBER", "NONUMBER", "FEEDBACK", "NOFEEDBACK", "DOUBLE", "NODOUBLE",
                    "ERRORSTOP", "NOERRORSTOP", "EXEC", "NOEXEC", "STIMER", "NOSTIMER", "NOWARN", "FLOW",
                    "NOFLOW", "THREADS", "NOTHREADS", "NOREMERGE"}
    header_values = {"OUTOBS", "INOBS", "UNDO_POLICY", "LOOPS", "DQUOTE", "BUFFERSIZE", "SORTSEQ", "CONSTDATETIME",
                     "REDUCEPUT", "IPASSTHRU"}
    header_datasets = set()

    def __init__(self, session, lx, line):
        super().__init__(session, lx, line)
        if "INOBS" in self.values:
            raise Unsupported("PROC SQL INOBS=", line)
        if str(self.values.get("DQUOTE", "SAS")).upper() != "SAS":
            raise Unsupported("PROC SQL DQUOTE=ANSI", line)
        import duckdb
        self.con = duckdb.connect()
        self.con.execute("SET default_null_order = 'nulls_first_on_asc_last_on_desc'")
        self.registered = set()
        self.metas = {}
        self.udfs = set()
        self._install_base()
        self.noprint = "NOPRINT" in self.flags

    def _install_base(self):
        from duckdb.sqltypes import DOUBLE, VARCHAR
        con = self.con

        def tonum(s):
            if s is None:
                return None
            v = V.to_num(s)
            return None if v != v else v

        def best(x):
            if x is None or x != x:
                return F.OPTIONS["missing"]
            return F.best(x, 12)
        con.create_function("sas_tonum", tonum, [VARCHAR], DOUBLE, null_handling="special")
        con.create_function("sas_best", best, [DOUBLE], VARCHAR, null_handling="special")
        con.execute("CREATE MACRO sas_num(x) AS CASE WHEN typeof(x) = 'VARCHAR' THEN sas_tonum(CAST(x AS VARCHAR)) "
                    "ELSE TRY_CAST(x AS DOUBLE) END")
        con.execute("CREATE MACRO sas_str(x) AS CASE WHEN typeof(x) = 'VARCHAR' THEN coalesce(CAST(x AS VARCHAR), '') "
                    "ELSE sas_best(TRY_CAST(x AS DOUBLE)) END")
        con.execute("CREATE MACRO sas_miss(x) AS (x IS NULL OR rtrim(CAST(x AS VARCHAR)) = '')")
        con.execute("CREATE MACRO sas_lt(a, b) AS CASE WHEN a IS NULL THEN (b IS NOT NULL) WHEN b IS NULL THEN false "
                    "ELSE a < b END")
        con.execute("CREATE MACRO sas_le(a, b) AS CASE WHEN a IS NULL THEN true WHEN b IS NULL THEN false "
                    "ELSE a <= b END")

        def putn(x, fmt):
            v = V.MISSING if x is None else x
            return F.format_value(v, fmt).rstrip(" ")

        def putc(x, fmt):
            return F.format_value(x or "", fmt).rstrip(" ")

        def inputn(s, fmt):
            v = F.informat_value(s or "", fmt)
            return None if V.num_missing(v) else v

        def inputc(s, fmt):
            return F.informat_value(s or "", fmt)
        con.create_function("sas_putn", putn, [DOUBLE, VARCHAR], VARCHAR, null_handling="special")
        con.create_function("sas_putc", putc, [VARCHAR, VARCHAR], VARCHAR, null_handling="special")
        con.create_function("sas_inputn", inputn, [VARCHAR, VARCHAR], DOUBLE, null_handling="special")
        con.create_function("sas_inputc", inputc, [VARCHAR, VARCHAR], VARCHAR, null_handling="special")

    def _install_udf(self, name, nargs, sig):
        key = (name, nargs)
        if key in self.udfs or sig is None:
            return
        from duckdb.sqltypes import DOUBLE, VARCHAR
        ret, args = sig.split(":")
        impl = FN.REGISTRY.get(name)
        if impl is None:
            raise Unsupported(f"La fonction {name} dans PROC SQL")
        fn = impl[0]

        def wrapper(*xs):
            vals = []
            for x, ty in zip(xs, args):
                if ty == "N":
                    vals.append(V.MISSING if x is None else float(x))
                else:
                    vals.append("" if x is None else x)
            r = fn(vals)
            if ret == "N":
                return None if (r is None or r != r) else float(r)
            return r if isinstance(r, str) else ("" if r is None else str(r))
        types = [DOUBLE if a == "N" else VARCHAR for a in args]
        self.con.create_function(f"sas_{name.lower()}_{nargs}", _fixed_arity(wrapper, nargs), types, DOUBLE if ret == "N" else VARCHAR,
                                 null_handling="special", side_effects=name in ("TODAY", "DATE", "DATETIME", "TIME"))
        self.udfs.add(key)

    def _register(self, libmember, line):
        if libmember in self.registered:
            return
        t = self.session.get_table(libmember, line)
        df = pd.DataFrame({c.name: (t.df[c.name].astype(object) if c.is_char else t.df[c.name].astype("float64"))
                           for c in t.columns}, columns=[c.name for c in t.columns])
        self.con.register(self._regname(libmember), df)
        self.registered.add(libmember)
        self.metas[libmember.upper()] = t

    def _regname(self, libmember):
        return "t__" + libmember.replace(".", "__").lower()

    def _invalidate(self, libmember):
        key = libmember
        if key in self.registered:
            self.con.unregister(self._regname(key))
            self.registered.discard(key)
        self.metas.pop(key.upper(), None)

    def add(self, text, line, datalines):
        text = unmask(text)
        toks = tokenize(text)
        if not toks:
            return
        k = toks[0].up()
        handler = {"SELECT": self.s_select, "CREATE": self.s_create, "INSERT": self.s_insert,
                   "UPDATE": self.s_update, "DELETE": self.s_delete, "DROP": self.s_drop, "RESET": self.s_reset,
                   "DESCRIBE": self.s_describe, "VALIDATE": self.s_validate, "ALTER": self.s_alter}.get(k)
        if k in ("CONNECT", "DISCONNECT", "EXECUTE"):
            raise Unsupported(f"PROC SQL {k} (passage direct à un SGBD)", line)
        if k == "RUN":
            self.log.note("RUN est sans effet dans PROC SQL (les instructions s'exécutent une à une).")
            return
        if handler is None:
            raise Unsupported(f"L'instruction {k} de PROC SQL", line)
        if re.search(r"\(\s*(keep|drop|rename|where|obs|firstobs|in)\s*=", text, re.I):
            raise Unsupported("Les options de table dans PROC SQL", line)
        handler(toks, line, text)

    def s_reset(self, toks, line, text):
        for t in toks[1:]:
            u = t.up()
            if u == "NOPRINT":
                self.noprint = True
            elif u == "PRINT":
                self.noprint = False
            elif u in ("OUTOBS",):
                pass
        m = re.search(r"outobs\s*=\s*(\d+|max)", text, re.I)
        if m:
            self.values["OUTOBS"] = None if m.group(1).upper() == "MAX" else int(m.group(1))

    def s_validate(self, toks, line, text):
        self._query_sql(toks[1:], line)
        self.log.note("La syntaxe de la requête est valide.")

    # --- requêtes ---
    def _query_sql(self, toks, line):
        tr = Translated()
        sql_text = translate_tokens(toks, tr)
        for name, nargs, sig in tr.udfs:
            if name.startswith("sas_"):
                continue
            self._install_udf(name, nargs, sig)
        import sqlglot
        from sqlglot import exp
        try:
            tree = sqlglot.parse_one(sql_text, read="duckdb")
        except sqlglot.errors.ParseError as e:
            raise SasError(f"PROC SQL : erreur de syntaxe ({str(e).splitlines()[0][:200]})", line)
        tree = self._transform(tree, line)
        return tr, tree

    def _transform(self, tree, line):
        from sqlglot import exp
        # tables
        cte_names = {c.alias_or_name.upper() for c in tree.find_all(exp.CTE)}
        for tbl in list(tree.find_all(exp.Table)):
            if not tbl.name or tbl.name.upper() in cte_names:
                continue
            if isinstance(tbl.this, exp.Anonymous) or isinstance(tbl.parent, exp.Anonymous):
                continue
            lib = tbl.db or None
            member = tbl.name
            full = self.session.qualify(f"{lib}.{member}" if lib else member)
            self._register(full, line)
            alias = tbl.alias
            new = exp.to_table(self._regname(full))
            if alias:
                new.set("alias", exp.TableAlias(this=exp.to_identifier(alias)))
            else:
                new.set("alias", exp.TableAlias(this=exp.to_identifier(member)))
            tbl.replace(new)

        def cmp(node):
            if isinstance(node, exp.EQ):
                return exp.NullSafeEQ(this=node.this, expression=node.expression)
            if isinstance(node, exp.NEQ):
                return exp.NullSafeNEQ(this=node.this, expression=node.expression)
            if isinstance(node, exp.LT):
                return exp.Anonymous(this="sas_lt", expressions=[node.this, node.expression])
            if isinstance(node, exp.LTE):
                return exp.Anonymous(this="sas_le", expressions=[node.this, node.expression])
            if isinstance(node, exp.GT):
                return exp.Anonymous(this="sas_lt", expressions=[node.expression, node.this])
            if isinstance(node, exp.GTE):
                return exp.Anonymous(this="sas_le", expressions=[node.expression, node.this])
            if isinstance(node, exp.Is) and isinstance(node.expression, exp.Null):
                return exp.Anonymous(this="sas_miss", expressions=[node.this])
            return node
        tree = tree.transform(cmp)
        tree = _booleans_as_numbers(tree)
        for sel in list(tree.find_all(exp.Select)):
            self._remerge(sel, line)
        return tree

    def _remerge(self, sel, line):
        from sqlglot import exp
        aggs = (exp.AggFunc,)

        def has_agg(e):
            return any(True for _ in e.find_all(*aggs) if not _.find_ancestor(exp.Window))

        def is_agg_only(e):
            # chaque colonne référencée l'est sous un agrégat
            for col in e.find_all(exp.Column):
                anc = col.find_ancestor(*aggs)
                if anc is None or anc.find_ancestor(exp.Select) is not sel and anc.find_ancestor(exp.Select) != sel:
                    if col.find_ancestor(exp.Select) is sel:
                        return False
            return True
        projections = sel.expressions
        if not any(has_agg(p) for p in projections) and not (sel.args.get("having") and has_agg(sel.args["having"])):
            return
        group = sel.args.get("group")
        group_exprs = [g.sql() for g in (group.expressions if group else [])]
        alias_map = {p.alias.upper(): p for p in projections if isinstance(p, exp.Alias)}
        need = False
        for p in projections:
            core = p.this if isinstance(p, exp.Alias) else p
            if isinstance(core, exp.Star):
                need = True
                break
            if has_agg(core):
                if not is_agg_only(core):
                    need = True
                continue
            if core.sql() in group_exprs:
                continue
            if isinstance(core, exp.Literal) or isinstance(core, exp.Null):
                continue
            if isinstance(core, exp.Column) and any(core.name.upper() == g.upper() for g in group_exprs):
                continue
            if any(isinstance(x, exp.Column) for x in core.find_all(exp.Column)):
                # une colonne nommée dans GROUP BY par son alias ?
                if isinstance(p, exp.Alias) and p.alias in group_exprs:
                    continue
                need = True
        if not need:
            return
        if sel.args.get("having"):
            raise Unsupported("La refusion (remerge) avec HAVING dans PROC SQL", line)
        if "NOREMERGE" in self.flags:
            raise SasError("La requête exige une refusion et l'option NOREMERGE est posée", line)
        self.log.note("La requête exige de refusionner les statistiques résumées avec les données d'origine.")
        part = [g.copy() for g in (group.expressions if group else [])]
        for p in projections:
            for agg in list(p.find_all(*aggs)):
                if agg.find_ancestor(exp.Window):
                    continue
                agg.replace(exp.Window(this=agg.copy(), partition_by=[x.copy() for x in part] or None))
        sel.set("group", None)

    def _result(self, tr, tree, line, target_name=None):
        from sqlglot import exp
        # expressions sans nom → _TEMA001
        sel = tree if isinstance(tree, exp.Select) else tree.find(exp.Select)
        if isinstance(tree, exp.Select):
            k = 0
            new = []
            for p in tree.expressions:
                if isinstance(p, (exp.Alias, exp.Column, exp.Star)) or (isinstance(p, exp.Dot)):
                    new.append(p)
                else:
                    k += 1
                    new.append(exp.Alias(this=p, alias=exp.to_identifier(f"_TEMA{k:03d}")))
            tree.set("expressions", new)
        outobs = self.values.get("OUTOBS")
        sql_text = tree.sql(dialect="duckdb")
        try:
            df = self.con.execute(sql_text).df()
        except Exception as e:  # noqa: BLE001 — DuckDB lève des types variés
            msg = str(e).split("\n")[0]
            raise SasError(f"PROC SQL : {msg[:300]}", line)
        if outobs is not None and len(df) > int(outobs):
            self.log.warning(f"La requête est limitée par OUTOBS={int(outobs)}.")
            df = df.iloc[: int(outobs)]
        # colonnes en double (select * sur une jointure)
        seen = set()
        keep = []
        for i, c in enumerate(df.columns):
            if str(c).upper() in seen:
                self.log.warning(f"La variable {c} existe déjà dans le résultat ; la seconde est ignorée.")
                continue
            seen.add(str(c).upper())
            keep.append(i)
        df = df.iloc[:, keep]
        metas = self._metas_for(tree, df, tr)
        for c in df.columns:
            if pd.api.types.is_bool_dtype(df[c]) or str(df[c].dtype) == "boolean":
                df[c] = df[c].astype("float64")
        t = Table.from_dataframe(df, metas)
        for i, col in enumerate(t.columns):
            m = tr.modifiers.get(i)
            if m:
                if "format" in m:
                    col.format = m["format"]
                if "informat" in m:
                    col.informat = m["informat"]
                if "label" in m:
                    col.label = m["label"]
                if "length" in m and col.is_char:
                    col.length = m["length"]
                    t.df[col.name] = t.df[col.name].map(lambda v, L=m["length"]: v[:L].rstrip(" "))
        return t

    def _metas_for(self, tree, df, tr):
        from sqlglot import exp
        metas = {}
        sources = list(self.metas.values())
        by_name = {}
        for t in sources:
            for c in t.columns:
                by_name.setdefault(c.key, c)
        sel = tree if isinstance(tree, exp.Select) else None
        if sel is not None:
            for p in sel.expressions:
                if isinstance(p, exp.Alias) and isinstance(p.this, exp.Column):
                    src = by_name.get(p.this.name.upper())
                    if src:
                        metas[p.alias.upper()] = src.copy(name=p.alias)
                elif isinstance(p, exp.Column):
                    src = by_name.get(p.name.upper())
                    if src:
                        metas[p.name.upper()] = src.copy()
            if any(isinstance(p, exp.Star) or (isinstance(p, exp.Column) and isinstance(p.this, exp.Star))
                   for p in sel.expressions):
                for c in df.columns:
                    src = by_name.get(str(c).upper())
                    if src and str(c).upper() not in metas:
                        metas[str(c).upper()] = src.copy()
        return metas

    def _set_into(self, tr, t):
        mp = self.session.macro
        for idx, (name, rng, sep, trimmed) in enumerate(tr.into):
            if idx >= len(t.columns):
                raise SasError("INTO : plus de variables macro que de colonnes")
            col = t.columns[idx]
            vals = list(t.df[col.name])

            def show(v):
                # sans TRIMMED, un nombre sans format s'écrit en BEST8. cadré à droite (comme SAS)
                if col.is_char:
                    s = (v or "").ljust(col.length)
                    return s.strip() if (trimmed or sep is not None) else s
                s = F.format_value(v, col.format) if col.format else F.best(v, 8).rjust(8)
                return s.strip() if (trimmed or sep is not None) else s
            if rng:
                m1 = re.match(r"^([A-Za-z_][A-Za-z0-9_]*?)(\d+)$", name)
                if not m1:
                    raise SasError("INTO :a1 - :aN invalide")
                prefix = m1.group(1)
                start = int(m1.group(2))
                if rng == "*":
                    stop = start + len(vals) - 1
                else:
                    m2 = re.match(r"^([A-Za-z_][A-Za-z0-9_]*?)(\d+)$", rng)
                    if not m2:
                        raise SasError("INTO :a1 - :aN invalide")
                    stop = int(m2.group(2))
                for k, v in enumerate(vals[: stop - start + 1]):
                    mp.let(f"{prefix}{start + k}", show(v).strip())
            elif sep is not None:
                mp.let(name, sep.join(show(v) for v in vals))
            elif vals:
                mp.let(name, show(vals[0]))
            elif not mp.exists(name):
                pass
        multi = any(r or s is not None for _, r, s, _ in tr.into)
        mp.globals.vars["SQLOBS"] = str(len(t.df) if multi else min(len(t.df), 1))

    def s_select(self, toks, line, text):
        tr, tree = self._query_sql(toks, line)
        t = self._result(tr, tree, line)
        self.session.macro.globals.vars["SQLOBS"] = str(t.nobs)
        self.session.macro.globals.vars["SQLRC"] = "0"
        if tr.into:
            self._set_into(tr, t)
            return
        if self.noprint:
            return
        headers = [c.label or c.name for c in t.columns]
        if "NUMBER" in self.flags:
            headers = ["Row"] + headers
        rows = []
        for i, r in enumerate(t.df.itertuples(index=False, name=None), 1):
            cells = [str(i)] if "NUMBER" in self.flags else []
            for c, v in zip(t.columns, r):
                if c.format:
                    cells.append(F.format_value(v, c.format).strip() if not c.is_char else F.format_value(v, c.format))
                elif c.is_char:
                    cells.append(v)
                else:
                    cells.append(F.best(v, 12))
            rows.append(cells)
        aligns = (["R"] if "NUMBER" in self.flags else []) + ["L" if c.is_char else "R" for c in t.columns]
        if not rows:
            self.log.note("Aucune ligne ne satisfait la requête.")
            return
        self.session.listing_write(render_table(headers, rows, aligns), self)

    def _target(self, toks, i):
        t = toks[i]
        if t.k != "name":
            raise SasError("PROC SQL : nom de table attendu")
        return self.session.qualify(t.v), i + 1

    def s_create(self, toks, line, text):
        i = 1
        if toks[i].up() == "VIEW":
            self.log.note("CREATE VIEW : la vue est matérialisée en table.")
        elif toks[i].up() == "INDEX" or (toks[i].up() == "UNIQUE" and toks[i + 1].up() == "INDEX"):
            self.log.note("CREATE INDEX est sans effet (aucun index n'est tenu).")
            return
        elif toks[i].up() != "TABLE":
            raise Unsupported(f"CREATE {toks[i].v}", line)
        name, i = self._target(toks, i + 1)
        rest = toks[i:]
        if rest and rest[0].up() == "AS":
            q = rest[1:]
            if q and q[0].k == "op" and q[0].v == "(" and q[-1].k == "op" and q[-1].v == ")":
                q = q[1:-1]
            if q and q[-1].up() == "ORDER" :
                pass
            tr, tree = self._query_sql(q, line)
            self._invalidate(name)
            t = self._result(tr, tree, line)
            self.session.macro.globals.vars["SQLOBS"] = str(t.nobs)
            self.session.store(name, t, {}, line)
            return
        if rest and rest[0].up() == "LIKE":
            src = self.session.qualify(rest[1].v)
            st = self.session.get_table(src, line)
            self.session.store(name, Table([c.copy() for c in st.columns]), {}, line)
            return
        if rest and rest[0].k == "op" and rest[0].v == "(":
            cols = self._column_defs(rest, line)
            self.session.store(name, Table(cols), {}, line)
            return
        raise SasError("CREATE TABLE … AS SELECT, LIKE ou (définitions de colonnes) attendu", line)

    def _column_defs(self, rest, line):
        args, end = _split_args(rest, 0)
        cols = []
        for a, b in args:
            part = rest[a:b]
            if not part:
                continue
            name = part[0].v
            typ = part[1].up() if len(part) > 1 else "NUM"
            length = 8
            if typ in ("CHAR", "CHARACTER", "VARCHAR"):
                ctype = "C"
                if len(part) > 2 and part[2].v == "(":
                    length = int(float(part[3].v))
            elif typ in ("NUM", "NUMERIC", "INT", "INTEGER", "SMALLINT", "FLOAT", "REAL", "DOUBLE", "DATE",
                         "DECIMAL"):
                ctype = "N"
            else:
                raise Unsupported(f"Le type SQL {typ}", line)
            col = Column(name, ctype, length if ctype == "C" else 8)
            j = 2
            while j < len(part):
                u = part[j].up() if part[j].k == "name" else None
                if u in ("FORMAT", "INFORMAT", "LABEL") and j + 2 < len(part):
                    val = part[j + 2].v
                    if u == "FORMAT":
                        col.format = F.check_format(val).text()
                    elif u == "INFORMAT":
                        col.informat = F.parse_spec(val).text()
                    else:
                        col.label = val
                    j += 3
                    continue
                j += 1
            if typ == "DATE" and not col.format:
                col.format = "DATE9."
            cols.append(col)
        return cols

    def _materialize(self, name, line):
        """La table cible d'une écriture : copiée dans DuckDB en vraie table."""
        self._invalidate(name)
        t = self.session.get_table(name, line)
        reg = self._regname(name)
        df = pd.DataFrame({c.name: (t.df[c.name].astype(object) if c.is_char else t.df[c.name].astype("float64"))
                           for c in t.columns}, columns=[c.name for c in t.columns])
        self.con.register("tmp_src", df)
        self.con.execute(f'DROP TABLE IF EXISTS "{reg}_w"')
        if t.columns:
            coldefs = ", ".join(f'"{c.name}" {"VARCHAR" if c.is_char else "DOUBLE"}' for c in t.columns)
            self.con.execute(f'CREATE TABLE "{reg}_w" ({coldefs})')
            self.con.execute(f'INSERT INTO "{reg}_w" SELECT * FROM tmp_src')
        self.con.unregister("tmp_src")
        return t, f"{reg}_w"

    def _store_back(self, name, base, wname, line, verb, count):
        df = self.con.execute(f'SELECT * FROM "{wname}"').df()
        self.con.execute(f'DROP TABLE IF EXISTS "{wname}"')
        out = Table.from_dataframe(df, {c.key: c for c in base.columns})
        for c, bc in zip(out.columns, base.columns):
            if c.is_char:
                c.length = max(bc.length, 1)
                out.df[c.name] = out.df[c.name].map(lambda v, L=c.length: (v or "")[:L].rstrip(" "))
        lib, member = self.session.split_name(name)
        self.session.library(lib).put(member, out)
        self.session.macro.globals.vars["SQLOBS"] = str(count)
        self.log.note(f"{count} lignes {verb} dans {lib.upper()}.{member.upper()}.")

    def _expr_sql(self, toks, line, wname, alias):
        """Une expression ou une condition sur la table cible (traduite et transformée)."""
        tr = Translated()
        txt = translate_tokens(toks, tr)
        for name, nargs, sig in tr.udfs:
            self._install_udf(name, nargs, sig)
        import sqlglot
        from sqlglot import exp
        try:
            e = sqlglot.parse_one(f"SELECT {txt}", read="duckdb")
        except sqlglot.errors.ParseError as err:
            raise SasError(f"PROC SQL : erreur de syntaxe ({str(err).splitlines()[0][:200]})", line)
        e = self._transform(e, line)
        return e.expressions[0].sql(dialect="duckdb")

    def s_insert(self, toks, line, text):
        if toks[1].up() != "INTO":
            raise SasError("INSERT INTO attendu", line)
        name, i = self._target(toks, 2)
        base, wname = self._materialize(name, line)
        cols = None
        if i < len(toks) and toks[i].k == "op" and toks[i].v == "(":
            args, end = _split_args(toks, i)
            cols = [toks[a].v for a, b in args]
            i = end + 1
        colnames = [c.name for c in base.columns]
        target_cols = cols or colnames
        k = toks[i].up() if i < len(toks) else None
        before = self.con.execute(f'SELECT count(*) FROM "{wname}"').fetchone()[0]
        collist = ", ".join(f'"{c}"' for c in target_cols)
        if k == "VALUES":
            j = i + 1
            while j < len(toks):
                if toks[j].k == "op" and toks[j].v == ",":
                    j += 1
                    continue
                if toks[j].up() == "VALUES":
                    j += 1
                    continue
                args, end = _split_args(toks, j)
                vals = [self._expr_sql(toks[a:b], line, wname, None) for a, b in args]
                if len(vals) != len(target_cols):
                    raise SasError("INSERT : le nombre de valeurs ne correspond pas aux colonnes", line)
                self.con.execute(f'INSERT INTO "{wname}" ({collist}) VALUES ({", ".join(vals)})')
                j = end + 1
        elif k == "SET":
            # INSERT INTO t SET a=1, b='x' [SET …]
            j = i
            while j < len(toks) and toks[j].up() == "SET":
                j += 1
                assigns = {}
                start = j
                depth = 0
                parts = []
                while j < len(toks) and not (toks[j].up() == "SET" and depth == 0):
                    if toks[j].k == "op" and toks[j].v == "(":
                        depth += 1
                    if toks[j].k == "op" and toks[j].v == ")":
                        depth -= 1
                    if toks[j].k == "op" and toks[j].v == "," and depth == 0:
                        parts.append(toks[start:j])
                        start = j + 1
                    j += 1
                parts.append(toks[start:j])
                for p in parts:
                    assigns[p[0].v] = self._expr_sql(p[2:], line, wname, None)
                cl = ", ".join(f'"{c}"' for c in assigns)
                self.con.execute(f'INSERT INTO "{wname}" ({cl}) VALUES ({", ".join(assigns.values())})')
        elif k == "SELECT" or (k is None and False):
            tr, tree = self._query_sql(toks[i:], line)
            q = tree.sql(dialect="duckdb")
            self.con.execute(f'INSERT INTO "{wname}" ({collist}) {q}')
        else:
            raise SasError("INSERT : VALUES, SET ou SELECT attendu", line)
        after = self.con.execute(f'SELECT count(*) FROM "{wname}"').fetchone()[0]
        self._store_back(name, base, wname, line, "insérées", after - before)

    def s_update(self, toks, line, text):
        name, i = self._target(toks, 1)
        alias = None
        if i < len(toks) and toks[i].k == "name" and toks[i].up() not in ("SET",):
            if toks[i].up() == "AS":
                i += 1
            alias = toks[i].v
            i += 1
        if toks[i].up() != "SET":
            raise SasError("UPDATE … SET attendu", line)
        base, wname = self._materialize(name, line)
        i += 1
        where_at = next((j for j in range(i, len(toks)) if toks[j].up() == "WHERE"), len(toks))
        sets = []
        start = i
        depth = 0
        for j in range(i, where_at + 1):
            if j == where_at or (toks[j].k == "op" and toks[j].v == "," and depth == 0):
                p = toks[start:j]
                if p:
                    sets.append(f'"{p[0].v}" = {self._expr_sql(p[2:], line, wname, alias)}')
                start = j + 1
                continue
            if toks[j].k == "op" and toks[j].v == "(":
                depth += 1
            if toks[j].k == "op" and toks[j].v == ")":
                depth -= 1
        where = ""
        if where_at < len(toks):
            where = " WHERE " + self._expr_sql(toks[where_at + 1:], line, wname, alias)
        als = f' AS "{alias}"' if alias else ""
        sql = f'UPDATE "{wname}"{als} SET {", ".join(sets)}{where}'
        cnt = self.con.execute(sql).fetchone()
        n = cnt[0] if cnt else 0
        self._store_back(name, base, wname, line, "modifiées", n)

    def s_delete(self, toks, line, text):
        if toks[1].up() != "FROM":
            raise SasError("DELETE FROM attendu", line)
        name, i = self._target(toks, 2)
        base, wname = self._materialize(name, line)
        before = self.con.execute(f'SELECT count(*) FROM "{wname}"').fetchone()[0]
        if i < len(toks) and toks[i].up() == "WHERE":
            cond = self._expr_sql(toks[i + 1:], line, wname, None)
            self.con.execute(f'DELETE FROM "{wname}" WHERE {cond}')
        else:
            self.con.execute(f'DELETE FROM "{wname}"')
        after = self.con.execute(f'SELECT count(*) FROM "{wname}"').fetchone()[0]
        self._store_back(name, base, wname, line, "supprimées", before - after)

    def s_drop(self, toks, line, text):
        if toks[1].up() not in ("TABLE", "VIEW"):
            if toks[1].up() == "INDEX":
                return
            raise Unsupported(f"DROP {toks[1].v}", line)
        for t in toks[2:]:
            if t.k == "op":
                continue
            name = self.session.qualify(t.v)
            lib, member = self.session.split_name(name)
            library = self.session.library(lib)
            self._invalidate(name)
            if library.exists(member):
                library.delete(member)
                self.log.note(f"La table {lib.upper()}.{member.upper()} a été supprimée.")
            else:
                self.log.warning(f"La table {lib.upper()}.{member.upper()} n'existe pas.")

    def s_alter(self, toks, line, text):
        if toks[1].up() != "TABLE":
            raise Unsupported("ALTER sans TABLE", line)
        name, i = self._target(toks, 2)
        t = self.session.get_table(name, line).copy()
        verb = toks[i].up()
        if verb == "DROP":
            names = [x.v.upper() for x in toks[i + 1:] if x.k == "name"]
            keep = [c.name for c in t.columns if c.key not in names]
            t = t.select(keep)
        elif verb == "ADD":
            rest = [Tok("op", "(")] + toks[i + 1:] + [Tok("op", ")")]
            for c in self._column_defs(rest, line):
                t.columns.append(c)
                t.df[c.name] = pd.Series([("" if c.is_char else float("nan"))] * t.nobs,
                                         dtype=object if c.is_char else "float64")
                t = Table(t.columns, t.df, t.label)
        else:
            raise Unsupported(f"ALTER TABLE … {verb}", line)
        self._invalidate(name)
        lib, member = self.session.split_name(name)
        self.session.library(lib).put(member, t)

    def s_describe(self, toks, line, text):
        if toks[1].up() not in ("TABLE", "VIEW"):
            raise Unsupported(f"DESCRIBE {toks[1].v}", line)
        for x in toks[2:]:
            if x.k != "name":
                continue
            name = self.session.qualify(x.v)
            t = self.session.get_table(name, line)
            defs = []
            for c in t.columns:
                d = f"{c.name} {'char(' + str(c.length) + ')' if c.is_char else 'num'}"
                if c.format:
                    d += f" format={c.format}"
                if c.label:
                    d += f" label='{c.label}'"
                defs.append(d)
            self.log.note(f"create table {name.upper()} ( " + ", ".join(defs) + " );")

    def execute(self):
        try:
            self.con.close()
        except Exception:  # noqa: BLE001
            pass
