#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Exemple d'appel du moteur low-code : un DAG -> une archive zip de code PySpark.
#
# Route `/tasks/actions` et NON `/code?language=` : cette dernière est marquée
# DEPRECATED dans `src/etl/dag/router.py` depuis 2023-10-31 et doit disparaître
# (voir IMPORT.md, « conventions d'appel »).
#
# Les identifiants S3 sont des RÉFÉRENCES d'environnement (`${AWS_ACCESS_KEY_ID}`…),
# jamais des clés : le code généré les lit par `os.environ`, et le moteur refuse une clé
# littérale (422). Le service ne détient aucun secret.
#
# Le corps est dans un heredoc QUOTÉ (<<'JSON') : la valeur « Côte d'Azur » porte
# une apostrophe, que l'ancien `-d '…'` ne pouvait pas contenir. Ce DAG est rejoué
# par `tests/unit/dag/test_reference_dags.py` : il doit rester valide.
set -euo pipefail

BASE_URL="${BASE_URL:-http://127.0.0.1:8000}"

curl -fsS -X POST "${BASE_URL}/tasks/actions" \
  -H 'accept: application/zip' \
  -H 'Content-Type: application/json' \
  --output etl_code_archive.zip \
  --data-binary @- <<'JSON'
{
  "type": "code",
  "language": "pyspark",
  "dag": {
    "id": "dag1",
    "tasks": [
      {
        "id": "task1",
        "type": "read",
        "params": {
          "type": "file",
          "object": {"type": "csv", "path": "mnt/data/data_test", "header": true, "separator": ";"},
          "connector": {
            "type": "s3",
            "options": {
              "bucket": "graalbucket",
              "access_key": "${AWS_ACCESS_KEY_ID}",
              "secret_key": "${AWS_SECRET_ACCESS_KEY}",
              "session_token": "${AWS_SESSION_TOKEN}"
            }
          },
          "structure": [
            {"name": "a", "type": "int64"},
            {"name": "b", "type": "str"},
            {"name": "region", "type": "str"}
          ]
        }
      },
      {
        "id": "task2",
        "type": "filter",
        "dependency": ["task1"],
        "params": {
          "type": "and",
          "conditions": [
            {"type": "equal", "left": "region", "right": "Provence-Alpes-Côte d'Azur"},
            {"type": "less", "left": "a", "right": "10"},
            {"type": "not_null", "left": "b"}
          ]
        }
      },
      {
        "id": "task3",
        "type": "filter",
        "dependency": ["task1"],
        "params": {
          "type": "or",
          "conditions": [
            {"type": "greater_or_equal", "left": "a", "right": "5"},
            {"type": "in", "left": "b", "right": ["x", "y"]}
          ]
        }
      },
      {
        "id": "task4",
        "type": "join",
        "dependency": ["task2", "task3"],
        "params": {"columns": [{"left": "a", "right": "a"}], "join_type": "inner"}
      },
      {
        "id": "task5",
        "type": "write",
        "dependency": ["task4"],
        "params": {
          "type": "file",
          "object": {"type": "parquet", "path": "/mnt/result/filter_task", "mode": "overwrite", "partition_by": ["b"]},
          "connector": {"type": "local"}
        }
      }
    ]
  }
}
JSON

unzip -l etl_code_archive.zip
