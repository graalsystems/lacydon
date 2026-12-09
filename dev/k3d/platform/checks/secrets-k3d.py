#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Les Secrets que citent les charts RENDUS POUR k3d existent-ils sur k3d — noms ET clés ?

    python3 dev/k3d/platform/checks/secrets-k3d.py            # rend les trois charts lui-même
    python3 dev/k3d/platform/checks/secrets-k3d.py --autotest # contrôle négatif du vérificateur

Pourquoi. `dev/k3d/platform/up.sh` empile `<exploitant>/deploy/<chart>/values-dev.yaml` puis
`values/<chart>-local.yaml`. Une clé ajoutée à values-dev qui nomme un Secret de la plateforme
(Infisical, Ansible) passe tous les contrôles des charts, puis laisse le pod k3d en
`CreateContainerConfigError` — et graal-api, Keycloak avec. Mesuré le 2026-10-03 :
`graal-postgres-cluster-walg-dev` (37c9f60e), vu seulement au `up.sh` suivant.

Ce que k3d fournit, et rien d'autre :
  - `graal-app-secrets`, créé par `up.sh` : ses clés sont les `--from-literal=CLE=` du script ;
  - les Secrets de l'opérateur Zalando, `<utilisateur>.<cluster>.credentials.postgresql.acid.zalan.do`
    (clés `username`, `password`) pour chaque utilisateur de la ressource `postgresql` rendue ;
  - les Secrets TLS de cert-manager : `Certificate.spec.secretName`, et `VirtualServer.spec.tls.secret`
    quand le VirtualServer porte `tls.cert-manager` (clés `tls.crt`, `tls.key`, `ca.crt`) ;
  - tout `kind: Secret` d'un rendu ou des manifestes k3d (`dev/k3d/**/manifests/*.yaml`).

Une référence `optional: true` absente est signalée sans échouer.
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
from pathlib import Path

import yaml

RACINE = Path(__file__).resolve().parents[4]
# Le profil de l'exploitant (values-dev.yaml) vit dans son dépôt de déploiement (2026-12-06) :
# GRAAL_EXPLOITANT_DIR, par défaut ../lacydon-deploy à côté du clone (même règle que dev/lib/common.sh).
EXPLOITANT = (RACINE / os.environ.get("GRAAL_EXPLOITANT_DIR", "../lacydon-deploy")).resolve()
CHARTS = ("postgres", "keycloak", "graal")  # postgres d'abord : il déclare les utilisateurs
NS = "graal"
UP_SH = RACINE / "dev/k3d/platform/up.sh"
MANIFESTES = sorted(RACINE.glob("dev/k3d/**/manifests/*.yaml"))
CLES_ZALANDO = {"username", "password"}
CLES_TLS = {"tls.crt", "tls.key", "ca.crt"}


def rendre(chart: str) -> list[dict]:
    sortie = subprocess.run(
        ["helm", "template", chart, str(RACINE / "deploy" / chart), "-n", NS,
         "-f", str(EXPLOITANT / "deploy" / chart / "values-dev.yaml"),
         "-f", str(RACINE / "dev/k3d/platform/values" / f"{chart}-local.yaml")],
        check=True, capture_output=True, text=True).stdout
    return [d for d in yaml.safe_load_all(sortie) if d]


def cles_up_sh(texte: str) -> set[str]:
    bloc = texte.split("create secret generic graal-app-secrets", 1)
    if len(bloc) < 2:
        return set()
    corps = bloc[1].split("| k ", 1)[0].split("| kubectl", 1)[0]
    return set(re.findall(r"--from-literal=([A-Za-z0-9_.-]+)=", corps))


def fournis(docs: list[dict], up_sh: str) -> dict[str, set[str] | None]:
    """Nom → clés connues (None = clés inconnues, le nom seul est vérifié)."""
    dispo: dict[str, set[str] | None] = {"graal-app-secrets": cles_up_sh(up_sh)}
    for d in docs:
        kind, spec = d.get("kind"), d.get("spec") or {}
        if kind == "postgresql":
            cluster = d["metadata"]["name"]
            for user in (spec.get("users") or {}):
                dispo[f"{user}.{cluster}.credentials.postgresql.acid.zalan.do"] = set(CLES_ZALANDO)
        elif kind == "Certificate" and spec.get("secretName"):
            dispo[spec["secretName"]] = set(CLES_TLS)
        elif kind == "VirtualServer" and (spec.get("tls") or {}).get("cert-manager") and spec["tls"].get("secret"):
            dispo[spec["tls"]["secret"]] = set(CLES_TLS)
        elif kind == "Secret":
            dispo[d["metadata"]["name"]] = set((d.get("data") or {}) | (d.get("stringData") or {}))
    return dispo


