# SPDX-License-Identifier: Apache-2.0
"""PROC DATASETS (interactive : DELETE, KILL, CHANGE, APPEND, MODIFY … RENAME/LABEL/FORMAT), PROC APPEND
(BASE=, DATA=, FORCE) et PROC DELETE (DATA=)."""

import pandas as pd

from .. import formats as F
from ..dataset import parse_dsref
from ..errors import SasError, Unsupported
from ..lexer import Lexer
from ..table import Column, Table, read_varlist
from .base import Proc


def append_tables(session, base_name, data_t, force, line, log):
    lib, member = session.split_name(base_name)
    library = session.library(lib)
    if not library.exists(member):
        session.store(base_name, data_t, {}, line, note=False)
        log.note(f"La table {lib.upper()}.{member.upper()} n'existait pas : elle est créée depuis DATA=.")
        return
    base = library.get(member)
    rows = []
    for c in base.columns:
        d = data_t.col(c.name)
        if d is None:
            rows.append(pd.Series([("" if c.is_char else float("nan"))] * data_t.nobs, dtype=object if c.is_char else "float64"))
            continue
        if d.type != c.type:
            if not force:
                raise SasError(f"PROC APPEND : la variable {c.name} n'a pas le même type dans BASE= et DATA= "
                               "(employer FORCE).", line)
            rows.append(pd.Series([("" if c.is_char else float("nan"))] * data_t.nobs, dtype=object if c.is_char else "float64"))
            continue
        s = data_t.df[d.name]
        if c.is_char and d.length > c.length:
            if not force:
                raise SasError(f"PROC APPEND : la variable {c.name} est plus longue dans DATA= que dans BASE= "
                               "(employer FORCE).", line)
            s = s.map(lambda v: v[: c.length].rstrip(" "))
        rows.append(s.reset_index(drop=True))
    extra = [c.name for c in data_t.columns if not base.has(c.name)]
    if extra and not force:
        raise SasError(f"PROC APPEND : DATA= contient des variables absentes de BASE= ({', '.join(extra)}) "
                       "(employer FORCE).", line)
    add = pd.DataFrame({c.name: s for c, s in zip(base.columns, rows)}, columns=[c.name for c in base.columns])
    new = base.with_df(pd.concat([base.df, add], ignore_index=True))
    library.put(member, new)
    log.note(f"{data_t.nobs} observations ajoutées à {lib.upper()}.{member.upper()}, qui en compte {new.nobs}.")


class ProcAppend(Proc):
    name = "APPEND"
    header_flags = {"FORCE", "NOWARN", "GETSORT"}
    header_datasets = {"BASE", "DATA", "OUT", "NEW"}
    statements = set()

    def execute(self):
        if "BASE" not in self.dsrefs:
            raise SasError("PROC APPEND exige BASE=", self.line)
        data_ref = self.dsrefs.get("DATA") or self.dsrefs.get("NEW")
        t = self.input_table("DATA" if "DATA" in self.dsrefs else "NEW") if data_ref else self.input_table()
        append_tables(self.session, self.dsrefs["BASE"].name, t, "FORCE" in self.flags, self.line, self.log)


class ProcDelete(Proc):
    name = "DELETE"
    header_flags = set()
    header_datasets = {"DATA", "LIBRARY", "LIB"}
    statements = set()

    def parse_header(self, lx):
        self.targets = []
        while not lx.at_end():
            t = lx.peek()
            if t.is_name("DATA") and lx.peek(1).is_op("="):
                lx.next()
                lx.next()
                while not lx.at_end():
                    self.targets.append(lx.dsname())
                    if lx.peek().is_op("("):
                        raise Unsupported("PROC DELETE avec options de table", self.line)
                break
            raise Unsupported(f"L'option {t.value} de PROC DELETE", self.line)

    def execute(self):
        for n in self.targets:
            lib, m = self.session.split_name(n)
            library = self.session.library(lib)
            if library.exists(m):
                library.delete(m)
                self.log.note(f"Suppression de {lib.upper()}.{m.upper()}.")
            else:
                self.log.warning(f"La table {lib.upper()}.{m.upper()} n'existe pas.")


