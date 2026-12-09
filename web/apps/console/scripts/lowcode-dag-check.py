# SPDX-License-Identifier: Apache-2.0
"""Contrat console ↔ moteur low-code, rejoué contre le VRAI moteur (`lowcode/src/etl`).

La console convertit le canevas en DAG (`src/features/editor/dag.ts`, `toDag`). Ce script prend les
DAG de référence qu'elle produit (`src/features/editor/fixtures/*.dag.json`, figés par
`dag.test.ts`) et leur fait subir exactement ce que subit un export ou un job low-code :

  1. `Dag.model_validate` — le schéma pydantic du moteur (discriminants `type`, `aggregation`…) ;
  2. `full_dag_check` — la vérification de schéma (`SchemaVisitor` : `structure` des lectures,
     colonnes des jointures et agrégations) et de compatibilité de framework ;
  3. `get_zipped_code` en PySpark et en Pandas, puis `ast.parse` de chaque fichier Python produit ;
     depuis le 2026-10-27, aussi en Polars et DuckDB (les exports de la console) : code produit,
     ou refus NOMMÉ (`UnsupportedTaskError`, affiché « refus ») pour ce qu'ils ne portent pas.

Avec `--schema FICHIER`, il écrit aussi le JSON Schema de `DagUnverified` : c'est l'instantané
contre lequel vitest valide la sortie de `toDag` sans Python (`lowcode-dag.schema.json`).

Usage, depuis la racine du dépôt (le moteur n'est pas modifié, rien n'est écrit dans `lowcode/`) :

    uv run --project lowcode --frozen --no-dev env PYTHONPATH=lowcode/src PYTHONDONTWRITEBYTECODE=1 \
      python web/apps/console/scripts/lowcode-dag-check.py \
      --schema web/apps/console/src/features/editor/fixtures/lowcode-dag.schema.json \
      web/apps/console/src/features/editor/fixtures/*.dag.json

Code de sortie : 0 si tous les DAG passent les trois étapes dans les deux langages, 1 sinon.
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
# Les exports du bouton « Exporter » (`EXPORT_LANGUAGES`, 2026-10-27) : ils ne portent que les
# fichiers CSV et Parquet, en local ou sur S3 ; un DAG qu'ils ne savent pas traduire doit être
# REFUSÉ PAR SON NOM (`UnsupportedTaskError`), jamais rendre un code faux.
EXPORTS = (LanguageType.POLARS, LanguageType.DUCKDB)


def check(path: Path) -> list[str]:
    problems: list[str] = []
    raw = json.loads(path.read_text(encoding="utf-8"))
    try:
        dag = Dag.model_validate(raw)
    except Exception as error:  # noqa: BLE001 — on rapporte, on ne masque pas
        return [f"{path.name}: schéma pydantic refusé — {error}"]
    for language in LANGUAGES + EXPORTS:
        try:
            full_dag_check(dag=dag, language=language)
            archive = dag.get_zipped_code(language=language)
        except UnsupportedTaskError as error:
            if language in EXPORTS:
                print(f"refus {path.name:<26} {language.value:<8} {error.message[:120]}")
                continue
            problems.append(f"{path.name} [{language.value}]: vérification refusée — {error!r}")
            continue
        except Exception as error:  # noqa: BLE001
            problems.append(f"{path.name} [{language.value}]: vérification refusée — {error!r}")
            continue
        payload = archive.getvalue() if hasattr(archive, "getvalue") else archive
        with zipfile.ZipFile(io.BytesIO(payload)) as bundle:
            if language == LanguageType.DUCKDB:
                sql = bundle.read("src/pipeline.sql").decode("utf-8")
                if "COPY (" not in sql:
                    problems.append(f"{path.name} [duckdb]: aucune écriture dans pipeline.sql")
            sources = [name for name in bundle.namelist() if name.endswith(".py")]
            if not sources:
                problems.append(f"{path.name} [{language.value}]: aucune source Python dans l'archive")
            for name in sources:
                code = bundle.read(name).decode("utf-8")
                try:
                    ast.parse(code, filename=name)
                except SyntaxError as error:
                    problems.append(f"{path.name} [{language.value}] {name}: code invalide — {error}")
            print(
                f"ok  {path.name:<28} {language.value:<8} "
                f"{len(payload):>6} octets  {', '.join(sorted(bundle.namelist()))}"
            )
    return problems


def main() -> int:
    logging.disable(logging.CRITICAL)
    parser = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    parser.add_argument("--schema", type=Path, help="écrit le JSON Schema de DagUnverified ici")
    parser.add_argument("dags", nargs="*", type=Path)
    args = parser.parse_args()

    if args.schema:
        schema = DagUnverified.model_json_schema()
        args.schema.write_text(json.dumps(schema, indent=2, ensure_ascii=False, sort_keys=True) + "\n")
        print(f"schéma écrit : {args.schema}")

    problems = [problem for path in args.dags for problem in check(path)]
    for problem in problems:
        print(f"ÉCHEC {problem}", file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
