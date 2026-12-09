# SPDX-License-Identifier: Apache-2.0
"""PROC SGPLOT : les graphiques des rapports — VBAR, HBAR, VLINE (catégories, RESPONSE=, STAT=SUM|MEAN|FREQ,
GROUP=, GROUPDISPLAY=CLUSTER|STACK, DATALABEL), SERIES et SCATTER (X=, Y=, GROUP=, MARKERS), XAXIS/YAXIS
(LABEL=, GRID, VALUES=( … ) ignoré sauf la plage), KEYLEGEND, WHERE, FORMAT, LABEL.

Le graphique est dessiné en SVG (aucune bibliothèque graphique) : intégré au document ODS HTML ; ses données
(une ligne par catégorie et groupe) vont à l'onglet ODS EXCEL et au listing. Les autres types de tracé
(HISTOGRAM, DENSITY, REG, LOESS, BOXPLOT, BUBBLE, HEATMAP…) et BY sont hors liste (code 3)."""

import html
import math

from .. import formats as F
from .. import values as V
from ..errors import SasError, Unsupported
from ..ods import END, OutGraph, OutTable, register
from .base import Proc, _render_text, display

PLOTS = {"VBAR", "HBAR", "VLINE", "HLINE", "SERIES", "SCATTER"}
PALETTE = ["#2b5c8a", "#d9822b", "#3c8d5a", "#b8423a", "#7a5aa6", "#8c6d31", "#4a9bb5", "#c25e94"]
COSMETIC = {"FILLATTRS", "LINEATTRS", "MARKERATTRS", "DATALABELATTRS", "BARWIDTH", "TRANSPARENCY", "NAME",
            "LEGENDLABEL", "CURVELABEL", "DATASKIN", "OUTLINE", "NOOUTLINE", "FILL", "NOFILL", "SMOOTHCONNECT",
            "BREAK", "DISCRETEOFFSET", "CLUSTERWIDTH", "FILLTYPE", "GROUPORDER", "LABELSTRIP", "DATALABELPOS"}


