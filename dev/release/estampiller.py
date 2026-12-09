#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Estampille les charts d'une release : chaque image pointe sur ce que la release vient de publier.

Le dépôt reste NEUTRE (`global.imageRegistry: ""`, épinglages de l'exploitant qui construit) ; c'est le chart
PUBLIÉ (oci://ghcr.io/graalsystems/charts) qui porte le registre public et les digests de la release.
Appelé par .github/workflows/release.yml, job `charts`, sur une copie de travail jetable :

    python3 dev/release/estampiller.py --version 1.2.3 --registre ghcr.io/graalsystems \\
        --digests digests.json [--verifier]

`digests.json` : {"graal/graal-api": "sha256:…", "graal/rabbitmq": "4.3.6@sha256:…", …} — une entrée par image
publiée : construite (tag = la version de la release) ou copiée d'un amont (`<tag amont>@sha256:…`, gardé tel
quel, le digest étant celui de l'amont). Ce qui est réécrit, hors commentaires :
  - deploy/graal/values.yaml : `global.imageRegistry` ; les références `"graal-runtime/<n>:<tag>@sha256:<d>"` ;
    les blocs `repository: <dépôt>` suivis de `tag:` / `digest:` ; `edge.agentImage` (référence complète) ;
  - deploy/keycloak/values.yaml : `keycloakx.image.repository` (référence COMPLÈTE : le sous-chart ne préfixe pas) ;
  - les Chart.yaml de deploy/{graal,keycloak,postgres,graal-runtime} : `version` (et `appVersion` de graal).
Refus (code 1) si une image épinglée du chart n'a pas de digest dans la release : un chart publié ne pointe
jamais sur une image absente du registre public. `--verifier` : contrôle à blanc, sans écrire.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

RACINE = Path(__file__).resolve().parents[2]
DIGEST_RX = re.compile(r"^(?:([A-Za-z0-9._-]+)@)?(sha256:[0-9a-f]{64})$")
# "graal-runtime/<nom>:<tag>@sha256:<hex>" (ou graal/…), entre guillemets, dans une valeur.
REF_RX = re.compile(r'"((?:graal|graal-runtime)/[a-z0-9._-]+):[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}"')
REPO_RX = re.compile(r"^(\s*)repository:\s*\"?((?:graal|graal-runtime)/[a-z0-9._-]+)\"?\s*$")
CHAMP_RX = re.compile(r"^(\s*)(tag|digest):\s*.*$")
# Images que le chart nomme sans les épingler et que la release ne publie pas (un autre dépôt les construit) :
# laissées telles quelles, leur bloc reste désactivé par défaut.
HORS_RELEASE = {"graal/graal-site"}


def commentaire(ligne: str) -> bool:
    return ligne.lstrip().startswith("#")


def estampiller_graal(texte: str, tags: dict, registre: str, digests: dict, vus: set, manques: list) -> str:
    lignes = texte.split("\n")
    sortie: list[str] = []
    bloc: tuple[str, str] | None = None  # (indentation du bloc image, dépôt) tant qu'on y est
    for ligne in lignes:
        if commentaire(ligne):
            sortie.append(ligne)
            continue
        if re.match(r'^  imageRegistry:\s*""\s*$', ligne):
            ligne = f'  imageRegistry: "{registre}"'
            vus.add("global.imageRegistry")
        if re.match(r'^  agentImage:\s*""\s*$', ligne):
            depot = "graal-runtime/edge-agent"
            if depot in digests:
                ligne = f'  agentImage: "{registre}/{depot}@{digests[depot]}"'
                vus.add(depot)
            else:
                manques.append(f"edge.agentImage ({depot})")

        def remplacer(m: re.Match) -> str:
            depot = m.group(1)
            if depot not in digests:
                manques.append(depot)
                return m.group(0)
            vus.add(depot)
            return f'"{depot}:{tags[depot]}@{digests[depot]}"'

        ligne = REF_RX.sub(remplacer, ligne)
        m = REPO_RX.match(ligne)
        if m:
            bloc = (m.group(1), m.group(2))
            if bloc[1] not in digests and bloc[1] not in HORS_RELEASE:
                manques.append(bloc[1])
            sortie.append(ligne)
            continue
        if bloc is not None:
            c = CHAMP_RX.match(ligne)
            if c and c.group(1) == bloc[0]:
                depot = bloc[1]
                if depot in digests:
                    vus.add(depot)
                    valeur = tags[depot] if c.group(2) == "tag" else digests[depot]
                    ligne = f'{c.group(1)}{c.group(2)}: "{valeur}"'
            elif ligne.strip() and (len(ligne) - len(ligne.lstrip())) < len(bloc[0]):
                bloc = None
        sortie.append(ligne)
    return "\n".join(sortie)


def estampiller_keycloak(texte: str, version: str, registre: str, digests: dict, vus: set, manques: list) -> str:
    depot = "graal-runtime/keycloak"
    if depot not in digests:
        manques.append(depot)
        return texte
    lignes = texte.split("\n")
    i_repo = next((i for i, l in enumerate(lignes) if re.match(r'^    repository:\s*""\s*$', l)), None)
    if i_repo is None:
        manques.append("keycloakx.image.repository (ligne `repository: \"\"` introuvable)")
        return texte
    lignes[i_repo] = f'    repository: "{registre}/{depot}"'
    for i in range(i_repo + 1, min(i_repo + 12, len(lignes))):
        if re.match(r"^    tag:", lignes[i]):
            lignes[i] = f'    tag: "{version}"'
        elif re.match(r"^    digest:", lignes[i]):
            lignes[i] = f'    digest: "{digests[depot]}"'
            break
    vus.add(depot)
    return "\n".join(lignes)


def estampiller_chart_yaml(texte: str, version: str, app_version: bool) -> str:
    texte = re.sub(r"(?m)^version:.*$", f"version: {version}", texte)
    if app_version:
        texte = re.sub(r"(?m)^appVersion:.*$", f'appVersion: "{version}"', texte)
    return texte


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--version", required=True, help="version SemVer de la release, sans `v`")
    ap.add_argument("--registre", required=True, help="registre public, ex. ghcr.io/graalsystems")
    ap.add_argument("--digests", required=True, type=Path, help="JSON dépôt → sha256:… des images publiées")
    ap.add_argument("--racine", type=Path, default=RACINE)
    ap.add_argument("--verifier", action="store_true", help="contrôle à blanc : n'écrit rien")
    a = ap.parse_args()

    if not re.fullmatch(r"\d+\.\d+\.\d+(-[0-9A-Za-z.-]+)?", a.version):
        print(f"version invalide : {a.version!r} (SemVer attendu, sans `v`)", file=sys.stderr)
        return 1
    brut = json.loads(a.digests.read_text())
    mauvais = [k for k, v in brut.items() if not DIGEST_RX.match(v)]
    if mauvais:
        print(f"digests invalides : {mauvais}", file=sys.stderr)
        return 1
    # dépôt → digest ; dépôt → tag (la version, sauf copie d'un amont qui garde son tag).
    digests = {k: DIGEST_RX.match(v).group(2) for k, v in brut.items()}
    tags = {k: DIGEST_RX.match(v).group(1) or a.version for k, v in brut.items()}

    vus: set[str] = set()
    manques: list[str] = []
    fichiers = {
        "deploy/graal/values.yaml": lambda t: estampiller_graal(t, tags, a.registre, digests, vus, manques),
        "deploy/keycloak/values.yaml": lambda t: estampiller_keycloak(t, a.version, a.registre, digests, vus, manques),
        "deploy/graal/Chart.yaml": lambda t: estampiller_chart_yaml(t, a.version, True),
        "deploy/keycloak/Chart.yaml": lambda t: estampiller_chart_yaml(t, a.version, False),
        "deploy/postgres/Chart.yaml": lambda t: estampiller_chart_yaml(t, a.version, False),
        "deploy/graal-runtime/Chart.yaml": lambda t: estampiller_chart_yaml(t, a.version, False),
    }
    nouveaux = {chemin: f((a.racine / chemin).read_text()) for chemin, f in fichiers.items()}
    if "global.imageRegistry" not in vus:
        manques.append('global.imageRegistry (ligne `imageRegistry: ""` introuvable)')
    if manques:
        print("REFUS — épinglé dans le chart, absent de la release :", file=sys.stderr)
        for m in sorted(set(manques)):
            print(f"  - {m}", file=sys.stderr)
        return 1
    inutiles = sorted(set(digests) - vus)
    if not a.verifier:
        for chemin, texte in nouveaux.items():
            (a.racine / chemin).write_text(texte)
    print(f"estampillé {a.version} sur {a.registre} : {len(vus) - 1} images"
          + (f" ; publiées sans référence dans les charts : {', '.join(inutiles)}" if inutiles else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main())
