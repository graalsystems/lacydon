# SPDX-License-Identifier: Apache-2.0
"""PROC REPORT : le sous-ensemble des rapports métier.

Pris en charge : ``DATA=``, ``OUT=``, ``MISSING`` ; ``COLUMN`` (variables, alias ``var=alias``, colonnes
calculées, ``N``/``PCTN`` seuls, groupes d'en-têtes ``('Titre' a b)``, ``ACROSS`` simple ``a,x`` /
``a,(x y)`` / ``x,a`` / ``a`` seul) ; ``DEFINE`` (``GROUP ORDER ACROSS ANALYSIS DISPLAY COMPUTED``,
statistiques, ``FORMAT=``, libellé, ``ORDER=``, ``DESCENDING``, ``NOPRINT``, ``MISSING``) ; ``BREAK
BEFORE|AFTER var / SUMMARIZE`` ; ``RBREAK BEFORE|AFTER / SUMMARIZE`` ; ``COMPUTE … ENDCOMP`` (affectations,
``IF THEN ELSE``, ``DO … END``, les expressions et fonctions de l'étape DATA, références ``var.stat``,
alias, ``_Cn_``, ``_BREAK_``, variables temporaires retenues) ; ``BY`` ; ``WHERE`` ; ``FORMAT`` ; ``LABEL``.

Sémantique SAS : ORDER=FORMATTED par défaut (tri sur la valeur formatée, cadrée comme SAS la cadre),
regroupement sur la valeur formatée, observations à valeur manquante d'une variable GROUP/ORDER/ACROSS
exclues sauf MISSING, rapport consolidé seulement sans variable DISPLAY ni ORDER (sinon les GROUP
deviennent des ORDER, avec la NOTE de SAS), PCTN et PCTSUM en PROPORTION (0,25) du total du rapport,
lignes de rupture (``_BREAK_`` = nom de la variable, ``_RBREAK_``) avec les valeurs des variables de
regroupement jusqu'à la variable de rupture.

Purement cosmétiques, acceptées sans effet : ``NOWD NOWINDOWS NOFS HEADLINE HEADSKIP CENTER NOCENTER BOX``,
``SPLIT= SPACING= LS= PS= COLWIDTH= CONTENTS= PSPACE= FORMCHAR(…)= STYLE(…)=[…]`` ; dans DEFINE ``WIDTH= SPACING= STYLE
CENTER LEFT RIGHT FLOW ID PAGE COLOR=`` ; dans BREAK/RBREAK ``SKIP OL UL DOL DUL PAGE SUPPRESS STYLE
COLOR=`` ; ``CALL DEFINE`` d'un attribut ``STYLE``. Tout le reste est refusé par son nom (code 3).

Rendu : un tableau (``render_table``), en-têtes empilés joints par « / » ; le caractère SPLIT d'un
libellé devient un blanc."""

import re

from .. import formats as F
from .. import values as V
from ..errors import SasError, Unsupported
from ..expr import Compiled, ExprCompiler, ExprParser
from ..lexer import Lexer
from ..table import Column, Table
from .base import Proc, by_line, check_sorted_by, groups_by, render_table
from .means import canon, compute as stat_compute

USAGES = {"GROUP", "ORDER", "ACROSS", "ANALYSIS", "DISPLAY", "COMPUTED"}
STATS = {"SUM", "MEAN", "N", "NMISS", "MIN", "MAX", "RANGE", "STD", "STDDEV", "VAR", "MEDIAN", "PCTN", "PCTSUM",
         "CSS", "USS", "CV", "STDERR", "Q1", "Q3", "P50"}
COSMETIC_FLAGS = {"NOWD", "NOWINDOWS", "NOFS", "HEADLINE", "HEADSKIP", "CENTER", "NOCENTER", "BOX"}
COSMETIC_VALUES = {"SPLIT", "SPACING", "LS", "PS", "COLWIDTH", "CONTENTS", "PSPACE"}
DEFINE_COSMETIC = {"CENTER", "LEFT", "RIGHT", "FLOW", "ID", "PAGE"}
DEFINE_COSMETIC_VALUES = {"WIDTH", "SPACING", "COLOR"}
BREAK_COSMETIC = {"SKIP", "OL", "UL", "DOL", "DUL", "PAGE", "SUPPRESS"}
FILL = set("-=._*+")


def skip_style(lx, line, what):
    """``STYLE[(lieux)]=[…]`` ou ``{…}`` ou ``=nom`` : cosmétique, sauté jeton par jeton."""
    if lx.accept_op("("):
        while not lx.accept_op(")"):
            if lx.at_end():
                raise SasError(f"{what} : STYLE( non fermé", line)
            lx.next()
    if not lx.accept_op("="):
        return
    if lx.peek().is_op("[", "{"):
        close = "]" if lx.next().value == "[" else "}"
        depth = 1
        while depth:
            t = lx.next()
            if t.kind == "EOF" or t.is_op(";"):
                raise SasError(f"{what} : STYLE=[ non fermé", line)
            if t.is_op("[", "{"):
                depth += 1
            elif t.is_op("]", "}"):
                depth -= 1
        return
    lx.next()


def clean_header(s, split="/"):
    """Un libellé de colonne : les caractères de remplissage (``'--Titre--'``) retirés, SPLIT → blanc."""
    s = s or ""
    if len(s) >= 2 and s[0] == s[-1] and s[0] in FILL:
        s = s.strip(s[0]).strip()
    if split:
        s = s.replace(split, " ")
    return s


# --- les instructions d'un bloc COMPUTE ---------------------------------------------------------------

_STR_RE = re.compile(r"('(?:[^']|'')*'|\"(?:[^\"]|\"\")*\")")
_COMPOUND_RE = re.compile(r"(?<![\w.])([A-Za-z_]\w*)\s*\.\s*([A-Za-z_]\w*)\b")


