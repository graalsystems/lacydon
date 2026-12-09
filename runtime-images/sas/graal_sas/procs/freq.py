# SPDX-License-Identifier: Apache-2.0
"""PROC FREQ : tables à une ou plusieurs dimensions (TABLES a a*b (a b)*c), regroupement par valeurs
FORMATÉES (comme SAS), OUT= (COUNT, PERCENT), MISSING, WEIGHT, BY, ORDER=INTERNAL|FREQ|DATA|FORMATTED."""

import math

from .. import formats as F
from .. import values as V
from ..dataset import parse_dsref
from ..errors import SasError, Unsupported
from ..table import Column, Table, expand_varlist
from .base import Proc, by_line, check_sorted_by, groups_by, render_table

TABLE_OPTS = {"NOCUM", "NOPERCENT", "NOROW", "NOCOL", "NOFREQ", "MISSING", "LIST", "SPARSE", "NOPRINT",
              "MISSPRINT", "OUTPCT", "OUTCUM", "NOSPARSE", "CROSSLIST", "FORMAT", "NOWARN"}
STAT_OPTS = {"CHISQ", "EXACT", "MEASURES", "CMH", "AGREE", "RELRISK", "RISKDIFF", "TREND", "BINOMIAL", "FISHER",
             "PLOTS", "ALL", "EXPECTED", "DEVIATION", "CELLCHI2", "TOTPCT"}


