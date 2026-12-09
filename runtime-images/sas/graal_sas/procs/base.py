# SPDX-License-Identifier: Apache-2.0
"""Socle commun des procédures : options de l'en-tête, instructions communes (VAR, BY, WHERE, FORMAT,
LABEL, TITLE), et le rendu texte d'un tableau pour le listing."""

from .. import formats as F
from .. import values as V
from ..dataset import DsRef, apply_input_options, filter_rows, parse_dsref
from ..errors import SasError, Unsupported
from ..expr import ExprParser
from ..lexer import Lexer
from ..table import expand_varlist, read_varlist


class Proc:
    interactive = False
    name = "?"
    header_flags = set()
    header_values = set()
    header_datasets = {"DATA"}
    statements = set()

    def __init__(self, session, lx, line):
        self.session = session
        self.log = session.log
        self.line = line
        self.flags = set()
        self.values = {}
        self.dsrefs = {}
        self.stmts = []
        self.parse_header(lx)

    def parse_header(self, lx):
        while not lx.at_end():
            t = lx.next()
            if t.kind != "NAME":
                raise SasError(f"PROC {self.name} : option inattendue « {lx._show(t)} »", self.line)
            k = t.upper
            if lx.peek().is_op("="):
                lx.next()
                if k in self.header_datasets:
                    self.dsrefs[k] = parse_dsref(lx, allow_in=False)
                    continue
                if k not in self.header_values:
                    raise Unsupported(f"L'option {k}= de PROC {self.name}", self.line)
                self.values[k] = self.read_value(lx)
                continue
            if k not in self.header_flags:
                raise Unsupported(f"L'option {k} de PROC {self.name}", self.line)
            self.flags.add(k)

    def read_value(self, lx):
        t = lx.next()
        if t.kind == "NUM":
            return t.value
        if t.kind == "STR":
            return t.value
        if t.kind == "NAME":
            nxt = lx.peek()
            if nxt.is_op(".") and nxt.pos == t.end:
                lx.next()
                n2 = lx.next()
                return t.value + "." + str(n2.value)
            return t.value
        if t.is_op("("):
            depth = 1
            out = []
            while depth:
                x = lx.next()
                if x.is_op("("):
                    depth += 1
                elif x.is_op(")"):
                    depth -= 1
                    if not depth:
                        break
                elif x.kind == "EOF":
                    raise SasError("Parenthèse non fermée", self.line)
                out.append(x.value)
            return out
        raise SasError(f"PROC {self.name} : valeur d'option invalide", self.line)

    def add(self, text, line, datalines):
        lx = Lexer(text, line)
        if lx.at_end():
            return
        t = lx.peek()
        if t.kind != "NAME":
            raise SasError(f"PROC {self.name} : instruction invalide", line)
        k = t.upper
        if k not in self.statements:
            raise Unsupported(f"L'instruction {k} de PROC {self.name}", line)
        lx.next()
        self.stmts.append((k, lx, line, datalines))

    def stmt(self, kind):
        return [s for s in self.stmts if s[0] == kind]

    def input_table(self, key="DATA"):
        ref = self.dsrefs.get(key)
        if ref is None:
            last = self.session.last_table
            if last is None:
                raise SasError(f"PROC {self.name} : aucune table (DATA= absent et aucune table créée)", self.line)
            ref = DsRef(last, {}, self.line)
        t = self.session.get_table(ref.name, self.line)
        t = apply_input_options(t, ref.options, self.session, self.line)
        for _, lx, line, _ in self.stmt("WHERE"):
            e = ExprParser(lx, where=True).parse()
            t = filter_rows(t, e, self.session)
        self.input_name = ref.name
        return t

    def varlist(self, kind, table, default=None):
        st = self.stmt(kind)
        if not st:
            return default
        toks = []
        for _, lx, line, _ in st:
            toks.extend(read_varlist(lx))
        return expand_varlist(toks, table.columns, self.line)

    def by_list(self, table):
        st = self.stmt("BY")
        if not st:
            return []
        out = []
        for _, lx, line, _ in st:
            desc = False
            while not lx.at_end():
                t = lx.next()
                if t.is_name("DESCENDING"):
                    desc = True
                    continue
                if t.is_name("NOTSORTED"):
                    continue
                if t.is_name("_ALL_", "_NUMERIC_", "_CHARACTER_"):
                    for n in expand_varlist([t.value], table.columns, line):
                        out.append((n, desc))
                    desc = False
                    continue
                if not table.has(t.value):
                    raise SasError(f"La variable BY {t.value} n'est pas dans la table.", line)
                out.append((table.col(t.value).name, desc))
                desc = False
        return out

    def apply_format_label(self, table):
        """FORMAT et LABEL dans la procédure : attributs temporaires sur une copie."""
        st_f = self.stmt("FORMAT")
        st_l = self.stmt("LABEL")
        if not st_f and not st_l:
            return table
        t = table.copy()
        for _, lx, line, _ in st_f:
            pending = []
            from ..datastep import read_one_var
            while not lx.at_end():
                f = lx.try_format()
                if f:
                    spec = F.check_format(f, line)
                    for n in expand_varlist(pending, t.columns, line):
                        t.col(n).format = spec.text()
                    pending = []
                    continue
                v = read_one_var(lx)
                if v is None:
                    raise SasError("FORMAT mal formé", line)
                pending.append(v)
            for n in expand_varlist(pending, t.columns, line) if pending else []:
                t.col(n).format = None
        for _, lx, line, _ in st_l:
            while not lx.at_end():
                name = lx.expect_name()
                lx.expect_op("=")
                txt = lx.next()
                if t.has(name):
                    t.col(name).label = txt.value
        return t

    def execute(self):
        raise NotImplementedError

    def finish(self):
        self.execute()


