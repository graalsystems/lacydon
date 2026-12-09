# SPDX-License-Identifier: Apache-2.0
"""ODS : les destinations de sortie des procédures — LISTING (le texte, ouvert par défaut), HTML/HTML5,
EXCEL (xlsx, openpyxl), CSV/CSVALL. Une procédure produit des TABLEAUX (``render_table``) et du texte ;
chaque destination ouverte reçoit la même sortie, avec les titres et notes de bas de page en vigueur.

Les fichiers produits (``FILE=``/``BODY=``) sont listés dans ``outputs`` : la plateforme les range avec le
run. Un graphique (PROC SGPLOT) arrive en SVG : intégré au HTML, et ses données dans l'onglet Excel."""

import csv
import html
import io
import os
import re

from .errors import SasError, Unsupported

# Tableaux en cours de rendu : render_table insère une ligne-repère « \x00T<n> » devant le texte d'un tableau
# et « \x00E » derrière ; listing_write retire les repères du texte et passe les objets aux destinations.
_TABLES = {}
_NEXT = [0]
MARK, END = "\x00T", "\x00E"


class OutTable:
    def __init__(self, headers, rows, aligns, title=None):
        self.headers = list(headers)
        self.rows = [list(r) for r in rows]
        self.aligns = list(aligns)
        self.title = title


class OutGraph:
    def __init__(self, svg, table, title=None):
        self.svg = svg
        self.table = table
        self.title = title


def register(obj):
    _NEXT[0] += 1
    _TABLES[_NEXT[0]] = obj
    return f"{MARK}{_NEXT[0]}"


def segments(lines):
    """Texte du listing (sans repères) et segments [(\"text\", ligne) | (\"table\", OutTable) | (\"graph\", …)]."""
    text, segs, skip = [], [], False
    for ln in lines:
        if ln.startswith(MARK):
            obj = _TABLES.pop(int(ln[len(MARK):]), None)
            if obj is not None:
                segs.append(("graph" if isinstance(obj, OutGraph) else "table", obj))
            skip = True
            continue
        if ln == END:
            skip = False
            continue
        text.append(ln)
        if not skip:
            segs.append(("text", ln))
    return text, segs


_NUM = re.compile(r"^-?\d+(\.\d+)?(E[+-]?\d+)?$", re.I)


def _cell_value(s):
    """Une cellule formatée rendue à Excel : un nombre nu redevient un nombre, le reste reste du texte."""
    t = s.strip()
    if _NUM.match(t):
        f = float(t)
        return int(f) if f.is_integer() and "." not in t and "E" not in t.upper() else f
    return t


CSS = """
:root { --fg:#1d232b; --muted:#5b6672; --line:#d5dbe2; --head:#eef2f6; --accent:#2b5c8a; }
body { font: 14px/1.45 system-ui, -apple-system, "Segoe UI", sans-serif; color: var(--fg); margin: 24px auto;
       max-width: 1100px; padding: 0 16px; background: #fff; }
h1 { font-size: 20px; margin: 28px 0 4px; color: var(--accent); }
h2 { font-size: 15px; margin: 18px 0 6px; }
p.text { margin: 8px 0; }
p.foot { color: var(--muted); font-size: 12px; margin: 6px 0 18px; }
p.by { font-weight: 600; margin: 14px 0 4px; }
.proc { margin: 0 0 22px; overflow-x: auto; }
table { border-collapse: collapse; margin: 6px 0 4px; }
th, td { border: 1px solid var(--line); padding: 4px 9px; white-space: nowrap; }
th { background: var(--head); text-align: left; font-weight: 600; }
td.r, th.r { text-align: right; font-variant-numeric: tabular-nums; }
caption { caption-side: top; text-align: left; font-weight: 600; padding: 4px 0; }
figure { margin: 10px 0 18px; } figure svg { max-width: 100%; height: auto; }
footer { margin-top: 32px; color: var(--muted); font-size: 11px; border-top: 1px solid var(--line); padding-top: 8px; }
"""


class _Dest:
    kind = "?"

    def __init__(self, path, opts):
        self.path = path
        self.opts = opts

    def emit(self, proc, titles, foots, segs):
        raise NotImplementedError

    def text(self, s):
        pass

    def close(self):
        pass