class ProcSgplot(Proc):
    name = "SGPLOT"
    header_flags = {"NOAUTOLEGEND", "NOBORDER", "NOWALL", "NOCYCLEATTRS", "NOOPAQUE"}
    header_values = {"DESCRIPTION", "DESCRIPTIONONLY", "SGANNO", "PAD", "DATTRMAP", "UNIFORM", "CYCLEATTRS"}
    statements = PLOTS | {"XAXIS", "YAXIS", "X2AXIS", "Y2AXIS", "KEYLEGEND", "WHERE", "FORMAT", "LABEL", "BY",
                          "INSET", "REFLINE"}

    def add(self, text, line, datalines):
        from ..lexer import Lexer
        lx = Lexer(text, line)
        if not lx.at_end():
            k = lx.peek()
            if k.kind == "NAME" and k.upper in ("HISTOGRAM", "DENSITY", "REG", "LOESS", "PBSPLINE", "VBOX", "HBOX",
                                                "BUBBLE", "HEATMAP", "ELLIPSE", "BAND", "NEEDLE", "STEP",
                                                "WATERFALL", "HIGHLOW", "VECTOR", "POLYGON", "TEXT", "SPLINE",
                                                "DOT", "VBARPARM", "HBARPARM", "VBARBASIC", "HBARBASIC"):
                raise Unsupported(f"PROC SGPLOT {k.upper}", line)
        super().add(text, line, datalines)

    def _opts(self, lx, line, kind, positional=True):
        pos, opts = [], {}
        while positional and not lx.at_end() and not lx.peek().is_op("/") and not lx.peek(1).is_op("="):
            pos.append(lx.expect_name(f"{kind} : variable attendue"))
        lx.accept_op("/")
        if True:
            while not lx.at_end():
                if lx.accept_op("/"):
                    continue
                t = lx.next()
                if t.kind != "NAME":
                    raise SasError(f"{kind} : option attendue, trouvé « {lx._show(t)} »", line)
                k = t.upper
                if lx.accept_op("="):
                    if lx.accept_op("("):
                        vals = []
                        while not lx.accept_op(")"):
                            vals.append(lx.next().value)
                        opts[k] = vals
                    else:
                        opts[k] = lx.next().value
                else:
                    opts[k] = True
        return pos, opts

    def execute(self):
        if self.stmt("BY"):
            raise Unsupported("PROC SGPLOT BY", self.line)
        t = self.apply_format_label(self.input_table())
        plots, axes = [], {}
        for kind, lx, line, _ in self.stmts:
            if kind in PLOTS:
                pos, opts = self._opts(lx, line, kind)
                plots.append((kind, pos, opts, line))
            elif kind in ("XAXIS", "YAXIS", "X2AXIS", "Y2AXIS"):
                _, opts = self._opts(lx, line, kind, positional=False)
                axes[kind[0]] = opts
        if not plots:
            raise SasError("PROC SGPLOT : aucune instruction de tracé (VBAR, SERIES…)", self.line)
        kinds = {k for k, *_ in plots}
        if len(kinds & {"VBAR", "HBAR", "VLINE", "HLINE"}) and len(kinds & {"SERIES", "SCATTER"}):
            raise Unsupported("PROC SGPLOT : barres ou VLINE mêlées à SERIES/SCATTER", self.line)
        title = next((self.session.titles[k] for k in sorted(self.session.titles) if self.session.titles[k]), None)
        if kinds <= {"VBAR", "HBAR", "VLINE", "HLINE"}:
            graph, table = self._categorical(t, plots, axes)
        else:
            graph, table = self._xy(t, plots, axes)
        lines = [register(OutGraph(graph, table, title))]
        lines.append(f"Graphique ({', '.join(sorted(kinds))}) : données tracées")
        lines.extend(_render_text(table.headers, table.rows, table.aligns))
        lines.append(END)
        self.session.listing_write(lines, self)

    # --- barres et lignes sur catégories ---------------------------------------------------------
    def _categorical(self, t, plots, axes):
        series, cats_all, table_rows = [], [], []
        horizontal = plots[0][0] in ("HBAR", "HLINE")
        cat_name = plots[0][1][0] if plots[0][1] else None
        for kind, pos, opts, line in plots:
            for k in opts:
                if k not in {"RESPONSE", "STAT", "GROUP", "GROUPDISPLAY", "DATALABEL", "MARKERS", "LEGENDLABEL",
                             "CATEGORYORDER", "MISSING"} | COSMETIC:
                    raise Unsupported(f"{kind} … {k}", line)
            if len(pos) != 1:
                raise SasError(f"{kind} : une variable de catégorie attendue", line)
            cat = t.col(pos[0])
            resp = t.col(str(opts["RESPONSE"])) if "RESPONSE" in opts else None
            stat = str(opts.get("STAT", "SUM" if resp is not None else "FREQ")).upper()
            if stat not in ("SUM", "MEAN", "FREQ", "PERCENT"):
                raise Unsupported(f"{kind} STAT={stat}", line)
            group = t.col(str(opts["GROUP"])) if "GROUP" in opts else None
            keep_missing = "MISSING" in opts
            agg = {}
            internal = {}
            for r in t.df.itertuples(index=False, name=None):
                rec = dict(zip([c.name for c in t.columns], r))
                cv = rec[cat.name]
                if (cv is None or cv == "" or (isinstance(cv, float) and cv != cv)) and not keep_missing:
                    continue
                cl = display(cv, cat).strip()
                internal.setdefault(cl, cv)
                gl = display(rec[group.name], group).strip() if group is not None else (
                    opts.get("LEGENDLABEL") or (resp.label or resp.name if resp is not None else "Effectif"))
                a = agg.setdefault((gl, cl), [0.0, 0])
                if resp is None:
                    a[0] += 1
                    a[1] += 1
                else:
                    v = rec[resp.name]
                    if v == v and v is not None:
                        a[0] += v
                        a[1] += 1
            order = str(opts.get("CATEGORYORDER", "")).upper()
            cats = sorted(internal, key=lambda c: V.sort_key_char(internal[c]) if cat.is_char else
                          V.sort_key_num(internal[c]))
            total = sum(a[0] for a in agg.values()) or 1.0
            groups = []
            for (gl, _) in agg:
                if gl not in groups:
                    groups.append(gl)
            for gl in groups:
                vals = []
                for c in cats:
                    s, n = agg.get((gl, c), (0.0, 0))
                    v = s / n if stat == "MEAN" and n else (s / total * 100 if stat == "PERCENT" else s)
                    vals.append(v if n or stat != "MEAN" else V.MISSING)
                series.append({"name": gl, "values": vals, "line": kind in ("VLINE", "HLINE"),
                               "stack": str(opts.get("GROUPDISPLAY", "STACK" if group is not None else "CLUSTER"))
                               .upper() == "STACK", "label": "DATALABEL" in opts, "markers": "MARKERS" in opts,
                               "fmt": resp.format if resp is not None and stat in ("SUM", "MEAN") else None})
            if order in ("RESPDESC", "RESPASC"):
                tot = {c: sum(s["values"][i] for s in series if s["values"][i] == s["values"][i])
                       for i, c in enumerate(cats)}
                cats2 = sorted(cats, key=lambda c: tot[c], reverse=order == "RESPDESC")
                idx = [cats.index(c) for c in cats2]
                for s in series:
                    s["values"] = [s["values"][i] for i in idx]
                cats = cats2
            for c in cats:
                if c not in cats_all:
                    cats_all.append(c)
            ylab = f"{stat.capitalize()} de {resp.label or resp.name}" if resp is not None else (
                "Pourcentage" if stat == "PERCENT" else "Effectif")
        # réaligner chaque série sur la liste complète des catégories
        cats = cats_all
        xlabel = axes.get("X", {}).get("LABEL") or (t.col(cat_name).label or cat_name)
        ylabel = axes.get("Y", {}).get("LABEL") or ylab
        if horizontal:
            xlabel, ylabel = axes.get("Y", {}).get("LABEL") or (t.col(cat_name).label or cat_name), \
                axes.get("X", {}).get("LABEL") or ylab
        svg = bar_svg(cats, series, horizontal, xlabel, ylabel, grid=any("GRID" in a for a in axes.values()))
        headers = [t.col(cat_name).label or cat_name] + [s["name"] for s in series]
        rows = [[c] + [_num(s["values"][i]) for s in series] for i, c in enumerate(cats)]
        return svg, OutTable(headers, rows, ["L"] + ["R"] * len(series))

    # --- séries et nuages de points ----------------------------------------------------------------
    def _xy(self, t, plots, axes):
        series, xcol = [], None
        for kind, pos, opts, line in plots:
            for k in opts:
                if k not in {"X", "Y", "GROUP", "MARKERS", "DATALABEL", "LEGENDLABEL"} | COSMETIC:
                    raise Unsupported(f"{kind} … {k}", line)
            if "X" not in opts or "Y" not in opts:
                raise SasError(f"{kind} : X= et Y= attendus", line)
            x, y = t.col(str(opts["X"])), t.col(str(opts["Y"]))
            if x.is_char or y.is_char:
                raise Unsupported(f"{kind} avec une variable caractère en X ou Y", line)
            xcol = xcol or x
            group = t.col(str(opts["GROUP"])) if "GROUP" in opts else None
            pts = {}
            for r in t.df.itertuples(index=False, name=None):
                rec = dict(zip([c.name for c in t.columns], r))
                xv, yv = rec[x.name], rec[y.name]
                if xv != xv or yv != yv:
                    continue
                gl = display(rec[group.name], group).strip() if group is not None else (
                    opts.get("LEGENDLABEL") or y.label or y.name)
                pts.setdefault(gl, []).append((float(xv), float(yv)))
            for gl, p in pts.items():
                if kind == "SERIES":
                    p.sort()
                series.append({"name": gl, "points": p, "line": kind == "SERIES",
                               "markers": kind == "SCATTER" or "MARKERS" in opts})
        xlabel = axes.get("X", {}).get("LABEL") or (xcol.label or xcol.name)
        ylabel = axes.get("Y", {}).get("LABEL") or (series[0]["name"] if len(series) == 1 else "")
        svg = xy_svg(series, xcol, xlabel, ylabel, grid=any("GRID" in a for a in axes.values()))
        headers = ["Série", xcol.label or xcol.name, "Valeur"]
        rows = [[s["name"], display(px, xcol).strip(), _num(py)] for s in series for px, py in s["points"]]
        return svg, OutTable(headers, rows, ["L", "R", "R"])


