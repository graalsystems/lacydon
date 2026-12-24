# SPDX-License-Identifier: Apache-2.0
"""The scenario of `test_live.py` launched as a platform `dlt` job, on a real Ecphoria store.

Only the sources (Confluence, Graph) are simulated: the clone, the image, the store binding and the five
steps are those of a real run. The store comes from the job binding (`ECPHORIA` prefix, role
`destination`); `CORPUS_LIVE_ECPHORIA_SERVICE_KEY` enables the search assertions. To be run on a
test store. Job: `project_dir: pipelines/corpus`, `python_path: pipelines/corpus/src`,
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
    # The production image has no pytest; the test modules only use decorators from it here.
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
    print(f"corpus live ok, search verified: {'yes' if asserted else 'no'}")
