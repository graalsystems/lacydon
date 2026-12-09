# SPDX-License-Identifier: Apache-2.0
"""Noms de tables, options de table (KEEP=, DROP=, RENAME=, WHERE=, FIRSTOBS=, OBS=, IN=, LABEL=) et
filtres WHERE évalués sur les lignes d'une table."""

import pandas as pd

from .errors import SasError, Unsupported
from .expr import ExprCompiler, ExprParser
from .table import Table, expand_varlist, read_varlist

DS_OPTIONS = {"KEEP", "DROP", "RENAME", "WHERE", "FIRSTOBS", "OBS", "IN", "LABEL"}
IGNORED_OPTIONS = {"COMPRESS", "REUSE", "BUFSIZE", "BUFNO", "SORTEDBY", "REPLACE", "ENCODING", "GENMAX", "TYPE",
                   "INDEX", "POINTOBS", "SPILL", "OUTREP"}


class DsRef:
    def __init__(self, name, options=None, line=None):
        self.name = name
        self.options = options or {}
        self.line = line

    def __repr__(self):
        return f"DsRef({self.name},{self.options})"


def parse_dsref(lx, allow_in=True):
    line = lx.line
    name = lx.dsname()
    opts = {}
    if lx.peek().is_op("("):
        lx.next()
        while not lx.accept_op(")"):
            key = lx.expect_name("Option de table").upper()
            if key in IGNORED_OPTIONS:
                lx.expect_op("=")
                if lx.accept_op("("):
                    depth = 1
                    while depth:
                        t = lx.next()
                        if t.is_op("("):
                            depth += 1
                        elif t.is_op(")"):
                            depth -= 1
                        elif t.kind == "EOF":
                            raise SasError("Option de table non fermée", line)
                else:
                    lx.next()
                continue
            if key not in DS_OPTIONS:
                raise Unsupported(f"L'option de table {key}=", line)
            lx.expect_op("=")
            if key in ("KEEP", "DROP"):
                paren = bool(lx.accept_op("("))
                stop_names = () if paren else tuple(DS_OPTIONS | IGNORED_OPTIONS)
                toks = read_varlist(lx, stop_ops=(")",), stop_names=stop_names)
                if paren:
                    lx.expect_op(")")
                opts[key] = toks
            elif key == "RENAME":
                lx.expect_op("(")
                pairs = {}
                while not lx.accept_op(")"):
                    old = lx.expect_name()
                    lx.expect_op("=")
                    new = lx.expect_name()
                    pairs[old] = new
                opts[key] = pairs
            elif key == "WHERE":
                lx.expect_op("(")
                opts[key] = ExprParser(lx, where=True).parse()
                lx.expect_op(")")
            elif key in ("FIRSTOBS", "OBS"):
                t = lx.next()
                if t.kind == "NUM":
                    opts[key] = int(t.value)
                elif t.is_name("MAX"):
                    opts[key] = None
                else:
                    raise SasError(f"{key}= attend un entier", line)
            elif key == "IN":
                if not allow_in:
                    raise SasError("IN= n'est permis que sur une table lue par SET ou MERGE", line)
                opts[key] = lx.expect_name()
            elif key == "LABEL":
                t = lx.next()
                opts[key] = t.value
    return DsRef(name, opts, line)


class RowEnv:
    """Environnement de compilation d'une expression évaluée sur une ligne d'une table."""

    class _V:
        __slots__ = ("name", "slot", "type", "length")

        def __init__(self, name, slot, type_, length):
            self.name, self.slot, self.type, self.length = name, slot, type_, length

    def __init__(self, table, session, what="WHERE"):
        self.table = table
        self.session = session
        self.what = what
        self.data_notes = []
        self.notes = {}

    def var(self, name):
        i = self.table._index.get(name.upper())
        if i is None:
            raise SasError(f"{self.what} : la variable {name} n'est pas dans la table.")
        c = self.table.columns[i]
        return self._V(c.name, i, c.type, c.length)

    def first_last(self, kind, name):
        raise SasError(f"{kind}.{name} n'est pas permis dans {self.what}")

    def array(self, name):
        return None

    def is_array(self, name):
        return False

    def of_list(self, items):
        names = expand_varlist(items, self.table.columns)
        return [self.var(n) for n in names]

    def note_once(self, msg):
        self.notes[msg] = self.notes.get(msg, 0) + 1

    def runtime_note(self, msg):
        self.notes[msg] = self.notes.get(msg, 0) + 1

    def register_lag(self, *a):
        raise SasError(f"LAG/DIF ne sont pas permis dans {self.what}")


def where_mask(table, node, session, what="WHERE"):
    env = RowEnv(table, session, what)
    fn = ExprCompiler(env).compile(node).fn
    from .values import truth
    return [truth(fn(row)) for row in table.df.itertuples(index=False, name=None)]


def filter_rows(table, node, session, what="WHERE"):
    if not table.nobs:
        return table
    mask = where_mask(table, node, session, what)
    return table.with_df(table.df[pd.Series(mask, index=table.df.index)].reset_index(drop=True))


def apply_input_options(table, opts, session, line=None, global_obs=True):
    t = table
    keep = opts.get("KEEP")
    drop = opts.get("DROP")
    ren = opts.get("RENAME")
    keep_names = expand_varlist(keep, t.columns, line) if keep else None
    drop_names = expand_varlist(drop, t.columns, line) if drop else None
    if ren:
        for old in ren:
            if not t.has(old):
                raise SasError(f"RENAME= : la variable {old} n'est pas dans la table.", line)
        t = t.rename(ren)
        rmap = {k.upper(): v for k, v in ren.items()}
        if keep_names:
            keep_names = [rmap.get(n.upper(), n) for n in keep_names]
        if drop_names:
            drop_names = [rmap.get(n.upper(), n) for n in drop_names]
    if "WHERE" in opts:
        t = filter_rows(t, opts["WHERE"], session, "WHERE=")
    if keep_names is not None or drop_names is not None:
        names = [c.name for c in t.columns]
        if keep_names is not None:
            ks = {n.upper() for n in keep_names}
            names = [n for n in names if n.upper() in ks]
        if drop_names is not None:
            ds = {n.upper() for n in drop_names}
            names = [n for n in names if n.upper() not in ds]
        t = t.select(names)
    first = opts.get("FIRSTOBS", 1) or 1
    obs = opts.get("OBS", "unset")
    if obs == "unset" and global_obs:
        obs = session.options.get("OBS")
        if session.options.get("FIRSTOBS", 1) != 1 and "FIRSTOBS" not in opts:
            first = session.options.get("FIRSTOBS", 1)
    if obs == "unset":
        obs = None
    if first != 1 or obs is not None:
        end = obs if obs is not None else len(t.df)
        t = t.with_df(t.df.iloc[first - 1:end].reset_index(drop=True))
    return t


def apply_output_options(table, opts, session, line=None):
    t = table
    if "WHERE" in opts:
        t = filter_rows(t, opts["WHERE"], session, "WHERE=")
    keep = opts.get("KEEP")
    drop = opts.get("DROP")
    if keep or drop:
        names = [c.name for c in t.columns]
        if keep:
            ks = {n.upper() for n in expand_varlist(keep, t.columns, line)}
            names = [n for n in names if n.upper() in ks]
        if drop:
            ds = {n.upper() for n in expand_varlist(drop, t.columns, line)}
            names = [n for n in names if n.upper() not in ds]
        t = t.select(names)
    if opts.get("RENAME"):
        t = t.rename(opts["RENAME"])
    if opts.get("LABEL"):
        t.label = opts["LABEL"]
    return t