class ComputeEnv:
    """L'environnement de compilation des blocs COMPUTE : un PDV (liste) où chaque colonne du rapport a
    une case, plus ``_BREAK_`` et les variables temporaires (retenues d'une ligne à l'autre)."""

    class _V:
        __slots__ = ("name", "slot", "type", "length", "kind")

        def __init__(self, name, slot, type_, length, kind):
            self.name, self.slot, self.type, self.length, self.kind = name, slot, type_, length, kind

    def __init__(self, proc, line):
        self.proc = proc
        self.session = proc.session
        self.line = line
        self.vars = {}
        self.slots = []
        self.compound = {}
        self.data_notes = []
        self.notes = {}

    def add(self, name, type_, length, kind):
        v = self._V(name, len(self.slots), type_, length, kind)
        self.slots.append(v)
        self.vars[name.upper()] = v
        return v

    def var(self, name):
        u = name.upper()
        if u in self.compound:
            return self.compound[u]
        v = self.vars.get(u)
        if v is None:
            # une variable temporaire de l'étape DATA (numérique si elle est lue avant d'être affectée)
            return self.add(name, "N", 8, "temp")
        if v.kind == "analysis-bare":
            raise SasError(f"COMPUTE : {name} est une variable d'analyse ; la nommer avec sa statistique "
                           f"({name}.SUM, {name}.MEAN…) ou par un alias", self.line)
        return v

    def first_last(self, kind, name):
        raise SasError(f"{kind}.{name} n'est pas permis dans un bloc COMPUTE", self.line)

    def array(self, name):
        return None

    def is_array(self, name):
        return False

    def of_list(self, items):
        out = []
        for kind, x in items:
            if kind != "VARS":
                raise Unsupported("PROC REPORT COMPUTE : liste OF d'un tableau", self.line)
            out.append(self.var(x))
        return out

    def note_once(self, msg):
        self.notes[msg] = self.notes.get(msg, 0) + 1

    def runtime_note(self, msg):
        self.notes[msg] = self.notes.get(msg, 0) + 1

    def register_lag(self, *a):
        raise Unsupported("LAG/DIF dans un bloc COMPUTE de PROC REPORT", self.line)


def rewrite_compound(text, env):
    """``ventes.sum`` → un nom interne résolu par l'environnement (hors des chaînes)."""
    parts = _STR_RE.split(text)
    out = []
    for i, p in enumerate(parts):
        if i % 2 == 1:
            out.append(p)
            continue

        def repl(m):
            stat = m.group(2).upper()
            if stat not in STATS:
                return m.group(0)
            key = f"__RC{m.group(1).upper()}__{canon(stat)}"
            if key not in env.compound:
                env.compound[key] = env.proc._compound_ref(m.group(1), canon(stat))
            return key
        out.append(_COMPOUND_RE.sub(repl, p))
    return "".join(out)


