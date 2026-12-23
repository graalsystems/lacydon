# SPDX-License-Identifier: Apache-2.0
"""PROC DATASETS (interactive: DELETE, KILL, CHANGE, APPEND, MODIFY … RENAME/LABEL/FORMAT), PROC APPEND
(BASE=, DATA=, FORCE) and PROC DELETE (DATA=)."""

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
        log.note(f"The table {lib.upper()}.{member.upper()} did not exist: it is created from DATA=.")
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
                raise SasError(f"PROC APPEND: variable {c.name} does not have the same type in BASE= and DATA= "
                               "(use FORCE).", line)
            rows.append(pd.Series([("" if c.is_char else float("nan"))] * data_t.nobs, dtype=object if c.is_char else "float64"))
            continue
        s = data_t.df[d.name]
        if c.is_char and d.length > c.length:
            if not force:
                raise SasError(f"PROC APPEND: variable {c.name} is longer in DATA= than in BASE= "
                               "(use FORCE).", line)
            s = s.map(lambda v: v[: c.length].rstrip(" "))
        rows.append(s.reset_index(drop=True))
    extra = [c.name for c in data_t.columns if not base.has(c.name)]
    if extra and not force:
        raise SasError(f"PROC APPEND: DATA= contains variables absent from BASE= ({', '.join(extra)}) "
                       "(use FORCE).", line)
    add = pd.DataFrame({c.name: s for c, s in zip(base.columns, rows)}, columns=[c.name for c in base.columns])
    new = base.with_df(pd.concat([base.df, add], ignore_index=True))
    library.put(member, new)
    log.note(f"{data_t.nobs} observations added to {lib.upper()}.{member.upper()}, which now has {new.nobs}.")


class ProcAppend(Proc):
    name = "APPEND"
    header_flags = {"FORCE", "NOWARN", "GETSORT"}
    header_datasets = {"BASE", "DATA", "OUT", "NEW"}
    statements = set()

    def execute(self):
        if "BASE" not in self.dsrefs:
            raise SasError("PROC APPEND requires BASE=", self.line)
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
                        raise Unsupported("PROC DELETE with table options", self.line)
                break
            raise Unsupported(f"The {t.value} option of PROC DELETE", self.line)

    def execute(self):
        for n in self.targets:
            lib, m = self.session.split_name(n)
            library = self.session.library(lib)
            if library.exists(m):
                library.delete(m)
                self.log.note(f"Deleting {lib.upper()}.{m.upper()}.")
            else:
                self.log.warning(f"The table {lib.upper()}.{m.upper()} does not exist.")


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
            self.log.note(f"Library {self.lib.upper()} emptied (KILL).")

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
            raise Unsupported(f"The {k} statement of PROC DATASETS", line)
        if k == "DELETE":
            names = read_varlist(lx, stop_ops=(";", "/"))
            for n in names:
                if library.exists(n):
                    library.delete(n)
                    self.log.note(f"Deleting {self.lib.upper()}.{n.upper()}.")
                else:
                    self.log.warning(f"The table {self.lib.upper()}.{n.upper()} does not exist.")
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
                self.log.note(f"{self.lib.upper()}.{old.upper()} renamed to {new.upper()}.")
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
                raise SasError("APPEND requires BASE= and DATA=", line)
            from ..dataset import apply_input_options
            t = apply_input_options(self.session.get_table(self._q(data.name), line), data.options, self.session, line)
            append_tables(self.session, self._q(base.name), t, force, line, self.log)
            return
        if k == "MODIFY":
            self.modify = lx.dsname()
            if not library.exists(self.modify):
                raise SasError(f"MODIFY: the table {self.lib.upper()}.{self.modify.upper()} does not exist.", line)
            return
        if k in ("RENAME", "LABEL", "FORMAT", "INFORMAT"):
            if self.modify is None:
                raise SasError(f"{k} requires a preceding MODIFY statement", line)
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
                        raise SasError(f"LABEL: unknown variable {name}", line)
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
                        raise SasError(f"Malformed {k}", line)
                    pending.append(v)
                for n in pending:
                    if k == "FORMAT":
                        t.col(n).format = None
                    else:
                        t.col(n).informat = None
            library.put(self.modify, Table(t.columns, t.df, t.label))
            return
        if k == "CONTENTS":
            raise Unsupported("CONTENTS in PROC DATASETS (use PROC CONTENTS)", line)
        raise Unsupported(f"The {k} statement of PROC DATASETS", line)

    def _q(self, name):
        return name if "." in name else f"{self.lib}.{name}"

    def execute(self):
        pass
