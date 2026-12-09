# SPDX-License-Identifier: Apache-2.0
"""Les tables SAS en mémoire : un DataFrame pandas (numérique = float64 avec NaN, caractère = str sans
blancs de fin) et les métadonnées de chaque colonne (type, longueur, format, informat, libellé)."""

import re
from dataclasses import dataclass, replace

import numpy as np
import pandas as pd

from .errors import SasError


@dataclass
class Column:
    name: str
    type: str = "N"          # N ou C
    length: int = 8
    format: str | None = None
    informat: str | None = None
    label: str | None = None

    @property
    def key(self):
        return self.name.upper()

    @property
    def is_char(self):
        return self.type == "C"

    def copy(self, **kw):
        return replace(self, **kw)


class Table:
    def __init__(self, columns, df=None, label=None):
        self.columns = list(columns)
        self.label = label
        if df is None:
            df = pd.DataFrame({c.name: pd.Series([], dtype=object if c.is_char else "float64") for c in self.columns})
        self.df = df
        self._index = {c.key: i for i, c in enumerate(self.columns)}

    @classmethod
    def from_rows(cls, columns, rows):
        cols = list(columns)
        if rows:
            data = list(zip(*rows))
        else:
            data = [[] for _ in cols]
        series = {}
        for c, vals in zip(cols, data):
            if c.is_char:
                series[c.name] = pd.Series(list(vals), dtype=object)
            else:
                series[c.name] = pd.Series(np.asarray(vals, dtype="float64"))
        df = pd.DataFrame(series, columns=[c.name for c in cols])
        return cls(cols, df)

    @classmethod
    def from_dataframe(cls, df, metas=None):
        """Un DataFrame quelconque (CSV, Parquet, SQL) normalisé vers les deux types SAS."""
        metas = {k.upper(): v for k, v in (metas or {}).items()}
        cols = []
        out = {}
        for name in df.columns:
            s = df[name]
            meta = metas.get(str(name).upper())
            if pd.api.types.is_bool_dtype(s):
                vals = s.astype("float64")
                col = Column(str(name), "N", 8)
            elif pd.api.types.is_numeric_dtype(s):
                vals = pd.to_numeric(s, errors="coerce").astype("float64")
                col = Column(str(name), "N", 8)
            elif pd.api.types.is_datetime64_any_dtype(s):
                base = pd.Timestamp("1960-01-01")
                if (s.dropna().dt.normalize() == s.dropna()).all() and not (meta and meta.format and "DATETIME" in meta.format.upper()):
                    vals = ((s - base).dt.days).astype("float64")
                    col = Column(str(name), "N", 8, "DATE9.")
                else:
                    vals = ((s - base).dt.total_seconds()).astype("float64")
                    col = Column(str(name), "N", 8, "DATETIME19.")
            else:
                def conv(v):
                    if v is None or (isinstance(v, float) and v != v):
                        return ""
                    if isinstance(v, bytes):
                        v = v.decode("utf-8", errors="replace")
                    if hasattr(v, "isoformat") and not isinstance(v, str):
                        return v.isoformat()
                    return str(v).rstrip(" ")
                vals = s.map(conv).astype(object)
                ln = int(vals.map(len).max()) if len(vals) else 1
                col = Column(str(name), "C", max(ln, 1))
            if meta:
                col = col.copy(length=meta.length if meta.type == col.type else col.length,
                               format=meta.format if meta.format else col.format,
                               informat=meta.informat, label=meta.label)
                if meta.name:
                    col.name = meta.name if meta.name.upper() == col.key else col.name
            cols.append(col)
            out[col.name] = vals.values if not col.is_char else list(vals)
        frame = pd.DataFrame({c.name: (pd.Series(out[c.name], dtype=object) if c.is_char else
                                       pd.Series(out[c.name], dtype="float64")) for c in cols},
                             columns=[c.name for c in cols])
        return cls(cols, frame)

    def col(self, name):
        i = self._index.get(name.upper())
        return self.columns[i] if i is not None else None

    def has(self, name):
        return name.upper() in self._index

    @property
    def nobs(self):
        return len(self.df)

    def names(self):
        return [c.name for c in self.columns]

    def rows(self):
        return list(self.df.itertuples(index=False, name=None))

    def copy(self):
        return Table([c.copy() for c in self.columns], self.df.copy(), self.label)

    def select(self, names):
        cols = [self.col(n) for n in names]
        return Table([c.copy() for c in cols], self.df[[c.name for c in cols]].copy(), self.label)

    def rename(self, mapping):
        m = {k.upper(): v for k, v in mapping.items()}
        cols = []
        ren = {}
        for c in self.columns:
            if c.key in m:
                nc = c.copy(name=m[c.key])
                ren[c.name] = nc.name
                cols.append(nc)
            else:
                cols.append(c.copy())
        return Table(cols, self.df.rename(columns=ren), self.label)

    def with_df(self, df):
        return Table([c.copy() for c in self.columns], df, self.label)


