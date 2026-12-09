# SPDX-License-Identifier: Apache-2.0
"""PROC TABULATE : tableaux croisés de statistiques.

Pris en charge : ``DATA=``, ``OUT=``, ``MISSING``, ``FORMAT=``, ``ORDER=`` ; ``CLASS`` (plusieurs instructions,
``/ MISSING ORDER= DESCENDING``) ; ``VAR`` ; ``TABLE [page,] [ligne,] colonne / BOX= RTS= MISSTEXT=`` avec
``*`` (croisement), blanc (concaténation), parenthèses, ``ALL``, ``F=``/``FORMAT=`` dans un croisement,
libellés ``='Texte'`` ; statistiques ``N NMISS SUM MEAN MIN MAX RANGE STD VAR MEDIAN PCTN PCTSUM ROWPCTN
COLPCTN ROWPCTSUM COLPCTSUM`` ; ``KEYLABEL`` ; ``BY`` ; ``WHERE`` ; ``FORMAT`` ; ``LABEL`` ; ``CLASSLEV`` et
``KEYWORD`` (style seulement : sans effet). Cosmétiques acceptées sans effet : ``NOSEPS NOTRAP TRAP
CONTENTS= FORMCHAR(…)= STYLE=``, ``TABLE / RTS= INDENT= ROW= NOCONTINUED STYLE=``, ``CLASS|VAR / STYLE=``.

Sémantique SAS : ORDER=UNFORMATTED par défaut, regroupement sur la valeur formatée ; une observation dont
une variable CLASS est manquante est exclue de toute la procédure, sauf MISSING ; statistique par défaut SUM
(variable d'analyse) ou N ; format des cellules 12.2 par défaut ; pourcentages en POURCENT (×100) ; PCTN et
PCTSUM rapportés à la page (tout le tableau d'un groupe BY sans dimension page), ROWPCT* à la ligne, COLPCT*
à la colonne ; seules les combinaisons de classes présentes dans les données font une ligne ou une colonne ;
une cellule sans observation vaut manquant (MISSTEXT=).

Rendu (choix documenté) : un tableau 2D aplati — une colonne de titre par position d'élément de la dimension
ligne (son en-tête = le libellé de la variable de classe à cette position), une colonne par chemin de la
dimension colonne, dont l'en-tête joint les libellés par « / » (``Région / Est / Ventes / Sum``) ; BOX= devient
la légende du tableau ; une page = un tableau, titré par ses libellés.

OUT= : variables BY, toutes les variables CLASS, ``_TYPE_`` (un chiffre par variable CLASS), ``_PAGE_``,
``_TABLE_``, puis une colonne par statistique (``var_Sum``, ``N``, ``PctN_<type du dénominateur>``,
``var_PctSum_<type>``) ; une ligne par combinaison de classes d'un TABLE (ordre des lignes : celui du tableau).

Refusé par son nom (code 3) : dénominateurs ``PCTN<…>``, ``PRINTMISS``, ``CONDENSE``, CLASS ``MLF
PRELOADFMT EXCLUSIVE``, ``FREQ``, ``WEIGHT``, ``CLASSDATA=``, les statistiques absentes de la liste."""

import itertools

from .. import formats as F
from .. import values as V
from ..errors import SasError, Unsupported
from ..table import Column, Table, expand_varlist, read_varlist
from .base import Proc, by_line, check_sorted_by, groups_by, render_table
from .means import compute as stat_compute
from .report import skip_style

STATS = {"N", "NMISS", "SUM", "MEAN", "MIN", "MAX", "RANGE", "STD", "STDDEV", "VAR", "MEDIAN", "PCTN", "PCTSUM",
         "ROWPCTN", "COLPCTN", "ROWPCTSUM", "COLPCTSUM"}
