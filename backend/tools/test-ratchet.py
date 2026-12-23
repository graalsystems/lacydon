#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Ratchet of the backend's red tests, name by name.

    python3 backend/tools/test-ratchet.py                # from the repository root
    python3 tools/test-ratchet.py                        # from backend/
    python3 tools/test-ratchet.py --prune                # removes the fixed reds from the list
    python3 tools/test-ratchet.py --key simple           # after the merge of the poms (C8)

┌─ WHY THIS FILE EXISTS ──────────────────────────────────────────────────────┐
│ `testFailureIgnore=true` (backend/pom.xml) makes `verify` return exit 0     │
│ with 103 inherited reds. Removing it today would paint EVERY build red, so  │
│ nothing could be read anymore. Keeping it with nothing else lets any NEW    │
│ red through. This script is the in-between: the list of known reds          │
│ (`known-red-tests.txt`) is the ceiling, and a red that is not in it makes   │
│ the build fail.                                                             │
│                                                                            │
│ The list ONLY SHRINKS. Never add a line to get a build through: fix the     │
│ test, or delete it and declare it.                                          │
└─────────────────────────────────────────────────────────────────────────────┘

Identity of a test (`--key`):
  module (default): (Maven module, SIMPLE class, method). The package may change
                    (rename fr.layer4 -> graal.systems, C5) without touching the list.
  simple          : (SIMPLE class, method). The module may change too (merge C8).
Both count as a multiset: two red `ClientTests#clients` require two lines.

Read: `**/target/surefire-reports/TEST-*.xml` under the backend root. failsafe writes its
reports into this SAME folder (root pom, `reportsDirectory`): the
`*IntegrationTest(s)` classes are therefore excluded by default — they will have their own ceiling
(C9-5). `--with-it` counts them anyway.