class HtmlDest(_Dest):
    kind = "HTML"

    def __init__(self, path, opts):
        super().__init__(path, opts)
        self.parts = []

    def emit(self, proc, titles, foots, segs):
        out = ['<section class="proc">']
        for t in titles:
            out.append(f"<h1>{html.escape(t)}</h1>")
        for kind, obj in segs:
            if kind == "text":
                if obj.strip():
                    cls = "by" if "=" in obj and not obj.startswith(" ") else "text"
                    out.append(f'<p class="{cls}">{html.escape(obj.strip())}</p>')
            elif kind == "table":
                out.append(_html_table(obj))
            else:
                cap = f"<figcaption>{html.escape(obj.title)}</figcaption>" if obj.title else ""
                out.append(f"<figure>{obj.svg}{cap}</figure>")
        for f in foots:
            out.append(f'<p class="foot">{html.escape(f)}</p>')
        out.append("</section>")
        self.parts.append("\n".join(out))

    def text(self, s):
        self.parts.append(f'<p class="text">{html.escape(s)}</p>')

    def close(self):
        title = html.escape(self.opts.get("TITLE") or os.path.basename(self.path))
        doc = (f'<!doctype html>\n<html lang="fr"><head><meta charset="utf-8">'
               f'<meta name="viewport" content="width=device-width, initial-scale=1"><title>{title}</title>'
               f"<style>{CSS}</style></head><body>\n" + "\n".join(self.parts) +
               "\n<footer>Produit par graal-sas (exécution sans licence SAS ; SAS est une marque de SAS Institute "
               "Inc.).</footer>\n</body></html>\n")
        with open(self.path, "w", encoding="utf-8") as f:
            f.write(doc)


def _html_table(t):
    aligns = t.aligns + ["L"] * (len(t.headers) - len(t.aligns))
    cls = lambda i: ' class="r"' if aligns[i] == "R" else ""
    out = ["<table>"]
    if t.title:
        out.append(f"<caption>{html.escape(t.title)}</caption>")
    out.append("<thead><tr>" + "".join(f"<th{cls(i)}>{html.escape(h)}</th>" for i, h in enumerate(t.headers))
               + "</tr></thead><tbody>")
    for r in t.rows:
        out.append("<tr>" + "".join(f"<td{cls(i)}>{html.escape(c)}</td>" for i, c in enumerate(r)) + "</tr>")
    out.append("</tbody></table>")
    return "\n".join(out)


class ExcelDest(_Dest):
    kind = "EXCEL"

    def __init__(self, path, opts):
        super().__init__(path, opts)
        from openpyxl import Workbook
        self.wb = Workbook()
        self.wb.remove(self.wb.active)
        self.ws = None
        self.row = 1
        self.n = 0
        self.apply_options(opts)

    def apply_options(self, opts):
        o = {k.upper(): v for k, v in (opts.get("OPTIONS") or {}).items()}
        self.interval = str(o.get("SHEET_INTERVAL", self.__dict__.get("interval", "TABLE"))).upper()
        if self.interval not in ("TABLE", "PROC", "NONE", "BYGROUP", "NOW"):
            raise SasError(f"ODS EXCEL SHEET_INTERVAL='{self.interval}' : TABLE, PROC, NONE ou NOW attendu")
        self.sheet_name = o.get("SHEET_NAME", self.__dict__.get("sheet_name"))
        if self.interval == "NOW":
            self.ws = None
            self.interval = "PROC"

    def _sheet(self, proc):
        from openpyxl.utils import quote_sheetname  # noqa: F401  (validation implicite du nom)
        self.n += 1
        base = self.sheet_name or (f"{proc.title()} {self.n}" if proc else f"Feuille {self.n}")
        name = re.sub(r"[\[\]\*\?/\\:]", "_", str(base))[:31]
        k, final = 2, name
        while final in self.wb.sheetnames:
            suffix = f" {k}"
            final = name[:31 - len(suffix)] + suffix
            k += 1
        self.ws = self.wb.create_sheet(final)
        self.row = 1
        self.has_table = False

    def emit(self, proc, titles, foots, segs):
        from openpyxl.styles import Alignment, Font, PatternFill
        bold, head_fill = Font(bold=True), PatternFill("solid", fgColor="EEF2F6")
        new_proc = True
        for kind, obj in segs:
            if kind == "text":
                continue
            t = obj.table if kind == "graph" else obj
            if t is None:
                continue
            if self.ws is None or (self.has_table and (self.interval == "TABLE" or
                                                       (self.interval == "PROC" and new_proc))):
                self._sheet(proc)
            new_proc = False
            self.has_table = True
            for tt in titles:
                self.ws.cell(self.row, 1, tt).font = Font(bold=True, size=12)
                self.row += 1
            if titles:
                self.row += 1
            if getattr(t, "title", None) or (kind == "graph" and obj.title):
                self.ws.cell(self.row, 1, t.title or obj.title).font = bold
                self.row += 1
            for j, h in enumerate(t.headers, 1):
                c = self.ws.cell(self.row, j, h)
                c.font, c.fill = bold, head_fill
            self.row += 1
            aligns = t.aligns + ["L"] * (len(t.headers) - len(t.aligns))
            for r in t.rows:
                for j, v in enumerate(r, 1):
                    c = self.ws.cell(self.row, j, _cell_value(v) if aligns[j - 1] == "R" else v)
                    if aligns[j - 1] == "R":
                        c.alignment = Alignment(horizontal="right")
                self.row += 1
            for f in foots:
                self.ws.cell(self.row, 1, f).font = Font(italic=True, color="5B6672")
                self.row += 1
            self.row += 1
            for j, h in enumerate(t.headers, 1):
                width = max([len(h)] + [len(r[j - 1]) for r in t.rows if j - 1 < len(r)]) + 2
                letter = self.ws.cell(1, j).column_letter
                self.ws.column_dimensions[letter].width = max(self.ws.column_dimensions[letter].width or 0,
                                                              min(width, 60))
        if self.interval == "NONE":
            self.row += 1

    def text(self, s):
        if self.ws is None:
            self._sheet(None)
        self.ws.cell(self.row, 1, s)
        self.row += 1

    def close(self):
        if not self.wb.sheetnames:
            self.wb.create_sheet("Vide")
        self.wb.save(self.path)


