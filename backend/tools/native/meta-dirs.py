#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# meta-dirs.py <dépôt de métadonnées décompressé> <dossier lib/> : pour chaque jar, le dossier de métadonnées
# d’accessibilité GraalVM de sa version (testée, sinon la plus haute qui ne la dépasse pas). Ce que fait le
# native-maven-plugin, sans lui (chantier natif, ADR 0107).
import json, os, re, sys, zipfile
meta, lib = sys.argv[1], sys.argv[2]
dirs = []
for jar in sorted(os.listdir(lib)):
    if not jar.endswith(".jar"): continue
    try:
        z = zipfile.ZipFile(os.path.join(lib, jar))
    except Exception:
        continue
    props = [n for n in z.namelist() if re.match(r"META-INF/maven/[^/]+/[^/]+/pom.properties$", n)]
    for p in props[:1]:
        kv = dict(l.split("=", 1) for l in z.read(p).decode("utf-8", "ignore").splitlines() if "=" in l and not l.startswith("#"))
        g, a, v = kv.get("groupId"), kv.get("artifactId"), kv.get("version")
        base = os.path.join(meta, g or "", a or "")
        idx = os.path.join(base, "index.json")
        if not (g and a and os.path.exists(idx)): continue
        entries = json.load(open(idx))
        chosen = None
        entries = [e for e in entries if "metadata-version" in e]
        for e in entries:
            if v in e.get("tested-versions", []): chosen = e; break
        if chosen is None:
            def key(x):
                return [int(p) if p.isdigit() else -1 for p in re.split(r"[.\-]", x)[:4]]
            older = [e for e in entries if key(e["metadata-version"]) <= key(v)]
            chosen = max(older, key=lambda e: key(e["metadata-version"])) if older else None
        if chosen:
            d = os.path.join(base, chosen["metadata-version"])
            if os.path.isdir(d): dirs.append(d)
print(",".join(sorted(set(dirs))))