Exit: 0 if REDS <= ceiling and no unknown red; 1 if the ratchet bites;
2 if nothing was read (no report = no suite launched, this is NOT "green").
"""
import argparse
import collections
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_ROOT = os.path.dirname(HERE)
DEFAULT_LIST = os.path.join(HERE, "known-red-tests.txt")
IT_FAILSAFE = re.compile(r"IntegrationTests?$")


def test_key(mode, module, class_name, method):
    simple = class_name.split(".")[-1]
    return (simple, method) if mode == "simple" else (module, simple, method)


def item_name(k):
    return "#".join(k[-2:]) if len(k) == 2 else f"{k[0]} {k[1]}#{k[2]}"


def read_reports(root, with_it):
    """[(status, module, class, method)] from the surefire/failsafe reports."""
    lines, excluded, unreadable = [], 0, []
    reason = os.path.join(root, "**", "target", "surefire-reports", "TEST-*.xml")
    for p in sorted(glob.glob(reason, recursive=True)):
        module = os.path.relpath(p, root).split(os.sep + "target" + os.sep)[0]
        try:
            xml_root = ET.parse(p).getroot()
        except ET.ParseError:
            unreadable.append(p)
            continue
        for tc in xml_root.iter("testcase"):
            class_name = tc.get("classname") or ""
            if not with_it and IT_FAILSAFE.search(class_name):
                excluded += 1
                continue
            if tc.find("failure") is not None:
                status = "FAIL"
            elif tc.find("error") is not None:
                status = "ERROR"
            elif tc.find("skipped") is not None:
                status = "SKIP"
            else:
                status = "OK"
            lines.append((status, module, class_name, tc.get("name") or ""))
    return lines, excluded, unreadable


def read_list(file_or_url_path):
    """Lines "module<TAB>class<TAB>method"; "#" = comment."""
    headers, entries = [], []
    with open(file_or_url_path, encoding="utf-8") as f:
        for n, raw in enumerate(f, 1):
            line = raw.rstrip("\n")
            if not line.strip() or line.lstrip().startswith("#"):
                if not entries:
                    headers.append(line)
                continue
            fields = line.split("\t")
            if len(fields) != 3 or not all(fields):
                sys.exit(f"{file_or_url_path}:{n}: expected 'module<TAB>class<TAB>method', read {line!r}")
            entries.append(tuple(fields))
    return headers, entries


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--root", default=DEFAULT_ROOT, help="backend root (default: ..)")
    ap.add_argument("--entries", default=DEFAULT_LIST, help="list of known red tests")
    ap.add_argument("--key", choices=("module", "simple"), default="module")
    ap.add_argument("--with-it", action="store_true",
                    help="also count the failsafe *IntegrationTest(s)")
    ap.add_argument("--prune", action="store_true",
                    help="rewrite the list WITHOUT the red tests that turned green or are absent (never any addition)")
    a = ap.parse_args()

    tests, excluded, unreadable = read_reports(a.root, a.with_it)
    headers, entries = read_list(a.entries)
    cap = len(entries)

    for p in unreadable:
        print(f"WARNING: unreadable report, skipped: {os.path.relpath(p, a.root)}")
    if not tests:
        print(f"ERROR: no surefire report under {a.root}/**/target/surefire-reports.", file=sys.stderr)
        print("       No suite ran: this is NOT 'zero red'.", file=sys.stderr)
        return 2

    red = lambda s: s in ("FAIL", "ERROR")
    known = collections.Counter(test_key(a.key, *e) for e in entries)
    failures = collections.Counter(test_key(a.key, m, c, t) for s, m, c, t in tests if red(s))
    seen_keys = collections.defaultdict(list)
    for s, m, c, t in tests:
        seen_keys[test_key(a.key, m, c, t)].append(s)

    new_items = []
    for k, n in sorted(failures.items()):
        if n > known.get(k, 0):
            new_items.append((k, n - known.get(k, 0)))
    fixed = sorted(k for k in known if k in seen_keys and failures.get(k, 0) < known[k])
    absent = sorted(k for k in known if k not in seen_keys)

    total_failures = sum(failures.values())
    item_count = collections.Counter("RED" if red(s) else s for s, *_ in tests)
    print(f"tests={len(tests)} green={item_count['OK']} skipped={item_count['SKIP']} red={total_failures}"
          f" (key={a.key}, *IntegrationTest(s) excluded={excluded})")

    if a.prune:
        keep, removed = [], []
        remaining_items = collections.Counter(failures)
        for e in entries:
            k = test_key(a.key, *e)
            if remaining_items[k] > 0:
                remaining_items[k] -= 1
                keep.append(e)
            else:
                removed.append(e)
        with open(a.entries, "w", encoding="utf-8") as f:
            f.write("\n".join(headers).rstrip("\n") + "\n")
            f.writelines("\t".join(e) + "\n" for e in keep)
        for e in removed:
            print(f"   removed: {e[0]} {e[1]}#{e[2]}")
        print(f"list pruned: {cap} -> {len(keep)} lines ({len(removed)} removed)")
        entries, cap = keep, len(keep)
        known = collections.Counter(test_key(a.key, *e) for e in entries)
        fixed, absent = [], []

    failure = False
    if new_items:
        failure = True
        print(f"\nNEW REDS ({sum(n for _, n in new_items)}) — absent from {os.path.relpath(a.entries)}:")
        for k, n in new_items:
            statuses = ",".join(sorted(set(s for s in seen_keys[k] if red(s))))
            print(f"   {item_name(k)}  [{statuses}]" + (f"  x{n}" if n > 1 else ""))
        print("   -> fix the test. Do NOT add a line to the list to make a build pass.")
    if total_failures > cap:
        failure = True
        print(f"\nREDS={total_failures} > cap={cap}")
    if fixed or absent:
        print(f"\nKnown red tests that no longer are ({len(fixed)} green, {len(absent)} absent):")
        for k in fixed:
            print(f"   green  : {item_name(k)}")
        for k in absent:
            print(f"   absent : {item_name(k)}")
        print("   -> remove them from the list: python3 tools/test-ratchet.py --prune (from backend/),")
        print("      after a FULL verify. The ceiling never goes back up.")

    if failure:
        print("\nRATCHET: FAILED")
        return 1
    print(f"\nREDS={total_failures} ≤ cap={cap}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