class CsvDest(_Dest):
    kind = "CSV"

    def __init__(self, path, opts, all_=False):
        super().__init__(path, opts)
        self.all = all_
        self.buf = io.StringIO()
        self.w = csv.writer(self.buf, lineterminator="\n")

    def emit(self, proc, titles, foots, segs):
        if self.all:
            for t in titles:
                self.w.writerow([t])
        for kind, obj in segs:
            t = obj.table if kind == "graph" else (obj if kind == "table" else None)
            if t is None:
                continue
            self.w.writerow(t.headers)
            for r in t.rows:
                self.w.writerow([c.strip() for c in r])
            self.w.writerow([])
        if self.all:
            for f in foots:
                self.w.writerow([f])

    def close(self):
        with open(self.path, "w", encoding="utf-8", newline="") as f:
            f.write(self.buf.getvalue())


EXT = {"HTML": ".html", "HTML5": ".html", "EXCEL": ".xlsx", "CSV": ".csv", "CSVALL": ".csv"}
IGNORED = {"STYLE", "NEWFILE", "GTITLE", "NOGTITLE", "GFOOTNOTE", "NOGFOOTNOTE", "STARTPAGE", "ENCODING",
           "RS", "AUTHOR", "OPTIONS_IGNORED", "CSSSTYLE", "HEADTEXT", "METATEXT", "DPI", "IMAGE_DPI", "CONTENTS",
           "FRAME", "PAGE", "ANCHOR", "NOTOC", "BOOKMARKGEN"}


