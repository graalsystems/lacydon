# SPDX-License-Identifier: Apache-2.0
"""PROC IMPORT and PROC EXPORT: delimited text (DBMS=CSV, TAB, DLM) and Excel workbooks (DBMS=XLSX, EXCEL:
SHEET=, RANGE=, GETNAMES, DATAROW; read and written by openpyxl, without Excel). Access, XLS (pre-2007
binary format), JMP, SPSS and the other engines are outside the list (code 3)."""

import csv
import io
import re

import pandas as pd

from .. import formats as F
from .. import values as V
from ..errors import SasError, Unsupported
from ..lexer import Lexer
from ..table import Column, Table
from .base import Proc

DBMS = {"CSV": ",", "TAB": "\t", "DLM": " "}
XLSX = {"XLSX", "EXCEL"}


def sas_name(s, used):
    n = re.sub(r"[^A-Za-z0-9_]", "_", (s or "").strip())
    if not n:
        n = "VAR"
    if n[0].isdigit():
        n = "_" + n
    n = n[:32]
    base = n
    k = 1
    while n.upper() in used:
        k += 1
        n = f"{base[:30]}{k}"
    used.add(n.upper())
    return n


def infer_column(values):
    """The type of an imported column: numeric, date (with its format), or character."""
    vals = [v for v in values if v is not None and v.strip() != ""]
    if not vals:
        return "N", None, None
    def all_match(rx):
        return all(re.fullmatch(rx, v.strip()) for v in vals)
    if all_match(r"[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?"):
        return "N", None, None
    if all_match(r"[+-]?\$?\d{1,3}(,\d{3})+(\.\d+)?"):
        return "N", "COMMA.", "COMMA"
    if all_match(r"\d{4}-\d{2}-\d{2}"):
        return "N", "YYMMDD10.", "YYMMDD"
    if all_match(r"\d{1,2}/\d{1,2}/\d{4}"):
        return "N", "MMDDYY10.", "MMDDYY"
    if all_match(r"\d{1,2}[A-Za-z]{3}\d{2,4}"):
        return "N", "DATE9.", "DATE"
    return "C", None, None