def _num(v):
    if v is None or (isinstance(v, float) and v != v):
        return "."
    return F.best(v, 12).strip()


# --- dessin SVG ------------------------------------------------------------------------------------

W, H, ML, MR, MT, MB = 760, 420, 78, 150, 24, 70


def _nice(lo, hi, n=5):
    if hi == lo:
        hi = lo + 1
    span = hi - lo
    step = 10 ** math.floor(math.log10(span / n))
    for m in (1, 2, 2.5, 5, 10):
        if span / (step * m) <= n:
            step *= m
            break
    a = math.floor(lo / step) * step
    b = math.ceil(hi / step) * step
    ticks, v = [], a
    while v <= b + step / 2:
        ticks.append(round(v, 10))
        v += step
    return a, b, ticks


def _tick(v):
    if abs(v) >= 1e6:
        return f"{v / 1e6:g} M"
    if abs(v) >= 1e4:
        return f"{v / 1e3:g} k"
    return f"{v:g}"


def _frame(xlabel, ylabel, legend):
    e = html.escape
    out = [f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {W} {H}" role="img" '
           f'font-family="system-ui, sans-serif" font-size="12">',
           f'<rect x="0" y="0" width="{W}" height="{H}" fill="#ffffff"/>',
           f'<text x="{ML + (W - ML - MR) / 2}" y="{H - 14}" text-anchor="middle" fill="#1d232b">{e(str(xlabel))}</text>',
           f'<text transform="translate(18 {MT + (H - MT - MB) / 2}) rotate(-90)" text-anchor="middle" '
           f'fill="#1d232b">{e(str(ylabel))}</text>']
    for i, name in enumerate(legend):
        y = MT + 10 + i * 20
        out.append(f'<rect x="{W - MR + 18}" y="{y - 9}" width="12" height="12" fill="{PALETTE[i % len(PALETTE)]}"/>')
        out.append(f'<text x="{W - MR + 36}" y="{y + 1}" fill="#1d232b">{e(str(name)[:22])}</text>')
    return out


