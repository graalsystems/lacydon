# SPDX-License-Identifier: Apache-2.0
"""PROC SORT : BY (DESCENDING), OUT=, DUPOUT=, NODUPKEY, NODUPRECS/NODUP. Tri stable (EQUALS),
valeur manquante en tête, caractères par ordre des octets."""

from ..errors import SasError
from .base import Proc, sort_keys


class ProcSort(Proc):
    name = "SORT"
    header_flags = {"NODUPKEY", "NODUPRECS", "NODUP", "EQUALS", "NOEQUALS", "FORCE", "REVERSE", "TAGSORT",
                    "THREADS", "NOTHREADS"}
    header_values = {"SORTSEQ", "SORTSIZE"}
    header_datasets = {"DATA", "OUT", "DUPOUT"}
    statements = {"BY", "WHERE", "FORMAT", "LABEL", "KEY"}

    def execute(self):
        t = self.input_table()
        if self.stmt("KEY"):
            from ..errors import Unsupported
            raise Unsupported("PROC SORT … KEY", self.line)
        if "SORTSEQ" in self.values:
            from ..errors import Unsupported
            raise Unsupported("PROC SORT SORTSEQ=", self.line)
        if "REVERSE" in self.flags:
            from ..errors import Unsupported
            raise Unsupported("PROC SORT REVERSE", self.line)
        by = self.by_list(t)
        if not by:
            raise SasError("PROC SORT exige une instruction BY", self.line)
        keys = sort_keys(t, by)
        order = sorted(range(t.nobs), key=lambda i: keys[i])
        df = t.df.iloc[order].reset_index(drop=True)
        dup_rows = []
        if "NODUPKEY" in self.flags:
            keep = []
            prev = object()
            for pos, i in enumerate(order):
                k = keys[i]
                if k != prev:
                    keep.append(pos)
                else:
                    dup_rows.append(pos)
                prev = k
            removed = len(dup_rows)
            dups = df.iloc[dup_rows].reset_index(drop=True)
            df = df.iloc[keep].reset_index(drop=True)
            self.log.note(f"{removed} observations avec des valeurs de clé en double ont été supprimées.")
        elif self.flags & {"NODUPRECS", "NODUP"}:
            keep = []
            prev = None
            rows = list(df.itertuples(index=False, name=None))
            norm = [tuple((x.rstrip() if isinstance(x, str) else ("." if x != x else x)) for x in r) for r in rows]
            for pos, r in enumerate(norm):
                if r != prev:
                    keep.append(pos)
                else:
                    dup_rows.append(pos)
                prev = r
            dups = df.iloc[dup_rows].reset_index(drop=True)
            df = df.iloc[keep].reset_index(drop=True)
            self.log.note(f"{len(dup_rows)} observations en double ont été supprimées.")
        out = t.with_df(df)
        target = self.dsrefs.get("OUT")
        name = target.name if target else self.input_name
        opts = target.options if target else {}
        self.session.store(name, out, opts, self.line)
        if "DUPOUT" in self.dsrefs and dup_rows:
            self.session.store(self.dsrefs["DUPOUT"].name, t.with_df(dups), self.dsrefs["DUPOUT"].options, self.line)
        elif "DUPOUT" in self.dsrefs:
            self.session.store(self.dsrefs["DUPOUT"].name, t.with_df(df.iloc[0:0]), {}, self.line)
