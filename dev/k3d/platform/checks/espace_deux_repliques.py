# SPDX-License-Identifier: Apache-2.0
"""D5 de deux-repliques.sh : le ticket d'un espace de travail ne s'échange qu'UNE fois, quelle que soit
la réplique de graal-api qui le reçoit (ADR 0028).

Mode essai (locataire graal-admin, platform-admin joue claire : le seed lit dev/.env lui-même).
Chaque réplique est jointe par son propre port-forward ; l'hôte de l'espace (`<id>.ws.<domaine>`) est
posé dans l'en-tête Host, comme le ferait l'ingress, avec `X-Forwarded-Proto: https`.

    uv run --project dev/seed python dev/k3d/platform/checks/espace_deux_repliques.py \
        --replique-a http://127.0.0.1:P1 --replique-b http://127.0.0.1:P2 [--domaine graal.localhost]

Code de sortie : 0 si chaque vérification est verte.
"""

from __future__ import annotations

import argparse
import sys
import time
import uuid
from pathlib import Path

import httpx

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "seed"))
from graal_seed import config  # noqa: E402
from graal_seed.etapes import ETAPES, NOM_INFRA, Options, construire, executer  # noqa: E402

TENANT = "graal-admin"
resultats: list[bool] = []


def verdict(nom: str, ok: bool, detail: str = "") -> bool:
    resultats.append(ok)
    print(f"  {'✓' if ok else '✘'} {nom}{' — ' + detail if detail else ''}", flush=True)
    return ok


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--replique-a", required=True)
    p.add_argument("--replique-b", required=True)
    p.add_argument("--domaine", default="graal.localhost")
    p.add_argument("--type", default="jupyter")
    p.add_argument("--attente", type=int, default=900, help="attente maximale de « running », en s")
    p.add_argument("--creations", type=int, default=16,
                   help="espaces créés d'affilée : le nom du Service (ws-<sig40>) doit passer quel que soit l'id")
    a = p.parse_args()

    cfg = config.charger(a.replique_a, TENANT, None)
    ctx = construire(cfg, Options(sans_env=True), lambda _m: None)
    executer(ctx, "verifier", ETAPES)
    api = ctx.api_user
    infra = api.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
    if not infra:
        verdict("infrastructure du seed présente", False, NOM_INFRA)
        return 1

    # Créations d'affilée (825fefe7) : avant, le Service `<sig40>-workspace` était refusé par
    # Kubernetes (DNS-1035) dès que le SHA-1 de l'id commençait par un chiffre, ~10 fois sur 16.
    # Le quota du locataire est de 5 espaces (400 QUOTA_EXCEEDED au-delà) : chaque espace créé
    # après le premier est supprimé aussitôt.
    crees: list[str] = []
    codes: list[int] = []
    for _ in range(a.creations):
        r = api.requete("POST", "/workspaces", "workspace", corps={
            "name": f"deux-repliques-{uuid.uuid4().hex[:6]}",
            "description": "contrôle k3d à deux répliques, supprimé à la fin",
            "type": a.type, "version": "1",
            "instance_type": "Standard_Development_D2_v1", "infrastructure_id": infra["id"]})
        codes.append(r.status_code)
        if r.status_code in (200, 201):
            crees.append(r.json()["id"])
            if len(crees) > 1:
                api.delete(f"/workspaces/{crees[-1]}")
    verdict(f"{a.creations} créations d'espace", len(crees) == a.creations,
            f"codes {sorted(set(codes))}, {len(crees)} créé(s)")
    if not crees:
        return 1
    wid = crees[0]
    try:
        debut, statut = time.time(), None
        while time.time() - debut < a.attente:
            statut = api.get(f"/workspaces/{wid}", "workspace").get("status")
            if statut == "running":
                break
            time.sleep(10)
        if not verdict("espace running", statut == "running", f"{int(time.time() - debut)} s, statut {statut}"):
            return 1

        jeton = api._jeton()
        s = httpx.post(f"{a.replique_a}/api/w/{wid}/_session",
                       headers={"Authorization": f"Bearer {jeton}", "X-Tenant": TENANT, "Accept": "application/json"})
        if not verdict("session (POST _session, réplique A)", s.status_code == 201, f"HTTP {s.status_code}"):
            return 1
        url = s.json()["url"]
        hote = f"{wid}.ws.{a.domaine}"
        chemin = url.split(hote, 1)[1]
        entetes = {"Host": hote, "X-Forwarded-Proto": "https", "X-Forwarded-Host": hote}

        echange = httpx.get(a.replique_a + chemin, headers=entetes, follow_redirects=False)
        verdict("ticket échangé sur la réplique A", echange.status_code == 303
                and any(c.startswith("__Host-graal_ws=") for c in echange.headers.get_list("set-cookie")),
                f"HTTP {echange.status_code}")
        rejoue_b = httpx.get(a.replique_b + chemin, headers=entetes, follow_redirects=False)
        verdict("même ticket REJOUÉ sur la réplique B : refusé", rejoue_b.status_code == 401,
                f"HTTP {rejoue_b.status_code}")
        rejoue_a = httpx.get(a.replique_a + chemin, headers=entetes, follow_redirects=False)
        verdict("même ticket rejoué sur la réplique A : refusé", rejoue_a.status_code == 401,
                f"HTTP {rejoue_a.status_code}")
    finally:
        for autre in crees:
            try:
                api.delete(f"/workspaces/{autre}")
            except Exception:  # noqa: BLE001, S110 — déjà supprimé plus haut, ou absent
                pass
        print(f"  {len(crees)} espace(s) supprimé(s)", flush=True)
    return 0 if all(resultats) else 1


if __name__ == "__main__":
    sys.exit(main())
