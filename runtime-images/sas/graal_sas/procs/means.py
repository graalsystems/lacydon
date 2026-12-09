# SPDX-License-Identifier: Apache-2.0
"""PROC MEANS et PROC SUMMARY : statistiques descriptives, CLASS (toutes les combinaisons et _TYPE_,
ou NWAY), BY, FREQ, OUTPUT OUT= (stat=, stat(var)=, AUTONAME). Centiles selon la définition 5 de SAS
(la définition par défaut), écart-type d'échantillon (VARDEF=DF)."""

import itertools
import math
import re

from .. import formats as F
from .. import values as V
from ..errors import SasError, Unsupported
from ..table import Column, Table, expand_varlist, read_varlist
from .base import Proc, by_line, check_sorted_by, groups_by, render_table

STATS = {"N", "NMISS", "MEAN", "STD", "STDDEV", "VAR", "MIN", "MAX", "RANGE", "SUM", "MEDIAN", "P1", "P5", "P10",
         "P20", "P25", "P30", "P40", "P50", "P60", "P70", "P75", "P80", "P90", "P95", "P99", "Q1", "Q3", "USS", "CSS",
         "CV", "STDERR", "MODE", "QRANGE", "SKEWNESS", "SKEW", "KURTOSIS", "KURT", "SUMWGT"}
DEFAULT_STATS = ["N", "MEAN", "STD", "MIN", "MAX"]
LABELS = {"N": "N", "NMISS": "N Miss", "MEAN": "Mean", "STD": "Std Dev", "VAR": "Variance", "MIN": "Minimum",
          "MAX": "Maximum", "RANGE": "Range", "SUM": "Sum", "MEDIAN": "Median", "USS": "USS", "CSS": "CSS",
          "CV": "Coeff of Variation", "STDERR": "Std Error", "MODE": "Mode", "QRANGE": "Quartile Range",
          "SKEWNESS": "Skewness", "KURTOSIS": "Kurtosis", "SUMWGT": "Sum Weights", "Q1": "Lower Quartile",
          "Q3": "Upper Quartile"}


AUTONAMES = {"N": "N", "NMISS": "NMiss", "MEAN": "Mean", "STD": "StdDev", "VAR": "Var", "MIN": "Min", "MAX": "Max",
             "RANGE": "Range", "SUM": "Sum", "MEDIAN": "Median", "Q1": "Q1", "Q3": "Q3", "CV": "CV",
             "STDERR": "StdErr", "USS": "USS", "CSS": "CSS", "MODE": "Mode", "QRANGE": "QRange",
             "SKEWNESS": "Skew", "KURTOSIS": "Kurt", "SUMWGT": "SumWgt"}


def canon(stat):
    s = stat.upper()
    return {"STDDEV": "STD", "SKEW": "SKEWNESS", "KURT": "KURTOSIS", "P50": "MEDIAN", "P25": "Q1",
            "P75": "Q3"}.get(s, s)


def pctl(xs, p):
    """Définition 5 de SAS (PCTLDEF=5)."""
    n = len(xs)
    if n == 0:
        return V.MISSING
    np_ = n * p
    j = int(math.floor(np_ + 1e-12))
    g = np_ - j
    if g > 1e-12:
        return xs[min(j, n - 1)]
    if j <= 0:
        return xs[0]
    if j >= n:
        return xs[-1]
    return (xs[j - 1] + xs[j]) / 2.0


def compute(stat, vals, nmiss, freq_total):
    xs = vals
    n = len(xs)
    s = canon(stat)
    if s == "N":
        return float(n)
    if s == "NMISS":
        return float(nmiss)
    if s == "SUMWGT":
        return float(n)
    if n == 0:
        return V.MISSING
    if s == "SUM":
        return math.fsum(xs)
    mean = math.fsum(xs) / n
    if s == "MEAN":
        return mean
    if s == "MIN":
        return min(xs)
    if s == "MAX":
        return max(xs)
    if s == "RANGE":
        return max(xs) - min(xs)
    if s == "USS":
        return math.fsum(x * x for x in xs)
    css = math.fsum((x - mean) ** 2 for x in xs)
    if s == "CSS":
        return css
    if s in ("STD", "VAR", "CV", "STDERR"):
        if n < 2:
            return V.MISSING
        var = css / (n - 1)
        if s == "VAR":
            return var
        std = math.sqrt(var)
        if s == "STD":
            return std
        if s == "STDERR":
            return std / math.sqrt(n)
        return std / mean * 100 if mean != 0 else V.MISSING
    sx = sorted(xs)
    if s == "MEDIAN":
        return pctl(sx, 0.5)
    if s == "Q1":
        return pctl(sx, 0.25)
    if s == "Q3":
        return pctl(sx, 0.75)
    if s == "QRANGE":
        return pctl(sx, 0.75) - pctl(sx, 0.25)
    m = re.fullmatch(r"P(\d+)", s)
    if m:
        return pctl(sx, int(m.group(1)) / 100.0)
    if s == "MODE":
        counts = {}
        for x in sx:
            counts[x] = counts.get(x, 0) + 1
        best = max(counts.values())
        if best == 1 and n > 1:
            return V.MISSING
        return min(k for k, c in counts.items() if c == best)
    if s == "SKEWNESS":
        if n < 3:
            return V.MISSING
        sd = math.sqrt(css / (n - 1))
        if sd == 0:
            return V.MISSING
        return n / ((n - 1) * (n - 2)) * math.fsum(((x - mean) / sd) ** 3 for x in xs)
    if s == "KURTOSIS":
        if n < 4:
            return V.MISSING
        sd = math.sqrt(css / (n - 1))
        if sd == 0:
            return V.MISSING
        m4 = math.fsum(((x - mean) / sd) ** 4 for x in xs)
        return (n * (n + 1) / ((n - 1) * (n - 2) * (n - 3)) * m4
                - 3 * (n - 1) ** 2 / ((n - 2) * (n - 3)))
    raise Unsupported(f"La statistique {stat}")


