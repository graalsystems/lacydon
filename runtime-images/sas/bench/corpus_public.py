# SPDX-License-Identifier: Apache-2.0
"""Mesure sur le corpus PUBLIC de SAS Institute (sassoftware/sas-code-examples, Apache-2.0), K3 du
dossier docs/design/port-sas.md §4.3 : chaque programme est exécuté avec des tables SASHELP de
substitution (bench/sashelp_substituts.py) ; on publie la répartition des codes de sortie. Le corpus
n'est pas recopié dans le dépôt : on le passe en argument.

    git clone --depth 1 https://github.com/sassoftware/sas-code-examples.git /tmp/sce
    python bench/corpus_public.py /tmp/sce /tmp/sce-runs
"""
import collections
import os
import re
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)


def main(src, out):
    os.makedirs(out, exist_ok=True)
    sashelp = os.path.join(out, "_sashelp")
    subprocess.run([sys.executable, os.path.join(HERE, "sashelp_substituts.py"), sashelp], check=True)
    autoexec = os.path.join(out, "_autoexec.sas")
    with open(autoexec, "w") as f:
        f.write(f"libname sashelp '{sashelp}' access=readonly;\n")
    env = dict(os.environ, PYTHONPATH=ROOT)
    res = []
    for d, _, fs in os.walk(src):
        for f in sorted(fs):
            if not f.endswith(".sas"):
                continue
            p = os.path.join(d, f)
            key = re.sub(r"[^A-Za-z0-9]+", "_", os.path.relpath(p, src))[:80]
            try:
                r = subprocess.run([sys.executable, "-m", "graal_sas", "run", p, "--out", os.path.join(out, key),
                                    "--no-listing-echo", "--autoexec", autoexec], capture_output=True, text=True,
                                   timeout=120, env=env)
                code = r.returncode
                err = next((ln for ln in r.stdout.splitlines() if ln.startswith("ERROR")), "")
            except subprocess.TimeoutExpired:
                code, err = "délai", "plus de 120 s"
            res.append((str(code), os.path.relpath(p, src), err[:170]))
    for c, p, e in sorted(res):
        print(c, p, "|", e)
    cnt = collections.Counter(c for c, _, _ in res)
    print(f"programmes={len(res)} " + " ".join(f"code{k}={v}" for k, v in sorted(cnt.items())))
    return 0 if cnt.get("1", 0) == 0 and cnt.get("délai", 0) == 0 else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2]))
