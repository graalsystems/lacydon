# Un mini pyspark en mémoire pour le test du comparateur (ADR 0105, H8) : juste ce que compare.py appelle.
import builtins
import json
import os
from collections import Counter

TABLES = json.loads(os.environ["GRAAL_FAKE_TABLES"])


def _name(n):
    return n.replace("`", "")


class Column:
    def __init__(self, fn, name, agg=None):
        self.fn, self.name, self.agg = fn, name, agg

    def alias(self, name):
        return Column(self.fn, name, self.agg)

    def isNull(self):
        return Column(lambda r: self.fn(r) is None, self.name)

    def isNotNull(self):
        return Column(lambda r: self.fn(r) is not None, self.name)

    def __and__(self, other):
        return Column(lambda r: bool(self.fn(r)) and bool(other.fn(r)), self.name)

    def __ne__(self, other):
        return Column(lambda r: self.fn(r) != other.fn(r), self.name)


def _col(c):
    return c if isinstance(c, Column) else col(c)


def col(name):
    key = _name(name)
    return Column(lambda r: r.get(key), key)


def count(c):
    c = _col(c)
    return Column(None, "count", lambda rows: builtins.sum(1 for r in rows if c.fn(r) is not None))


def _values(c, rows):
    return [v for v in (c.fn(r) for r in rows) if v is not None]


def sum(c):  # noqa: A001 (nom de pyspark)
    c = _col(c)
    return Column(None, "sum", lambda rows: builtins.sum(_values(c, rows)) if _values(c, rows) else None)


def min(c):  # noqa: A001
    c = _col(c)
    return Column(None, "min", lambda rows: builtins.min(_values(c, rows)) if _values(c, rows) else None)


def max(c):  # noqa: A001
    c = _col(c)
    return Column(None, "max", lambda rows: builtins.max(_values(c, rows)) if _values(c, rows) else None)


def struct(*cols):
    cols = [_col(c) for c in cols]
    return Column(lambda r: [c.fn(r) for c in cols], "struct")


def to_json(c):
    return Column(lambda r: json.dumps(c.fn(r)), "to_json")


def sha2(c, bits):
    return Column(lambda r: str(hash(c.fn(r))), "sha2")


class Row(dict):
    def __getitem__(self, k):
        return dict.__getitem__(self, k)

    def asDict(self):
        return dict(self)


class Frame:
    def __init__(self, rows, types, prefix=None):
        self.rows, self.types, self.prefix = rows, types, prefix

    @property
    def dtypes(self):
        return list(self.types.items())

    @property
    def columns(self):
        return list(self.types)

    def count(self):
        return len(self.rows)

    def agg(self, *cols):
        return Frame([Row({c.name: c.agg(self.rows) for c in cols})], {c.name: "x" for c in cols})

    def collect(self):
        return [Row(r) for r in self.rows]

    def select(self, *cols):
        cols = [_col(c) for c in cols]
        return Frame([{c.name: c.fn(r) for c in cols} for r in self.rows], {c.name: self.types.get(c.name, "x") for c in cols})

    def withColumn(self, name, c):
        return Frame([dict(r, **{name: c.fn(r)}) for r in self.rows], dict(self.types, **{name: "string"}))

    def alias(self, prefix):
        return Frame(self.rows, self.types, prefix)

    def join(self, other, on, how):
        assert how == "full_outer"
        def key(r):
            return tuple(r.get(k) for k in on)
        left = {key(r): r for r in self.rows}
        right = {key(r): r for r in other.rows}
        out = []
        for k in list(left) + [k for k in right if k not in left]:
            row = dict(zip(on, k))
            for side, rows in ((self.prefix, left), (other.prefix, right)):
                for c, v in (rows.get(k) or {}).items():
                    if c not in on:
                        row[side + "." + c] = v
            out.append(row)
        return Frame(out, {})

    def filter(self, c):
        return Frame([r for r in self.rows if c.fn(r)], self.types)

    def exceptAll(self, other):
        rest = Counter(json.dumps(r, sort_keys=True) for r in other.rows)
        out = []
        for r in self.rows:
            k = json.dumps(r, sort_keys=True)
            if rest[k]:
                rest[k] -= 1
            else:
                out.append(r)
        return Frame(out, self.types)

    def limit(self, n):
        return Frame(self.rows[:n], self.types)


class Reader:
    def format(self, kind):
        self.kind = kind
        return self

    def load(self, path):
        t = TABLES[self.kind + ":" + path]
        return Frame(t["rows"], t["types"])


class Spark:
    @property
    def read(self):
        return Reader()

    def table(self, name):
        t = TABLES.get(_name(name))
        if t is None:
            raise RuntimeError("Table or view not found: " + name)
        return Frame(t["rows"], t["types"])


class Builder:
    def getOrCreate(self):
        return Spark()


class SparkSession:
    builder = Builder()
