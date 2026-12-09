# SPDX-License-Identifier: Apache-2.0
"""PROC CONTENTS : attributs des variables d'une table (ou de toute une bibliothèque, DATA=lib._ALL_),
OUT= (LIBNAME MEMNAME NAME TYPE LENGTH VARNUM LABEL FORMAT NOBS), VARNUM, SHORT, NOPRINT."""

from ..errors import SasError
from ..table import Column, Table
from .base import Proc, render_table


class ProcContents(Proc):
    name = "CONTENTS"
    header_flags = {"VARNUM", "SHORT", "NOPRINT", "NODS", "DETAILS", "NODETAILS", "POSITION", "ORDER",
                    "CENTILES", "DIRECTORY", "FMTLEN"}
    header_values = {"ORDER", "MEMTYPE"}
    header_datasets = {"DATA", "OUT"}
    statements = set()

    def execute(self):
        ref = self.dsrefs.get("DATA")
        if ref is None:
            ref_name = self.session.last_table
            if ref_name is None:
                raise SasError("PROC CONTENTS : aucune table", self.line)
        else:
            ref_name = ref.name
        lib, member = self.session.split_name(ref_name)
        if member.upper() == "_ALL_":
            library = self.session.library(lib)
            members = library.members()
        else:
            members = [member]
        out_rows = []
        listing = []
        for m in members:
            t = self.session.get_table(f"{lib}.{m}", self.line)
            cols = list(enumerate(t.columns, 1))
            if "VARNUM" not in self.flags and str(self.values.get("ORDER", "")).upper() != "VARNUM":
                cols = sorted(cols, key=lambda x: x[1].name.upper())
            if "SHORT" in self.flags:
                listing.append(" ".join(c.name for _, c in cols))
            else:
                listing.append(f"Table {lib.upper()}.{m.upper()} : {t.nobs} observations, {len(t.columns)} variables")
                listing.append("")
                rows = [[str(i), c.name, "Car" if c.is_char else "Num", str(c.length), c.format or "",
                         c.informat or "", c.label or ""] for i, c in cols]
                listing.extend(render_table(["#", "Variable", "Type", "Long.", "Format", "Informat", "Libellé"],
                                            rows, ["R", "L", "L", "R", "L", "L", "L"]))
                listing.append("")
            for i, c in enumerate(t.columns, 1):
                out_rows.append((lib.upper(), m.upper(), c.name, 2.0 if c.is_char else 1.0, float(c.length),
                                 float(i), c.label or "", __import__("graal_sas.formats", fromlist=["x"]).parse_spec(c.format).name if c.format else "",
                                 float(t.nobs)))
        if "NOPRINT" not in self.flags:
            self.session.listing_write(listing, self)
        if "OUT" in self.dsrefs:
            cols = [Column("LIBNAME", "C", 8), Column("MEMNAME", "C", 32), Column("NAME", "C", 32),
                    Column("TYPE", "N", 8), Column("LENGTH", "N", 8), Column("VARNUM", "N", 8),
                    Column("LABEL", "C", 256), Column("FORMAT", "C", 32), Column("NOBS", "N", 8)]
            out = self.dsrefs["OUT"]
            self.session.store(out.name, Table.from_rows(cols, out_rows), out.options, self.line)