class ProcImport(Proc):
    name = "IMPORT"
    header_flags = {"REPLACE"}
    header_values = {"DATAFILE", "FILE", "DBMS", "DATATABLE", "TABLE"}
    header_datasets = {"OUT"}
    statements = {"GETNAMES", "DATAROW", "DELIMITER", "GUESSINGROWS", "SHEET", "RANGE", "MIXED"}

    def add(self, text, line, datalines):
        lx = Lexer(text, line)
        if lx.at_end():
            return
        k = lx.next().upper
        if k not in self.statements:
            raise Unsupported(f"The {k} statement of PROC IMPORT", line)
        if k == "MIXED":
            raise Unsupported("PROC IMPORT MIXED", line)
        lx.expect_op("=")
        t = lx.next()
        v = t.value
        if t.kind == "STR" and t.suffix == "x":
            from ..expr import literal_from_str
            v = literal_from_str(t).a
        self.stmts.append((k, v, line, None))

    def opt(self, k, default=None):
        for s in self.stmts:
            if s[0] == k:
                return s[1]
        return default

    def execute(self):
        dbms = str(self.values.get("DBMS", "CSV")).upper()
        if dbms not in DBMS and dbms not in XLSX:
            raise Unsupported(f"PROC IMPORT DBMS={dbms}", self.line)
        path_v = self.values.get("DATAFILE") or self.values.get("FILE")
        if path_v is None:
            raise SasError("PROC IMPORT requires DATAFILE=", self.line)
        is_ref = "DATAFILE" not in self.values and str(path_v).upper() in self.session.filerefs
        path = self.session.resolve_input(None if is_ref else path_v, path_v if is_ref else None, self.line)
        out = self.dsrefs.get("OUT")
        if out is None:
            raise SasError("PROC IMPORT requires OUT=", self.line)
        lib, member = self.session.split_name(out.name)
        if self.session.library(lib).exists(member) and "REPLACE" not in self.flags:
            self.log.warning(f"The table {lib.upper()}.{member.upper()} already exists; add REPLACE to overwrite it.")
            return
        getnames = str(self.opt("GETNAMES", "YES")).upper() in ("YES", "Y")
        datarow = int(self.opt("DATAROW", 2 if getnames else 1))
        if dbms in XLSX:
            return self._xlsx(path, out, getnames, datarow)
        if self.opt("SHEET") is not None or self.opt("RANGE") is not None:
            raise SasError(f"PROC IMPORT: SHEET= and RANGE= only apply to DBMS=XLSX", self.line)
        dlm = self.opt("DELIMITER", DBMS[dbms])
        with open(path, encoding="utf-8-sig", errors="replace", newline="") as f:
            rows = list(csv.reader(f, delimiter=dlm))
        if not rows:
            raise SasError(f"PROC IMPORT: the file {path} is empty", self.line)
        header = rows[0] if getnames else [f"VAR{i + 1}" for i in range(len(rows[0]))]
        data = rows[datarow - 1:]
        used = set()
        names = [sas_name(h, used) for h in header]
        width = len(names)
        data = [(r + [""] * width)[:width] for r in data if any(x.strip() for x in r)]
        cols = []
        series = {}
        for i, nm in enumerate(names):
            vals = [r[i] for r in data]
            typ, fmt, inf = infer_column(vals)
            if typ == "N":
                spec = F.parse_spec(inf + ".") if inf else None
                conv = [F.informat_value(v, spec) if spec else V.to_num(v) for v in vals]
                cols.append(Column(nm, "N", 8, fmt, (inf + ".") if inf else None))
                series[nm] = pd.Series(conv, dtype="float64")
            else:
                vs = [v.rstrip(" ") for v in vals]
                cols.append(Column(nm, "C", max([len(v) for v in vs] + [1])))
                series[nm] = pd.Series(vs, dtype=object)
        t = Table(cols, pd.DataFrame(series, columns=names))
        self.session.store(out.name, t, out.options, self.line)

    def _xlsx(self, path, out, getnames, datarow):
        """A sheet (SHEET=, the first otherwise), or a range (RANGE='Sheet$A1:D20' or 'A1:D20'). A number
        stays a number, an Excel date becomes a SAS date (DATE9.), a date-time a SAS date-time; a
        column mixing text and numbers is character, as SAS does (MIXED=YES)."""
        import datetime as dt
        from openpyxl import load_workbook
        try:
            wb = load_workbook(path, read_only=True, data_only=True)
        except Exception as e:  # zipfile.BadZipFile, KeyError…: a file that is not an xlsx workbook
            raise SasError(f"PROC IMPORT: {path} is not a readable XLSX workbook ({e.__class__.__name__})", self.line)
        sheet, rng = self.opt("SHEET"), self.opt("RANGE")
        if rng and "$" in str(rng):
            sheet, _, rng = str(rng).partition("$")
            rng = rng or None
        if sheet is not None:
            names = {n.upper(): n for n in wb.sheetnames}
            if str(sheet).upper() not in names:
                raise SasError(f"PROC IMPORT: sheet '{sheet}' does not exist in {path} "
                               f"(sheets: {', '.join(wb.sheetnames)})", self.line)
            ws = wb[names[str(sheet).upper()]]
        else:
            ws = wb[wb.sheetnames[0]]
        cells = ws[rng] if rng else ws.iter_rows()
        rows = [[c.value for c in r] for r in cells]
        wb.close()
        rows = [r for r in rows if any(v is not None and str(v).strip() != "" for v in r)]
        if not rows:
            raise SasError(f"PROC IMPORT: the sheet of {path} is empty", self.line)
        width = max(len(r) for r in rows)
        rows = [(list(r) + [None] * width)[:width] for r in rows]
        header = [("" if v is None else str(v)) for v in rows[0]] if getnames else [f"VAR{i + 1}" for i in range(width)]
        data = rows[datarow - 1:]
        used = set()
        names = [sas_name(h or f"VAR{i + 1}", used) for i, h in enumerate(header)]
        cols, series = [], {}
        for i, nm in enumerate(names):
            vals = [r[i] for r in data]
            present = [v for v in vals if v is not None and not (isinstance(v, str) and v.strip() == "")]
            if present and all(isinstance(v, dt.datetime) for v in present) and \
                    any(v.time() != dt.time(0) for v in present):
                conv = [V.MISSING if v is None or isinstance(v, str) else (v - V.EPOCH_DT).total_seconds()
                        for v in vals]
                cols.append(Column(nm, "N", 8, "DATETIME19.", None))
                series[nm] = pd.Series(conv, dtype="float64")
            elif present and all(isinstance(v, (dt.date, dt.datetime)) for v in present):
                conv = [V.MISSING if v is None or isinstance(v, str) else
                        float(((v.date() if isinstance(v, dt.datetime) else v) - V.EPOCH).days) for v in vals]
                cols.append(Column(nm, "N", 8, "DATE9.", None))
                series[nm] = pd.Series(conv, dtype="float64")
            elif all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in present):
                conv = [V.MISSING if v is None or isinstance(v, str) else float(v) for v in vals]
                cols.append(Column(nm, "N", 8))
                series[nm] = pd.Series(conv, dtype="float64")
            else:
                def txt(v):
                    if v is None:
                        return ""
                    if isinstance(v, float):
                        return F.best(v, 32).strip()
                    if isinstance(v, (dt.date, dt.datetime)):
                        return v.isoformat()
                    return str(v).rstrip(" ")
                vs = [txt(v) for v in vals]
                cols.append(Column(nm, "C", max([len(v) for v in vs] + [1])))
                series[nm] = pd.Series(vs, dtype=object)
        t = Table(cols, pd.DataFrame(series, columns=names))
        self.session.store(out.name, t, out.options, self.line)