class Ods:
    def __init__(self, session):
        self.session = session
        self.listing = True
        self.dests = {}
        self.outputs = []
        self.proc_title = True

    @property
    def any_open(self):
        return bool(self.dests)

    def statement(self, lx, line):
        """``ODS <destination> FILE=… | CLOSE ;``, ``ODS LISTING [CLOSE]``, ``ODS TEXT='…'``, ``ODS _ALL_ CLOSE``."""
        t = lx.next()
        if t.kind != "NAME":
            raise SasError("ODS : destination attendue", line)
        dest = t.upper
        if dest.startswith("TAGSETS") and lx.accept_op("."):
            dest = f"TAGSETS.{lx.expect_name().upper()}"
        if dest == "TEXT":
            lx.expect_op("=")
            s = lx.next()
            self.text(str(s.value))
            return
        if dest in ("NOPROCTITLE", "PROCTITLE"):
            self.proc_title = dest == "PROCTITLE"
            return
        if dest in ("GRAPHICS", "TRACE", "RESULTS", "NORESULTS", "PATH", "ESCAPECHAR", "NOPTITLE", "PTITLE",
                    "PROCLABEL", "LAYOUT", "REGION"):
            while not lx.at_end():
                lx.next()
            return
        if dest == "_ALL_":
            if lx.accept_name("CLOSE"):
                self.close_all()
                self.listing = False
                return
            raise Unsupported("ODS _ALL_ (autre que CLOSE)", line)
        if dest == "LISTING":
            if lx.accept_name("CLOSE"):
                self.listing = False
            else:
                self.listing = True
                while not lx.at_end():
                    lx.next()
            return
        if dest == "TAGSETS.EXCELXP":
            dest = "EXCEL"
        if dest not in EXT:
            raise Unsupported(f"ODS {dest}", line)
        if lx.accept_name("CLOSE"):
            self.close(dest)
            return
        opts = self._options(lx, line, dest)
        if opts.get("_select"):
            raise Unsupported(f"ODS {dest} SELECT/EXCLUDE", line)
        key = "HTML" if dest == "HTML5" else ("CSV" if dest == "CSVALL" else dest)
        if key in self.dests and not (opts.get("FILE") or opts.get("BODY")):
            # ODS EXCEL OPTIONS(SHEET_NAME=…) au milieu d'un document : nouvelles options, même fichier
            if key == "EXCEL":
                self.dests[key].apply_options(opts)
                return
            raise SasError(f"ODS {dest} : FILE= attendu", line)
        target = opts.get("FILE") or opts.get("BODY")
        if not target:
            raise SasError(f"ODS {dest} : FILE= attendu (graal-sas n'a pas de visionneuse de résultats)", line)
        if key in self.dests:
            self.close(key)
        path = self._path(target, opts.get("PATH"), line)
        if not os.path.splitext(path)[1]:
            path += EXT[dest]
        if key == "HTML":
            d = HtmlDest(path, opts)
        elif key == "EXCEL":
            d = ExcelDest(path, opts)
        else:
            d = CsvDest(path, opts, all_=dest == "CSVALL")
        self.dests[key] = d
        self.session.log.note(f"Écriture de la destination ODS {dest} : {path}")

    def _options(self, lx, line, dest):
        opts = {}
        while not lx.at_end():
            k = lx.next()
            if k.kind != "NAME":
                raise SasError(f"ODS {dest} : option attendue, trouvé « {k.value} »", line)
            name = k.upper
            if name in ("SELECT", "EXCLUDE"):
                opts["_select"] = True
                continue
            if name == "OPTIONS":
                lx.expect_op("(")
                sub = {}
                while not lx.accept_op(")"):
                    sk = lx.expect_name("Option de destination").upper()
                    lx.expect_op("=")
                    sub[sk] = str(lx.next().value)
                opts["OPTIONS"] = sub
                continue
            if not lx.accept_op("="):
                if name in IGNORED:
                    continue
                raise Unsupported(f"ODS {dest} … {name}", line)
            v = lx.next()
            if v.kind == "NAME" and v.upper in self.session.filerefs and name in ("FILE", "BODY", "PATH"):
                opts[name] = self.session.filerefs[v.upper]
                continue
            val = v.value
            if lx.accept_op("("):  # PATH='…' (URL=NONE), BODY='x' (URL=…)
                while not lx.accept_op(")"):
                    lx.next()
            if name in ("FILE", "BODY", "PATH", "TITLE"):
                opts[name] = str(val)
            elif name in IGNORED or name in ("STYLE", "GPATH", "CONTENTS", "FRAME", "PAGE"):
                continue
            else:
                raise Unsupported(f"ODS {dest} … {name}=", line)
        return opts

    def _path(self, target, base, line):
        if target.startswith("s3://"):
            raise Unsupported("ODS vers s3:// (écrire le fichier dans le répertoire du run, graal le range)", line)
        if not os.path.isabs(target) and base:
            target = os.path.join(base, target)
        if not os.path.isabs(target):
            target = os.path.join(self.session.out_dir, target)
        d = os.path.dirname(target)
        try:
            os.makedirs(d, exist_ok=True)
        except OSError as e:
            raise SasError(f"ODS : le répertoire {d} ne peut pas être créé ({e.strerror})", line)
        return target

    def emit(self, proc, lines):
        """Une sortie de procédure : le texte va au LISTING (s'il est ouvert), les segments aux destinations."""
        text, segs = segments(lines)
        if self.dests:
            titles = [self.session.titles[k] for k in sorted(self.session.titles) if self.session.titles[k]]
            foots = [self.session.footnotes[k] for k in sorted(self.session.footnotes) if self.session.footnotes[k]]
            for d in self.dests.values():
                d.emit(proc, titles, foots, segs)
        return text

    def text(self, s):
        for d in self.dests.values():
            d.text(s)
        if self.listing:
            self.session.listing.append(s)

    def close(self, key):
        key = "HTML" if key == "HTML5" else ("CSV" if key == "CSVALL" else key)
        d = self.dests.pop(key, None)
        if d is None:
            return
        try:
            d.close()
        except OSError as e:
            raise SasError(f"ODS {key} : le fichier {d.path} ne peut pas être écrit ({e.strerror})")
        size = os.path.getsize(d.path)
        self.outputs.append({"kind": d.kind, "path": d.path, "bytes": size})
        self.session.log.note(f"ODS {key} : {d.path} écrit ({size} octets).")

    def close_all(self):
        for key in list(self.dests):
            self.close(key)
