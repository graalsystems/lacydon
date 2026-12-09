# SPDX-License-Identifier: Apache-2.0
"""PROC TRANSPOSE : BY, ID, IDLABEL, VAR, PREFIX=, SUFFIX=, NAME=, LABEL=, LET, DELIMITER=."""

import re

from .. import formats as F
from .. import values as V
from ..errors import SasError, Unsupported
from ..table import Column, Table, expand_varlist, read_varlist
from .base import Proc, check_sorted_by, groups_by


def valid_name(s):
    s = re.sub(r"[^A-Za-z0-9_]", "_", s.strip())
    if not s:
        s = "_"
    if s[0].isdigit():
        s = "_" + s
    return s[:32]


class ProcTranspose(Proc):
    name = "TRANSPOSE"
    header_flags = {"LET"}
    header_values = {"PREFIX", "SUFFIX", "NAME", "LABEL", "DELIMITER", "DELIM"}
    header_datasets = {"DATA", "OUT"}
    statements = {"BY", "ID", "IDLABEL", "VAR", "WHERE", "FORMAT", "LABEL", "COPY"}

    def execute(self):
        if self.stmt("COPY"):
            raise Unsupported("L'instruction COPY de PROC TRANSPOSE", self.line)
        t = self.apply_format_label(self.input_table())
        by = self.by_list(t)
        check_sorted_by(t, by, self.input_name, self.session)
        ids = self.varlist("ID", t, default=[])
        idlabel = self.varlist("IDLABEL", t, default=[])
        excluded = {b.upper() for b, _ in by} | {i.upper() for i in ids} | {i.upper() for i in idlabel}
        vars_ = self.varlist("VAR", t, default=[c.name for c in t.columns if not c.is_char and c.key not in excluded])
        prefix = str(self.values.get("PREFIX", "")) if "PREFIX" in self.values else None
        suffix = str(self.values.get("SUFFIX", ""))
        name_col = str(self.values.get("NAME", "_NAME_"))
        label_col = str(self.values.get("LABEL", "_LABEL_"))
        delim = str(self.values.get("DELIMITER", self.values.get("DELIM", "")))
        char_out = any(t.col(v).is_char for v in vars_)
        has_labels = any(t.col(v).label for v in vars_)
        groups = groups_by(t, by)
        # noms des colonnes de sortie
        out_names = []
        out_labels = {}
        per_group = []
        maxn = 0
        for key, g in groups:
            if ids:
                names_in_group = []
                for r in g.df[[g.col(i).name for i in ids]].itertuples(index=False, name=None):
                    parts = []
                    for i, x in zip(ids, r):
                        c = g.col(i)
                        parts.append(F.format_value(x, c.format).strip() if c.format else
                                     (x.strip() if isinstance(x, str) else F.best(x, 12)))
                    raw = delim.join(parts)
                    nm = valid_name((prefix or "") + raw + suffix)
                    names_in_group.append(nm)
                if len({n.upper() for n in names_in_group}) != len(names_in_group) and "LET" not in self.flags:
                    raise SasError("PROC TRANSPOSE : la valeur ID apparaît deux fois dans le même groupe BY "
                                   "(employer LET).", self.line)
                for k, nm in enumerate(names_in_group):
                    if nm.upper() not in {o.upper() for o in out_names}:
                        out_names.append(nm)
                    if idlabel:
                        out_labels.setdefault(nm.upper(), str(g.df[g.col(idlabel[0]).name].iloc[k]).strip())
                per_group.append((key, g, names_in_group))
            else:
                maxn = max(maxn, g.nobs)
                per_group.append((key, g, None))
        if not ids:
            out_names = [f"{prefix if prefix is not None else 'COL'}{i + 1}{suffix}" for i in range(maxn)]
        cols = [t.col(b).copy() for b, _ in by] + [Column(name_col, "C", 8, None, None, "NAME OF FORMER VARIABLE")]
        if has_labels:
            cols.append(Column(label_col, "C", 40, None, None, "LABEL OF FORMER VARIABLE"))
        fmt = None
        if len(vars_) and all(t.col(v).format == t.col(vars_[0]).format for v in vars_) and not char_out:
            fmt = t.col(vars_[0]).format
        clen = max([t.col(v).length for v in vars_ if t.col(v).is_char] + [8]) if char_out else 8
        for nm in out_names:
            cols.append(Column(nm, "C" if char_out else "N", clen, fmt, None, out_labels.get(nm.upper())))
        rows = []
        upper_pos = {nm.upper(): i for i, nm in enumerate(out_names)}
        for key, g, names_in_group in per_group:
            for v in vars_:
                col = g.col(v)
                vals = list(g.df[col.name])
                cells = [("" if char_out else V.MISSING)] * len(out_names)
                for k, x in enumerate(vals):
                    pos = upper_pos[names_in_group[k].upper()] if names_in_group is not None else k
                    if char_out and not isinstance(x, str):
                        x = "" if x != x else F.best(x, 12)
                    cells[pos] = x
                row = list(key) + [col.name] + ([col.label or ""] if has_labels else []) + cells
                rows.append(tuple(row))
        # longueur de _NAME_
        cols[len(by)].length = max([len(v) for v in vars_] + [8])
        out = Table.from_rows(cols, rows)
        target = self.dsrefs.get("OUT")
        name = target.name if target else self.session.next_data_name()
        self.session.store(name, out, target.options if target else {}, self.line)