class BlockCompiler:
    """Compile les instructions d'un bloc COMPUTE en fermetures sur le PDV."""

    def __init__(self, env, assignable):
        self.env = env
        self.assignable = assignable   # nom (majuscules) → vrai si la cible peut être affectée

    def compile(self, stmts):
        nodes, i = self._block(stmts, 0, False)
        return self._seq(nodes)

    def _seq(self, fns):
        def run(pdv):
            for f in fns:
                f(pdv)
        return run

    def _block(self, stmts, i, until_end):
        out = []
        while i < len(stmts):
            text, line = stmts[i]
            lx = Lexer(rewrite_compound(text, self.env), line)
            if lx.at_end():
                i += 1
                continue
            if until_end and lx.peek().is_name("END") and lx.peek(1).kind == "EOF":
                return out, i + 1
            fn, i = self._stmt(lx, line, stmts, i)
            if fn is not None:
                out.append(fn)
        if until_end:
            raise SasError("COMPUTE : DO sans END", stmts[-1][1] if stmts else None)
        return out, i

    def _stmt(self, lx, line, stmts, i):
        """Une instruction commençant au jeton courant ; rend (fermeture, indice suivant)."""
        t = lx.peek()
        if t.is_name("IF"):
            lx.next()
            cond = ExprCompiler(self.env).compile(ExprParser(lx).parse()).fn
            if not lx.accept_name("THEN"):
                raise SasError("COMPUTE : IF sans THEN (le IF filtrant n'existe pas dans PROC REPORT)", line)
            then, i = self._tail(lx, line, stmts, i)
            else_ = None
            if i < len(stmts):
                lx2 = Lexer(rewrite_compound(stmts[i][0], self.env), stmts[i][1])
                if lx2.peek().is_name("ELSE"):
                    lx2.next()
                    else_, i = self._tail(lx2, stmts[i][1], stmts, i)

            def run_if(pdv, cond=cond, then=then, else_=else_):
                if V.truth(cond(pdv)):
                    if then:
                        then(pdv)
                elif else_:
                    else_(pdv)
            return run_if, i
        if t.is_name("ELSE"):
            raise SasError("COMPUTE : ELSE sans IF … THEN", line)
        if t.is_name("DO"):
            lx.next()
            if not lx.at_end():
                raise Unsupported("PROC REPORT COMPUTE : DO itératif, WHILE ou UNTIL", line)
            body, j = self._block(stmts, i + 1, True)
            return self._seq(body), j
        if t.is_name("END"):
            raise SasError("COMPUTE : END sans DO", line)
        if t.is_name("CALL") and lx.peek(1).is_name("DEFINE"):
            lx.next()
            lx.next()
            lx.expect_op("(")
            args = []
            depth = 0
            cur = []
            while True:
                x = lx.next()
                if x.kind == "EOF":
                    raise SasError("CALL DEFINE : parenthèse non fermée", line)
                if x.is_op("(") :
                    depth += 1
                elif x.is_op(")"):
                    if depth == 0:
                        args.append(cur)
                        break
                    depth -= 1
                elif x.is_op(",") and depth == 0:
                    args.append(cur)
                    cur = []
                    continue
                cur.append(x)
            attr = args[1][0].value if len(args) >= 2 and args[1] and args[1][0].kind == "STR" else None
            if attr is None or attr.strip().upper() not in ("STYLE", "STYLE/MERGE", "STYLE/REPLACE"):
                raise Unsupported(f"PROC REPORT CALL DEFINE (attribut {attr!r} ; seul STYLE est accepté)", line)
            return None, i + 1
        if t.kind == "NAME" and t.upper in ("LINE", "LENGTH", "SELECT", "OUTPUT", "DELETE", "RETAIN", "ARRAY",
                                            "PUT", "LEAVE", "RETURN", "CALL", "LINK", "GOTO", "FORMAT"):
            raise Unsupported(f"L'instruction {t.upper} dans un bloc COMPUTE de PROC REPORT", line)
        if t.kind == "NAME" and lx.peek(1).is_op("="):
            name = lx.next().value
            lx.next()
            rhs = ExprCompiler(self.env).compile(ExprParser(lx).parse())
            if not lx.at_end():
                raise SasError(f"COMPUTE : fin d'instruction attendue, trouvé « {lx._show(lx.peek())} »", line)
            return self._assign(name, rhs, line), i + 1
        raise SasError(f"COMPUTE : instruction non reconnue « {lx.rest()[:40]} »", line)

    def _tail(self, lx, line, stmts, i):
        """La partie THEN/ELSE : une instruction du même texte, ou ``DO ;`` suivi d'un bloc."""
        if lx.at_end():
            return None, i + 1
        if lx.peek().is_name("DO") and lx.peek(1).kind == "EOF":
            lx.next()
            body, j = self._block(stmts, i + 1, True)
            return self._seq(body), j
        rest = lx.rest()
        sub = Lexer(rest, line)
        fn, j = self._stmt(sub, line, [(rest, line)] + stmts[i + 1:], 0)
        return fn, i + j

    def _assign(self, name, rhs, line):
        env = self.env
        u = name.upper()
        if u.startswith("__RC"):
            raise Unsupported("PROC REPORT COMPUTE : affectation à une statistique d'analyse (var.stat)", line)
        v = env.vars.get(u)
        if v is None:
            v = env.add(name, rhs.type, rhs.length if rhs.is_char else 8, "temp")
        elif v.kind != "temp" and not self.assignable(u):
            raise Unsupported(f"PROC REPORT COMPUTE : affectation à la colonne {name} (variable {v.kind})", line)
        slot, f, length = v.slot, rhs.fn, v.length
        if v.type == "C":
            def run(pdv):
                x = f(pdv)
                if not isinstance(x, str):
                    x = V.to_char(x)
                pdv[slot] = x[:length].rstrip()
        else:
            def run(pdv):
                x = f(pdv)
                pdv[slot] = V.to_num(x) if isinstance(x, str) else x
        return run


# --- la procédure -------------------------------------------------------------------------------------

class Item:
    """Un élément du rapport tel que COLUMN le nomme (variable, alias, N, colonne calculée)."""

    def __init__(self, name, var, titles):
        self.name, self.var, self.titles = name, var, list(titles)
        self.usage = None
        self.stat = None
        self.fmt = None
        self.label = None
        self.order = "FORMATTED"
        self.descending = False
        self.noprint = False
        self.missing = False
        self.src = None
        self.is_char = False
        self.length = 8


class Col:
    """Une colonne physique (numérotée comme ``_Cn_``)."""

    def __init__(self, item, number, header, across=None, level=None):
        self.item, self.number, self.header, self.across, self.level = item, number, header, across, level
        self.slot = None
        self.dim = None