class ProcExport(Proc):
    name = "EXPORT"
    header_flags = {"REPLACE", "LABEL"}
    header_values = {"OUTFILE", "FILE", "DBMS", "OUTTABLE"}
    header_datasets = {"DATA"}
    statements = {"PUTNAMES", "DELIMITER", "SHEET"}

    def add(self, text, line, datalines):
        lx = Lexer(text, line)
        if lx.at_end():
            return
        k = lx.next().upper
        if k not in self.statements:
            raise Unsupported(f"The {k} statement of PROC EXPORT", line)
        lx.expect_op("=")
        t = lx.next()
        v = t.value
        if t.kind == "STR" and t.suffix == "x":
            from ..expr import literal_from_str
            v = literal_from_str(t).a
        self.stmts.append((k, v, line, None))

    def execute(self):
        dbms = str(self.values.get("DBMS", "CSV")).upper()
        if dbms not in DBMS and dbms not in XLSX:
            raise Unsupported(f"PROC EXPORT DBMS={dbms}", self.line)
        t = self.input_table()
        target = self.values.get("OUTFILE") or self.values.get("FILE")
        if target is None:
            raise SasError("PROC EXPORT requires OUTFILE=", self.line)
        is_ref = "OUTFILE" not in self.values and str(target).upper() in self.session.filerefs
        path = self.session.resolve_output(None if is_ref else target, target if is_ref else None, self.line)
        import os
        if dbms in XLSX:
            # an existing workbook gets one more sheet; REPLACE only applies to a sheet that is already there
            return self._xlsx(t, path)
        if os.path.exists(path) and "REPLACE" not in self.flags:
            self.log.warning(f"The file {path} already exists; add REPLACE to overwrite it.")
            return
        dlm = DBMS[dbms]
        putnames = True
        for k, v, line, _ in self.stmts:
            if k == "DELIMITER":
                dlm = v
            if k == "PUTNAMES":
                putnames = str(v).upper() in ("YES", "Y")
        buf = io.StringIO()
        w = csv.writer(buf, delimiter=dlm, lineterminator="\n", quoting=csv.QUOTE_MINIMAL)
        if putnames:
            w.writerow([(c.label if "LABEL" in self.flags and c.label else c.name) for c in t.columns])
        for r in t.df.itertuples(index=False, name=None):
            out = []
            for c, v in zip(t.columns, r):
                if c.is_char:
                    out.append(F.format_value(v, c.format, align=False) if c.format else (v or ""))
                elif V.num_missing(v):
                    out.append("")
                else:
                    out.append(F.format_value(v, c.format, align=False) if c.format else F.best(v, 32))
            w.writerow(out)
        with open(path, "w", encoding="utf-8", newline="") as f:
            f.write(buf.getvalue())
        self.log.note(f"{t.nobs} observations written to {path}.")

    def _xlsx(self, t, path):
        """One sheet per table (SHEET=, the table name otherwise); an existing workbook gets one more
        sheet (REPLACE replaces the sheet of the same name). Numbers and dates stay numbers and dates."""
        import datetime as dt
        import os
        from openpyxl import Workbook, load_workbook
        from openpyxl.styles import Font
        data = self.dsrefs.get("DATA")
        sheet = next((str(v) for k, v, _, _ in self.stmts if k == "SHEET"), None) or \
            (data.name.split(".")[-1] if data is not None else "Sheet1")
        sheet = re.sub(r"[\[\]\*\?/\\:]", "_", sheet)[:31]
        wb = load_workbook(path) if os.path.exists(path) else Workbook()
        if not os.path.exists(path):
            wb.remove(wb.active)
        if sheet in wb.sheetnames:
            if "REPLACE" not in self.flags:
                self.log.warning(f"Sheet {sheet} already exists in {path}; add REPLACE to overwrite it.")
                return
            del wb[sheet]
        ws = wb.create_sheet(sheet)
        putnames = next((str(v).upper() in ("YES", "Y") for k, v, _, _ in self.stmts if k == "PUTNAMES"), True)
        r0 = 1
        if putnames:
            for j, c in enumerate(t.columns, 1):
                ws.cell(1, j, c.label if "LABEL" in self.flags and c.label else c.name).font = Font(bold=True)
            r0 = 2
        for i, row in enumerate(t.df.itertuples(index=False, name=None)):
            for j, (c, v) in enumerate(zip(t.columns, row), 1):
                if c.is_char:
                    val = F.format_value(v, c.format, align=False).strip() if c.format else (v or None)
                elif V.num_missing(v):
                    val = None
                elif c.format and re.match(r"^(DATE|DDMMYY|MMDDYY|YYMMDD|E8601DA|IS8601DA|MONYY|WORDDATE)",
                                           c.format.upper()):
                    val = V.EPOCH + dt.timedelta(days=int(v))
                elif c.format and re.match(r"^(DATETIME|E8601DT|IS8601DT)", c.format.upper()):
                    val = V.EPOCH_DT + dt.timedelta(seconds=float(v))
                else:
                    val = float(v) if not float(v).is_integer() else int(v)
                cell = ws.cell(r0 + i, j, val)
                if isinstance(val, dt.datetime):
                    cell.number_format = "yyyy-mm-dd hh:mm:ss"
                elif isinstance(val, dt.date):
                    cell.number_format = "yyyy-mm-dd"
        try:
            wb.save(path)
        except OSError as e:
            raise SasError(f"PROC EXPORT: {path} cannot be written ({e.strerror})", self.line)
        self.session.ods.outputs.append({"kind": "XLSX", "path": path, "bytes": os.path.getsize(path)})
        self.log.note(f"{t.nobs} observations written to {path} (sheet {sheet}).")
