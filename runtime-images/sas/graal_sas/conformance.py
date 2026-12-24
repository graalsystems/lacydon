# SPDX-License-Identifier: Apache-2.0
"""The conformance bench: runs each program of the corpus and compares its tables with the expected
outputs (docs/adr/0052 §4).

Header of a corpus program:

    /* graal-corpus
       exit: 0                 expected exit code (0, 2 or 3)
       tables: WORK.A, WORK.B  tables compared with <name>.expected/<table>.csv
       unordered: WORK.B       compared as a multiset (order not defined by SAS)
       log: text               a log line must contain this text (repeatable)
       error: text             the expected ERROR must contain this text (codes 2 and 3)
       construct: name         the covered construct (published list)
       outputs: a.html, b.xlsx the produced files listed by the status, each once, in this order
    */

Expected file: CSV, header of column names (``$`` suffix = character column), missing numeric
value = empty field. Comparison: column names and types, number of rows, values
(numerics to 1e-9 relative, characters without trailing blanks)."""

import csv
import io
import math
import os
import re
import sys
import tempfile
from dataclasses import dataclass, field

from .log import Log
from .session import Session

HEADER_RE = re.compile(r"/\*\s*graal-corpus(.*?)\*/", re.S)


@dataclass
class Spec:
    path: str
    exit: int = 0
    tables: list = field(default_factory=list)
    unordered: set = field(default_factory=set)
    logs: list = field(default_factory=list)
    errors: list = field(default_factory=list)
    constructs: list = field(default_factory=list)
    outputs: list | None = None


def read_spec(path):
    with open(path, encoding="utf-8") as f:
        text = f.read()
    m = HEADER_RE.search(text)
    spec = Spec(path)
    if not m:
        raise ValueError(f"{path}: graal-corpus header missing")
    for line in m.group(1).splitlines():
        line = line.strip()
        if not line or ":" not in line:
            continue
        k, _, v = line.partition(":")
        k, v = k.strip().lower(), v.strip()
        if k == "exit":
            spec.exit = int(v)
        elif k == "tables":
            spec.tables = [x.strip().upper() for x in v.split(",") if x.strip()]
        elif k == "unordered":
            spec.unordered = {x.strip().upper() for x in v.split(",") if x.strip()}
        elif k == "log":
            spec.logs.append(v)
        elif k == "error":
            spec.errors.append(v)
        elif k == "outputs":
            spec.outputs = [x.strip() for x in v.split(",") if x.strip()]
        elif k == "construct":
            spec.constructs.extend(x.strip() for x in v.split(",") if x.strip())
    return spec, text


def _norm_num(s):
    if s is None or s == "":
        return None
    return float(s)


def compare_table(actual, expected_path, ordered=True):
    """List of differences (empty = conformant)."""
    with open(expected_path, encoding="utf-8", newline="") as f:
        rows = list(csv.reader(f))
    header = rows[0]
    exp_rows = rows[1:]
    names = []
    types = []
    for h in header:
        if h.endswith("$"):
            names.append(h[:-1])
            types.append("C")
        else:
            names.append(h)
            types.append("N")
    diffs = []
    act_names = [c.name for c in actual.columns]
    if [n.upper() for n in act_names] != [n.upper() for n in names]:
        return [f"columns: expected {names}, got {act_names}"]
    for c, t in zip(actual.columns, types):
        if c.type != t:
            diffs.append(f"type of {c.name}: expected {t}, got {c.type}")
    if diffs:
        return diffs
    act = list(actual.df.itertuples(index=False, name=None))
    if len(act) != len(exp_rows):
        diffs.append(f"rows: expected {len(exp_rows)}, got {len(act)}")

    def key_act(r):
        return tuple(("" if (isinstance(v, float) and v != v) else (round(v, 9) if isinstance(v, float) else str(v).rstrip()))
                     for v in r)

    def key_exp(r):
        out = []
        for v, t in zip(r, types):
            if t == "N":
                try:
                    out.append("" if v == "" else round(float(v), 9))
                except ValueError:
                    out.append(v)
            else:
                out.append(v.rstrip())
        return tuple(out)
    if not ordered:
        act = sorted(act, key=lambda r: [str(x) for x in key_act(r)])
        exp_rows = sorted(exp_rows, key=lambda r: [str(x) for x in key_exp(r)])
    for i, (a, e) in enumerate(zip(act, exp_rows)):
        e = (e + [""] * len(types))[: len(types)]
        for j, (av, ev, t) in enumerate(zip(a, e, types)):
            if t == "N":
                try:
                    en = _norm_num(ev)
                except ValueError:
                    diffs.append(f"row {i + 1}, {names[j]}: non-numeric expected value {ev!r}")
                    continue
                an = None if (isinstance(av, float) and av != av) else av
                if en is None and an is None:
                    continue
                if en is None or an is None or not math.isclose(an, en, rel_tol=1e-9, abs_tol=1e-12):
                    diffs.append(f"row {i + 1}, {names[j]}: expected {ev!r}, got {av!r}")
            else:
                if (av or "").rstrip() != ev.rstrip():
                    diffs.append(f"row {i + 1}, {names[j]}: expected {ev!r}, got {av!r}")
        if len(diffs) > 20:
            break
    return diffs