class ProcDatasets(Proc):
    name = "DATASETS"
    interactive = True
    header_flags = {"NOLIST", "KILL", "NOWARN", "NODETAILS", "DETAILS", "FORCE"}
    header_values = {"LIBRARY", "LIB", "DD", "MEMTYPE", "MT"}
    header_datasets = set()
    statements = {"DELETE", "CHANGE", "APPEND", "MODIFY", "RENAME", "LABEL", "FORMAT", "INFORMAT", "SAVE",
                  "COPY", "CONTENTS", "REPAIR", "AGE", "EXCHANGE", "INDEX", "IC", "AUDIT", "RUN", "SELECT",
                  "EXCLUDE"}

    def __init__(self, session, lx, line):
        super().__init__(session, lx, line)
        self.lib = str(self.values.get("LIBRARY", self.values.get("LIB", "WORK")))
        self.modify = None
        if "KILL" in self.flags:
            library = self.session.library(self.lib)
            for m in list(library.members()):
                library.delete(m)
            self.log.note(f"Bibliothèque {self.lib.upper()} vidée (KILL).")

    def add(self, text, line, datalines):
        lx = Lexer(text, line)
        if lx.at_end():
            return
        k = lx.next().upper
        library = self.session.library(self.lib)
        if k == "RUN":
            self.modify = None
            return
        if k not in self.statements:
            raise Unsupported(f"L'instruction {k} de PROC DATASETS", line)
        if k == "DELETE":
            names = read_varlist(lx, stop_ops=(";", "/"))
            for n in names:
                if library.exists(n):
                    library.delete(n)
                    self.log.note(f"Suppression de {self.lib.upper()}.{n.upper()}.")
                else:
                    self.log.warning(f"La table {self.lib.upper()}.{n.upper()} n'existe pas.")
            return
        if k == "SAVE":
            names = {n.upper() for n in read_varlist(lx, stop_ops=(";", "/"))}
            for m in list(library.members()):
                if m.upper() not in names:
                    library.delete(m)
            return
        if k == "CHANGE":
            while not lx.at_end():
                old = lx.expect_name()
                lx.expect_op("=")
                new = lx.expect_name()
                t = library.get(old)
                library.put(new, t)
                library.delete(old)
                self.log.note(f"{self.lib.upper()}.{old.upper()} renommée en {new.upper()}.")
            return
        if k == "APPEND":
            base = data = None
            force = False
            while not lx.at_end():
                key = lx.expect_name().upper()
                if key == "FORCE":
                    force = True
                    continue
                lx.expect_op("=")
                ref = parse_dsref(lx, allow_in=False)
                if key == "BASE":
                    base = ref
                elif key in ("DATA", "NEW"):
                    data = ref
            if base is None or data is None:
                raise SasError("APPEND exige BASE= et DATA=", line)
            from ..dataset import apply_input_options
            t = apply_input_options(self.session.get_table(self._q(data.name), line), data.options, self.session, line)
            append_tables(self.session, self._q(base.name), t, force, line, self.log)
            return
        if k == "MODIFY":
            self.modify = lx.dsname()
            if not library.exists(self.modify):
                raise SasError(f"MODIFY : la table {self.lib.upper()}.{self.modify.upper()} n'existe pas.", line)
            return
        if k in ("RENAME", "LABEL", "FORMAT", "INFORMAT"):
            if self.modify is None:
                raise SasError(f"{k} exige une instruction MODIFY préalable", line)
            t = library.get(self.modify).copy()
            if k == "RENAME":
                pairs = {}
                while not lx.at_end():
                    old = lx.expect_name()
                    lx.expect_op("=")
                    pairs[old] = lx.expect_name()
                t = t.rename(pairs)
            elif k == "LABEL":
                while not lx.at_end():
                    name = lx.expect_name()
                    lx.expect_op("=")
                    v = lx.next()
                    col = t.col(name)
                    if col is None:
                        raise SasError(f"LABEL : variable {name} inconnue", line)
                    col.label = v.value if v.kind == "STR" else None
            else:
                pending = []
                from ..datastep import read_one_var
                while not lx.at_end():
                    f = lx.try_format()
                    if f:
                        spec = F.check_format(f, line) if k == "FORMAT" else F.parse_spec(f)
                        for n in pending:
                            col = t.col(n)
                            if k == "FORMAT":
                                col.format = spec.text()
                            else:
                                col.informat = spec.text()
                        pending = []
                        continue
                    v = read_one_var(lx)
                    if v is None:
                        raise SasError(f"{k} mal formé", line)
                    pending.append(v)
                for n in pending:
                    if k == "FORMAT":
                        t.col(n).format = None
                    else:
                        t.col(n).informat = None
            library.put(self.modify, Table(t.columns, t.df, t.label))
            return
        if k == "CONTENTS":
            raise Unsupported("CONTENTS dans PROC DATASETS (employer PROC CONTENTS)", line)
        raise Unsupported(f"L'instruction {k} de PROC DATASETS", line)

    def _q(self, name):
        return name if "." in name else f"{self.lib}.{name}"

    def execute(self):
        pass