def references(o, chemin: str, acc: list[tuple[str, str | None, bool, str]]) -> None:
    """(nom, clé ou None, facultatif, où)."""
    if isinstance(o, dict):
        for k, v in o.items():
            ici = f"{chemin}.{k}"
            if k == "secretKeyRef" and isinstance(v, dict):
                acc.append((v.get("name"), v.get("key"), bool(v.get("optional")), ici))
            elif k == "secretRef" and isinstance(v, dict):
                acc.append((v.get("name"), None, bool(v.get("optional")), ici))
            elif k == "secret" and isinstance(v, dict) and "secretName" in v:
                acc.append((v["secretName"], None, bool(v.get("optional")), ici))
            elif k == "imagePullSecrets" and isinstance(v, list):
                acc.extend((x.get("name"), None, False, ici) for x in v)
            else:
                references(v, ici, acc)
    elif isinstance(o, list):
        for i, x in enumerate(o):
            references(x, f"{chemin}[{i}]", acc)


def verifier(docs: list[dict], up_sh: str) -> tuple[list[str], list[str]]:
    dispo = fournis(docs, up_sh)
    erreurs, notes = [], []
    for d in docs:
        if d.get("kind") == "VirtualServer":
            continue  # son tls.secret est un PRODUIT (cert-manager), pas une dépendance
        acc: list = []
        references(d.get("spec") or {}, "spec", acc)
        for nom, cle, facultatif, ou in acc:
            objet = f"{d['kind']}/{d['metadata']['name']} {ou}"
            cles = dispo.get(nom, "absent")
            if cles == "absent":
                cible = notes if facultatif else erreurs
                cible.append(f"Secret « {nom} » absent de k3d — {objet}")
            elif cle and cles is not None and cle not in cles:
                cible = notes if facultatif else erreurs
                cible.append(f"clé « {cle} » absente du Secret « {nom} » sur k3d — {objet}")
    return erreurs, notes


def autotest() -> int:
    up = (
        "k create secret generic graal-app-secrets --dry-run=client -o yaml \\\n"
        "  --from-literal=A=1 \\\n  | k apply -f -"
    )
    base = [{"kind": "postgresql", "metadata": {"name": "pg"}, "spec": {"users": {"graal": []}}}]
    pod = lambda refs: {"kind": "Deployment", "metadata": {"name": "x"},  # noqa: E731
                        "spec": {"template": {"spec": {"containers": [{"env": refs}]}}}}
    ref = lambda n, k, opt=False: {"valueFrom": {"secretKeyRef": {"name": n, "key": k, "optional": opt}}}  # noqa: E731
    cas = [
        ("Secret absent", [pod([ref("walg-dev", "AWS_ACCESS_KEY_ID")])], 1),
        ("clé absente de graal-app-secrets", [pod([ref("graal-app-secrets", "B")])], 1),
        ("clé présente", [pod([ref("graal-app-secrets", "A")])], 0),
        ("Secret Zalando dérivé", [pod([ref("graal.pg.credentials.postgresql.acid.zalan.do", "password")])], 0),
        ("absent mais facultatif", [pod([ref("walg-dev", "X", True)])], 0),
    ]
    rc = 0
    for nom, docs, attendu in cas:
        erreurs, _ = verifier(base + docs, up)
        ok = (len(erreurs) > 0) == bool(attendu)
        rc |= not ok
        print(f"  {'✓' if ok else '✗'} autotest : {nom} ({len(erreurs)} erreur(s))")
    return rc


def main() -> int:
    if "--autotest" in sys.argv:
        return autotest()
    docs = [d for c in CHARTS for d in rendre(c)]
    for f in MANIFESTES:
        docs += [d for d in yaml.safe_load_all(f.read_text()) if d]
    erreurs, notes = verifier(docs, UP_SH.read_text())
    for n in notes:
        print(f"  · {n} (facultatif)")
    for e in erreurs:
        print(f"  ✗ {e}", file=sys.stderr)
    if erreurs:
        print(f"  {len(erreurs)} référence(s) que k3d ne fournit pas : surcharger dans "
              "dev/k3d/platform/values/<chart>-local.yaml, ou fournir le Secret dans up.sh.", file=sys.stderr)
        return 1
    print(f"  Secrets cités par les rendus k3d : tous fournis ({len(fournis(docs, UP_SH.read_text()))} connus)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
