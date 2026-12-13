# SPDX-License-Identifier: Apache-2.0
"""Le scénario de `test_live.py` lancé comme un job `dlt` de la plateforme, sur un vrai magasin Ecphoria.

Seules les sources (Confluence, Graph) sont simulées : le clone, l'image, la liaison du magasin et les cinq
étapes sont ceux d'un run réel. Le magasin vient de la liaison du job (préfixe `ECPHORIA`, rôle
`destination`) ; `CORPUS_LIVE_ECPHORIA_SERVICE_KEY` active les assertions de recherche. À lancer sur un
magasin d'essai. Job : `project_dir: pipelines/corpus`, `python_path: pipelines/corpus/src`,
`file: tests/live_job.py`.
"""

from __future__ import annotations

import os
import sys
import tempfile
import types
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

try:
    import pytest  # noqa: F401
except ModuleNotFoundError:
    # L'image de production n'a pas pytest ; les modules de test n'en emploient ici que des décorateurs.
    shim = types.ModuleType("pytest")
    shim.fixture = lambda f=None, **_: f if f else (lambda g: g)  # type: ignore[attr-defined]
    shim.mark = types.SimpleNamespace(live=None, skipif=lambda *_a, **_k: None)  # type: ignore[attr-defined]
    sys.modules["pytest"] = shim

os.environ["CORPUS_LIVE_ECPHORIA_URL"] = os.environ["ECPHORIA_BASE_URL"]
os.environ["CORPUS_LIVE_ECPHORIA_KEY"] = os.environ["ECPHORIA_API_KEY"]
os.environ["CORPUS_LIVE_ECPHORIA_TENANT"] = os.environ.get("ECPHORIA_TENANT", "")
os.environ["CORPUS_LIVE_ECPHORIA_SSLROOTCERT"] = os.environ.get(
    "ECPHORIA_SSLROOTCERT", ""
)

from tests.test_live import test_end_to_end_against_a_real_ecphoria  # noqa: E402

if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        test_end_to_end_against_a_real_ecphoria(Path(tmp))
    asserted = bool(os.environ.get("CORPUS_LIVE_ECPHORIA_SERVICE_KEY"))
    print(f"corpus live ok, recherche vérifiée : {'oui' if asserted else 'non'}")