def _value_axis(lo, hi, horizontal, grid):
    a, b, ticks = _nice(min(lo, 0.0), hi)
    out = []
    pw, ph = W - ML - MR, H - MT - MB
    for v in ticks:
        if horizontal:
            x = ML + (v - a) / (b - a) * pw
            out.append(f'<line x1="{x:.1f}" y1="{MT}" x2="{x:.1f}" y2="{MT + ph}" stroke="{"#e3e7ec" if grid else "none"}"/>')
            out.append(f'<text x="{x:.1f}" y="{MT + ph + 16}" text-anchor="middle" fill="#5b6672">{_tick(v)}</text>')
        else:
            y = MT + ph - (v - a) / (b - a) * ph
            out.append(f'<line x1="{ML}" y1="{y:.1f}" x2="{ML + pw}" y2="{y:.1f}" stroke="{"#e3e7ec" if grid else "none"}"/>')
            out.append(f'<text x="{ML - 6}" y="{y + 4:.1f}" text-anchor="end" fill="#5b6672">{_tick(v)}</text>')
    out.append(f'<line x1="{ML}" y1="{MT + ph}" x2="{ML + pw}" y2="{MT + ph}" stroke="#5b6672"/>')
    out.append(f'<line x1="{ML}" y1="{MT}" x2="{ML}" y2="{MT + ph}" stroke="#5b6672"/>')
    return a, b, out


