#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Seed de démonstration graal — idempotent, rejouable, contre l'API.

Usage :
  dev/seed/seed.py [--api URL] [--tenant ID] [options]     met la plateforme dans l'état de départ de la démo
  dev/seed/seed.py --check [...]                            ne crée rien ; code de sortie = état
  dev/seed/seed.py --reset [...]                            supprime ce que le seed a créé (et rien d'autre)

Codes de sortie : 0 tout est en place · 1 au moins un objet manque ou a échoué ·
                  2 (seed) une étape est bloquée par un chantier · 3 (--check) le locataire de démo est absent.

Variables : GRAAL_DEMO_PASSWORD (mot de passe de claire et d'admin-demo, jamais écrit) ; dev/.env pour le reste.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from shutil import which as shutil_which
import time
from pathlib import Path

_ICI = Path(__file__).resolve().parent
sys.path.insert(0, str(_ICI))

# ┌─ SE RELANCER SOUS `uv`, DEPUIS SON PROPRE DOSSIER ─────────────────────────────────────────┐
# │ Les dépendances (httpx, boto3, pyarrow, numpy) vivent dans le `pyproject.toml` d'à côté.    │
# │ Le shebang portait `uv run --project <chemin absolu d'un worktree>` : le script ne tournait │
# │ que depuis CE worktree, et rendait `ModuleNotFoundError: numpy` partout ailleurs — mesuré   │
# │ depuis le clone principal le 2026-09-26. Un chemin absolu dans un shebang est un chemin qui │
# │ sera faux pour tout le monde sauf son auteur.                                               │
# │                                                                                              │
# │ On se relance donc soi-même, avec le projet déduit de `__file__`. `GRAAL_SEED_SOUS_UV` coupe │
# │ la récursion ; passer `--project` explicitement le désactive aussi (on est déjà dedans).     │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
if not os.environ.get("GRAAL_SEED_SOUS_UV"):
    try:
        import httpx  # noqa: F401
    except ModuleNotFoundError:
        if not shutil_which("uv"):
            sys.exit("dépendances absentes et `uv` introuvable : `pipx install uv`, ou `uv run --project "
                     f"{_ICI} {Path(__file__).name} …`")
        os.environ["GRAAL_SEED_SOUS_UV"] = "1"
        sys.exit(subprocess.call(["uv", "run", "--project", str(_ICI), str(Path(__file__).resolve()), *sys.argv[1:]]))

from graal_seed import config  # noqa: E402
from graal_seed.etapes import ETAPES, Contexte, Options, construire, executer  # noqa: E402


def _journal(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8080", help="URL de graal-api (défaut : http://localhost:8080)")
    p.add_argument("--tenant", default="energie-demo", help="locataire de démo (graal-admin = mode essai)")
    p.add_argument("--data-dir", type=Path, default=None, help=f"données de fetch.py (défaut : {config.DATA_DIR})")
    mode = p.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="vérifier sans rien créer")
    mode.add_argument("--reset", action="store_true", help="supprimer ce que le seed a créé")
    p.add_argument("--sans-donnees", action="store_true", help="ne pas toucher au S3")
    p.add_argument("--garder-donnees", action="store_true", help="--reset : conserver les données S3")
    p.add_argument("--sans-csv", action="store_true", help="ne pas déposer le CSV brut 2025 (38 Mio)")
    p.add_argument(
        "--ouvrir-grant", action="store_true", help="DEV : ouvrir le grant password sur graal-ui du realm si fermé"
    )
    p.add_argument(
        "--sans-env",
        action="store_true",
        help="ne rien lire ni écrire pour l'agent MCP dans dev/.env (seed d'un autre environnement que la pile A : k3d…)",
    )
    p.add_argument(
        "--force-env",
        action="store_true",
        help="écrire dans dev/.env même si --api n'est pas la pile A (GRAAL_PILE_A_API, défaut http://localhost:8080)",
    )
    p.add_argument("--mesurer-run", action="store_true", help="mesurer POST /jobs/{id}/runs (le run créé est supprimé)")
    p.add_argument(
        "--reset-force",
        action="store_true",
        help="--reset : supprimer même les objets sans la marque du seed (locataire d'essai seulement)",
    )
    p.add_argument(
        "--reset-locataire",
        action="store_true",
        help="--reset : supprimer aussi le locataire et son realm (seulement s'il porte la marque du seed)",
    )
    p.add_argument("--kubeconfig", type=Path, default=None, help="créer l'infrastructure ce-cluster avec ce kubeconfig")
    p.add_argument("--contexte-k8s", default="", help="contexte du kubeconfig (défaut : le courant)")
    p.add_argument(
        "--in-cluster",
        action="store_true",
        help="créer l'infrastructure ce-cluster en mode in-cluster (graal-api DANS le cluster : dev, prod)",
    )
    p.add_argument("--etapes", default="", help="sous-ensemble d'étapes (préfixes de nom, séparés par des virgules)")
    args = p.parse_args(argv)

    try:
        cfg = config.charger(args.api, args.tenant, args.data_dir)
    except config.ConfigError as e:
        _journal(f"ÉCHEC : {e}")
        return 1
    options = Options(
        sans_donnees=args.sans_donnees,
        garder_donnees=args.garder_donnees,
        sans_csv=args.sans_csv,
        ouvrir_grant=args.ouvrir_grant,
        sans_env=args.sans_env,
        force_env=args.force_env,
        mesurer_run=args.mesurer_run,
        reset_locataire=args.reset_locataire,
        reset_force=args.reset_force,
        kubeconfig=args.kubeconfig,
        contexte_k8s=args.contexte_k8s,
        in_cluster=args.in_cluster,
    )
    action = "verifier" if args.check else "supprimer" if args.reset else "appliquer"
    _journal(
        f"seed graal — {action} · API {cfg.api_url} · locataire {cfg.tenant}"
        f"{' (mode essai)' if cfg.mode_essai else ''} · S3 {cfg.s3_endpoint} · Keycloak {cfg.kc_url}"
    )
    etapes = ETAPES
    if args.etapes:
        prefixes = [x.strip() for x in args.etapes.split(",") if x.strip()]
        etapes = [e for e in ETAPES if any(e.nom.startswith(pre) for pre in prefixes)]
    ctx: Contexte = construire(cfg, options, _journal)
    t0 = time.monotonic()
    resultats = executer(ctx, action, etapes)
    comptes = {
        s: sum(1 for _, e, _ in resultats if e.statut == s) for s in ("ok", "absent", "bloque", "echec", "saute")
    }
    _journal(
        f"── {comptes['ok']} ok · {comptes['absent']} absent(s) · {comptes['bloque']} bloqué(s) · "
        f"{comptes['echec']} échec(s) · {comptes['saute']} sauté(s) · {time.monotonic() - t0:.1f} s"
    )
    if action == "verifier":
        locataire = next((e for et, e, _ in resultats if et.nom == "locataire"), None)
        if locataire and locataire.statut != "ok":
            return 3
        # Un ○ (bloqué par un chantier) n'est pas un rouge : c'est une décision en attente, comme A5 du smoke.
        return 0 if comptes["absent"] + comptes["echec"] == 0 else 1
    if action == "supprimer":
        return 0 if comptes["echec"] == 0 else 1
    if comptes["echec"] + comptes["absent"]:
        return 1
    return 2 if comptes["bloque"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