class ProcMeans(Proc):
    name = "MEANS"
    default_print = True
    header_flags = STATS | {"NOPRINT", "NWAY", "MISSING", "NOLABELS", "PRINT", "DESCENDTYPES", "CHARTYPE",
                            "NONOBS", "PRINTALLTYPES", "NOTRAP", "FW", "MAXDEC"}
    header_values = {"MAXDEC", "FW", "VARDEF", "PCTLDEF", "ORDER", "QMETHOD", "ALPHA"}
    statements = {"VAR", "CLASS", "BY", "OUTPUT", "FREQ", "WEIGHT", "WHERE", "FORMAT", "LABEL", "TYPES", "WAYS",
                  "ID"}

    def execute(self):
        for k in ("WEIGHT", "TYPES", "WAYS", "ID"):
            if self.stmt(k):
                raise Unsupported(f"L'instruction {k} de PROC {self.name}", self.line)
        if str(self.values.get("VARDEF", "DF")).upper() != "DF":
            raise Unsupported(f"PROC {self.name} VARDEF={self.values['VARDEF']}", self.line)
        if "PCTLDEF" in self.values and int(self.values["PCTLDEF"]) != 5:
            raise Unsupported(f"PROC {self.name} PCTLDEF={int(self.values['PCTLDEF'])}", self.line)
        if str(self.values.get("ORDER", "UNFORMATTED")).upper() not in ("UNFORMATTED", "INTERNAL"):
            raise Unsupported(f"PROC {self.name} ORDER={self.values['ORDER']}", self.line)
        t = self.apply_format_label(self.input_table())
        by = self.by_list(t)
        check_sorted_by(t, by, self.input_name, self.session)
        classes = []
        class_missing = "MISSING" in self.flags
        for _, lx, line, _ in self.stmt("CLASS"):
            toks = read_varlist(lx, stop_ops=(";", "/"))
            if lx.accept_op("/"):
                while not lx.at_end():
                    o = lx.next()
                    if o.is_name("MISSING"):
                        class_missing = True
                    elif o.is_name("ORDER") or o.is_name("MLF") or o.is_name("PRELOADFMT") or o.is_name("EXCLUSIVE"):
                        raise Unsupported(f"CLASS / {o.upper}", line)
            classes.extend(expand_varlist(toks, t.columns, line))
        bynames = {b.upper() for b, _ in by}
        clsnames = {c.upper() for c in classes}
        varnames = self.varlist("VAR", t, default=[c.name for c in t.columns if not c.is_char
                                                    and c.key not in bynames and c.key not in clsnames])
        for v in varnames:
            if t.col(v).is_char:
                raise SasError(f"La variable {v} de VAR est caractère ; PROC {self.name} n'analyse que des numériques.",
                               self.line)
        freq_var = None
        for _, lx, line, _ in self.stmt("FREQ"):
            freq_var = lx.expect_name()
        stats_req = [canon(s) for s in self.flags if s in STATS]
        order = [s for s in ["N", "NMISS", "MEAN", "STD", "VAR", "MIN", "MAX", "RANGE", "SUM", "MEDIAN", "Q1", "Q3",
                             "QRANGE", "USS", "CSS", "CV", "STDERR", "MODE", "SKEWNESS", "KURTOSIS", "SUMWGT"]
                 if s in stats_req] + sorted(s for s in stats_req if re.fullmatch(r"P\d+", s))
        print_stats = order or DEFAULT_STATS
        outputs = [self._parse_output(lx, line, varnames) for _, lx, line, _ in self.stmt("OUTPUT")]
        nway = "NWAY" in self.flags
        out_rows = {i: [] for i in range(len(outputs))}
        listing = []
        maxdec = self.values.get("MAXDEC")
        for key, g in groups_by(t, by):
            cells = self._cells(g, classes, class_missing, nway)
            if by:
                listing.append("")
                listing.append(by_line(by, key))
            # impression : la combinaison complète seulement
            full = (1 << len(classes)) - 1
            if self.prints():
                rows = []
                headers = [c for c in classes] + (["N Obs"] if classes else []) + ["Variable"] + \
                          [LABELS.get(s, s) for s in print_stats]
                aligns = ["L"] * len(classes) + (["R"] if classes else []) + ["L"] + ["R"] * len(print_stats)
                for typ, cvals, sub, nobs in cells:
                    if typ != full:
                        continue
                    first = True
                    for v in varnames:
                        vals, nm = self._values(sub, v, freq_var)
                        r = []
                        if classes:
                            r = [self._show_class(t, c, cv) if first else "" for c, cv in zip(classes, cvals)]
                            r.append(str(int(nobs)) if first else "")
                        r.append(v)
                        for s in print_stats:
                            r.append(self._fmt_stat(compute(s, vals, nm, nobs), s, maxdec))
                        rows.append(r)
                        first = False
                title = f"Procédure {self.name.capitalize()}"
                listing.extend(render_table(headers, rows, aligns))
            for oi, (dsref, specs, default_long) in enumerate(outputs):
                for typ, cvals, sub, nobs in cells:
                    if default_long:
                        for s in ["N", "MIN", "MAX", "MEAN", "STD"]:
                            row = list(key) + list(cvals) + [float(typ), float(nobs), s]
                            for v in varnames:
                                vals, nm = self._values(sub, v, freq_var)
                                row.append(compute(s, vals, nm, nobs))
                            out_rows[oi].append(row)
                    else:
                        row = list(key) + list(cvals) + [float(typ), float(nobs)]
                        for stat, var, outname in specs:
                            vals, nm = self._values(sub, var, freq_var)
                            row.append(compute(stat, vals, nm, nobs))
                        out_rows[oi].append(row)
        if self.prints() and listing:
            self.session.listing_write(listing, self)
        for oi, (dsref, specs, default_long) in enumerate(outputs):
            cols = [t.col(b).copy() for b, _ in by] + [t.col(c).copy() for c in classes] + \
                   [Column("_TYPE_", "N", 8), Column("_FREQ_", "N", 8)]
            if default_long:
                cols.append(Column("_STAT_", "C", 8))
                cols.extend(Column(v, "N", 8, t.col(v).format, None, t.col(v).label) for v in varnames)
            else:
                for stat, var, outname in specs:
                    src = t.col(var)
                    fmt = src.format if stat not in ("N", "NMISS", "VAR", "CSS", "USS", "CV", "SKEWNESS", "KURTOSIS") else None
                    cols.append(Column(outname, "N", 8, fmt, None, src.label if outname.upper() == var.upper() else None))
            table = Table.from_rows(cols, [tuple(r) for r in out_rows[oi]])
            self.session.store(dsref.name, table, dsref.options, self.line)

    def prints(self):
        return self.default_print and "NOPRINT" not in self.flags or "PRINT" in self.flags

    def _show_class(self, t, c, v):
        col = t.col(c)
        if col.format:
            return F.format_value(v, col.format).strip()
        return v if isinstance(v, str) else F.best(v, 12)

    def _fmt_stat(self, x, stat, maxdec):
        if x != x:
            return "."
        if canon(stat) in ("N", "NMISS"):
            return str(int(x))
        if maxdec is not None:
            return F.fixed(x, None, int(maxdec)).strip()
        return F.best(x, 12)

    def _values(self, sub, var, freq_var):
        col = sub.col(var)
        s = sub.df[col.name]
        if freq_var:
            fq = sub.df[sub.col(freq_var).name]
            vals = []
            nm = 0
            for x, f in zip(s, fq):
                k = int(f) if f == f and f > 0 else 0
                if x != x:
                    nm += k
                else:
                    vals.extend([float(x)] * k)
            return vals, nm
        vals = [float(x) for x in s if x == x]
        return vals, len(s) - len(vals)

    def _cells(self, g, classes, class_missing, nway):
        """[(type, valeurs de classe, sous-table, _FREQ_)] dans l'ordre de SAS : _TYPE_ croissant, puis
        valeurs de classe triées (manquant en tête)."""
        k = len(classes)
        df = g.df
        if classes:
            cols = [g.col(c) for c in classes]
            keys = []
            mask = []
            for r in df[[c.name for c in cols]].itertuples(index=False, name=None):
                miss = any(V.is_missing(x) for x in r)
                mask.append(class_missing or not miss)
                kk = []
                for c, x in zip(cols, r):
                    if c.format:
                        kk.append(F.format_value(x, c.format).strip())
                    else:
                        kk.append(x.rstrip() if isinstance(x, str) else x)
                keys.append(tuple(kk))
            import pandas as pd
            m = pd.Series(mask, index=df.index)
            df = df[m]
            keys = [kk for kk, ok in zip(keys, mask) if ok]
            sub_all = g.with_df(df.reset_index(drop=True))
        else:
            keys = [() for _ in range(len(df))]
            sub_all = g
        types = [(1 << k) - 1] if nway else list(range(1 << k))
        raws = list(sub_all.df[[g.col(c).name for c in classes]].itertuples(index=False, name=None)) if classes else []
        out = []
        for typ in types:
            bits = [(typ >> (k - 1 - i)) & 1 for i in range(k)]
            groups = {}
            reps = {}
            for idx, kk in enumerate(keys):
                gk = tuple(v if b else None for v, b in zip(kk, bits))
                groups.setdefault(gk, []).append(idx)
                if gk not in reps:
                    reps[gk] = list(raws[idx]) if classes else []
            def sk(gk):
                rep = reps[gk]
                out_k = []
                for v, b, c in zip(rep, bits, classes):
                    if not b:
                        out_k.append((0, 0))
                    elif isinstance(v, str):
                        out_k.append((1, v.rstrip()))
                    else:
                        out_k.append(V.sort_key_num(v))
                return tuple(out_k)
            if not keys and typ == 0:
                out.append((typ, [("" if g.col(c).is_char else V.MISSING) for c in classes], sub_all.with_df(sub_all.df.iloc[0:0]), 0))
                continue
            for gk in sorted(groups, key=sk):
                idxs = groups[gk]
                sub = sub_all.with_df(sub_all.df.iloc[idxs].reset_index(drop=True))
                rep = reps[gk]
                cvals = []
                for v, b, c in zip(rep, bits, classes):
                    if b:
                        cvals.append(v)
                    else:
                        cvals.append("" if g.col(c).is_char else V.MISSING)
                out.append((typ, cvals, sub, len(idxs)))
        return out

    def _parse_output(self, lx, line, varnames):
        dsref = None
        specs = []
        autoname = False
        any_stat = False
        from ..dataset import parse_dsref
        pending = []
        while not lx.at_end():
            t = lx.peek()
            if t.is_op("/"):
                lx.next()
                while not lx.at_end():
                    o = lx.next()
                    if o.is_name("AUTONAME"):
                        autoname = True
                    elif o.is_name("AUTOLABEL", "INHERIT", "NOINHERIT", "KEEPLEN"):
                        pass
                    else:
                        raise Unsupported(f"OUTPUT / {o.value}", line)
                break
            name = lx.expect_name().upper()
            if name == "OUT":
                lx.expect_op("=")
                dsref = parse_dsref(lx, allow_in=False)
                continue
            if canon(name) not in {canon(s) for s in STATS}:
                raise Unsupported(f"OUTPUT {name}=", line)
            stat = canon(name)
            any_stat = True
            vars_ = list(varnames)
            if lx.accept_op("("):
                toks = read_varlist(lx, stop_ops=(")",))
                lx.expect_op(")")
                vars_ = toks
            lx.expect_op("=")
            names = []
            while lx.peek().kind == "NAME" and not lx.peek(1).is_op("=", "(") and not lx.peek().is_op("/"):
                names.append(lx.next().value)
            pending.append((stat, vars_, names))
        if dsref is None:
            from ..dataset import DsRef
            dsref = DsRef(self.session.next_data_name(), {}, line)
        if not any_stat:
            return (dsref, [], True)
        used = set()
        for stat, vars_, names in pending:
            for i, v in enumerate(vars_):
                if i < len(names):
                    outname = names[i]
                elif autoname:
                    outname = f"{v}_{AUTONAMES.get(stat, stat)}"
                elif not names:
                    outname = v
                else:
                    continue
                if outname.upper() in used:
                    if autoname or names:
                        raise SasError(f"OUTPUT : le nom {outname} est employé deux fois", line)
                    self.log.warning(f"OUTPUT : la variable {outname} existe déjà ; la statistique {stat} n'est pas écrite.")
                    continue
                used.add(outname.upper())
                specs.append((stat, v, outname))
        return (dsref, specs, False)


class ProcSummary(ProcMeans):
    name = "SUMMARY"
    default_print = False