def bar_svg(cats, series, horizontal, xlabel, ylabel, grid=False):
    ok = lambda v: v is not None and v == v
    stacked = [s for s in series if not s["line"] and s["stack"]]
    hi = 0.0
    for i in range(len(cats)):
        hi = max([hi] + [s["values"][i] for s in series if ok(s["values"][i])])
        if stacked:
            hi = max(hi, sum(s["values"][i] for s in stacked if ok(s["values"][i])))
    lo = min([0.0] + [s["values"][i] for s in series for i in range(len(cats)) if ok(s["values"][i])])
    out = _frame(xlabel, ylabel, [s["name"] for s in series] if len(series) > 1 else [])
    a, b, axis = _value_axis(lo, hi, horizontal, grid)
    out.extend(axis)
    pw, ph = W - ML - MR, H - MT - MB
    n = max(len(cats), 1)
    band = (ph if horizontal else pw) / n
    scale = (pw if horizontal else ph) / (b - a)
    bars = [s for s in series if not s["line"]]
    clustered = [s for s in bars if not s["stack"]]
    e = html.escape
    for i, c in enumerate(cats):
        c0 = (MT if horizontal else ML) + i * band
        if horizontal:
            out.append(f'<text x="{ML - 6}" y="{c0 + band / 2 + 4:.1f}" text-anchor="end" fill="#1d232b">{e(c[:18])}</text>')
        else:
            out.append(f'<text x="{c0 + band / 2:.1f}" y="{MT + ph + 16}" text-anchor="middle" fill="#1d232b">'
                       f'{e(c[:14])}</text>')
        base = 0.0
        k = max(len(clustered), 1)
        for j, s in enumerate(series):
            v = s["values"][i]
            if not ok(v) or s["line"]:
                continue
            color = PALETTE[j % len(PALETTE)]
            if s["stack"]:
                v0, v1, off, wd = base, base + v, band * 0.18, band * 0.64
                base += v
            else:
                ci = clustered.index(s)
                wd = band * 0.64 / k
                v0, v1, off = 0.0, v, band * 0.18 + ci * wd
            if horizontal:
                x0, x1 = ML + (min(v0, v1) - a) * scale, ML + (max(v0, v1) - a) * scale
                out.append(f'<rect x="{x0:.1f}" y="{c0 + off:.1f}" width="{x1 - x0:.1f}" height="{wd:.1f}" fill="{color}"/>')
                if s["label"]:
                    out.append(f'<text x="{x1 + 4:.1f}" y="{c0 + off + wd / 2 + 4:.1f}" fill="#1d232b">'
                               f'{_label(v, s)}</text>')
            else:
                y0, y1 = MT + ph - (max(v0, v1) - a) * scale, MT + ph - (min(v0, v1) - a) * scale
                out.append(f'<rect x="{c0 + off:.1f}" y="{y0:.1f}" width="{wd:.1f}" height="{y1 - y0:.1f}" fill="{color}"/>')
                if s["label"]:
                    out.append(f'<text x="{c0 + off + wd / 2:.1f}" y="{y0 - 4:.1f}" text-anchor="middle" '
                               f'fill="#1d232b">{_label(v, s)}</text>')
    for j, s in enumerate(series):
        if not s["line"]:
            continue
        color = PALETTE[j % len(PALETTE)]
        pts = []
        for i in range(len(cats)):
            v = s["values"][i]
            if not ok(v):
                continue
            c = (MT if horizontal else ML) + i * band + band / 2
            p = (ML + (v - a) * scale, c) if horizontal else (c, MT + ph - (v - a) * scale)
            pts.append(p)
        if pts:
            out.append(f'<polyline fill="none" stroke="{color}" stroke-width="2" points="'
                       + " ".join(f"{x:.1f},{y:.1f}" for x, y in pts) + '"/>')
            if s["markers"]:
                out.extend(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="3" fill="{color}"/>' for x, y in pts)
            if s["label"]:
                out.extend(f'<text x="{x:.1f}" y="{y - 7:.1f}" text-anchor="middle" fill="#1d232b">{_label(v, s)}</text>'
                           for (x, y), v in zip(pts, [v for v in s["values"] if ok(v)]))
    out.append("</svg>")
    return "".join(out)


def _label(v, s):
    """Étiquette de donnée : le format de la variable de réponse (SUM, MEAN), comme SAS ; sinon un nombre court."""
    if s.get("fmt"):
        return html.escape(F.format_value(v, s["fmt"]).strip())
    return _tick(round(v, 6)) if abs(v) < 1e4 else _tick(v)


def xy_svg(series, xcol, xlabel, ylabel, grid=False):
    xs = [p[0] for s in series for p in s["points"]]
    ys = [p[1] for s in series for p in s["points"]]
    if not xs:
        raise SasError("PROC SGPLOT : aucune donnée à tracer")
    out = _frame(xlabel, ylabel, [s["name"] for s in series] if len(series) > 1 else [])
    a, b, axis = _value_axis(min(ys), max(ys), False, grid)
    if min(ys) > 0 and (max(ys) - min(ys)) < 0.5 * max(ys):
        a, b, axis = _value_axis_free(min(ys), max(ys), grid)
    out.extend(axis)
    xa, xb, xt = _nice(min(xs), max(xs))
    pw, ph = W - ML - MR, H - MT - MB
    fx = lambda v: ML + (v - xa) / (xb - xa) * pw
    fy = lambda v: MT + ph - (v - a) / (b - a) * ph
    for v in xt:
        lbl = display(v, xcol).strip() if xcol.format else _tick(v)
        out.append(f'<text x="{fx(v):.1f}" y="{MT + ph + 16}" text-anchor="middle" fill="#5b6672">'
                   f'{html.escape(lbl)}</text>')
    for j, s in enumerate(series):
        color = PALETTE[j % len(PALETTE)]
        pts = [(fx(x), fy(y)) for x, y in s["points"]]
        if s["line"]:
            out.append(f'<polyline fill="none" stroke="{color}" stroke-width="2" points="'
                       + " ".join(f"{x:.1f},{y:.1f}" for x, y in pts) + '"/>')
        if s["markers"]:
            out.extend(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="3" fill="{color}"/>' for x, y in pts)
    out.append("</svg>")
    return "".join(out)


def _value_axis_free(lo, hi, grid):
    """Axe des valeurs qui ne part pas de zéro (séries de niveaux, températures)."""
    a, b, ticks = _nice(lo, hi)
    pw, ph = W - ML - MR, H - MT - MB
    out = []
    for v in ticks:
        y = MT + ph - (v - a) / (b - a) * ph
        out.append(f'<line x1="{ML}" y1="{y:.1f}" x2="{ML + pw}" y2="{y:.1f}" stroke="{"#e3e7ec" if grid else "none"}"/>')
        out.append(f'<text x="{ML - 6}" y="{y + 4:.1f}" text-anchor="end" fill="#5b6672">{_tick(v)}</text>')
    out.append(f'<line x1="{ML}" y1="{MT + ph}" x2="{ML + pw}" y2="{MT + ph}" stroke="#5b6672"/>')
    out.append(f'<line x1="{ML}" y1="{MT}" x2="{ML}" y2="{MT + ph}" stroke="#5b6672"/>')
    return a, b, out