def run_program(path, out_dir=None):
    spec, text = read_spec(path)
    buf = io.StringIO()
    log = Log(stream=buf)
    with tempfile.TemporaryDirectory() as tmp:
        files = os.path.join(os.path.dirname(path), "files")
        s = Session(program_path=path, out_dir=out_dir or tmp, files_dir=files if os.path.isdir(files) else tmp,
                    log=log, echo_listing=True)
        code = s.run_text(text)
    problems = []
    if code != spec.exit:
        problems.append(f"exit code: expected {spec.exit}, got {code}")
    exp_dir = os.path.splitext(path)[0] + ".expected"
    for t in spec.tables:
        lib, _, member = t.partition(".")
        if not member:
            lib, member = "WORK", lib
        try:
            actual = s.libs[lib].get(member)
        except Exception as e:  # noqa: BLE001
            problems.append(f"{t}: table missing ({e})")
            continue
        ep = os.path.join(exp_dir, f"{member.lower()}.csv")
        if not os.path.exists(ep):
            problems.append(f"{t}: expected file {ep} missing")
            continue
        for d in compare_table(actual, ep, ordered=t not in spec.unordered):
            problems.append(f"{t}: {d}")
    if spec.outputs is not None:
        names = [o.get("name") for o in s.status.get("outputs") or []]
        if names != spec.outputs:
            problems.append(f"output files: expected {spec.outputs}, got {names}")
    log_text = buf.getvalue()
    for want in spec.logs:
        if want not in log_text:
            problems.append(f"log: '{want}' missing")
    err_lines = [ln for ln in log_text.splitlines() if ln.startswith("ERROR")]
    for want in spec.errors:
        if not any(want in ln for ln in err_lines):
            problems.append(f"expected an ERROR containing “{want}”; got: {err_lines[:3]}")
    if spec.exit == 0 and err_lines:
        problems.append(f"unexpected ERROR:  {err_lines[:3]}")
    if "Internal error" in log_text:
        problems.append("engine failure (exception not translated into ERROR)")
    return spec, problems, log_text


def corpus_files(root):
    out = []
    for d, _, files in os.walk(root):
        parts = os.path.relpath(d, root).split(os.sep)
        if "files" in parts or any(x.endswith(".expected") for x in parts):  # helper files, subfolders included
            continue
        for f in files:
            if f.endswith(".sas"):
                out.append(os.path.join(d, f))
    return sorted(out)


def main(argv=None):
    root = (argv or sys.argv[1:] or [os.path.join(os.path.dirname(__file__), "..", "corpus")])[0]
    ok = ko = 0
    by_cat = {}
    for p in corpus_files(root):
        spec, problems, log_text = run_program(p)
        cat = os.path.basename(os.path.dirname(p))
        c = by_cat.setdefault(cat, [0, 0])
        if problems:
            ko += 1
            c[1] += 1
            print(f"FAILED {os.path.relpath(p, root)}")
            for pr in problems[:8]:
                print(f"    {pr}")
        else:
            ok += 1
            c[0] += 1
    print()
    for cat, (a, b) in sorted(by_cat.items()):
        print(f"{cat:12s} {a:4d} passing / {a + b:4d}")
    print(f"TOTAL        {ok:4d} passing / {ok + ko:4d}")
    return 0 if ko == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
