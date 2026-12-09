# SPDX-License-Identifier: Apache-2.0
"""Le locataire a-t-il un stockage de bibliothèques ? Sonde en LECTURE (GET /libraries), pour que
deux-repliques.sh nomme l'échec ATTENDU de l'acte 4 au lieu d'un rouge muet.

Sur k3d, graal-admin (seed Liquibase, metadata '{}') n'a pas les clés libraries-blob-storage-* :
le code d'un job n'y est jamais rattaché et tout run échoue. Le geste qui le corrige — reprovisionner
le stockage d'un locataire EXISTANT (createTenantResources n'est appelé qu'à POST /tenants) — est une
dette backend ; un PATCH du locataire écrirait les secrets en clair (ADR 0015).

Sortie : « sans-stockage » (400 TENANT_CONFIGURATION_ERROR), « stockage » (2xx), « inconnu » sinon.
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
    r = ctx.api_user.requete("GET", "/libraries", "blobmetadata")
    try:
        code = r.json().get("code") if r.status_code >= 400 else None
    except (ValueError, AttributeError):
        code = None
    if r.status_code == 400 and code == "TENANT_CONFIGURATION_ERROR":
        print("sans-stockage")
    elif r.status_code < 300:
        print("stockage")
    else:
        print(f"inconnu (HTTP {r.status_code} {code})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
