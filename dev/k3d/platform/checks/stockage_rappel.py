# SPDX-License-Identifier: Apache-2.0
"""D8 de deux-repliques.sh : rappelle POST /tenants/<id>/storage (9e27385b) avec le jeton plateforme
du seed et imprime le bucket rendu. L'idempotence se juge à côté : empreinte du secret SCELLÉ en base
avant/après (jamais le clair), même bucket, acte 4 toujours vert.

    uv run --project dev/seed python dev/k3d/platform/checks/stockage_rappel.py --api http://127.0.0.1:P
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "seed"))
from graal_seed import config  # noqa: E402
from graal_seed.etapes import Options, construire  # noqa: E402


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--api", required=True)
    p.add_argument("--tenant", default="graal-admin")
    a = p.parse_args()
    ctx = construire(config.charger(a.api, a.tenant, None), Options(sans_env=True), lambda _m: None)
    locataire = ctx.api_admin.post(f"/tenants/{a.tenant}/storage", "tenant", None)
    print((locataire.get("metadata") or {}).get("libraries-blob-storage-bucket") or "")
    return 0


if __name__ == "__main__":
    sys.exit(main())