class ProcFreq(Proc):
    name = "FREQ"
    header_flags = {"NOPRINT", "NLEVELS", "COMPRESS", "PAGE"}
    header_values = {"ORDER", "FORMCHAR"}
    statements = {"TABLES", "TABLE", "BY", "WEIGHT", "WHERE", "FORMAT", "LABEL", "EXACT", "TEST", "OUTPUT"}

    def execute(self):
        for k in ("EXACT", "TEST", "OUTPUT"):
            if self.stmt(k):
                raise Unsupported(f"L'instruction {k} de PROC FREQ", self.line)
        if "NLEVELS" in self.flags:
            raise Unsupported("PROC FREQ NLEVELS", self.line)
        t = self.apply_format_label(self.input_table())
        order = str(self.values.get("ORDER", "INTERNAL")).upper()
        if order not in ("INTERNAL", "FREQ", "DATA", "FORMATTED"):
            raise SasError(f"ORDER={order} invalide", self.line)
        by = self.by_list(t)
        check_sorted_by(t, by, self.input_name, self.session)
        weight = None
        for _, lx, line, _ in self.stmt("WEIGHT"):
            weight = lx.expect_name()
            if not t.has(weight):
                raise SasError(f"WEIGHT : la variable {weight} n'est pas dans la table", line)
        requests = []
        stmts = self.stmt("TABLES") + self.stmt("TABLE")
        if not stmts:
            bynames = {b.upper() for b, _ in by}
            requests.append(([[c.name] for c in t.columns if c.key not in bynames and c.key != (weight or "").upper()],
                             set(), None))
        for _, lx, line, _ in stmts:
            reqs, opts, out = self._parse_tables(lx, line, t)
            requests.append((reqs, opts, out))
        listing = []
        outs = []
        for key, g in groups_by(t, by):
            if by:
                listing.append("")
                listing.append(by_line(by, key))
            for reqs, opts, out in requests:
                for i, vars_ in enumerate(reqs):
                    counts, nmiss, levels = self._count(g, vars_, weight, "MISSING" in opts, order)
                    if "NOPRINT" not in opts and "NOPRINT" not in self.flags:
                        listing.extend(self._render(g, vars_, counts, nmiss, levels, opts))
                        listing.append("")
                    if out is not None and i == len(reqs) - 1:
                        outs.append((out, g, vars_, counts, levels, opts, key))
        if listing and any(x.strip() for x in listing):
            self.session.listing_write(listing, self)
        by_cols = [t.col(b).copy() for b, _ in by]
        grouped = {}
        for out, g, vars_, counts, levels, opts, key in outs:
            grouped.setdefault(id(out), (out, vars_, opts, []))[3].append((g, counts, levels, key))
        for out, vars_, opts, parts in grouped.values():
            cols = by_cols + [t.col(v).copy() for v in vars_] + [Column("COUNT", "N", 8, None, None, "Frequency Count"),
                                                                Column("PERCENT", "N", 8, None, None, "Percent of Total Frequency")]
            rows = []
            for g, counts, levels, key in parts:
                total = sum(c for k, c in counts.items() if not self._has_missing(k) or "MISSING" in opts)
                for lv in levels:
                    c = counts[lv]
                    raw = self._raw[lv]
                    miss = self._has_missing(lv) and "MISSING" not in opts
                    pct = V.MISSING if miss or total == 0 else c / total * 100.0
                    rows.append(tuple(list(key) + list(raw) + [float(c), pct]))
            self.session.store(out.name, Table.from_rows(cols, rows), out.options, self.line)

    def _has_missing(self, lv):
        return any(m for m in self._miss.get(lv, ()))

    def _parse_tables(self, lx, line, t):
        reqs = []
        terms = []
        while not lx.at_end() and not lx.peek().is_op("/"):
            terms.append(self._factor(lx, line, t))
            while lx.accept_op("*"):
                rhs = self._factor(lx, line, t)
                terms[-1] = [a + b for a in terms[-1] for b in rhs]
        for term in terms:
            reqs.extend(term)
        opts = set()
        out = None
        if lx.accept_op("/"):
            while not lx.at_end():
                o = lx.next()
                k = o.upper if o.kind == "NAME" else o.value
                if k == "OUT":
                    lx.expect_op("=")
                    out = parse_dsref(lx, allow_in=False)
                    continue
                if k in STAT_OPTS:
                    raise Unsupported(f"PROC FREQ TABLES / {k} (tests statistiques)", line)
                if k not in TABLE_OPTS:
                    raise Unsupported(f"PROC FREQ TABLES / {k}", line)
                if k in ("OUTPCT", "OUTCUM", "CROSSLIST", "SPARSE"):
                    raise Unsupported(f"PROC FREQ TABLES / {k}", line)
                if lx.accept_op("="):
                    lx.next()
                opts.add(k)
        return reqs, opts, out

    def _factor(self, lx, line, t):
        if lx.accept_op("("):
            items = []
            while not lx.accept_op(")"):
                name = lx.expect_name()
                if lx.peek().is_op("-"):
                    lx.next()
                    name = name + "-" + lx.expect_name()
                items.extend(expand_varlist([name], t.columns, line))
            return [[x] for x in items]
        name = lx.expect_name()
        if lx.peek().is_op("-"):
            lx.next()
            if lx.peek().is_op("-"):
                lx.next()
                name = name + "--" + lx.expect_name()
            else:
                name = name + "-" + lx.expect_name()
        return [[x] for x in expand_varlist([name], t.columns, line)]

    def _count(self, g, vars_, weight, missing, order):
        cols = [g.col(v) for v in vars_]
        self._raw = getattr(self, "_raw", {})
        self._miss = getattr(self, "_miss", {})
        counts = {}
        first_seen = []
        sortkeys = {}
        nmiss = 0
        wcol = g.df[g.col(weight).name] if weight else None
        names = [c.name for c in cols]
        for i, r in enumerate(g.df[names].itertuples(index=False, name=None)):
            w = 1.0
            if wcol is not None:
                w = wcol.iloc[i]
                if w != w or w < 0:
                    continue
            formatted = []
            miss = []
            for c, x in zip(cols, r):
                ismiss = V.is_missing(x)
                miss.append(ismiss)
                if c.format:
                    formatted.append(F.format_value(x, c.format).strip())
                else:
                    formatted.append(x.rstrip() if isinstance(x, str) else ("." if x != x else F.best(x, 12)))
            k = tuple(formatted)
            if k not in counts:
                counts[k] = 0.0
                first_seen.append(k)
                self._raw[k] = r
                self._miss[k] = tuple(miss)
                sortkeys[k] = tuple((V.sort_key_char(x) if isinstance(x, str) else V.sort_key_num(x)) for x in r)
            counts[k] += w
        levels = list(first_seen)
        if order == "INTERNAL":
            levels.sort(key=lambda k: sortkeys[k])
        elif order == "FORMATTED":
            levels.sort()
        elif order == "FREQ":
            levels.sort(key=lambda k: (-counts[k], sortkeys[k]))
        return counts, nmiss, levels

    def _fmt_pct(self, x):
        return f"{x:.2f}" if x == x else "."

    def _fmt_count(self, c):
        return str(int(c)) if float(c).is_integer() else F.best(c, 12)

    def _render(self, g, vars_, counts, nmiss, levels, opts):
        missing_opt = "MISSING" in opts
        valid = [lv for lv in levels if missing_opt or not self._has_missing(lv)]
        miss_total = sum(counts[lv] for lv in levels if lv not in valid)
        total = sum(counts[lv] for lv in valid)
        if len(vars_) == 1 or "LIST" in opts:
            headers = list(vars_)
            aligns = ["L"] * len(vars_)
            if "NOFREQ" not in opts:
                headers.append("Frequency")
                aligns.append("R")
            if "NOPERCENT" not in opts:
                headers.append("Percent")
                aligns.append("R")
            if "NOCUM" not in opts:
                headers += ["Cumulative Frequency"]
                aligns.append("R")
                if "NOPERCENT" not in opts:
                    headers.append("Cumulative Percent")
                    aligns.append("R")
            rows = []
            cum = 0.0
            for lv in valid:
                c = counts[lv]
                cum += c
                r = list(lv)
                if "NOFREQ" not in opts:
                    r.append(self._fmt_count(c))
                if "NOPERCENT" not in opts:
                    r.append(self._fmt_pct(c / total * 100 if total else V.MISSING))
                if "NOCUM" not in opts:
                    r.append(self._fmt_count(cum))
                    if "NOPERCENT" not in opts:
                        r.append(self._fmt_pct(cum / total * 100 if total else V.MISSING))
                rows.append(r)
            out = render_table(headers, rows, aligns)
            if miss_total:
                out.append(f"Frequency Missing = {self._fmt_count(miss_total)}")
            return out
        # croisement à deux dimensions (les dimensions supplémentaires en strates)
        strata = {}
        for lv in valid:
            strata.setdefault(lv[:-2], []).append(lv)
        out = []
        for st, lvs in strata.items():
            if st:
                out.append("Contrôle : " + ", ".join(f"{v}={x}" for v, x in zip(vars_[:-2], st)))
            rvals = []
            cvals = []
            for lv in lvs:
                if lv[-2] not in rvals:
                    rvals.append(lv[-2])
                if lv[-1] not in cvals:
                    cvals.append(lv[-1])
            sub_total = sum(counts[lv] for lv in lvs)
            headers = [f"{vars_[-2]} \\ {vars_[-1]}"] + cvals + ["Total"]
            rows = []
            for rv in rvals:
                cells = [rv]
                rt = 0.0
                for cv in cvals:
                    c = counts.get(st + (rv, cv), 0.0)
                    rt += c
                    txt = self._fmt_count(c)
                    if "NOPERCENT" not in opts and sub_total:
                        txt += f" ({c / sub_total * 100:.2f}%)"
                    cells.append(txt)
                cells.append(self._fmt_count(rt))
                rows.append(cells)
            tot = ["Total"]
            for cv in cvals:
                tot.append(self._fmt_count(sum(counts.get(st + (rv, cv), 0.0) for rv in rvals)))
            tot.append(self._fmt_count(sub_total))
            rows.append(tot)
            out.extend(render_table(headers, rows, ["L"] + ["R"] * (len(cvals) + 1)))
        if miss_total:
            out.append(f"Frequency Missing = {self._fmt_count(miss_total)}")
        return out