REFUSED_STATS = {"REPPCTN", "REPPCTSUM", "PAGEPCTN", "PAGEPCTSUM", "CSS", "USS", "CV", "STDERR", "LCLM", "UCLM",
                 "CLM", "T", "PROBT", "KURTOSIS", "KURT", "SKEWNESS", "SKEW", "SUMWGT", "MODE", "P1", "P5", "P10",
                 "P25", "P50", "P75", "P90", "P95", "P99", "Q1", "Q3", "QRANGE"}
STAT_LABEL = {"N": "N", "NMISS": "NMiss", "SUM": "Sum", "MEAN": "Mean", "MIN": "Min", "MAX": "Max",
              "RANGE": "Range", "STD": "Std", "VAR": "Var", "MEDIAN": "Median", "PCTN": "PctN", "PCTSUM": "PctSum",
              "ROWPCTN": "RowPctN", "COLPCTN": "ColPctN", "ROWPCTSUM": "RowPctSum", "COLPCTSUM": "ColPctSum"}
OUT_NAME = {"N": "N", "NMISS": "NMiss", "SUM": "Sum", "MEAN": "Mean", "MIN": "Min", "MAX": "Max", "RANGE": "Range",
            "STD": "Std", "VAR": "Var", "MEDIAN": "Median"}
COSMETIC_FLAGS = {"NOSEPS", "NOTRAP", "TRAP"}
COSMETIC_VALUES = {"CONTENTS"}
TABLE_COSMETIC = {"NOCONTINUED", "INDENT", "ROW", "CONTENTS"}


def _canon(s):
    return "STD" if s == "STDDEV" else s


