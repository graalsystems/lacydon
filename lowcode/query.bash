#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Example call of the low-code engine: a DAG -> a zip archive of PySpark code.
#
# Route `/tasks/actions` and NOT `/code?language=`: the latter has been marked
# DEPRECATED in `src/etl/dag/router.py` since 2023-10-31 and is to disappear
# (see IMPORT.md, "conventions d'call").
#
# The S3 credentials are environment REFERENCES (`${AWS_ACCESS_KEY_ID}`…),
# never keys: the generated code reads them with `os.environ`, and the engine refuses a literal
# key (422). The service holds no secret.
#
# The body is in a QUOTED heredoc (<<'JSON'): the value "Côte d'Azur" carries
# an apostrophe, which the old `-d '…'` could not contain. This DAG is replayed
# by `tests/unit/dag/test_reference_dags.py`: it must remain valid.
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
