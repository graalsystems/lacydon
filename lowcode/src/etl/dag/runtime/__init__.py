# SPDX-License-Identifier: Apache-2.0
"""The runtime module embedded in the archive of the generated code (Pandas, PySpark).

`graal_runtime.py` is copied AS IS into the archive (`src/graal_runtime.py`): it is a static
file, never DAG data. The engine does not import it (it reads it as text).
"""

from functools import lru_cache
from pathlib import Path

RUNTIME_FILENAME = "src/graal_runtime.py"
RUNTIME_IMPORT = "import graal_runtime as gr"


@lru_cache(maxsize=1)
def runtime_source() -> str:
    return (Path(__file__).parent / "graal_runtime.py").read_text(encoding="utf-8")