class ProcTabulate(Proc):
    name = "TABULATE"
    header_datasets = {"DATA", "OUT"}
    statements = {"CLASS", "VAR", "TABLE", "TABLES", "KEYLABEL", "BY", "WHERE", "FORMAT", "LABEL", "CLASSLEV",
                  "KEYWORD", "FREQ", "WEIGHT"}

    def parse_header(self, lx):
        from ..dataset import parse_dsref
        while not lx.at_end():
            t = lx.next()
            if t.kind != "NAME":
                raise SasError(f"PROC TABULATE : option inattendue « {lx._show(t)} »", self.line)
            k = t.upper
            if k == "STYLE":
                skip_style(lx, self.line, "PROC TABULATE")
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
                elif k == "FORMAT":
                    f = lx.try_format()
                    if not f:
                        raise SasError("PROC TABULATE FORMAT= : format attendu", self.line)
                    self.values[k] = F.check_format(f, self.line).text()
                elif k == "ORDER":
                    v = lx.expect_name("Valeur de ORDER=").upper()
                    self.values[k] = self._order(v)
                elif k in COSMETIC_VALUES:
                    self.read_value(lx)
                else:
                    raise Unsupported(f"L'option {k}= de PROC TABULATE", self.line)
                continue
            if k == "MISSING" or k in COSMETIC_FLAGS:
                self.flags.add(k)
                continue
            raise Unsupported(f"L'option {k} de PROC TABULATE", self.line)

    def _order(self, v):
        v = {"UNFORMATTED": "INTERNAL"}.get(v, v)
        if v not in ("INTERNAL", "FORMATTED", "DATA", "FREQ"):
            raise SasError(f"ORDER={v} invalide (INTERNAL, UNFORMATTED, FORMATTED, DATA, FREQ)", self.line)
        return v

    # --- instructions ---------------------------------------------------------------------------------
    def _classes(self, t):
        classes = []      # [nom]
        opts = {}         # NOM → {missing, order, descending}
        for _, lx, line, _ in self.stmt("CLASS"):
            toks = read_varlist(lx, stop_ops=(";", "/"))
            names = expand_varlist(toks, t.columns, line)
            o = {"missing": False, "order": None, "descending": False}
            if lx.accept_op("/"):
                while not lx.at_end():
                    x = lx.next()
                    k = x.upper if x.kind == "NAME" else x.value
                    if k == "MISSING":
                        o["missing"] = True
                    elif k == "ORDER":
                        lx.expect_op("=")
                        o["order"] = self._order(lx.expect_name("Valeur de ORDER=").upper())
                    elif k == "DESCENDING":
                        o["descending"] = True
                    elif k == "ASCENDING":
                        o["descending"] = False
                    elif k == "STYLE":
                        skip_style(lx, line, "CLASS")
                    else:
                        raise Unsupported(f"PROC TABULATE CLASS / {k}", line)
            for n in names:
                if n.upper() not in opts:
                    classes.append(t.col(n).name)
                opts[n.upper()] = o
        return classes, opts

    def _vars(self, t):
        out = []
        for _, lx, line, _ in self.stmt("VAR"):
            toks = read_varlist(lx, stop_ops=(";", "/"))
            if lx.accept_op("/"):
                while not lx.at_end():
                    x = lx.next()
                    if x.is_name("STYLE"):
                        skip_style(lx, line, "VAR")
                    else:
                        raise Unsupported(f"PROC TABULATE VAR / {x.value}", line)
            for n in expand_varlist(toks, t.columns, line):
                c = t.col(n)
                if c.is_char:
                    raise SasError(f"La variable {c.name} de VAR est caractère ; PROC TABULATE n'analyse que des "
                                   "numériques.", line)
                if c.name.upper() not in {v.upper() for v in out}:
                    out.append(c.name)
        return out

    def _keylabels(self):
        kl = {}
        for _, lx, line, _ in self.stmt("KEYLABEL"):
            while not lx.at_end():
                k = lx.expect_name("Mot-clé").upper()
                lx.expect_op("=")
                v = lx.next()
                if v.kind != "STR":
                    raise SasError("KEYLABEL : libellé entre guillemets attendu", line)
                kl[_canon(k)] = v.value
        return kl

    # --- l'expression TABLE ---------------------------------------------------------------------------
    def _parse_table(self, lx, line):
        dims = [self._dim(lx, line)]
        while lx.accept_op(","):
            dims.append(self._dim(lx, line))
        if len(dims) > 3:
            raise SasError("TABLE : au plus trois dimensions (page, ligne, colonne)", line)
        opts = {"BOX": None, "MISSTEXT": None}
        if lx.accept_op("/"):
            while not lx.at_end():
                x = lx.next()
                if x.kind != "NAME":
                    raise SasError(f"TABLE / : option inattendue « {lx._show(x)} »", line)
                k = x.upper
                if k == "BOX":
                    lx.expect_op("=")
                    if lx.peek().is_op("[", "{"):
                        raise Unsupported("TABLE / BOX=[…] (boîte stylée)", line)
                    v = lx.next()
                    if v.kind == "STR":
                        opts["BOX"] = v.value
                    elif v.kind == "NAME" and v.upper == "_PAGE_":
                        opts["BOX"] = "_PAGE_"
                    elif v.kind == "NAME":
                        opts["BOX"] = ("VAR", v.value)
                    else:
                        raise SasError("TABLE / BOX= : texte attendu", line)
                elif k == "MISSTEXT":
                    lx.expect_op("=")
                    v = lx.next()
                    if v.kind != "STR":
                        raise SasError("TABLE / MISSTEXT= : texte attendu", line)
                    opts["MISSTEXT"] = v.value
                elif k == "RTS" or k == "RTSPACE":
                    lx.expect_op("=")
                    lx.next()
                elif k == "STYLE":
                    skip_style(lx, line, "TABLE")
                elif k in TABLE_COSMETIC:
                    if lx.accept_op("="):
                        lx.next()
                elif k == "FORMAT_PRECEDENCE":
                    lx.expect_op("=")
                    v = lx.expect_name().upper()
                    if v != "COLUMN":
                        raise Unsupported(f"TABLE / FORMAT_PRECEDENCE={v}", line)
                else:
                    raise Unsupported(f"PROC TABULATE TABLE / {k}", line)
        if not lx.at_end():
            raise SasError(f"TABLE : « {lx._show(lx.peek())} » inattendu", line)
        return dims, opts

    def _dim(self, lx, line):
        terms = []
        while not lx.at_end() and not lx.peek().is_op(",", "/", ")"):
            terms.append(self._term(lx, line))
        if not terms:
            raise SasError("TABLE : dimension vide", line)
        return ("concat", terms)

    def _term(self, lx, line):
        f = [self._factor(lx, line)]
        while lx.accept_op("*"):
            f.append(self._factor(lx, line))
        return ("cross", f)

    def _factor(self, lx, line):
        if lx.accept_op("("):
            d = self._dim(lx, line)
            lx.expect_op(")")
            if lx.peek().is_op("="):
                raise Unsupported("TABLE : libellé d'un groupe entre parenthèses", line)
            return d
        t = lx.next()
        if t.kind != "NAME":
            raise SasError(f"TABLE : élément attendu, trouvé « {lx._show(t)} »", line)
        k = t.upper
        if k in ("F", "FORMAT") and lx.peek().is_op("="):
            lx.next()
            f = lx.try_format()
            if not f:
                raise SasError("TABLE : format attendu après F=", line)
            return ("elem", "fmt", F.check_format(f, line).text(), None)
        if lx.peek().is_op("<"):
            raise Unsupported(f"TABLE : dénominateur {k}<…>", line)
        if k in ("STYLE", "S") and lx.peek().is_op("=", "("):
            skip_style(lx, line, "TABLE")
            return ("elem", "noop", None, None)
        label = None
        if lx.peek().is_op("=") and lx.peek(1).kind == "STR":
            lx.next()
            label = lx.next().value
        return ("elem", "name", t.value, label)

    def _paths(self, node, classes, vars_, line):
        kind = node[0]
        if kind == "concat":
            out = []
            for x in node[1]:
                out.extend(self._paths(x, classes, vars_, line))
            return out
        if kind == "cross":
            acc = [[]]
            for x in node[1]:
                sub = self._paths(x, classes, vars_, line)
                acc = [a + b for a in acc for b in sub]
            return acc
        _, ek, name, label = node
        if ek == "fmt":
            return [[{"k": "fmt", "fmt": name}]]
        if ek == "noop":
            return [[]]
        u = name.upper()
        if u in {c.upper() for c in classes}:
            return [[{"k": "class", "var": next(c for c in classes if c.upper() == u), "label": label}]]
        if u in {v.upper() for v in vars_}:
            return [[{"k": "var", "var": next(v for v in vars_ if v.upper() == u), "label": label}]]
        if u == "ALL":
            return [[{"k": "all", "label": label}]]
        if u in STATS:
            return [[{"k": "stat", "stat": _canon(u), "label": label}]]
        if u in REFUSED_STATS:
            raise Unsupported(f"PROC TABULATE : la statistique {u}", line)
        raise SasError(f"TABLE : la variable {name} n'est ni dans CLASS ni dans VAR (ni une statistique).", line)

    # --- exécution -------------------------------------------------------------------------------------
    def execute(self):
        for k in ("FREQ", "WEIGHT"):
            if self.stmt(k):
                raise Unsupported(f"L'instruction {k} de PROC TABULATE", self.line)
        t = self.apply_format_label(self.input_table())
        by = self.by_list(t)
        check_sorted_by(t, by, self.input_name, self.session)
        classes, copts = self._classes(t)
        vars_ = self._vars(t)
        self.keylabels = self._keylabels()
        for _, lx, line, _ in self.stmt("CLASSLEV") + self.stmt("KEYWORD"):
            while not lx.at_end():
                x = lx.next()
                if x.is_name("STYLE"):
                    skip_style(lx, line, "CLASSLEV")
        tables = []
        for _, lx, line, _ in self.stmt("TABLE") + self.stmt("TABLES"):
            dims, opts = self._parse_table(lx, line)
            paths = [self._paths(d, classes, vars_, line) for d in dims]
            while len(paths) < 3:
                paths.insert(0, [[]])
                dims.insert(0, None)
            self._check(paths, line)
            tables.append((paths, dims, opts, line))
        if not tables:
            raise SasError("PROC TABULATE : instruction TABLE attendue", self.line)
        self.classes, self.vars_list = classes, vars_
        self.default_fmt = self.values.get("FORMAT", "12.2")
        self.order = self.values.get("ORDER", "INTERNAL")
        missing_all = "MISSING" in self.flags
        out_ref = self.dsrefs.get("OUT")
        listing = []
        out_records = []
        out_stats = []
        pages_no = {}
        for key, g in groups_by(t, by):
            df = g.df
            n = len(df)
            raw = {c.upper(): list(df[g.col(c).name]) for c in classes}
            keep = list(range(n))
            for c in classes:
                if missing_all or copts[c.upper()]["missing"]:
                    continue
                vals = raw[c.upper()]
                keep = [i for i in keep if not V.is_missing(vals[i])]
            if not keep:
                self.log.note("PROC TABULATE : aucune observation à tabuler" + (f" ({by_line(by, key)})" if by else "")
                              + " ; pas de tableau.")
                continue
            self.raw = raw
            self.vals = {v.upper(): list(df[g.col(v).name]) for v in vars_}
            self.levels = {c.upper(): self._levels(g.col(c), raw[c.upper()], keep, copts[c.upper()]) for c in classes}
            if by:
                listing.append("")
                listing.append(by_line(by, key))
            for ti, (paths, dims, opts, line) in enumerate(tables, 1):
                for page_label, pidx, prow, cells in self._one_table(paths, dims, opts, keep, line):
                    pno = pages_no[ti] = pages_no.get(ti, 0) + 1
                    listing.extend(self._render(page_label, prow, cells, opts, paths))
                    listing.append("")
                    if out_ref is not None:
                        self._collect(out_records, out_stats, key, ti, pno, cells, classes)
        if listing:
            self.session.listing_write(listing, self)
        if out_ref is not None:
            cols = [t.col(b).copy() for b, _ in by] + [t.col(c).copy() for c in classes] + [
                Column("_TYPE_", "C", max(len(classes), 1)), Column("_PAGE_", "N", 8), Column("_TABLE_", "N", 8)]
            fmts = {}
            for name, fmt in out_stats:
                fmts[name] = fmt
            cols += [Column(name, "N", 8) for name, _ in out_stats]
            rows = []
            for rec in out_records:
                r = list(rec["by"]) + [rec["class"].get(c.upper(), "" if t.col(c).is_char else V.MISSING)
                                       for c in classes]
                r += [rec["type"], float(rec["page"]), float(rec["table"])]
                r += [rec["stats"].get(name, V.MISSING) for name, _ in out_stats]
                rows.append(tuple(r))
            self.session.store(out_ref.name, Table.from_rows(cols, rows), out_ref.options, self.line)
        self.log.note(f"{t.nobs} observations ont été lues dans la table {self.session.qualify(self.input_name)}.")

    def _check(self, paths, line):
        stat_dims = set()
        for d, ps in enumerate(paths):
            for p in ps:
                if any(e["k"] == "stat" for e in p):
                    stat_dims.add(d)
                if sum(1 for e in p if e["k"] == "stat") > 1:
                    raise SasError("TABLE : deux statistiques croisées dans une même cellule", line)
                if sum(1 for e in p if e["k"] == "var") > 1:
                    raise SasError("TABLE : deux variables d'analyse croisées dans une même cellule", line)
                seen = set()
                for e in p:
                    if e["k"] == "class":
                        if e["var"].upper() in seen:
                            raise SasError(f"TABLE : la variable {e['var']} est croisée avec elle-même", line)
                        seen.add(e["var"].upper())
        if len(stat_dims) > 1:
            raise SasError("TABLE : des statistiques dans plus d'une dimension", line)
        for pp, rp, cp in itertools.product(*paths):
            cell = pp + rp + cp
            if sum(1 for e in cell if e["k"] == "var") > 1:
                raise SasError("TABLE : plusieurs variables d'analyse pour une même cellule", line)
            if sum(1 for e in cell if e["k"] == "stat") > 1:
                raise SasError("TABLE : plusieurs statistiques pour une même cellule", line)
            classes = [e["var"].upper() for e in cell if e["k"] == "class"]
            if len(classes) != len(set(classes)):
                raise SasError("TABLE : une variable de classe apparaît dans deux dimensions d'une même cellule",
                               line)

    def _levels(self, col, vals, keep, o):
        fmt = col.format
        key, first, count, rep = {}, {}, {}, {}
        for i in keep:
            v = vals[i]
            if fmt:
                s = F.format_value(v, fmt).strip()
            elif isinstance(v, str):
                s = v.rstrip()
            else:
                s = F.best(v, 12)
            key[i] = s
            if s not in first:
                first[s] = len(first)
                rep[s] = i
                count[s] = 0
            count[s] += 1
        order = o["order"] or self.values.get("ORDER", "INTERNAL")

        def internal(k):
            v = vals[rep[k]]
            return V.sort_key_char(v) if isinstance(v, str) else V.sort_key_num(v)
        if order == "INTERNAL":
            sk = internal
        elif order == "DATA":
            sk = first.get
        elif order == "FREQ":
            sk = lambda k: (-count[k], internal(k))
        else:
            sk = lambda k: k
        lv = sorted(first, key=sk)
        if o["descending"]:
            lv.reverse()
        return {"key": key, "rank": {k: n for n, k in enumerate(lv)}, "rep": rep, "fmt": fmt}

    def _expand(self, node, idxs, line):
        """Développe une dimension sur les données : [(éléments, niveaux des classes, observations)] dans
        l'ordre de SAS — un croisement ``a*(b c)`` emboîte b et c sous chaque niveau de a ; seuls les
        niveaux présents dans ``idxs`` font une ligne ou une colonne."""
        if node is None:
            return [([], [], idxs)]
        kind = node[0]
        if kind == "concat":
            out = []
            for x in node[1]:
                out.extend(self._expand(x, idxs, line))
            return out
        if kind == "cross":
            acc = [([], [], idxs)]
            for f in node[1]:
                acc = [(p + p2, c + c2, s2) for p, c, s in acc for p2, c2, s2 in self._expand(f, s, line)]
            return acc
        elems = self._paths(node, self.classes, self.vars_list, line)[0]
        if not elems:
            return [([], [], idxs)]
        e = elems[0]
        if e["k"] != "class":
            return [([e], [], idxs)]
        lv = self.levels[e["var"].upper()]
        groups = {}
        for i in idxs:
            groups.setdefault(lv["key"][i], []).append(i)
        return [([e], [k], groups[k]) for k in sorted(groups, key=lv["rank"].get)]

    def _labels(self, path, combo):
        """[(libellé, niveau ?, libellé de la classe)] des éléments d'un chemin développé."""
        return [(a.strip() if isinstance(a, str) else a, b, c.strip() if isinstance(c, str) else c)
                for a, b, c in self._labels_raw(path, combo)]

    def _labels_raw(self, path, combo):
        out = []
        it = iter(combo)
        for e in path:
            if e["k"] == "class":
                lv = next(it)
                out.append((lv, e["var"], self._class_label(e)))
            elif e["k"] == "all":
                out.append((e["label"] if e["label"] is not None else self.keylabels.get("ALL", "All"), None, None))
            elif e["k"] == "var":
                out.append((e["label"] if e["label"] is not None else self._var_label(e["var"]), None, None))
            elif e["k"] == "stat":
                out.append((e["label"] if e["label"] is not None else
                            self.keylabels.get(e["stat"], STAT_LABEL[e["stat"]]), None, None))
        return out

    def _class_label(self, e):
        if e["label"] is not None:
            return e["label"]
        c = self.input_table_obj.col(e["var"])
        return c.label or c.name

    def _var_label(self, v):
        c = self.input_table_obj.col(v)
        return c.label or c.name

    def input_table(self, key="DATA"):
        t = super().input_table(key)
        self.input_table_obj = t
        return t

    def apply_format_label(self, table):
        t = super().apply_format_label(table)
        self.input_table_obj = t
        return t

    def _one_table(self, paths, dims, opts, keep, line):
        any_stat = any(e["k"] == "stat" for ps in paths for p in ps for e in p)
        pdim, rdim, cdim = dims
        for pp, pcombo, pidx in self._expand(pdim, keep, line):
            rows = self._expand(rdim, pidx, line)
            colsx = self._expand(cdim, pidx, line)
            cells = []
            for rp, rcombo, ridx in rows:
                rset = set(ridx)
                line_cells = []
                for cp, ccombo, cidx in colsx:
                    cell_idx = [i for i in cidx if i in rset]
                    line_cells.append(self._cell(pp, rp, cp, pcombo, rcombo, ccombo, pidx, ridx, cidx, cell_idx,
                                                 line))
                cells.append(((rp, rcombo), line_cells))
            page_label = " / ".join(y for x, _, cname in self._labels(pp, pcombo) for y in (cname, x) if y) \
                if pp else ""
            yield page_label, pidx, (rows, colsx, any_stat), cells

    def _cell(self, pp, rp, cp, pcombo, rcombo, ccombo, pidx, ridx, cidx, idx, line):
        cell = pp + rp + cp
        var = next((e["var"] for e in cell if e["k"] == "var"), None)
        stat = next((e["stat"] for e in cell if e["k"] == "stat"), None) or ("SUM" if var else "N")
        fmt = None
        for p in (cp, rp, pp):
            f = next((e["fmt"] for e in reversed(p) if e["k"] == "fmt"), None)
            if f:
                fmt = f
                break
        fmt = fmt or self.default_fmt
        classes = {}
        for p, combo in ((pp, pcombo), (rp, rcombo), (cp, ccombo)):
            it = iter(combo)
            for e in p:
                if e["k"] == "class":
                    lv = next(it)
                    classes[e["var"].upper()] = (lv, self.levels[e["var"].upper()]["rep"][lv])
        info = {"var": var, "stat": stat, "fmt": fmt, "classes": classes,
                "ptype": [e["var"].upper() for e in pp if e["k"] == "class"],
                "rtype": [e["var"].upper() for e in rp if e["k"] == "class"],
                "ctype": [e["var"].upper() for e in cp if e["k"] == "class"]}
        if not idx:
            info["value"] = V.MISSING
            info["empty"] = True
            return info
        info["empty"] = False
        if stat in ("NMISS", "SUM", "MEAN", "MIN", "MAX", "RANGE", "STD", "VAR", "MEDIAN", "PCTSUM", "ROWPCTSUM",
                    "COLPCTSUM") and var is None:
            raise SasError(f"TABLE : la statistique {stat} demande une variable d'analyse (VAR)", line)

        def values(ix):
            vals = self.vals[var.upper()]
            xs = [float(vals[i]) for i in ix if vals[i] == vals[i]]
            return xs, len(ix) - len(xs)

        def count(ix):
            if var is None:
                return float(len(ix))
            return float(len(values(ix)[0]))

        def total(ix):
            xs, _ = values(ix)
            return stat_compute("SUM", xs, 0, len(ix)) if xs else V.MISSING
        if stat in ("PCTN", "ROWPCTN", "COLPCTN", "PCTSUM", "ROWPCTSUM", "COLPCTSUM"):
            den_idx = {"PCT": pidx, "ROW": ridx, "COL": cidx}[stat[:3] if stat[:3] in ("ROW", "COL") else "PCT"]
            if stat.endswith("PCTN"):
                num, den = count(idx), count(den_idx)
            else:
                num, den = total(idx), total(den_idx)
            info["value"] = num / den * 100.0 if (num == num and den == den and den != 0) else V.MISSING
            info["den"] = {"PCT": info["ptype"], "ROW": info["ptype"] + info["rtype"],
                           "COL": info["ptype"] + info["ctype"]}[stat[:3] if stat[:3] in ("ROW", "COL") else "PCT"]
            return info
        if var is None:
            info["value"] = float(len(idx))
            return info
        xs, nm = values(idx)
        info["value"] = stat_compute(stat, xs, nm, len(idx))
        return info

    # --- rendu ----------------------------------------------------------------------------------------
    def _render(self, page_label, prow, cells, opts, paths):
        rows, colsx, any_stat = prow
        rlabels = [self._labels(rp, rcombo) for rp, rcombo, _ in rows]
        width = max((len(x) for x in rlabels), default=0)
        heads = []
        for pos in range(width):
            names = []
            for lab in rlabels:
                if pos < len(lab) and lab[pos][2] is not None and lab[pos][2] not in names:
                    names.append(lab[pos][2])
            heads.append(" / ".join(n for n in names if n))
        all_rows_var = all(any(e["k"] == "var" for e in rp) for rp, _, _ in rows) if rows else False
        no_row_var = not any(any(e["k"] == "var" for e in rp) for rp, _, _ in rows)
        page_var = any(e["k"] == "var" for p in paths[0] for e in p)
        for cp, ccombo, _ in colsx:
            parts = []
            for lab, cls, cname in self._labels(cp, ccombo):
                if cls is not None:
                    if cname:
                        parts.append(cname)
                parts.append(lab)
            if not any_stat:
                has_var = any(e["k"] == "var" for e in cp) or all_rows_var or page_var
                if has_var or no_row_var:
                    parts.append(self.keylabels.get("SUM" if has_var else "N", "Sum" if has_var else "N"))
            heads.append(" / ".join(p for p in parts if p))
        box = opts["BOX"]
        if box == "_PAGE_":
            box = page_label
        elif isinstance(box, tuple):
            box = self._var_label(box[1])
        misstext = opts["MISSTEXT"]
        body = []
        for (rp, rcombo), line_cells in cells:
            lab = [x for x, _, _ in self._labels(rp, rcombo)]
            r = lab + [""] * (width - len(lab))
            for info in line_cells:
                v = info["value"]
                if v != v:
                    r.append(misstext if misstext is not None else F.format_value(v, info["fmt"], align=False).strip())
                else:
                    r.append(F.format_value(v, info["fmt"], align=False).strip())
            body.append(r)
        aligns = ["L"] * width + ["R"] * len(colsx)
        title = page_label or None
        if box:
            title = f"{title} — {box}" if title else box
        return render_table(heads, body, aligns, title)

    # --- OUT= -----------------------------------------------------------------------------------------
    def _collect(self, records, stats, bykey, table_no, page_no, cells, classes):
        order = [c.upper() for c in classes]
        index = {}
        for rec in records:
            if rec["table"] == table_no and rec["page"] == page_no:
                index[rec["key"]] = rec
        for _, line_cells in cells:
            for info in line_cells:
                if info["empty"]:
                    continue
                cls = info["classes"]
                key = tuple(sorted(cls))
                key = tuple((k, cls[k][0]) for k in sorted(cls, key=order.index))
                rec = index.get(key)
                if rec is None:
                    rec = {"key": key, "by": bykey, "table": table_no, "page": page_no,
                           "type": "".join("1" if c in cls else "0" for c in order) or "0",
                           "class": {k: _clean(self.raw[k][cls[k][1]]) for k in cls}, "stats": {}}
                    index[key] = rec
                    records.append(rec)
                stat, var = info["stat"], info["var"]
                if stat in OUT_NAME:
                    name = OUT_NAME[stat] if var is None else f"{var}_{OUT_NAME[stat]}"
                else:
                    den = "".join("1" if c in info["den"] else "0" for c in order) or "0"
                    base = "PctN" if stat.endswith("PCTN") else "PctSum"
                    name = f"{base}_{den}" if var is None else f"{var}_{base}_{den}"
                if name.upper() not in {n.upper() for n, _ in stats}:
                    stats.append((name, info["fmt"]))
                rec["stats"][next(n for n, _ in stats if n.upper() == name.upper())] = info["value"]


def _clean(v):
    return v.rstrip() if isinstance(v, str) else v