def check_sorted_by(table, by, name, session):
    """SAS exige des tables triées par les variables BY d'une procédure."""
    if not by or not table.nobs:
        return
    keys = sort_keys(table, by)
    prev = None
    for k in keys:
        if prev is not None and k < prev:
            raise SasError(f"Les variables BY ne sont pas triées correctement dans la table {name.upper()}.")
        prev = k


class _Rev:
    __slots__ = ("k",)

    def __init__(self, k):
        self.k = k

    def __lt__(self, o):
        return self.k > o.k

    def __eq__(self, o):
        return self.k == o.k

    def __hash__(self):
        return hash(self.k)


def sort_keys(table, by):
    cols = []
    for name, desc in by:
        c = table.col(name)
        s = table.df[c.name]
        if c.is_char:
            vals = [V.sort_key_char(v) for v in s]
        else:
            vals = [V.sort_key_num(v) for v in s]
        if desc:
            vals = [_Rev(v) for v in vals]
        cols.append(vals)
    return list(zip(*cols)) if cols else [() for _ in range(table.nobs)]


def groups_by(table, by):
    """[(valeurs BY, sous-table)] dans l'ordre de la table."""
    if not by:
        return [((), table)]
    names = [table.col(n).name for n, _ in by]
    out = []
    cur = None
    start = 0
    rows = list(table.df[names].itertuples(index=False, name=None))
    keys = []
    for r in rows:
        keys.append(tuple((x.rstrip(" ") if isinstance(x, str) else ("." if x != x else x)) for x in r))
    for i, k in enumerate(keys):
        if cur is None:
            cur = k
            start = i
        elif k != cur:
            out.append((rows[start], table.with_df(table.df.iloc[start:i].reset_index(drop=True))))
            cur = k
            start = i
    if cur is not None:
        out.append((rows[start], table.with_df(table.df.iloc[start:].reset_index(drop=True))))
    return out


def display(v, col):
    if col.format:
        return F.format_value(v, col.format)
    if col.is_char:
        return v or ""
    return F.best(v, 12)


def render_table(headers, rows, aligns, title=None):
    """Un tableau texte : en-têtes, une ligne de tirets, des colonnes alignées. Encadré de deux repères ODS
    (retirés du listing) : les destinations HTML, EXCEL, CSV reçoivent le tableau lui-même."""
    from ..ods import END, OutTable, register
    return [register(OutTable(headers, rows, aligns, title))] + _render_text(headers, rows, aligns, title) + [END]


def _render_text(headers, rows, aligns, title=None):
    widths = [len(h) for h in headers]
    for r in rows:
        for i, c in enumerate(r):
            widths[i] = max(widths[i], len(c))
    out = []
    if title:
        out.append(title)
        out.append("")
    def fmt_row(r):
        cells = []
        for i, c in enumerate(r):
            cells.append(c.rjust(widths[i]) if aligns[i] == "R" else c.ljust(widths[i]))
        return "  ".join(cells).rstrip()
    out.append(fmt_row(headers))
    out.append("  ".join("-" * w for w in widths))
    for r in rows:
        out.append(fmt_row(r))
    return out


def by_line(by, key):
    return " ".join(f"{n}={v if isinstance(v, str) else F.best(v, 12)}" for (n, _), v in zip(by, key))