def expand_varlist(tokens, available, line=None, allow_new=False):
    """Une liste de variables SAS (``a b``, ``x1-x3``, ``a--c``, ``_numeric_``, ``pre:``) contre une
    liste ordonnée de colonnes ``available`` (objets Column)."""
    names = [c.name for c in available]
    upper = [n.upper() for n in names]
    out = []
    i = 0
    while i < len(tokens):
        t = tokens[i]
        tu = t.upper()
        if tu == "_ALL_":
            out.extend(names)
        elif tu == "_NUMERIC_":
            out.extend(c.name for c in available if not c.is_char)
        elif tu == "_CHARACTER_" or tu == "_CHAR_":
            out.extend(c.name for c in available if c.is_char)
        elif tu.endswith(":"):
            p = tu[:-1]
            hits = [n for n, u in zip(names, upper) if u.startswith(p)]
            if not hits and not allow_new:
                raise SasError(f"Aucune variable ne commence par {t[:-1]}", line)
            out.extend(hits)
        elif "--" in t:
            a, b = t.split("--", 1)
            typ = None
            if "-NUMERIC-" in tu or "-CHARACTER-" in tu:
                raise SasError(f"Liste de variables non prise en charge : {t}", line)
            try:
                ia, ib = upper.index(a.upper()), upper.index(b.upper())
            except ValueError:
                raise SasError(f"Variable inconnue dans la liste {t}", line)
            out.extend(names[ia:ib + 1] if ia <= ib else names[ib:ia + 1])
        elif "-" in t:
            m = re.fullmatch(r"([A-Za-z_]+?)(\d+)-\1?(\d+)", t, re.I)
            if not m:
                m2 = re.fullmatch(r"([A-Za-z_][A-Za-z0-9_]*?)(\d+)-([A-Za-z_][A-Za-z0-9_]*?)(\d+)", t)
                if not m2 or m2.group(1).upper() != m2.group(3).upper():
                    raise SasError(f"Liste de variables invalide : {t}", line)
                pre, a, b = m2.group(1), m2.group(2), m2.group(4)
            else:
                pre, a, b = m.group(1), m.group(2), m.group(3)
            ia, ib = int(a), int(b)
            step = 1 if ib >= ia else -1
            for k in range(ia, ib + step, step):
                nm = f"{pre}{k}"
                if nm.upper() in upper:
                    out.append(names[upper.index(nm.upper())])
                elif allow_new:
                    out.append(nm)
                else:
                    raise SasError(f"Variable {nm} inconnue (liste {t})", line)
        else:
            if tu in upper:
                out.append(names[upper.index(tu)])
            elif allow_new:
                out.append(t)
            else:
                raise SasError(f"Variable {t} introuvable", line)
        i += 1
    # dédoublonnage en gardant l'ordre
    seen = set()
    res = []
    for n in out:
        if n.upper() not in seen:
            seen.add(n.upper())
            res.append(n)
    return res


def read_varlist(lx, stop_ops=(";",), stop_names=()):
    """Lit des jetons de liste de variables depuis un lexer jusqu'à un opérateur d'arrêt."""
    toks = []
    while True:
        t = lx.peek()
        if t.kind == "EOF" or (t.kind == "OP" and t.value in stop_ops):
            break
        if t.kind == "NAME" and t.upper in stop_names and lx.peek(1).is_op("="):
            break
        if t.kind != "NAME":
            if t.is_op("-") and toks:
                # x1-x3, a--b, a-numeric-b : recoller
                lx.next()
                if lx.peek().is_op("-"):
                    lx.next()
                    nxt = lx.expect_name()
                    toks[-1] = toks[-1] + "--" + nxt
                else:
                    nxt = lx.expect_name()
                    toks[-1] = toks[-1] + "-" + nxt
                continue
            if t.is_op(":") and toks:
                lx.next()
                toks[-1] = toks[-1] + ":"
                continue
            break
        lx.next()
        toks.append(t.value)
    return toks
