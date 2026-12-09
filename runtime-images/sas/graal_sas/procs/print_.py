# SPDX-License-Identifier: Apache-2.0
"""PROC PRINT : DATA= (OBS=, FIRSTOBS=), VAR, ID, BY, SUM, NOOBS, LABEL, N. Les N PREMIÈRES
observations (le legacy tirait un échantillon aléatoire)."""

import math

from .. import formats as F
from .base import Proc, by_line, check_sorted_by, display, groups_by, render_table


class ProcPrint(Proc):
    name = "PRINT"
    header_flags = {"NOOBS", "LABEL", "N", "UNIFORM", "DOUBLE", "ROUND", "HEADING", "WIDTH", "BLANKLINE",
                    "SPLIT", "STYLE", "NOSUMLABEL", "OBS"}
    header_values = {"SPLIT", "HEADING", "WIDTH", "ROWS", "OBS", "BLANKLINE", "STYLE", "CONTENTS"}
    statements = {"VAR", "ID", "BY", "SUM", "WHERE", "FORMAT", "LABEL", "PAGEBY", "SUMBY"}

    def execute(self):
        t = self.apply_format_label(self.input_table())
        varnames = self.varlist("VAR", t, default=[c.name for c in t.columns])
        ids = self.varlist("ID", t, default=[])
        sums = self.varlist("SUM", t, default=[])
        by = self.by_list(t)
        check_sorted_by(t, by, self.input_name, self.session)
        use_label = "LABEL" in self.flags or "SPLIT" in self.values
        noobs = "NOOBS" in self.flags or bool(ids)
        obs_label = self.values.get("OBS", "Obs") if isinstance(self.values.get("OBS"), str) else "Obs"
        lines = []
        if t.nobs == 0:
            self.log.note(f"Aucune observation dans la table {self.session.qualify(self.input_name)}.")
            return
        cols = [t.col(n) for n in ids + [v for v in varnames if v.upper() not in {i.upper() for i in ids}
                                          and v.upper() not in {b.upper() for b, _ in by}]]
        obs_no = 0
        for key, g in groups_by(t, by):
            if by:
                lines.append("")
                lines.append(by_line(by, key).center(60).rstrip())
                lines.append("")
            headers = ([] if noobs else [obs_label]) + [
                (c.label if use_label and c.label else c.name) for c in cols]
            aligns = ([] if noobs else ["R"]) + ["L" if c.is_char else "R" for c in cols]
            rows = []
            for r in g.df.itertuples(index=False, name=None):
                obs_no += 1
                cells = [] if noobs else [str(obs_no)]
                rec = dict(zip([c.name for c in g.columns], r))
                for c in cols:
                    cells.append(display(rec[c.name], c).strip() if not c.is_char else display(rec[c.name], c))
                rows.append(cells)
            if sums:
                total = []
                if not noobs:
                    total.append("")
                for c in cols:
                    if c.name.upper() in {s.upper() for s in sums}:
                        vals = [v for v in g.df[c.name] if v == v]
                        s = math.fsum(vals)
                        total.append(display(s, c).strip())
                    else:
                        total.append("")
                rows.append(["=" * max(len(x), 1) if x else "" for x in total])
                rows.append(total)
            lines.extend(render_table(headers, rows, aligns))
            if "N" in self.flags:
                lines.append("")
                lines.append(f"N = {g.nobs}")
        self.session.listing_write(lines, self)
        self.log.note(f"{obs_no} observations ont été lues dans la table {self.session.qualify(self.input_name)}.")
