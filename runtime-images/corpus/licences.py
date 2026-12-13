#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Relevé des licences déclarées des paquets installés dans un venv (bibliothèque standard seule).

Usage : <venv>/bin/python -I runtime-images/corpus/licences.py [--tsv]
Rejoue le relevé de runtime-images/README.md (« Licences à connaître », image corpus) : pour chaque
distribution installée, le nom, la version, la licence déclarée (`License-Expression`, sinon `License`,
sinon les classifieurs `License ::`) et sa famille. C'est un relevé de MÉTADONNÉES déclarées, pas un
avis juridique ; pip, pytest et les outils de test ajoutés au venv sont écartés avec `--lock FICHIER`
(les paquets du verrou seulement).
"""
from __future__ import annotations

import argparse
import re
import sys
from importlib import metadata
from pathlib import Path

PERMISSIVE = ("mit", "bsd", "apache", "isc", "psf", "python software foundation", "unlicense",
              "zlib", "0bsd", "cc0", "public domain", "hpnd", "bsl-1.0", "boost")
WEAK = ("mpl", "mozilla", "lgpl", "gnu lesser", "eclipse", "epl", "cddl")
STRONG = ("gpl", "gnu general public", "agpl", "affero")


def declared(dist: metadata.Distribution) -> str:
    md = dist.metadata
    expr = md.get("License-Expression")
    if expr:
        return expr.strip()
    lic = (md.get("License") or "").strip()
    if lic and lic.upper() != "UNKNOWN" and len(lic) <= 100 and "\n" not in lic:
        return lic
    cls = [c.split("::")[-1].strip() for c in md.get_all("Classifier") or [] if c.startswith("License ::")]
    cls = [c for c in cls if c != "OSI Approved"]
    if cls:
        return " ; ".join(cls)
    return lic.splitlines()[0][:100] + " (texte)" if lic and lic.upper() != "UNKNOWN" else ""


def family(text: str) -> str:
    low = text.lower()
    if not low:
        return "inconnue"
    # Une expression « A AND B » ou « A OR B » prend la famille la plus contraignante qu'elle cite.
    if any(re.search(rf"(?<![a-z]){re.escape(k)}", low) for k in STRONG) and "lgpl" not in low.replace("agpl", ""):
        return "copyleft fort"
    if any(re.search(rf"(?<![a-z]){re.escape(k)}", low) for k in WEAK):
        return "copyleft faible"
    if any(k in low for k in PERMISSIVE):
        return "permissive"
    return "inconnue"


def lock_names(path: Path) -> set[str]:
    out = set()
    for line in path.read_text(encoding="utf-8").splitlines():
        m = re.match(r"^([A-Za-z0-9_.-]+)==", line)
        if m:
            out.add(re.sub(r"[-_.]+", "-", m.group(1)).lower())
    return out


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--lock", type=Path, default=Path(__file__).with_name("requirements.lock"),
                    help="ne relever que les paquets de ce verrou (défaut : requirements.lock voisin)")
    ap.add_argument("--all", action="store_true", help="tous les paquets du venv, verrou ou non")
    args = ap.parse_args()
    only = None if args.all else lock_names(args.lock)
    rows = []
    for dist in metadata.distributions():
        name = dist.metadata["Name"]
        if only is not None and re.sub(r"[-_.]+", "-", name).lower() not in only:
            continue
        lic = declared(dist)
        rows.append((name.lower(), dist.version, lic, family(lic)))
    rows.sort()
    print("nom\tversion\tlicence déclarée\tfamille")
    for r in rows:
        print("\t".join(r))
    counts: dict[str, int] = {}
    for r in rows:
        counts[r[3]] = counts.get(r[3], 0) + 1
    print(f"# {len(rows)} paquets : " + ", ".join(f"{k} {v}" for k, v in sorted(counts.items())), file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
