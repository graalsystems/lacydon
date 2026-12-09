# SPDX-License-Identifier: Apache-2.0
"""Le module d'exécution embarqué dans l'archive du code généré (Pandas, PySpark).

`graal_runtime.py` est copié TEL QUEL dans l'archive (`src/graal_runtime.py`) : c'est un fichier
statique, jamais une donnée du DAG. Le moteur ne l'importe pas (il le lit comme du texte).
"""

from functools import lru_cache
from pathlib import Path

RUNTIME_FILENAME = "src/graal_runtime.py"
RUNTIME_IMPORT = "import graal_runtime as gr"


@lru_cache(maxsize=1)
def runtime_source() -> str:
    return (Path(__file__).parent / "graal_runtime.py").read_text(encoding="utf-8")