class ProcReport(Proc):
    name = "REPORT"
    header_datasets = {"DATA", "OUT"}
    statements = {"COLUMN", "COLUMNS", "DEFINE", "BREAK", "RBREAK", "BY", "WHERE", "FORMAT", "LABEL", "FREQ",
                  "WEIGHT"}

    def __init__(self, session, lx, line):
        self._in_compute = None
        self.computes = []
        super().__init__(session, lx, line)

    def parse_header(self, lx):
        from ..dataset import parse_dsref
        while not lx.at_end():
            t = lx.next()
            if t.kind != "NAME":
                raise SasError(f"PROC REPORT : option inattendue « {lx._show(t)} »", self.line)
            k = t.upper
            if k == "STYLE":
                skip_style(lx, self.line, "PROC REPORT")
                continue
            if k == "FORMCHAR":
                if lx.accept_op("("):
                    while not lx.accept_op(")"):
                        if lx.at_end():
                            raise SasError("FORMCHAR( non fermé", self.line)
                        lx.next()
                lx.expect_op("=")
                lx.next()
                continue
            if lx.peek().is_op("="):
                lx.next()
                if k in self.header_datasets:
                    self.dsrefs[k] = parse_dsref(lx, allow_in=False)
                    continue
                if k not in COSMETIC_VALUES:
                    raise Unsupported(f"L'option {k}= de PROC REPORT", self.line)
                self.values[k] = self.read_value(lx)
                continue
            if k == "MISSING" or k in COSMETIC_FLAGS:
                self.flags.add(k)
                continue
            raise Unsupported(f"L'option {k} de PROC REPORT", self.line)

    # COMPUTE … ENDCOMP : les instructions du bloc arrivent une à une
    def add(self, text, line, datalines):
        lx = Lexer(text, line)
        if lx.at_end():
            return
        first = lx.peek()
        if self._in_compute is not None:
            if first.is_name("ENDCOMP") and lx.peek(1).kind == "EOF":
                self.computes.append(self._in_compute)
                self._in_compute = None
                return
            if first.is_name("COMPUTE"):
                raise SasError("COMPUTE imbriqué (ENDCOMP manquant)", line)
            self._in_compute["body"].append((text, line))
            return
        if first.is_name("COMPUTE"):
            lx.next()
            self._in_compute = self._parse_compute(lx, line)
            return
        if first.is_name("ENDCOMP"):
            raise SasError("ENDCOMP sans COMPUTE", line)
        if first.is_name("ENDCOMPUTE"):
            raise SasError("ENDCOMPUTE n'existe pas : ENDCOMP", line)
        super().add(text, line, datalines)

    def _parse_compute(self, lx, line):
        c = {"where": None, "target": None, "char": False, "length": 8, "body": [], "line": line}
        t = lx.next()
        if t.kind != "NAME":
            raise SasError("COMPUTE : un élément du rapport, BEFORE ou AFTER attendu", line)
        if t.upper in ("BEFORE", "AFTER") and (lx.at_end() or lx.peek().kind == "NAME" or lx.peek().is_op("/")):
            c["where"] = t.upper
            if lx.peek().kind == "NAME":
                v = lx.next().value
                if v.upper() == "_PAGE_":
                    raise Unsupported(f"COMPUTE {t.upper} _PAGE_", line)
                c["target"] = v
        else:
            name = t.value
            if lx.peek().is_op(".") and lx.peek().pos == t.end:
                lx.next()
                name = name + "." + lx.expect_name()
                raise Unsupported(f"COMPUTE {name} (bloc d'une statistique d'analyse)", line)
            c["target"] = name
        if lx.accept_op("/"):
            while not lx.at_end():
                o = lx.next()
                if o.is_name("CHARACTER", "CHAR"):
                    c["char"] = True
                elif o.is_name("LENGTH"):
                    lx.expect_op("=")
                    n = lx.next()
                    if n.kind != "NUM" or not (1 <= n.value <= 32767):
                        raise SasError("COMPUTE / LENGTH= : longueur invalide", line)
                    c["length"] = int(n.value)
                elif o.is_name("STYLE"):
                    skip_style(lx, line, "COMPUTE")
                else:
                    raise Unsupported(f"COMPUTE / {o.value}", line)
        if not lx.at_end():
            raise SasError(f"COMPUTE : « {lx._show(lx.peek())} » inattendu", line)
        return c

    def finish(self):
        if self._in_compute is not None:
            raise SasError("COMPUTE sans ENDCOMP", self._in_compute["line"])
        self.execute()

    # --- COLUMN ---------------------------------------------------------------------------------------
    def _parse_columns(self, t, by):
        st = self.stmt("COLUMN") + self.stmt("COLUMNS")
        if not st:
            bynames = {b.upper() for b, _ in by}
            return [("item", Item(c.name, c.name, [])) for c in t.columns if c.key not in bynames]
        entries = []
        for _, lx, line, _ in st:
            while not lx.at_end():
                entries.extend(self._col_elem(lx, line, []))
        return entries

    def _col_elem(self, lx, line, titles):
        left = self._col_primary(lx, line, titles)
        if lx.accept_op(","):
            right = self._col_elem(lx, line, titles)
            return [("stack", left, right, line)]
        return left

    def _col_primary(self, lx, line, titles):
        if lx.accept_op("("):
            heads = []
            while lx.peek().kind == "STR":
                heads.append(lx.next().value)
            inner = []
            while not lx.accept_op(")"):
                if lx.at_end():
                    raise SasError("COLUMN : parenthèse non fermée", line)
                if lx.peek().kind == "STR":
                    raise SasError("COLUMN : un titre de groupe se place juste après la parenthèse", line)
                inner.extend(self._col_elem(lx, line, titles + heads))
            return inner
        t = lx.next()
        if t.kind != "NAME":
            raise SasError(f"COLUMN : nom attendu, trouvé « {lx._show(t)} »", line)
        if lx.accept_op("="):
            alias = lx.expect_name("Alias")
            return [("item", Item(alias, t.value, titles))]
        return [("item", Item(t.value, t.value, titles))]

    # --- DEFINE, BREAK, RBREAK -----------------------------------------------------------------------
    def _parse_defines(self):
        defs = {}
        for _, lx, line, _ in self.stmt("DEFINE"):
            name = lx.expect_name("Élément du rapport")
            d = {"usage": None, "stat": None, "fmt": None, "label": None, "order": None, "descending": False,
                 "noprint": False, "missing": False, "line": line}
            if lx.peek().is_op(".") and lx.peek().pos == lx.prev.end:
                raise Unsupported("DEFINE var.stat", line)
            if lx.accept_op("/"):
                while not lx.at_end():
                    o = lx.next()
                    if o.kind == "STR":
                        d["label"] = o.value if d["label"] is None else d["label"] + " " + o.value
                        continue
                    if o.kind != "NAME":
                        raise SasError(f"DEFINE {name} : option inattendue « {lx._show(o)} »", line)
                    k = o.upper
                    if k in USAGES and not (k == "ORDER" and lx.peek().is_op("=")):
                        d["usage"] = k
                    elif k in STATS:
                        d["stat"] = canon(k)
                    elif k == "FORMAT" or k == "F":
                        lx.expect_op("=")
                        f = lx.try_format()
                        if not f:
                            raise SasError(f"DEFINE {name} : format attendu après FORMAT=", line)
                        d["fmt"] = F.check_format(f, line).text()
                    elif k == "ORDER" and lx.peek().is_op("="):
                        lx.next()
                        v = lx.expect_name("Valeur de ORDER=").upper()
                        if v == "UNFORMATTED":
                            v = "INTERNAL"
                        if v not in ("INTERNAL", "FORMATTED", "DATA", "FREQ"):
                            raise SasError(f"DEFINE {name} : ORDER={v} invalide", line)
                        d["order"] = v
                    elif k == "DESCENDING":
                        d["descending"] = True
                    elif k == "NOPRINT":
                        d["noprint"] = True
                    elif k == "MISSING":
                        d["missing"] = True
                    elif k == "STYLE":
                        skip_style(lx, line, f"DEFINE {name}")
                    elif k in DEFINE_COSMETIC:
                        pass
                    elif k in DEFINE_COSMETIC_VALUES:
                        lx.expect_op("=")
                        lx.next()
                    else:
                        raise Unsupported(f"DEFINE {name} / {k}", line)
            elif not lx.at_end():
                raise SasError(f"DEFINE {name} : « / » attendu", line)
            defs[name.upper()] = d
        return defs

    def _parse_breaks(self):
        breaks = []
        for kind in ("BREAK", "RBREAK"):
            for _, lx, line, _ in self.stmt(kind):
                loc = lx.expect_name("BEFORE ou AFTER").upper()
                if loc not in ("BEFORE", "AFTER"):
                    raise SasError(f"{kind} : BEFORE ou AFTER attendu", line)
                var = None
                if kind == "BREAK":
                    var = lx.expect_name("Variable de rupture")
                    if var.upper() == "_PAGE_":
                        raise Unsupported("BREAK … _PAGE_", line)
                summarize = suppress = False
                if lx.accept_op("/"):
                    while not lx.at_end():
                        o = lx.next()
                        k = o.upper if o.kind == "NAME" else o.value
                        if k == "SUMMARIZE":
                            summarize = True
                        elif k == "SUPPRESS":
                            suppress = True
                        elif k in BREAK_COSMETIC:
                            pass
                        elif k == "STYLE":
                            skip_style(lx, line, kind)
                        elif k == "COLOR":
                            lx.expect_op("=")
                            lx.next()
                        else:
                            raise Unsupported(f"{kind} / {k}", line)
                elif not lx.at_end():
                    raise SasError(f"{kind} : « / » attendu", line)
                breaks.append({"kind": kind, "loc": loc, "var": var, "summarize": summarize,
                               "suppress": suppress, "line": line})
        return breaks

    # --- résolution des éléments ------------------------------------------------------------------------
    def _resolve(self, item, defs, t):
        d = defs.get(item.name.upper())
        src = t.col(item.var) if t.has(item.var) else None
        item.src = src
        usage = d["usage"] if d else None
        stat = d["stat"] if d else None
        if src is None:
            if usage == "COMPUTED":
                pass
            elif item.var.upper() in ("N", "PCTN") and item.name == item.var:
                usage, stat = "STAT", item.var.upper()
            elif item.var.upper() in STATS:
                raise Unsupported(f"COLUMN : la statistique {item.var.upper()} comme élément (seuls N et PCTN ; "
                                  "l'empilement var,stat n'est pas pris en charge)", self.line)
            else:
                raise SasError(f"La variable {item.var} n'est pas dans la table {self.session.qualify(self.input_name)}"
                               f" (une colonne calculée se déclare DEFINE {item.var} / COMPUTED).", self.line)
        if usage is None:
            usage = "ANALYSIS" if (stat or not src.is_char) else "DISPLAY"
        if usage == "ANALYSIS":
            if src is None:
                raise SasError(f"{item.var} : une variable d'analyse doit être dans la table", self.line)
            if src.is_char:
                raise SasError(f"La variable {item.var} est caractère : la statistique {stat} est impossible.",
                               self.line)
            stat = stat or "SUM"
        elif stat and usage not in ("STAT",):
            raise SasError(f"DEFINE {item.name} : une statistique ne s'applique qu'à une variable ANALYSIS", self.line)
        item.usage, item.stat = usage, stat
        if d:
            item.fmt = d["fmt"]
            item.label = d["label"]
            item.order = d["order"] or "FORMATTED"
            item.descending = d["descending"]
            item.noprint = d["noprint"]
            item.missing = d["missing"]
        if item.fmt is None and src is not None:
            item.fmt = src.format
        if usage == "COMPUTED":
            c = self._compute_for(item.name)
            item.is_char = bool(c and c["char"])
            item.length = c["length"] if c and c["char"] else 8
        elif usage in ("ANALYSIS", "STAT"):
            item.is_char, item.length = False, 8
        else:
            item.is_char, item.length = src.is_char, src.length

    def _compute_for(self, name):
        for c in self.computes:
            if c["where"] is None and c["target"].upper() == name.upper():
                return c
        return None

    def _label(self, item):
        if item.label is not None:
            return clean_header(item.label, self.split)
        if item.usage == "STAT":
            return item.stat.lower() if item.stat == "N" else item.stat
        if item.src is not None and item.src.label:
            return clean_header(item.src.label, self.split)
        return item.var

    # --- exécution -------------------------------------------------------------------------------------
    def execute(self):
        for k in ("FREQ", "WEIGHT"):
            if self.stmt(k):
                raise Unsupported(f"L'instruction {k} de PROC REPORT", self.line)
        split = self.values.get("SPLIT", "/")
        self.split = split if isinstance(split, str) and split else "/"
        t = self.apply_format_label(self.input_table())
        by = self.by_list(t)
        check_sorted_by(t, by, self.input_name, self.session)
        entries = self._parse_columns(t, by)
        defs = self._parse_defines()
        breaks = self._parse_breaks()
        items = []
        for e in entries:
            if e[0] == "item":
                items.append(e[1])
            else:
                for side in (e[1], e[2]):
                    for x in side:
                        if x[0] != "item":
                            raise Unsupported("COLUMN : empilement à plusieurs niveaux (a,b,c)", e[3])
                        items.append(x[1])
        names = {i.name.upper() for i in items}
        for n, d in defs.items():
            if n not in names:
                self.log.warning(f"DEFINE {n} : {n} n'est pas dans l'instruction COLUMN ; ignorée.")
        for it in items:
            self._resolve(it, defs, t)
        for c in self.computes:
            if c["where"] is None and c["target"].upper() not in names:
                raise SasError(f"COMPUTE {c['target']} : {c['target']} n'est pas un élément du rapport", c["line"])
            if c["where"] is None:
                it = next(i for i in items if i.name.upper() == c["target"].upper())
                if it.usage in ("ANALYSIS", "STAT", "ACROSS"):
                    raise Unsupported(f"COMPUTE {c['target']} (bloc d'une colonne {it.usage})", c["line"])
        # les empilements : une variable ACROSS d'un côté
        layout = []
        for e in entries:
            if e[0] == "item":
                it = e[1]
                if it.usage == "ACROSS":
                    layout.append(("across", it, [], True))
                else:
                    layout.append(("item", it))
                continue
            left, right, line = [x[1] for x in e[1]], [x[1] for x in e[2]], e[3]
            if len(left) == 1 and left[0].usage == "ACROSS":
                acr, subs, first = left[0], right, True
            elif len(right) == 1 and right[0].usage == "ACROSS":
                acr, subs, first = right[0], left, False
            else:
                raise Unsupported("COLUMN a,b sans variable ACROSS (empilement de statistiques)", line)
            for s in subs:
                if s.usage not in ("ANALYSIS", "STAT"):
                    raise Unsupported(f"COLUMN : {s.name} ({s.usage}) sous une variable ACROSS", line)
                if s.stat in ("PCTN", "PCTSUM"):
                    raise Unsupported(f"PROC REPORT : {s.stat} sous une variable ACROSS", line)
            layout.append(("across", acr, subs, first))
        usages = {i.usage for i in items}
        dims = [i for i in items if i.usage in ("GROUP", "ORDER")]
        detail = "DISPLAY" in usages or "ORDER" in usages
        if detail and "GROUP" in usages:
            g = next(i for i in items if i.usage == "GROUP")
            blocker = next(i for i in items if i.usage in ("DISPLAY", "ORDER"))
            if blocker.usage == "DISPLAY":
                self.log.note(f"Les groupes ne sont pas créés parce que l'usage de {blocker.name} est DISPLAY. "
                              f"Les variables GROUP sont traitées comme des variables ORDER.")
        if detail and any(x[0] == "across" for x in layout):
            raise Unsupported("PROC REPORT : ACROSS dans un rapport détaillé (variables DISPLAY ou ORDER)", self.line)
        dimnames = {d.name.upper(): k for k, d in enumerate(dims)}
        for b in breaks:
            if b["var"] is not None and b["var"].upper() not in dimnames:
                raise SasError(f"BREAK {b['loc']} {b['var']} : la variable de rupture doit être GROUP ou ORDER",
                               b["line"])
        for c in self.computes:
            if c["where"] and c["target"] and c["target"].upper() not in dimnames:
                raise SasError(f"COMPUTE {c['where']} {c['target']} : la variable doit être GROUP ou ORDER",
                               c["line"])
        missing_all = "MISSING" in self.flags
        out_ref = self.dsrefs.get("OUT")
        out_rows = []
        out_cols = None
        listing = []
        nrows = 0
        for key, g in groups_by(t, by):
            cols, rows = self._one_report(g, items, layout, dims, detail, breaks, missing_all)
            if out_ref is not None:
                if out_cols is None:
                    out_cols = self._out_columns(cols, t, by)
                elif [c.name.upper() for c in self._out_columns(cols, t, by)] != [c.name.upper() for c in out_cols]:
                    raise Unsupported("PROC REPORT OUT= avec BY : colonnes ACROSS différentes d'un groupe BY à l'autre",
                                      self.line)
                for r in rows:
                    out_rows.append(tuple(list(key) + [r["vals"][c.slot] for c in cols] + [r["break"]]))
            if not rows:
                self.log.note("PROC REPORT : aucune observation à présenter" + (f" ({by_line(by, key)})" if by else "")
                              + " ; pas de rapport.")
                continue
            nrows += len(rows)
            if by:
                listing.append("")
                listing.append(by_line(by, key))
            listing.extend(self._render(cols, rows))
        if listing:
            self.session.listing_write(listing, self)
        if out_ref is not None:
            if out_cols is None:
                out_cols = [t.col(b).copy() for b, _ in by] + [Column("_BREAK_", "C", 32)]
            self.session.store(out_ref.name, Table.from_rows(out_cols, out_rows), out_ref.options, self.line)
        self.log.note(f"{t.nobs} observations ont été lues dans la table {self.session.qualify(self.input_name)}.")

    def _out_columns(self, cols, t, by):
        out = [t.col(b).copy() for b, _ in by]
        for c in cols:
            it = c.item
            name = f"_C{c.number}_" if c.across is not None else it.name
            if it.usage in ("GROUP", "ORDER", "DISPLAY"):
                out.append(it.src.copy(name=name))
            elif it.usage == "COMPUTED":
                out.append(Column(name, "C" if it.is_char else "N", it.length if it.is_char else 8,
                                  it.fmt if not it.is_char else None))
            else:
                fmt = it.fmt if it.stat not in ("N", "NMISS", "PCTN", "PCTSUM") else None
                out.append(Column(name, "N", 8, fmt, None, it.src.label if it.src is not None else None))
        out.append(Column("_BREAK_", "C", 32))
        return out

    # --- un rapport (un groupe BY) -------------------------------------------------------------------
    def _one_report(self, g, items, layout, dims, detail, breaks, missing_all):
        df = g.df
        nobs = len(df)

        def column_values(it):
            return list(df[it.src.name]) if it.src is not None else None
        raw = {}
        for it in items:
            if it.src is not None and it.var.upper() not in raw:
                raw[it.var.upper()] = column_values(it)
        # exclusion des observations à valeur manquante (GROUP, ORDER, ACROSS) sauf MISSING
        keep = list(range(nobs))
        class_items = [i for i in items if i.usage in ("GROUP", "ORDER", "ACROSS")]
        for it in class_items:
            if missing_all or it.missing:
                continue
            vals = raw[it.var.upper()]
            keep = [i for i in keep if not V.is_missing(vals[i])]
        # niveaux : clé = valeur formatée (sans blancs) ; rang selon ORDER=
        keys, ranks, reps = {}, {}, {}
        for it in class_items:
            k, r, rep = self._levels(it, raw[it.var.upper()], keep)
            keys[id(it)], ranks[id(it)], reps[id(it)] = k, r, rep
        # colonnes physiques
        cols = []
        for entry in layout:
            if entry[0] == "item":
                it = entry[1]
                cols.append(Col(it, len(cols) + 1, [clean_header(x, self.split) for x in it.titles] + [self._label(it)]))
                continue
            _, acr, subs, first = entry
            levels = sorted(set(keys[id(acr)][i] for i in keep), key=lambda lv: ranks[id(acr)][lv])
            alab = self._label(acr)
            for lv in levels:
                if subs:
                    for s in subs:
                        lab = self._label(s)
                        head = ([alab, lv, lab] if first else [lab, alab, lv])
                        cols.append(Col(s, len(cols) + 1, [clean_header(x, self.split) for x in acr.titles] + head,
                                        acr, lv))
                else:
                    nitem = Item("N", "N", [])
                    nitem.usage, nitem.stat = "STAT", "N"
                    cols.append(Col(nitem, len(cols) + 1, [clean_header(x, self.split) for x in acr.titles]
                                    + [alab, lv], acr, lv))
        for c in cols:
            c.slot = c.number - 1
            if c.item in dims:
                c.dim = dims.index(c.item)
        env, blocks, loc_blocks = self._compile(cols, items, dims)
        pdv = [None] * len(env.slots)
        for v in env.slots:
            pdv[v.slot] = "" if v.type == "C" else V.MISSING
        brk_slot = env.vars["_BREAK_"].slot
        totals = {}

        def stat_of(it, idxs):
            if it.usage == "STAT":
                n = len(idxs)
                if it.stat == "N":
                    return float(n)
                return n / len(keep) if keep else V.MISSING
            vals = raw[it.var.upper()]
            xs = [float(vals[i]) for i in idxs if vals[i] == vals[i]]
            nm = len(idxs) - len(xs)
            if it.stat == "PCTN":
                k = ("N", it.var.upper())
                if k not in totals:
                    totals[k] = float(sum(1 for i in keep if vals[i] == vals[i]))
                return len(xs) / totals[k] if totals[k] else V.MISSING
            if it.stat == "PCTSUM":
                k = ("SUM", it.var.upper())
                if k not in totals:
                    tx = [float(vals[i]) for i in keep if vals[i] == vals[i]]
                    totals[k] = stat_compute("SUM", tx, 0, 0) if tx else V.MISSING
                s = stat_compute("SUM", xs, nm, len(idxs))
                tot = totals[k]
                return s / tot if (s == s and tot == tot and tot != 0) else V.MISSING
            return stat_compute(it.stat, xs, nm, len(idxs))

        def build(idxs, level, brk, obs=None):
            """Les valeurs d'une ligne : ``level`` = dernier niveau de regroupement renseigné."""
            for c in cols:
                it = c.item
                if it.usage == "COMPUTED":
                    pdv[c.slot] = "" if it.is_char else V.MISSING
            pdv[brk_slot] = brk or ""
            for c in cols:
                it = c.item
                if it.usage in ("GROUP", "ORDER"):
                    if obs is not None:
                        pdv[c.slot] = _clean(raw[it.var.upper()][obs])
                    elif c.dim is not None and c.dim <= level:
                        pdv[c.slot] = _clean(raw[it.var.upper()][reps[id(it)][keys[id(it)][idxs[0]]]]) \
                            if idxs else ("" if it.is_char else V.MISSING)
                    else:
                        pdv[c.slot] = "" if it.is_char else V.MISSING
                elif it.usage == "DISPLAY":
                    pdv[c.slot] = _clean(raw[it.var.upper()][obs]) if obs is not None else ("" if it.is_char else V.MISSING)
                elif it.usage in ("ANALYSIS", "STAT"):
                    sub = idxs
                    if c.across is not None:
                        kk = keys[id(c.across)]
                        sub = [i for i in idxs if kk[i] == c.level]
                    pdv[c.slot] = stat_of(it, sub)
                fn = blocks.get(c.number)
                if fn is not None:
                    fn(pdv)
            return pdv

        rows = []
        if not keep:
            return cols, rows
        brk_by = {}
        for b in breaks:
            brk_by[(b["loc"], (b["var"] or "").upper())] = b

        def location(loc, var, idxs, level, brk_name):
            b = brk_by.get((loc, (var or "").upper()))
            fn = loc_blocks.get((loc, (var or "").upper()))
            if b is None and fn is None:
                return
            if b is not None and not b["summarize"] and fn is None:
                return
            build(idxs, level, brk_name)
            if fn is not None:
                fn(pdv)
            if b is not None and b["summarize"]:
                rows.append({"vals": list(pdv), "kind": "B", "level": level, "suppress": b["suppress"],
                             "break": brk_name})

        def emit(idxs, level):
            if level == len(dims):
                if detail:
                    for i in idxs:
                        build([i], level, None, obs=i)
                        rows.append({"vals": list(pdv), "kind": "D", "obs": i, "break": ""})
                else:
                    build(idxs, level - 1, None)
                    rows.append({"vals": list(pdv), "kind": "D", "obs": idxs[0], "break": ""})
                return
            d = dims[level]
            kk, rk = keys[id(d)], ranks[id(d)]
            parts = {}
            for i in idxs:
                parts.setdefault(kk[i], []).append(i)
            for lv in sorted(parts, key=lambda x: rk[x]):
                part = parts[lv]
                location("BEFORE", d.name, part, level, d.name)
                emit(part, level + 1)
                location("AFTER", d.name, part, level, d.name)

        location("BEFORE", None, keep, -1, "_RBREAK_")
        emit(keep, 0)
        location("AFTER", None, keep, -1, "_RBREAK_")
        self._dims_cols = [c for c in cols if c.dim is not None]
        self._keys = keys
        return cols, rows

    def _levels(self, it, vals, keep):
        """Clé de regroupement (valeur formatée sans blancs) de chaque observation, rang de chaque niveau,
        observation représentative du niveau."""
        fmt = it.fmt
        key, aligned, first, count, rep = {}, {}, {}, {}, {}
        for i in keep:
            v = vals[i]
            if fmt:
                s = F.format_value(v, fmt)
            elif isinstance(v, str):
                s = v
            else:
                s = F.best(v, 9).rjust(9)
            k = s.strip()
            key[i] = k
            if k not in first:
                first[k] = len(first)
                aligned[k] = s
                rep[k] = i
                count[k] = 0
            count[k] += 1
        order = it.order
        if order == "INTERNAL":
            def sk(k):
                v = vals[rep[k]]
                return V.sort_key_char(v) if isinstance(v, str) else V.sort_key_num(v)
        elif order == "DATA":
            def sk(k):
                return first[k]
        elif order == "FREQ":
            def sk(k):
                return (-count[k], aligned[k])
        else:
            def sk(k):
                return aligned[k]
        lv = sorted(first, key=sk)
        if it.descending:
            lv.reverse()
        rank = {k: n for n, k in enumerate(lv)}
        return key, rank, rep

    # --- COMPUTE --------------------------------------------------------------------------------------
    def _compound_ref(self, var, stat):
        for c in self._cols_for_compile:
            it = c.item
            if c.across is None and it.usage == "ANALYSIS" and it.var.upper() == var.upper() and it.stat == stat \
                    and it.name.upper() == it.var.upper():
                return self._env.slots[c.slot]
        for c in self._cols_for_compile:
            it = c.item
            if c.across is None and it.usage == "ANALYSIS" and it.var.upper() == var.upper() and it.stat == stat:
                return self._env.slots[c.slot]
        raise SasError(f"COMPUTE : {var}.{stat} n'est pas une colonne du rapport", self.line)

    def _compile(self, cols, items, dims):
        env = ComputeEnv(self, self.line)
        self._env = env
        self._cols_for_compile = cols
        kinds = {"GROUP": "group", "ORDER": "order", "DISPLAY": "display", "COMPUTED": "computed",
                 "ANALYSIS": "analysis", "STAT": "analysis"}
        for c in cols:
            it = c.item
            typ = "C" if it.is_char else "N"
            name = f"_C{c.number}_"
            v = env.add(name, typ, it.length, "across" if c.across is not None else kinds[it.usage])
            env.vars[name.upper()] = v
        for c in cols:
            it = c.item
            if c.across is not None:
                continue
            u = it.name.upper()
            if u in env.vars and env.vars[u].kind != "temp" and env.vars[u].slot != c.slot:
                continue   # la même variable deux fois : la première colonne
            v = env.slots[c.slot]
            if it.usage == "ANALYSIS" and it.name.upper() == it.var.upper():
                env.vars[u] = ComputeEnv._V(it.name, c.slot, "N", 8, "analysis-bare")
            else:
                env.vars[u] = v
        env.add("_BREAK_", "C", 32, "break")
        assignable = lambda u: env.vars.get(u) is not None and env.vars[u].kind in ("computed", "group", "order",
                                                                                      "display", "temp")
        blocks, loc_blocks = {}, {}
        for comp in self.computes:
            fn = BlockCompiler(env, assignable).compile(comp["body"])
            if comp["where"] is None:
                for c in cols:
                    if c.across is None and c.item.name.upper() == comp["target"].upper():
                        blocks[c.number] = fn
                        break
            else:
                loc_blocks[(comp["where"], (comp["target"] or "").upper())] = fn
        return env, blocks, loc_blocks

    # --- rendu ----------------------------------------------------------------------------------------
    def _render(self, cols, rows):
        shown = [c for c in cols if not c.item.noprint and not (c.across is not None and c.across.noprint)]
        headers = [" / ".join(h for h in c.header if h) for c in shown]
        aligns = ["L" if c.item.is_char else "R" for c in shown]
        out = []
        prev = None
        for r in rows:
            vals = r["vals"]
            cells = []
            if r["kind"] == "D":
                keyt = tuple(_disp(vals[c.slot], c.item) for c in self._dims_cols)
            for c in shown:
                v = vals[c.slot]
                it = c.item
                if it.usage in ("GROUP", "ORDER") and c.dim is not None:
                    if r["kind"] == "D":
                        if prev is not None and keyt[:c.dim + 1] == prev[:c.dim + 1]:
                            cells.append("")
                            continue
                    elif r.get("suppress"):
                        cells.append("")
                        continue
                cells.append(_disp(v, it))
            if r["kind"] == "D":
                prev = keyt
            out.append(cells)
        return render_table(headers, out, aligns)


def _clean(v):
    if isinstance(v, str):
        return v.rstrip()
    return v


def _disp(v, it):
    if it.is_char:
        if it.fmt:
            return F.format_value(v, it.fmt, align=False).strip()
        return v or ""
    if it.fmt:
        return F.format_value(v, it.fmt, align=False).strip()
    return F.best(v, 9)
