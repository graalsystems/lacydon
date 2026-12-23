# SPDX-License-Identifier: Apache-2.0
"""Console ↔ low-code engine contract, replayed against the REAL engine (`lowcode/src/etl`).

The console converts the canvas into a DAG (`src/features/editor/dag.ts`, `toDag`). This script takes the
reference DAGs it produces (`src/features/editor/fixtures/*.dag.json`, frozen by
`dag.test.ts`) and subjects them to exactly what an export or a low-code job goes through:

  1. `Dag.model_validate` — the engine's pydantic schema (`type`, `aggregation` discriminants…);
  2. `full_dag_check` — the schema check (`SchemaVisitor`: `structure` of the reads,
     columns of joins and aggregations) and the framework compatibility check;
  3. `get_zipped_code` in PySpark and Pandas, then `ast.parse` of each Python file produced;
     since 2026-10-27, also in Polars and DuckDB (the console's exports): code produced,
     or explicit refusal (`UnsupportedTaskError`, shown as "refusal") for what they do not carry.

With `--schema FILE`, it also writes the JSON Schema of `DagUnverified`: it is the snapshot
against which vitest validates the output of `toDag` without Python (`lowcode-dag.schema.json`).

Usage, from the repository root (the engine is not modified, nothing is written in `lowcode/`):

    uv run --project lowcode --frozen --no-dev env PYTHONPATH=lowcode/src PYTHONDONTWRITEBYTECODE=1 \
      python web/apps/console/scripts/lowcode-dag-check.py \
      --schema web/apps/console/src/features/editor/fixtures/lowcode-dag.schema.json \
      web/apps/console/src/features/editor/fixtures/*.dag.json

Exit code: 0 if all DAGs pass the three steps in both languages, 1 otherwise.
"""

from __future__ import annotations

import argparse
import ast
import io
import json
import logging
import sys
import zipfile
from pathlib import Path

from etl.custom_exceptions import UnsupportedTaskError
from etl.dag.schemas.dag import Dag, DagUnverified
from etl.dag.schemas.enums import LanguageType
from etl.dag.service import full_dag_check

LANGUAGES = (LanguageType.PYSPARK, LanguageType.PANDAS)
# The exports of the "Export" button (`EXPORT_LANGUAGES`, 2026-10-27): they only carry
# CSV and Parquet files, locally or on S3; a DAG they cannot translate must be
# REFUSED BY NAME (`UnsupportedTaskError`), never produce wrong code.
EXPORTS = (LanguageType.POLARS, LanguageType.DUCKDB)


def check(path: Path) -> list[str]:
    problems: list[str] = []
    raw = json.loads(path.read_text(encoding="utf-8"))
    try:
        dag = Dag.model_validate(raw)
    except Exception as error:  # noqa: BLE001 — we report, we do not hide
        return [f"{path.name}: pydantic schema refused — {error}"]
    for language in LANGUAGES + EXPORTS:
        try:
            full_dag_check(dag=dag, language=language)
            archive = dag.get_zipped_code(language=language)
        except UnsupportedTaskError as error:
            if language in EXPORTS:
                print(f"refusal {path.name:<26} {language.value:<8} {error.message[:120]}")
                continue
            problems.append(f"{path.name} [{language.value}]: verification refused — {error!r}")
            continue
        except Exception as error:  # noqa: BLE001
            problems.append(f"{path.name} [{language.value}]: verification refused — {error!r}")
            continue
        payload = archive.getvalue() if hasattr(archive, "getvalue") else archive
        with zipfile.ZipFile(io.BytesIO(payload)) as bundle:
            if language == LanguageType.DUCKDB:
                sql = bundle.read("src/pipeline.sql").decode("utf-8")
                if "COPY (" not in sql:
                    problems.append(f"{path.name} [duckdb]: no write in pipeline.sql")
            sources = [name for name in bundle.namelist() if name.endswith(".py")]
            if not sources:
                problems.append(f"{path.name} [{language.value}]: no Python source in the archive")
            for name in sources:
                code = bundle.read(name).decode("utf-8")
                try:
                    ast.parse(code, filename=name)
                except SyntaxError as error:
                    problems.append(f"{path.name} [{language.value}] {name}: code invalid — {error}")
            print(
                f"ok  {path.name:<28} {language.value:<8} "
                f"{len(payload):>6} octets  {', '.join(sorted(bundle.namelist()))}"
            )
    return problems


def main() -> int:
    logging.disable(logging.CRITICAL)
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    parser.add_argument("--schema", type=Path, help="writes the JSON Schema of DagUnverified here")
    parser.add_argument("dags", nargs="*", type=Path)
    args = parser.parse_args()

    if args.schema:
        schema = DagUnverified.model_json_schema()
        args.schema.write_text(json.dumps(schema, indent=2, ensure_ascii=False, sort_keys=True) + "\n")
        print(f"schema written: {args.schema}")

    problems = [problem for path in args.dags for problem in check(path)]
    for problem in problems:
        print(f"FAILED {problem}", file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
