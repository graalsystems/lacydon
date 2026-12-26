# SPDX-License-Identifier: Apache-2.0
"""graal runtime module, embedded AS IS in the archive of the generated code (`src/graal_runtime.py`).

Lot L07 (2026-10-10). This file is STATIC: a copy of a source file of the low-code engine, it NEVER
carries data from a DAG (no path, column or secret). The generated code (`src/code.py`)
imports it (`import graal_runtime as gr`) and passes it its values as arguments.

It carries:
- the SFTP file system with a PINNED host key (fsspec protocol `graalsftp`);
- the read of a paginated REST API (`http_read`);
- the read of a sas7bdat file through fsspec (`read_sas`);
- the TLS options of the SQL drivers (`sql_connect_args`);
- Iceberg through the graal-api REST façade (`iceberg_read`, `iceberg_write`);
- the bounded read of a PostgreSQL logical replication stream (`cdc_read`, pgoutput decoder);
- the non-SQL managed stores over REST (ADR 0120): Neo4j (Query API), Qdrant, Milvus (REST v2),
  OpenSearch — `connection`, `<engine>_read`, `<engine>_write`; the `vector` column type;
- the quality checks (`expect`) and the preview (`preview`);
- column-level OpenLineage lineage (`start`, `observe`).

Contract with graal-api (read back from the pod log at the end of the run): at most ONE line of each,
on standard output, prefix then a space then compact JSON:
`GRAAL_PREVIEW`, `GRAAL_QUALITY_REPORT`, `GRAAL_OPENLINEAGE` (see `lowcode/CLAUDE.md`).

Dependencies: the standard library; pandas, fsspec, paramiko, requests, pyarrow, pyiceberg,
psycopg2 and pyspark are imported LAZILY, only by the function that needs them. Python
3.10 at least (spark-py image: Ubuntu 22.04).
"""

from __future__ import annotations

import atexit
import base64
import datetime as _dt
import hashlib
import hmac
import json
import math
import os
import re
import signal
import struct
import sys
import time
import uuid
from decimal import Decimal
from urllib.parse import quote, urljoin, urlsplit

PRODUCER = "https://graal.systems/lowcode"
RUN_EVENT_SCHEMA = "https://openlineage.io/spec/2-0-2/OpenLineage.json#/$defs/RunEvent"
SCHEMA_FACET = (
    "https://openlineage.io/spec/facets/1-1-1/SchemaDatasetFacet.json"
    "#/$defs/SchemaDatasetFacet"
)
COLUMN_LINEAGE_FACET = (
    "https://openlineage.io/spec/facets/1-2-0/ColumnLineageDatasetFacet.json"
    "#/$defs/ColumnLineageDatasetFacet"
)
ICEBERG_CONFIG = "/workspace/secrets/iceberg.json"
HTTP_TIMEOUT = 30
MAX_PREVIEW_ROWS = 500
MAX_TEXT = 1024

_STATE = {
    "dag": None,
    "plan": {},
    "order": [],
    "observed": {},
    "checks": [],
    "has_expect": False,
    "exception": None,
    "commit_hooks": [],
    "finished": False,
}


class QualityCheckError(RuntimeError):
    """An `error` check failed: the run fails (after the report and the clean stop)."""


class HostKeyMismatchError(RuntimeError):
    """The presented SFTP host key does not have the expected fingerprint: refusal BEFORE authentication."""


def _now() -> _dt.datetime:
    return _dt.datetime.now(_dt.timezone.utc)


def _iso(moment: _dt.datetime) -> str:
    return (
        moment.astimezone(_dt.timezone.utc)
        .isoformat(timespec="milliseconds")
        .replace("+00:00", "Z")
    )


def _emit(prefix: str, payload) -> None:
    line = json.dumps(
        payload, separators=(",", ":"), ensure_ascii=False, allow_nan=False
    )
    sys.stdout.write(f"{prefix} {line}\n")
    sys.stdout.flush()


def _warn(message: str) -> None:
    sys.stderr.write(f"graal_runtime: {message}\n")
    sys.stderr.flush()


# ── Life cycle: exception, end of script ───────────────────────────────────


def _excepthook(kind, value, traceback):
    _STATE["exception"] = f"{kind.__name__}: {value}"
    _PREVIOUS_EXCEPTHOOK[0](kind, value, traceback)


def _on_sigterm(signum, frame):
    _STATE["exception"] = "SIGTERM"
    raise SystemExit(128 + signum)


_PREVIOUS_EXCEPTHOOK = [sys.excepthook]


def install() -> None:
    """Hooks the end of the script (atexit), exceptions and SIGTERM. Called by `start` (first
    line of the generated code): importing this module alone has no side effect."""
    if _STATE.get("installed"):
        return
    _STATE["installed"] = True
    _PREVIOUS_EXCEPTHOOK[0] = sys.excepthook
    sys.excepthook = _excepthook
    atexit.register(_finish)
    try:
        if signal.getsignal(signal.SIGTERM) in (signal.SIG_DFL, None):
            signal.signal(signal.SIGTERM, _on_sigterm)
    except (ValueError, OSError):  # outside the main thread: no handler
        pass


def start(dag_id, plan) -> None:
    """The lineage plan computed by the engine: one entry per task, in DAG order."""
    install()
    _STATE["dag"] = dag_id
    _STATE["order"] = [task["id"] for task in plan]
    _STATE["plan"] = {task["id"]: task for task in plan}
    _STATE["has_expect"] = any(task.get("type") == "expect" for task in plan)


def _finish() -> None:
    if _STATE["finished"]:
        return
    _STATE["finished"] = True
    success = _STATE["exception"] is None
    if success:
        for hook in _STATE["commit_hooks"]:
            try:
                hook()
            except Exception as error:  # the acknowledgement is not the data: we say so
                _warn(f"acknowledgment failed ({type(error).__name__}: {error})")
    if _STATE["has_expect"] or _STATE["checks"]:
        try:
            _emit("GRAAL_QUALITY_REPORT", quality_report())
        except Exception as error:
            _warn(f"quality report not written ({type(error).__name__}: {error})")
    try:
        event = lineage_event("COMPLETE" if success else "FAIL")
        _emit("GRAAL_OPENLINEAGE", event)
        target = os.environ.get("GRAAL_LINEAGE_FILE")
        if target:
            with open(target, "w", encoding="utf-8") as handle:
                json.dump(event, handle, ensure_ascii=False, indent=2)
    except Exception as error:
        _warn(f"lineage not written ({type(error).__name__}: {error})")


# ── JSON-safe values ──────────────────────────────────────────────────────────


def json_safe(value, depth: int = 0):
    """A cell value made JSON: NaN/NaT → null, ISO dates, bytes as truncated base64,
    strings truncated at 1,024 characters."""
    if depth > 8:
        return None
    if value is None or isinstance(value, bool):
        return value
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    if isinstance(value, str):
        return value[:MAX_TEXT]
    if isinstance(value, (bytes, bytearray, memoryview)):
        return base64.b64encode(bytes(value)[: MAX_TEXT * 3 // 4]).decode("ascii")
    if isinstance(value, Decimal):
        return float(value) if value.is_finite() else None
    if isinstance(value, (_dt.datetime, _dt.date, _dt.time)):
        if value != value:  # pandas NaT
            return None
        try:
            return value.isoformat()
        except ValueError:  # pandas NaT
            return None
    if isinstance(value, _dt.timedelta):
        return value.total_seconds()
    module = type(value).__module__
    if module.startswith(("numpy", "pandas")):
        try:
            import pandas as pd

            if pd.isna(value):
                return None
        except (TypeError, ValueError, ImportError):
            pass
        if hasattr(value, "isoformat"):
            return json_safe(
                value.to_pydatetime()
                if hasattr(value, "to_pydatetime")
                else str(value),
                depth + 1,
            )
        if hasattr(value, "tolist"):
            return json_safe(value.tolist(), depth + 1)
        if hasattr(value, "item"):
            return json_safe(value.item(), depth + 1)
    if hasattr(value, "asDict"):  # pyspark Row
        return {str(k): json_safe(v, depth + 1) for k, v in value.asDict().items()}
    if isinstance(value, dict):
        return {str(k)[:MAX_TEXT]: json_safe(v, depth + 1) for k, v in value.items()}
    if isinstance(value, (list, tuple, set)):
        return [json_safe(item, depth + 1) for item in list(value)[:MAX_PREVIEW_ROWS]]
    return str(value)[:MAX_TEXT]


def _is_spark(df) -> bool:
    return type(df).__module__.startswith("pyspark")


def _columns(df):
    """[(name, type)] of a Pandas or Spark frame (without a Spark action)."""
    if _is_spark(df):
        return [(str(name), str(kind)) for name, kind in df.dtypes]
    return [(str(name), str(kind)) for name, kind in df.dtypes.items()]


# ── Preview (§13) ─────────────────────────────────────────────────────────────


def preview(task_id, df, limit=100) -> None:
    """ONE `GRAAL_PREVIEW` line: the first `limit` rows (at most 500), JSON-safe."""
    limit = max(1, min(int(limit), MAX_PREVIEW_ROWS))
    columns = _columns(df)
    if _is_spark(df):
        rows = [list(row) for row in df.limit(limit + 1).collect()]
    else:
        head = df.head(limit + 1)
        rows = [list(row) for row in head.itertuples(index=False, name=None)]
    truncated = len(rows) > limit
    rows = rows[:limit]
    _emit(
        "GRAAL_PREVIEW",
        {
            "version": 1,
            "task_id": task_id,
            "columns": [{"name": name, "type": kind} for name, kind in columns],
            "rows": [[json_safe(value) for value in row] for row in rows],
            "row_count_sampled": len(rows),
            "truncated": truncated,
        },
    )


# ── Quality checks (§7) ───────────────────────────────────────────────────────


def _spark_col(name):
    from pyspark.sql import functions as F

    return F.col("`" + str(name).replace("`", "``") + "`")


def _number(value):
    value = json_safe(value)
    return value if isinstance(value, (int, float)) else None


def _evaluate(df, check, rows):
    """(observed, expected, failed, message) of a check. Never any row value beyond
    counters and min/max."""
    kind = check["check"]
    spark = _is_spark(df)
    names = [name for name, _ in _columns(df)]
    cited = check.get("columns") or ([check["column"]] if "column" in check else [])
    missing = [name for name in cited if name not in names]
    if missing:
        return {}, {}, True, f"missing column(s): {', '.join(missing)}"
    if kind == "row_count":
        expected = {k: check[k] for k in ("min", "max") if k in check}
        failed = ("min" in check and rows < check["min"]) or (
            "max" in check and rows > check["max"]
        )
        return {"rows": rows}, expected, failed, f"{rows} row(s)"
    if kind == "not_null":
        column = check["column"]
        if spark:
            nulls = df.filter(_spark_col(column).isNull()).count()
        else:
            nulls = int(df[column].isna().sum())
        return (
            {"rows": rows, "nulls": nulls},
            {"nulls": 0},
            nulls > 0,
            f"{nulls} null value(s) in '{column}'",
        )
    if kind == "unique":
        columns = check["columns"]
        if spark:
            duplicates = (
                rows - df.select(*[_spark_col(c) for c in columns]).distinct().count()
            )
        else:
            duplicates = int(df.duplicated(subset=columns).sum())
        return (
            {"rows": rows, "duplicate_rows": duplicates},
            {"duplicate_rows": 0},
            duplicates > 0,
            f"{duplicates} duplicate row(s) on {', '.join(columns)}",
        )
    if kind == "between":
        column, low, high = check["column"], check.get("min"), check.get("max")
        if spark:
            from pyspark.sql import functions as F

            value = _spark_col(column).cast("double")
            outside = F.lit(False)
            if low is not None:
                outside = outside | (value < F.lit(float(low)))
            if high is not None:
                outside = outside | (value > F.lit(float(high)))
            row = df.select(
                F.min(value).alias("mn"),
                F.max(value).alias("mx"),
                F.sum(F.when(value.isNotNull() & outside, 1).otherwise(0)).alias("out"),
            ).first()
            minimum, maximum, out = row["mn"], row["mx"], int(row["out"] or 0)
        else:
            import pandas as pd

            values = pd.to_numeric(df[column], errors="coerce").dropna()
            mask = values != values  # all false
            if low is not None:
                mask = mask | (values < low)
            if high is not None:
                mask = mask | (values > high)
            out = int(mask.sum())
            minimum = values.min() if len(values) else None
            maximum = values.max() if len(values) else None
        expected = {k: check[k] for k in ("min", "max") if k in check}
        return (
            {
                "rows": rows,
                "out_of_range": out,
                "min": _number(minimum),
                "max": _number(maximum),
            },
            expected,
            out > 0,
            f"{out} value(s) out of bounds in '{column}'",
        )
    if kind == "regex":
        column, pattern = check["column"], check["pattern"]
        if spark:
            text = _spark_col(column).cast("string")
            mismatches = df.filter(
                text.isNotNull() & ~text.rlike("^(?:" + pattern + ")$")
            ).count()
        else:
            values = df[column].dropna().astype(str)
            mismatches = int((~values.str.fullmatch(pattern)).sum())
        return (
            {"rows": rows, "mismatches": mismatches},
            {"pattern": pattern},
            mismatches > 0,
            f"{mismatches} value(s) of '{column}' not matching the pattern",
        )
    if kind == "freshness":
        column, max_age = check["column"], check["max_age_seconds"]
        if spark:
            from pyspark.sql import functions as F

            latest = df.select(F.max(_spark_col(column).cast("timestamp"))).first()[0]
            if latest is not None and latest.tzinfo is None:
                latest = latest.astimezone(_dt.timezone.utc)
        else:
            import pandas as pd

            stamps = pd.to_datetime(df[column], utc=True, errors="coerce").dropna()
            latest = stamps.max().to_pydatetime() if len(stamps) else None
        if latest is None:
            return (
                {"rows": rows, "max": None, "age_seconds": None},
                {"max_age_seconds": max_age},
                True,
                f"no readable date in '{column}'",
            )
        age = (_now() - latest).total_seconds()
        return (
            {"rows": rows, "max": _iso(latest), "age_seconds": round(age, 3)},
            {"max_age_seconds": max_age},
            age > max_age,
            f"most recent value of '{column}' is {round(age)} s old",
        )
    if kind == "in_set":
        column, values = check["column"], check["values"]
        if spark:
            outside = df.filter(
                _spark_col(column).isNotNull() & ~_spark_col(column).isin(values)
            ).count()
        else:
            series = df[column].dropna()
            outside = int((~series.isin(values)).sum())
        return (
            {"rows": rows, "outside": outside},
            {"values": values},
            outside > 0,
            f"{outside} value(s) of '{column}' outside the set",
        )
    return {}, {}, True, f"unknown check: {kind}"


def expect(task_id, df, checks) -> None:
    """Evaluates the checks of an `expect` task. A failing `error` check raises
    `QualityCheckError` AFTER all the checks of the task have been evaluated."""
    install()
    _STATE["has_expect"] = True
    rows = df.count() if _is_spark(df) else len(df)
    errors = []
    for check in checks:
        try:
            observed, expected, failed, message = _evaluate(df, check, rows)
        except Exception as error:  # a check that crashes is a failed check
            observed, expected, failed = {}, {}, True
            message = f"check in error: {type(error).__name__}"
        severity = check.get("severity", "error")
        entry = {"task_id": task_id, "check": check["check"]}
        if "column" in check:
            entry["column"] = check["column"]
        if "columns" in check:
            entry["columns"] = list(check["columns"])
        entry.update(
            {
                "severity": severity,
                "status": "failed" if failed else "passed",
                "observed": observed,
                "expected": expected,
                "message": message,
            }
        )
        _STATE["checks"].append(entry)
        if failed and severity == "error":
            errors.append(f"{check['check']} ({message})")
    if errors:
        raise QualityCheckError(
            f"quality checks failed in '{task_id}': " + "; ".join(errors)
        )


def quality_report() -> dict:
    checks = _STATE["checks"]
    if any(c["status"] == "failed" and c["severity"] == "error" for c in checks):
        status = "failed"
    elif any(c["status"] == "failed" for c in checks):
        status = "warning"
    else:
        status = "passed"
    return {
        "version": 1,
        "status": status,
        "generated_at": _iso(_now()),
        "tenant": os.environ.get("GRAAL_TENANT"),
        "project": os.environ.get("GRAAL_PROJECT"),
        "job": os.environ.get("GRAAL_JOB"),
        "run": os.environ.get("GRAAL_RUN"),
        "checks": checks,
    }


# ── Column-level OpenLineage lineage (§8) ─────────────────────────────────────


def observe(task_id, df) -> None:
    """Columns and types of a frame after a task: what makes column lineage exact
    even without a declared `structure`."""
    install()
    if df is None or not hasattr(df, "dtypes"):
        return
    try:
        _STATE["observed"][task_id] = _columns(df)
    except Exception as error:
        _warn(f"cannot observe '{task_id}' ({type(error).__name__})")


def _observed_names(task_id):
    columns = _STATE["observed"].get(task_id)
    return None if columns is None else [name for name, _ in columns]


def _iceberg_namespace() -> str:
    try:
        with open(
            os.environ.get("GRAAL_ICEBERG_CONFIG", ICEBERG_CONFIG), encoding="utf-8"
        ) as handle:
            config = json.load(handle)
        host = urlsplit(config.get("uri", "")).netloc or "unknown"
        return f"iceberg://{host}", config.get("namespace")
    except (OSError, ValueError):
        return "iceberg://unknown", None


def _dataset(task):
    dataset = task.get("dataset")
    if not dataset:
        return None
    if "datastore" in dataset:
        spec = dataset["datastore"]
        return _datastore_namespace(spec), spec["name"]
    if "iceberg" in dataset:
        namespace, default = _iceberg_namespace()
        spec = dataset["iceberg"]
        return (
            namespace,
            f"{spec.get('namespace') or default or 'unknown'}.{spec['table']}",
        )
    return dataset["namespace"], dataset["name"]


def _resolve(task_id, column, memo, depth=0):
    key = (task_id, column)
    if key in memo:
        return memo[key]
    memo[key] = []
    task = _STATE["plan"].get(task_id)
    if task is None or depth > 1000:
        return []
    mapping = task.get("map") or {}
    if task.get("type") == "read":
        dataset = _dataset(task)
        if dataset is None:
            return []
        fields = mapping[column] if column in mapping else [column]
        result = [(dataset[0], dataset[1], field) for field in fields]
        memo[key] = result
        return result
    inputs = task.get("inputs") or []
    if column in mapping:
        sources = [(index, name) for index, name in mapping[column]]
    elif task.get("mode") == "none":
        sources = []
    else:
        sources = []
        for index, upstream in enumerate(inputs):
            names = _observed_names(upstream)
            if names is None or column in names:
                sources.append((index, column))
        if not sources and task.get("mode") == "join" and column[-2:] in ("_x", "_y"):
            index = 0 if column.endswith("_x") else 1
            if index < len(inputs):
                sources = [(index, column[:-2])]
    result = []
    for index, name in sources:
        if index < len(inputs):
            for field in _resolve(inputs[index], name, memo, depth + 1):
                if field not in result:
                    result.append(field)
    memo[key] = result
    return result


def _schema_facet(columns):
    return {
        "_producer": PRODUCER,
        "_schemaURL": SCHEMA_FACET,
        "fields": [{"name": name, "type": kind} for name, kind in columns],
    }


def lineage_event(event_type: str) -> dict:
    plan, observed = _STATE["plan"], _STATE["observed"]
    inputs, outputs, seen_in, seen_out = [], [], set(), set()
    memo = {}
    for task_id in _STATE["order"]:
        task = plan[task_id]
        if task_id not in observed or task.get("type") not in ("read", "write"):
            continue
        dataset = _dataset(task)
        if dataset is None:
            continue
        exclude = set(task.get("exclude") or [])
        columns = [(n, t) for n, t in observed[task_id] if n not in exclude]
        if task["type"] == "read":
            if dataset in seen_in:
                continue
            seen_in.add(dataset)
            inputs.append(
                {
                    "namespace": dataset[0],
                    "name": dataset[1],
                    "facets": {"schema": _schema_facet(columns)},
                }
            )
            continue
        if dataset in seen_out:
            continue
        seen_out.add(dataset)
        fields = {}
        upstream = (task.get("inputs") or [None])[0]
        for name, _ in columns:
            sources = _resolve(upstream, name, memo) if upstream else []
            fields[name] = {
                "inputFields": [
                    {"namespace": ns, "name": ds, "field": field}
                    for ns, ds, field in sources
                ]
            }
        outputs.append(
            {
                "namespace": dataset[0],
                "name": dataset[1],
                "facets": {
                    "schema": _schema_facet(columns),
                    "columnLineage": {
                        "_producer": PRODUCER,
                        "_schemaURL": COLUMN_LINEAGE_FACET,
                        "fields": fields,
                    },
                },
            }
        )
    return {
        "eventType": event_type,
        "eventTime": _iso(_now()),
        "producer": PRODUCER,
        "schemaURL": RUN_EVENT_SCHEMA,
        "run": {"runId": os.environ.get("GRAAL_RUN") or _RUN_ID},
        "job": {
            "namespace": os.environ.get("GRAAL_TENANT") or "graal",
            "name": os.environ.get("GRAAL_JOB")
            or str(_STATE["dag"] or "graal-lowcode"),
        },
        "inputs": inputs,
        "outputs": outputs,
    }


_RUN_ID = str(uuid.uuid4())


# ── Pandas ↔ Spark, conformance to a structure ────────────────────────────────

_INT_TYPES = ("int32", "int64", "int", "integer", "long", "bigint")
_FLOAT_TYPES = ("double", "float", "float32", "float64")
_BOOL_TYPES = ("bool", "boolean")


def _family(kind):
    kind = str(kind).strip().lower()
    if kind == "vector":
        return "vector"
    if kind in _INT_TYPES:
        return "int"
    if kind in _FLOAT_TYPES:
        return "float"
    if kind in _BOOL_TYPES:
        return "bool"
    return "str"


def _to_bool(value):
    if value is None:
        return None
    if isinstance(value, bool):
        return value
    text = str(value).strip().lower()
    if text in ("true", "t", "1", "yes", "y", "oui"):
        return True
    if text in ("false", "f", "0", "no", "n", "non"):
        return False
    return None


def conform(df, structure):
    """Pandas frame reduced to the columns of `structure`, in that order, with the announced types
    (tolerant conversion: unreadable → null). Absent column: null."""
    import pandas as pd

    if not structure:
        return df
    out = pd.DataFrame(index=df.index)
    for column in structure:
        name, family = column["name"], _family(column.get("type", "str"))
        series = (
            df[name]
            if name in df.columns
            else pd.Series([None] * len(df), index=df.index)
        )
        if family == "int":
            out[name] = pd.to_numeric(series, errors="coerce").astype("Int64")
        elif family == "float":
            out[name] = pd.to_numeric(series, errors="coerce").astype("float64")
        elif family == "bool":
            out[name] = series.map(_to_bool).astype("boolean")
        elif family == "vector":
            out[name] = series.map(to_vector).astype(object)
        else:
            out[name] = series.map(
                lambda v: (
                    None if _missing(v) else (v if isinstance(v, str) else _text(v))
                )
            ).astype(object)
    return out.reset_index(drop=True)


def _missing(value) -> bool:
    if value is None:
        return True
    if isinstance(value, float):
        return math.isnan(value)
    if isinstance(value, (str, bytes, list, dict, tuple)):
        return False
    try:
        import pandas as pd

        return bool(pd.isna(value))
    except (TypeError, ValueError, ImportError):
        return False


def _text(value) -> str:
    if isinstance(value, (list, dict)):
        return json.dumps(json_safe(value), ensure_ascii=False)
    return str(value)


def _spark_type(kind):
    from pyspark.sql import types as T

    family = str(kind).strip().lower()
    if family in ("int32", "int", "integer"):
        return T.IntegerType()
    if family in ("int64", "long", "bigint"):
        return T.LongType()
    if family in _FLOAT_TYPES:
        return T.DoubleType()
    if family in _BOOL_TYPES:
        return T.BooleanType()
    if family == "vector":
        return T.ArrayType(T.FloatType(), True)
    return T.StringType()


def _dtype_family(dtype) -> str:
    kind = getattr(dtype, "kind", "O")
    name = str(dtype).lower()
    if name in ("int32", "int16", "int8", "uint8", "uint16"):
        return "int32"
    if kind in ("i", "u"):
        return "int64"
    if kind == "f":
        return "double"
    if kind == "b" or name == "boolean":
        return "bool"
    return "str"


def _column_family(series, dtype) -> str:
    """Family of a Pandas column without `structure`: an object column whose non-null values are
    ALL lists (or numpy arrays) of numbers is a `vector` (ADR 0120)."""
    family = _dtype_family(dtype)
    if family != "str":
        return family
    found = False
    for value in series:
        if value is None or (isinstance(value, float) and math.isnan(value)):
            continue
        if hasattr(value, "tolist") and not isinstance(value, (str, bytes)):
            value = value.tolist()
        if not (
            isinstance(value, (list, tuple))
            and value
            and all(
                isinstance(item, (int, float)) and not isinstance(item, bool)
                for item in value
            )
        ):
            return "str"
        found = True
    return "vector" if found else "str"


def spark_from_pandas(spark, pdf, structure=None):
    """Spark frame of a Pandas frame read on the driver (SFTP, sas7bdat, REST API, Iceberg,
    CDC): explicit schema (that of `structure`, otherwise that of the dtypes), never any inference
    on an empty column."""
    from pyspark.sql import types as T

    if structure:
        pdf = conform(pdf, structure)
        fields = [(c["name"], c.get("type", "str")) for c in structure]
    else:
        fields = [
            (str(name), _column_family(pdf[name], dtype))
            for name, dtype in pdf.dtypes.items()
        ]
    schema = T.StructType(
        [T.StructField(name, _spark_type(kind), True) for name, kind in fields]
    )
    converters = []
    for name, kind in fields:
        family = _family(kind)
        if family == "int":
            converters.append(lambda v: None if _missing(v) else int(v))
        elif family == "float":
            converters.append(lambda v: None if _missing(v) else float(v))
        elif family == "bool":
            converters.append(_to_bool_or_none)
        elif family == "vector":
            converters.append(to_vector)
        else:
            converters.append(
                lambda v: (
                    None
                    if _missing(v)
                    else (v if isinstance(v, str) else _text(json_safe(v)))
                )
            )
    rows = [
        tuple(convert(value) for convert, value in zip(converters, row))
        for row in pdf[[name for name, _ in fields]].itertuples(index=False, name=None)
    ]
    return spark.createDataFrame(rows, schema)


def _to_bool_or_none(value):
    return None if _missing(value) else _to_bool(value)


def spark_to_pandas(df):
    """Pandas frame of a Spark frame, on the driver (SFTP, Iceberg writes): modest volumes."""
    return df.toPandas()


# ── SQL: TLS options of the Pandas drivers (§1) ───────────────────────────────


def _system_cafile():
    import ssl

    paths = ssl.get_default_verify_paths()
    for candidate in (
        paths.cafile,
        paths.openssl_cafile,
        "/etc/ssl/certs/ca-certificates.crt",
    ):
        if candidate and os.path.exists(candidate):
            return candidate
    return None


def _unverified_context():
    """`ssl_mode: require`: encrypted, the certificate is not looked at."""
    import ssl

    context = ssl.create_default_context()
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE
    return context


def sql_connect_args(scheme, ssl_mode, host=None, port=None, service=None):
    """`connect_args` (SQLAlchemy) of the driver, for `ssl_mode` (closed enumeration). Absent: {}.

    Oracle over TLS also needs `host`, `port` and `service`: SQLAlchemy builds a connect descriptor
    that says `PROTOCOL=TCP`, and the driver's `protocol` argument does not change a descriptor it is
    given. With that argument alone the connection was made in CLEAR (ADR 0141): the whole
    descriptor is replaced."""
    if ssl_mode is None:
        return {}
    if scheme == "postgresql":
        return {
            "disable": {"sslmode": "disable"},
            "require": {"sslmode": "require"},
            # libpq ≥ 16: `sslrootcert=system` = the system certificate store.
            "verify": {"sslmode": "verify-full", "sslrootcert": "system"},
        }[ssl_mode]
    if scheme in ("mysql", "mariadb"):
        if ssl_mode == "disable":
            return {"ssl_disabled": True}
        if ssl_mode == "require":
            return {"ssl": {"verify_mode": False, "check_hostname": False}}
        return {
            "ssl_ca": _system_cafile(),
            "ssl_verify_cert": True,
            "ssl_verify_identity": True,
        }
    if scheme == "oracle":
        if ssl_mode == "disable":
            return {}
        if host is None or port is None or service is None:
            raise ValueError("oracle over TLS: host, port and service are required")
        args = {
            "dsn": (
                f"(DESCRIPTION=(ADDRESS=(PROTOCOL=tcps)(HOST={host})(PORT={port}))"
                f"(CONNECT_DATA=(SERVICE_NAME={service})))"
            ),
            "ssl_server_dn_match": ssl_mode == "verify",
        }
        if ssl_mode == "require":
            args["ssl_context"] = _unverified_context()
        return args
    if scheme == "sqlserver":
        if ssl_mode == "disable":
            return {}
        raise ValueError("sqlserver in Pandas: ssl_mode require/verify not available")
    raise ValueError(f"unknown DBMS: {scheme}")


def sql_dtypes(scheme, df):
    """`dtype` of `to_sql`: Oracle refuses the `Float(precision=53)` that pandas chooses for a
    float64 (SQLAlchemy 2: "binary precision") — measured in e2e on 2026-10-10; decimals there
    become BINARY_DOUBLE. Elsewhere: `None` (pandas' choice)."""
    if scheme != "oracle":
        return None
    from sqlalchemy.dialects import oracle

    return {
        str(name): oracle.BINARY_DOUBLE()
        for name, dtype in df.dtypes.items()
        if getattr(dtype, "kind", "") == "f"
    }


# ── Files : sas7bdat (§4) ──────────────────────────────────────────────────


def read_sas(path, storage_options=None, encoding="infer"):
    """`pd.read_sas` on a file opened by fsspec (local, s3, azure, sftp, hdfs).

    `infer` reads the encoding declared by the file; a file that declares no known one
    (pandas then raises `LookupError`) is reread as latin-1, which decodes any byte, with a
    warning."""
    import pandas as pd

    def load(text_encoding):
        if "://" not in path:
            with open(path, "rb") as handle:
                return pd.read_sas(handle, format="sas7bdat", encoding=text_encoding)
        import fsspec

        with fsspec.open(path, "rb", **(storage_options or {})) as handle:
            return pd.read_sas(handle, format="sas7bdat", encoding=text_encoding)

    try:
        return load(encoding)
    except LookupError:
        if encoding != "infer":
            raise
        _warn("sas7bdat: encoding not declared by the file, read as latin-1")
        return load("latin-1")


# ── SFTP with pinned host key (§3) ────────────────────────────────────────────

SFTP_PROTOCOL = "graalsftp"
_SFTP_CLASS = []
_HOST_KEY_TYPES = (
    "ssh-ed25519",
    "ecdsa-sha2-nistp256",
    "ecdsa-sha2-nistp384",
    "ecdsa-sha2-nistp521",
    "rsa-sha2-512",
    "rsa-sha2-256",
)


def ssh_fingerprint(key_blob: bytes) -> str:
    """OpenSSH fingerprint: `SHA256:` + unpadded base64 of the digest of the public key."""
    digest = hashlib.sha256(key_blob).digest()
    return "SHA256:" + base64.b64encode(digest).decode("ascii").rstrip("=")


def _load_private_key(text):
    import io

    import paramiko

    for kind in ("Ed25519Key", "ECDSAKey", "RSAKey"):
        cls = getattr(paramiko, kind, None)
        if cls is None:
            continue
        try:
            return cls.from_private_key(io.StringIO(text))
        except Exception:
            continue
    raise ValueError(
        "SFTP private key unreadable (Ed25519, ECDSA or RSA, without passphrase)"
    )


def sftp_connect(host, port, username, host_key, password=None, private_key=None):
    """paramiko SFTP client. The host key fingerprint is compared BEFORE any
    authentication; one key type after the other (the server often has several), on a
    new connection each time. Never `AutoAddPolicy`, never `known_hosts`."""
    import socket

    import paramiko

    presented = []
    for key_type in _HOST_KEY_TYPES:
        sock = socket.create_connection((host, int(port)), timeout=HTTP_TIMEOUT)
        transport = paramiko.Transport(sock)
        transport.get_security_options().key_types = (key_type,)
        try:
            transport.start_client(timeout=HTTP_TIMEOUT)
        except paramiko.SSHException:
            transport.close()
            continue
        found = ssh_fingerprint(transport.get_remote_server_key().asbytes())
        if not hmac.compare_digest(found, host_key):
            presented.append(f"{key_type} {found}")
            transport.close()
            continue
        if password is not None:
            transport.auth_password(username, password)
        else:
            transport.auth_publickey(username, _load_private_key(private_key))
        return paramiko.SFTPClient.from_transport(transport)
    raise HostKeyMismatchError(
        f"SFTP host key of {host}:{port} refused: expected {host_key}, presented "
        + (", ".join(presented) or "none")
        + " (no authentication attempted)"
    )


def _sftp_filesystem_class():
    if _SFTP_CLASS:
        return _SFTP_CLASS[0]
    import fsspec
    from fsspec.implementations.sftp import SFTPFileSystem

    class GraalSFTPFileSystem(SFTPFileSystem):
        """`SFTPFileSystem` of fsspec whose connection pins the host key."""

        protocol = (SFTP_PROTOCOL,)

        def __init__(self, host, port=22, username=None, host_key=None, password=None,
                     private_key=None, **kwargs):  # fmt: skip
            if getattr(self, "_cached", False):
                return
            self._graal = {
                "host": host,
                "port": int(port),
                "username": username,
                "host_key": host_key,
                "password": password,
                "private_key": private_key,
            }
            super().__init__(host, **kwargs)

        def _connect(self):
            self.client = None
            self.ftp = sftp_connect(**self._graal)

        @classmethod
        def _strip_protocol(cls, path):
            path = str(path)
            prefix = SFTP_PROTOCOL + "://"
            if path.startswith(prefix):
                rest = path[len(prefix) :]
                slash = rest.find("/")
                return rest[slash:] if slash >= 0 else "/"
            return path

        @staticmethod
        def _get_kwargs_from_urls(urlpath):
            return {}

    fsspec.register_implementation(SFTP_PROTOCOL, GraalSFTPFileSystem, clobber=True)
    _SFTP_CLASS.append(GraalSFTPFileSystem)
    return GraalSFTPFileSystem


def sftp_storage(host, port, username, host_key, password=None, private_key=None):
    """The `storage_options` of a `graalsftp://…` path (registers the protocol along the way)."""
    _sftp_filesystem_class()
    options = {
        "host": host,
        "port": int(port),
        "username": username,
        "host_key": host_key,
    }
    if password is not None:
        options["password"] = password
    if private_key is not None:
        options["private_key"] = private_key
    return options


# ── API REST (§5) ─────────────────────────────────────────────────────────────


def _origin(url):
    parts = urlsplit(url)
    port = parts.port or (443 if parts.scheme == "https" else 80)
    return parts.scheme, (parts.hostname or "").lower(), port


def _dig(document, dotted):
    current = document
    for part in dotted.split("."):
        if isinstance(current, dict):
            current = current.get(part)
        elif isinstance(current, list) and part.isdigit() and int(part) < len(current):
            current = current[int(part)]
        else:
            return None
    return current


def _records(document, records_path):
    found = _dig(document, records_path) if records_path else document
    if found is None:
        return []
    if isinstance(found, list):
        return [item if isinstance(item, dict) else {"value": item} for item in found]
    if isinstance(found, dict):
        return [found]
    return [{"value": found}]


def _http_get(session, url, base, params, headers, auth):
    """GET without automatic redirection: a redirection to another host is refused."""
    for _ in range(6):
        response = session.get(
            url, params=params, headers=headers, auth=auth,
            timeout=HTTP_TIMEOUT, allow_redirects=False,
        )  # fmt: skip
        if response.status_code in (301, 302, 303, 307, 308):
            target = urljoin(response.url, response.headers.get("Location", ""))
            if _origin(target) != _origin(base):
                raise RuntimeError(
                    f"http: redirect to another host refused ({_origin(target)[1]})"
                )
            url, params = target, None
            continue
        response.raise_for_status()
        return response
    raise RuntimeError("http: too many redirects")


def http_read(base_url, path, params=None, auth=None, records_path=None, pagination=None,
              max_pages=100):  # fmt: skip
    """Records (list of dicts) of a paginated REST API. 30 s network timeout per request,
    stops on an empty page, `max_pages` at most (10,000)."""
    import requests

    auth = auth or {"type": "none"}
    pagination = pagination or {"type": "none"}
    max_pages = max(1, min(int(max_pages), 10_000))
    headers = {"Accept": "application/json"}
    basic = None
    if auth["type"] == "bearer":
        headers["Authorization"] = "Bearer " + auth["token"]
    elif auth["type"] == "basic":
        basic = (auth["username"], auth["password"])
    elif auth["type"] == "header":
        headers[auth["header"]] = auth["token"]
    session = requests.Session()
    url = base_url.rstrip("/") + path
    query = dict(params or {})
    kind = pagination.get("type", "none")
    records, page, offset, cursor = [], 0, 0, None
    if kind == "page":
        page = int(pagination.get("start", 1))
    for count in range(max_pages):
        current = dict(query)
        if kind == "page":
            current[pagination["param"]] = str(page)
            if pagination.get("size_param") and pagination.get("size") is not None:
                current[pagination["size_param"]] = str(pagination["size"])
        elif kind == "offset":
            current[pagination["param"]] = str(offset)
            current[pagination["limit_param"]] = str(pagination["limit"])
        elif kind == "cursor" and cursor is not None:
            current[pagination["param"]] = str(cursor)
        response = _http_get(
            session, url, base_url, current if kind != "link" or count == 0 else None,
            headers, basic,
        )  # fmt: skip
        document = response.json()
        batch = _records(document, records_path)
        if not batch:
            return records
        records.extend(batch)
        if kind == "none":
            return records
        if kind == "page":
            page += 1
        elif kind == "offset":
            offset += int(pagination["limit"])
        elif kind == "cursor":
            following = _dig(document, pagination["cursor_path"])
            if following in (None, "") or following == cursor:
                return records
            cursor = following
        elif kind == "link":
            following = response.links.get("next", {}).get("url")
            if not following:
                return records
            following = urljoin(response.url, following)
            if _origin(following) != _origin(base_url):
                _warn("http: 'next' link to another host, pagination stopped")
                return records
            url = following
    _warn(f"http: max_pages ({max_pages}) reached, pagination stopped")
    return records


# ── Iceberg through the graal-api REST façade (§14) ───────────────────────────


def _iceberg_catalog():
    path = os.environ.get("GRAAL_ICEBERG_CONFIG", ICEBERG_CONFIG)
    with open(path, encoding="utf-8") as handle:
        config = json.load(handle)
    if config.get("type") == "sql":
        # Local SQL catalog of pyiceberg: tests only (GRAAL_ICEBERG_CONFIG).
        from pyiceberg.catalog.sql import SqlCatalog

        return SqlCatalog(
            "graal", uri=config["uri"], warehouse=config["warehouse"]
        ), config
    from pyiceberg.catalog.rest import RestCatalog

    # `properties`: the run's catalog in both modes (ADR 0087) — the façade and the run token
    # in jdbc (S3 signed by graal-api), Polaris and the run token as `credential` in rest
    # (S3 credentials vended per table). The top-level `uri` remains the façade, READ only
    # after the switchover: writing to it returns 503. No warehouse key in the run, in both cases.
    properties = config.get("properties") or {
        "uri": config["uri"],
        "token": config["token"],
    }
    return RestCatalog(
        "graal", **{k: v for k, v in properties.items() if k != "type"}
    ), config


def _iceberg_identifier(config, namespace, table):
    namespace = namespace or config.get("namespace")
    if not namespace:
        raise ValueError(
            "iceberg: unknown namespace (neither in the DAG nor in the configuration)"
        )
    return (namespace, table)


def iceberg_read(namespace, table):
    catalog, config = _iceberg_catalog()
    return (
        catalog.load_table(_iceberg_identifier(config, namespace, table))
        .scan()
        .to_pandas()
    )


def _arrow_table(df):
    import pyarrow as pa

    table = pa.Table.from_pandas(df, preserve_index=False)
    columns = []
    for field, column in zip(table.schema, table.columns):
        if pa.types.is_null(field.type):
            column = column.cast(pa.string())
        elif pa.types.is_large_string(field.type):
            column = column.cast(pa.string())
        columns.append(column)
    return pa.Table.from_arrays(columns, names=table.column_names)


def _align(arrow, table):
    """Columns and types of the existing Iceberg table (absent columns are null there)."""
    import pyarrow as pa

    target = table.schema().as_arrow()
    columns = []
    for field in target:
        if field.name in arrow.column_names:
            column = arrow.column(field.name)
            if column.type != field.type:
                column = column.cast(field.type)
        else:
            column = pa.nulls(len(arrow), type=field.type)
        columns.append(column)
    return pa.Table.from_arrays(columns, schema=target)


def _key_literal(value, field_type):
    """The value of a key in the type of the Iceberg column: a text `id` and an integer key (or
    the reverse) do not bind (`Cannot convert LongLiteral into string`, measured on k3d)."""
    from pyiceberg.types import IntegerType, LongType, StringType

    if value is None:
        return None
    if isinstance(field_type, StringType):
        return str(value)
    if isinstance(field_type, (IntegerType, LongType)):
        return int(value)
    return value


def _key_filter(keys, rows, schema=None):
    from pyiceberg.expressions import And, EqualTo, In, Or

    if schema is not None:
        types = [schema.find_field(key).field_type for key in keys]
        rows = [tuple(_key_literal(v, t) for v, t in zip(row, types)) for row in rows]
    if len(keys) == 1:
        return In(keys[0], sorted({row[0] for row in rows}, key=repr))
    expression = None
    for row in rows:
        term = None
        for key, value in zip(keys, row):
            equal = EqualTo(key, value)
            term = equal if term is None else And(term, equal)
        expression = term if expression is None else Or(expression, term)
    return expression


def iceberg_write(df, namespace, table, mode="append", keys=None):
    """Writes a Pandas frame: `append`, `overwrite`, or `merge` (upsert on `keys`; `_op` = `d`
    deletes the key, `t` empties the table). The table is created at the first `write` from the
    Arrow schema of the frame."""
    from pyiceberg.expressions import AlwaysTrue

    catalog, config = _iceberg_catalog()
    identifier = _iceberg_identifier(config, namespace, table)
    ops = None
    if mode == "merge" and "_op" in df.columns:
        ops = df["_op"].astype(object).where(df["_op"].notna(), None).tolist()
        df = df.drop(columns=["_op"])
    arrow = _arrow_table(df)
    if hasattr(catalog, "create_namespace_if_not_exists"):
        try:
            catalog.create_namespace_if_not_exists(identifier[0])
        except Exception:  # the façade creates the tenant namespace itself
            pass
    if not len(arrow) and not catalog.table_exists(identifier):
        # Nothing to write and no table: do not create one with the schema of an EMPTY frame (without
        # `structure`, everything in it would be text, and integer keys would no longer bind to it).
        return
    target = catalog.create_table_if_not_exists(identifier, schema=arrow.schema)
    if mode == "append":
        if len(arrow):
            target.append(_align(arrow, target))
        return
    if mode == "overwrite":
        target.overwrite(_align(arrow, target))
        return
    keys = list(keys or [])
    if ops is None:
        ops = [None] * len(df)
    if "t" in ops:
        last = len(ops) - 1 - ops[::-1].index("t")
        target.delete(AlwaysTrue())
        df, ops = df.iloc[last + 1 :], ops[last + 1 :]
    # Last change per key (stream order = LSN order).
    latest = {}
    records = (
        df[keys]
        .astype(object)
        .where(df[keys].notna(), None)
        .itertuples(index=False, name=None)
    )
    for position, (key, op) in enumerate(zip(records, ops)):
        if any(part is None for part in key):
            continue
        latest[tuple(key)] = (position, op)
    deleted = [key for key, (_, op) in latest.items() if op == "d"]
    kept = sorted(
        position for _, (position, op) in latest.items() if op not in ("d", "t")
    )
    if deleted:
        target.delete(_key_filter(keys, deleted, target.schema()))
        target = catalog.load_table(identifier)
    if kept:
        rows = _align(_arrow_table(df.iloc[kept].reset_index(drop=True)), target)
        target.upsert(rows, join_cols=keys)


# ── PostgreSQL CDC: pgoutput decoder (protocol 1) and bounded read (§15) ──

_PG_EPOCH = _dt.datetime(2000, 1, 1, tzinfo=_dt.timezone.utc)
_PG_INT = {20, 21, 23, 26}
_PG_FLOAT = {700, 701}
_PG_BOOL = {16}


def format_lsn(lsn: int) -> str:
    return f"{lsn >> 32:X}/{lsn & 0xFFFFFFFF:X}"


def parse_lsn(text: str) -> int:
    high, low = text.split("/")
    return (int(high, 16) << 32) + int(low, 16)


class _Reader:
    def __init__(self, data: bytes):
        self.data, self.pos = data, 0

    def take(self, size):
        if self.pos + size > len(self.data):
            raise ValueError("pgoutput: truncated message")
        chunk = self.data[self.pos : self.pos + size]
        self.pos += size
        return chunk

    def byte(self):
        return self.take(1)

    def int8(self):
        return struct.unpack("!b", self.take(1))[0]

    def int16(self):
        return struct.unpack("!h", self.take(2))[0]

    def int32(self):
        return struct.unpack("!i", self.take(4))[0]

    def uint32(self):
        return struct.unpack("!I", self.take(4))[0]

    def int64(self):
        return struct.unpack("!q", self.take(8))[0]

    def uint64(self):
        return struct.unpack("!Q", self.take(8))[0]

    def string(self):
        end = self.data.index(b"\x00", self.pos)
        text = self.data[self.pos : end].decode("utf-8")
        self.pos = end + 1
        return text


def _pg_value(text, type_oid):
    if text is None:
        return None
    if type_oid in _PG_INT:
        return int(text)
    if type_oid in _PG_FLOAT:
        return float(text)
    if type_oid in _PG_BOOL:
        return text == "t"
    return text


class PgOutputDecoder:
    """Decodes the messages of the `pgoutput` plugin (protocol 1): Begin, Commit, Origin, Relation,
    Type, Insert, Update, Delete, Truncate, Message. Returns, per message, a list of events
    `{"kind": "change"|"truncate"|"commit", …}`."""

    def __init__(self):
        self.relations = {}
        self.commit_ts = None
        self.in_transaction = False

    def _tuple(self, reader, relation):
        values = {}
        count = reader.int16()
        columns = relation["columns"]
        for index in range(count):
            kind = reader.byte()
            name, type_oid = (
                columns[index] if index < len(columns) else (f"col{index}", 25)
            )
            if kind == b"n":
                values[name] = None
            elif kind == b"u":  # unchanged TOAST: value not transmitted
                values[name] = None
            elif kind == b"t":
                values[name] = _pg_value(
                    reader.take(reader.int32()).decode("utf-8"), type_oid
                )
            elif kind == b"b":
                values[name] = reader.take(reader.int32())
            else:
                raise ValueError(f"pgoutput: column of unknown type {kind!r}")
        return values

    def _change(self, op, relation, values, lsn):
        return {
            "kind": "change",
            "op": op,
            "schema": relation["schema"],
            "table": relation["table"],
            "values": values,
            "lsn": lsn,
            "commit_ts": self.commit_ts,
        }

    def feed(self, payload: bytes, lsn: int = 0):
        reader = _Reader(bytes(payload))
        kind = reader.byte()
        if kind == b"B":
            reader.uint64()  # LSN final
            self.commit_ts = _PG_EPOCH + _dt.timedelta(microseconds=reader.int64())
            reader.int32()
            self.in_transaction = True
            return []
        if kind == b"C":
            reader.int8()
            commit_lsn = reader.uint64()
            end_lsn = reader.uint64()
            reader.int64()
            self.in_transaction = False
            return [{"kind": "commit", "lsn": commit_lsn, "end_lsn": end_lsn}]
        if kind == b"O":
            reader.uint64()
            reader.string()
            return []
        if kind == b"R":
            relid = reader.uint32()
            schema = reader.string()
            table = reader.string()
            reader.int8()
            columns = []
            for _ in range(reader.int16()):
                reader.int8()
                name = reader.string()
                type_oid = reader.uint32()
                reader.int32()
                columns.append((name, type_oid))
            self.relations[relid] = {
                "schema": schema,
                "table": table,
                "columns": columns,
            }
            return []
        if kind == b"Y":
            reader.uint32()
            reader.string()
            reader.string()
            return []
        if kind == b"I":
            relation = self.relations[reader.uint32()]
            if reader.byte() != b"N":
                raise ValueError("pgoutput: Insert without 'N' tuple")
            return [self._change("c", relation, self._tuple(reader, relation), lsn)]
        if kind == b"U":
            relation = self.relations[reader.uint32()]
            marker = reader.byte()
            if marker in (b"K", b"O"):
                self._tuple(reader, relation)
                marker = reader.byte()
            if marker != b"N":
                raise ValueError("pgoutput: Update without 'N' tuple")
            return [self._change("u", relation, self._tuple(reader, relation), lsn)]
        if kind == b"D":
            relation = self.relations[reader.uint32()]
            if reader.byte() not in (b"K", b"O"):
                raise ValueError("pgoutput: Delete without 'K' or 'O' tuple")
            return [self._change("d", relation, self._tuple(reader, relation), lsn)]
        if kind == b"T":
            count = reader.int32()
            reader.int8()
            events = []
            for _ in range(count):
                relation = self.relations.get(reader.uint32())
                if relation is not None:
                    events.append(
                        {"kind": "truncate", "schema": relation["schema"], "table": relation["table"],
                         "lsn": lsn, "commit_ts": self.commit_ts}
                    )  # fmt: skip
            return events
        if kind == b"M":
            return []
        raise ValueError(f"pgoutput: unknown message {kind!r}")


_CDC_COLUMNS = ("_op", "_lsn", "_commit_ts", "_table")


def cdc_frame(events, columns, schema, table):
    """Pandas frame of the changes of ONE table: columns of the table + `_op` (`c`/`u`/`d`, `t`
    for a truncation), `_lsn`, `_commit_ts` (ISO 8601 UTC), `_table`."""
    import pandas as pd

    rows = []
    for event in events:
        if event.get("schema") != schema or event.get("table") != table:
            continue
        row = dict.fromkeys(columns)
        if event["kind"] == "change":
            row.update({k: v for k, v in event["values"].items() if k in row})
            row["_op"] = event["op"]
        else:
            row["_op"] = "t"
        row["_lsn"] = format_lsn(event["lsn"])
        row["_commit_ts"] = _iso(event["commit_ts"]) if event.get("commit_ts") else None
        row["_table"] = f"{schema}.{table}"
        rows.append(row)
    return pd.DataFrame(rows, columns=list(columns) + list(_CDC_COLUMNS))


def _pg_connect(host, port, db, user, password, **kwargs):
    import psycopg2

    return psycopg2.connect(
        host=host, port=int(port), dbname=db, user=user, password=password,
        connect_timeout=HTTP_TIMEOUT, application_name="graal-lowcode-cdc", **kwargs,
    )  # fmt: skip


def cdc_read(host, port, db, user, password, slot, publication, schema, table, create=True,
             timeout=None):  # fmt: skip
    """BOUNDED read: all the changes of `schema.table` up to the current LSN taken at the
    start (`pg_current_wal_lsn()`). The acknowledgement (`pg_replication_slot_advance`) only happens at
    the END of a successful run, after the writes: at-least-once."""
    import select
    import time

    import psycopg2.extras
    from psycopg2 import sql

    install()
    timeout = float(timeout or os.environ.get("GRAAL_CDC_TIMEOUT", "600"))
    conn = _pg_connect(host, port, db, user, password)
    conn.autocommit = True
    with conn.cursor() as cursor:
        cursor.execute(
            "SELECT a.attname, a.atttypid FROM pg_attribute a "
            "JOIN pg_class c ON c.oid = a.attrelid JOIN pg_namespace n ON n.oid = c.relnamespace "
            "WHERE n.nspname = %s AND c.relname = %s AND a.attnum > 0 AND NOT a.attisdropped "
            "ORDER BY a.attnum",
            (schema, table),
        )
        columns = [name for name, _ in cursor.fetchall()]
        if not columns:
            raise RuntimeError(f"cdc: table {schema}.{table} not found")
        if create:
            cursor.execute(
                "SELECT 1 FROM pg_publication WHERE pubname = %s", (publication,)
            )
            if cursor.fetchone() is None:
                cursor.execute(
                    sql.SQL("CREATE PUBLICATION {} FOR TABLE {}.{}").format(
                        sql.Identifier(publication),
                        sql.Identifier(schema),
                        sql.Identifier(table),
                    )
                )
            cursor.execute(
                "SELECT 1 FROM pg_replication_slots WHERE slot_name = %s", (slot,)
            )
            if cursor.fetchone() is None:
                cursor.execute(
                    "SELECT pg_create_logical_replication_slot(%s, 'pgoutput')", (slot,)
                )
        cursor.execute("SELECT pg_current_wal_lsn()::text")
        target = parse_lsn(cursor.fetchone()[0])
    conn.close()

    replication = _pg_connect(
        host, port, db, user, password,
        connection_factory=psycopg2.extras.LogicalReplicationConnection,
    )  # fmt: skip
    events, decoder, ack = [], PgOutputDecoder(), 0
    try:
        cursor = replication.cursor()
        cursor.start_replication(
            slot_name=slot, decode=False,
            options={"proto_version": "1", "publication_names": publication},
        )  # fmt: skip
        deadline = time.monotonic() + timeout
        while True:
            message = cursor.read_message()
            if message is not None:
                for event in decoder.feed(message.payload, message.data_start):
                    if event["kind"] == "commit":
                        ack = max(ack, event["end_lsn"])
                    else:
                        events.append(event)
                if ack >= target and not decoder.in_transaction:
                    break
                continue
            wal_end = getattr(cursor, "wal_end", 0) or 0
            if not decoder.in_transaction and wal_end >= target:
                ack = max(ack, wal_end)
                break
            if time.monotonic() > deadline:
                raise TimeoutError(
                    f"cdc: LSN {format_lsn(target)} not reached in {timeout} s"
                )
            cursor.send_feedback(reply=True)
            select.select([cursor], [], [], 1.0)
    finally:
        replication.close()

    def acknowledge():
        # The slot is inactive (replication connection closed): advance through SQL.
        ack_conn = _pg_connect(host, port, db, user, password)
        ack_conn.autocommit = True
        try:
            with ack_conn.cursor() as ack_cursor:
                ack_cursor.execute(
                    "SELECT pg_replication_slot_advance(%s, %s::pg_lsn)",
                    (slot, format_lsn(ack)),
                )
        finally:
            ack_conn.close()

    if ack:
        _STATE["commit_hooks"].append(acknowledge)
    return cdc_frame(events, columns, schema, table)


# ── Non-SQL managed stores (ADR 0120, 2026-11-14): Neo4j, Qdrant, Milvus, OpenSearch ──
#
# Everything goes through REST (`requests`, already in the images): no new driver. The DAG only carries
# the id of a CONNECTION of the project; graal-api binds it to the job (ADR 0109) and sets in the pod
# `<PREFIX>_BASE_URL`, `_HOST`, `_PORT`, `_USER`, `_PASSWORD` and `_SSLROOTCERT` (PEM file under
# `/etc/graal-connections/`), `<PREFIX>` = `LOWCODE_CONN_<UPPERCASE UUID WITHOUT HYPHENS>`.
# The names (labels, collections, indexes, fields) arrive validated by the engine; they are
# REVALIDATED here before going into a URL path, a Cypher or a Milvus expression.

DATASTORE_TIMEOUT = 60
_CONNECTION_PREFIX = re.compile(r"[A-Z][A-Z0-9_]{0,47}")
_DATASTORE_NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,127}")
_DATASTORE_FIELD = re.compile(
    r"[A-Za-z_][A-Za-z0-9_]{0,127}(?:\.[A-Za-z_][A-Za-z0-9_]{0,127}){0,7}"
)
_NEO4J_DATABASE = re.compile(r"[a-z][a-z0-9.-]{2,62}")
_QDRANT_COLLECTION = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,254}")
_MILVUS_COLLECTION = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,254}")
_OPENSEARCH_INDEX = re.compile(r"[a-z0-9][a-z0-9_-]{0,254}")
_INTEGER_TEXT = re.compile(r"-?[0-9]+")
_DECIMAL_TEXT = re.compile(r"-?[0-9]+\.[0-9]+")
_UUID_TEXT = re.compile(
    r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
)
_REQUIRED_SUFFIXES = ("BASE_URL", "USER", "PASSWORD")


class DatastoreError(RuntimeError):
    """A store refused the request (HTTP status, Milvus error code, `_bulk` item)."""


def _name(value, pattern, what):
    if not isinstance(value, str) or not pattern.fullmatch(value):
        raise ValueError(f"{what} refused: {value!r}")
    return value


def connection(prefix, name):
    """The connection `name` (its UUID, for the messages) bound to the job: the
    `<prefix>_*` variables. A missing mandatory variable raises an error that NAMES the connection."""
    _name(prefix, _CONNECTION_PREFIX, "connection prefix")
    missing = [
        f"{prefix}_{suffix}"
        for suffix in _REQUIRED_SUFFIXES
        if f"{prefix}_{suffix}" not in os.environ
    ]
    if missing:
        raise RuntimeError(
            f"connection {name}: variable(s) {', '.join(missing)} missing from "
            "the run environment — graal-api did not bind it to the job (unknown connection, "
            "of another project, or without read permission)"
        )
    base_url = os.environ[f"{prefix}_BASE_URL"].rstrip("/")
    parts = urlsplit(base_url)
    if parts.scheme not in ("http", "https") or not parts.hostname:
        raise RuntimeError(
            f"connection {name}: {prefix}_BASE_URL is not an http(s) URL"
        )
    cafile = os.environ.get(f"{prefix}_SSLROOTCERT") or ""
    if cafile and not os.path.isfile(cafile):
        raise RuntimeError(
            f"connection {name}: certificate {prefix}_SSLROOTCERT not found ({cafile})"
        )
    return {
        "name": str(name),
        "base_url": base_url,
        "host": os.environ.get(f"{prefix}_HOST") or parts.hostname,
        "port": os.environ.get(f"{prefix}_PORT")
        or str(parts.port or (443 if parts.scheme == "https" else 80)),
        "user": os.environ[f"{prefix}_USER"],
        "password": os.environ[f"{prefix}_PASSWORD"],
        "verify": cafile or True,
    }


def _datastore_namespace(spec) -> str:
    """`<engine>://<host>:<port>` of the connection (binding variables); failing that
    `<engine>://connection-<uuid>` (lineage only: never an error)."""
    engine, prefix = spec.get("engine", "datastore"), spec.get("prefix") or ""
    host = os.environ.get(f"{prefix}_HOST")
    port = os.environ.get(f"{prefix}_PORT")
    if not host:
        parts = urlsplit(os.environ.get(f"{prefix}_BASE_URL", ""))
        host = parts.hostname
        if parts.scheme:
            port = port or str(parts.port or (443 if parts.scheme == "https" else 80))
    if not host:
        return f"{engine}://connection-{spec.get('connection')}"
    return f"{engine}://{host}:{port}" if port else f"{engine}://{host}"


def _session(conn, headers=None, basic=False):
    import requests

    session = requests.Session()
    session.verify = conn["verify"]
    session.headers.update({"Accept": "application/json", **(headers or {})})
    if basic and conn["user"]:
        session.auth = (conn["user"], conn["password"])
    return session


def _call(session, conn, method, path, what, expected=(200,), **kwargs):
    """A request to the store; never a redirection followed (the secret would go elsewhere)."""
    response = session.request(
        method,
        conn["base_url"] + path,
        timeout=DATASTORE_TIMEOUT,
        allow_redirects=False,
        **kwargs,
    )
    if response.status_code not in expected:
        raise DatastoreError(
            f"{what} (connection {conn['name']}): HTTP {response.status_code} "
            f"{response.text[:500]}"
        )
    return response


def _plain(value, depth=0):
    """A cell value as JSON WITHOUT loss (unlike `json_safe`, nothing is
    truncated): NaN/NaT → None, numpy → Python, dates in ISO 8601, bytes in base64."""
    if depth > 32:
        raise ValueError("value nested too deeply")
    if value is None or isinstance(value, (bool, str)):
        return value
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    if isinstance(value, Decimal):
        return float(value) if value.is_finite() else None
    if isinstance(value, (bytes, bytearray, memoryview)):
        return base64.b64encode(bytes(value)).decode("ascii")
    if isinstance(value, dict):
        return {str(k): _plain(v, depth + 1) for k, v in value.items()}
    if isinstance(value, (list, tuple, set)):
        return [_plain(item, depth + 1) for item in value]
    if isinstance(value, (_dt.datetime, _dt.date, _dt.time)):
        if value != value:  # NaT
            return None
        try:
            return value.isoformat()
        except ValueError:
            return None
    if isinstance(value, _dt.timedelta):
        return value.total_seconds()
    module = type(value).__module__
    if module.startswith(("numpy", "pandas")):
        if hasattr(value, "tolist") and getattr(value, "ndim", 0):
            return _plain(value.tolist(), depth + 1)
        try:
            import pandas as pd

            if pd.isna(value):
                return None
        except (TypeError, ValueError, ImportError):
            pass
        if hasattr(value, "to_pydatetime"):
            return _plain(value.to_pydatetime(), depth + 1)
        if hasattr(value, "item"):
            return _plain(value.item(), depth + 1)
    if hasattr(value, "asDict"):  # pyspark Row
        return _plain(value.asDict(), depth + 1)
    return str(value)


def to_vector(value):
    """A cell as a vector (list of float): list, tuple, numpy array or JSON text
    "[0.1, 0.2]". Null or unreadable → None (tolerant conversion, like `cast`)."""
    if value is None:
        return None
    if isinstance(value, str):
        try:
            value = json.loads(value)
        except ValueError:
            return None
    if hasattr(value, "tolist") and not isinstance(value, (list, tuple)):
        value = value.tolist()
    if not isinstance(value, (list, tuple)):
        return None
    out = []
    for item in value:
        if isinstance(item, bool) or not isinstance(item, (int, float)):
            return None
        number = float(item)
        if not math.isfinite(number):
            return None
        out.append(number)
    return out


def _vector(value, dimension, column, row):
    vector = to_vector(value)
    if vector is None:
        raise ValueError(
            f"row {row}: column '{column}' — null or unreadable vector (list of finite "
            "numbers expected)"
        )
    if dimension is not None and len(vector) != int(dimension):
        raise ValueError(
            f"row {row}: column '{column}' — vector of dimension {len(vector)}, "
            f"{int(dimension)} expected"
        )
    return vector


def _rows_of(df):
    """[(row number, {column: Python value})] of a Pandas frame."""
    columns = [str(name) for name in df.columns]
    for index, values in enumerate(df.itertuples(index=False, name=None)):
        yield index, {name: _plain(value) for name, value in zip(columns, values)}


def _batches(items, size):
    batch = []
    for item in items:
        batch.append(item)
        if len(batch) >= size:
            yield batch
            batch = []
    if batch:
        yield batch


def _frame(rows, columns, last=()):
    """Pandas frame of the rows read: announced columns first, `last` at the end (even if empty)."""
    import pandas as pd

    if not rows:
        names = [*columns, *last]
        return pd.DataFrame({name: pd.Series([], dtype=object) for name in names})
    frame = pd.DataFrame(rows)
    ordered = [c for c in columns if c in frame.columns]
    ordered += [c for c in frame.columns if c not in ordered and c not in last]
    ordered += [c for c in last if c in frame.columns and c not in ordered]
    return frame[ordered]


def _require_columns(df, columns, what):
    missing = [c for c in columns if c is not None and c not in df.columns]
    if missing:
        raise ValueError(f"{what}: column(s) missing from the frame: {missing}")


def _filter_value(text):
    """DAG filter value (text): integer, decimal, otherwise text — like `py_value`, plus
    decimal (a store types its fields)."""
    if isinstance(text, str):
        if _INTEGER_TEXT.fullmatch(text):
            return int(text)
        if _DECIMAL_TEXT.fullmatch(text):
            return float(text)
    return text


def _right(node):
    right = node.get("right")
    values = right if isinstance(right, list) else ([] if right is None else [right])
    return [_filter_value(value) for value in values]


def _numeric(value, what):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(
            f"{what}: ordering comparison on a non-numeric value {value!r}"
        )
    return value


_RANGE = {
    "less": "lt",
    "less_or_equal": "lte",
    "greater": "gt",
    "greater_or_equal": "gte",
}


# ── Qdrant ────────────────────────────────────────────────────────────────────


def qdrant_filter(node):
    """The engine's operator tree as a Qdrant filter (`must`, `should`, `must_not`)."""
    if node is None:
        return None
    condition = _qdrant_condition(node)
    if set(condition) & {"must", "should", "must_not"}:
        return condition
    return {"must": [condition]}


def _qdrant_condition(node):
    kind = node["type"]
    if kind == "and":
        return {"must": [_qdrant_condition(c) for c in node["conditions"]]}
    if kind == "or":
        return {"should": [_qdrant_condition(c) for c in node["conditions"]]}
    if kind == "not":
        return {"must_not": [_qdrant_condition(node["condition"])]}
    key = _name(node["left"], _DATASTORE_FIELD, "Qdrant filter field")
    values = _right(node)
    if kind in ("equal", "not_equal"):
        value = values[0]
        if isinstance(value, float):  # `match` does not accept a decimal: closed interval
            condition = {"key": key, "range": {"gte": value, "lte": value}}
        else:
            condition = {"key": key, "match": {"value": value}}
        return condition if kind == "equal" else {"must_not": [condition]}
    if kind == "in":
        return {"key": key, "match": {"any": values}}
    if kind == "like":
        return {"key": key, "match": {"text": str(node["right"])}}
    if kind == "not_null":
        return {"must_not": [{"is_empty": {"key": key}}]}
    if kind in _RANGE:
        return {"key": key, "range": {_RANGE[kind]: _numeric(values[0], key)}}
    if kind == "between":
        low, high = (_numeric(v, key) for v in values[:2])
        return {"key": key, "range": {"gte": low, "lte": high}}
    raise ValueError(f"Qdrant filter: unknown operator {kind!r}")


def _qdrant_session(conn):
    return _session(conn, {"api-key": conn["password"]} if conn["password"] else None)


def _qdrant_path(collection, suffix=""):
    _name(collection, _QDRANT_COLLECTION, "collection Qdrant")
    return f"/collections/{quote(collection, safe='')}{suffix}"


def qdrant_read(conn, collection, with_vectors=False, fields=None, filter=None, limit=None,
                id_column="id", vector_column="vector", page=256):  # fmt: skip
    """Points of a collection (`points/scroll`, page after page): `id_column`, the payload
    (fields `fields`, otherwise all of it), then the vector if `with_vectors` (named vectors: one
    column per name)."""
    for field in fields or []:
        _name(field, _DATASTORE_FIELD, "Qdrant field")
    _name(id_column, _DATASTORE_NAME, "id column")
    _name(vector_column, _DATASTORE_NAME, "vector column")
    session = _qdrant_session(conn)
    body = {
        "with_payload": list(fields) if fields else True,
        "with_vector": bool(with_vectors),
    }
    condition = qdrant_filter(filter)
    if condition is not None:
        body["filter"] = condition
    rows, offset = [], None
    while limit is None or len(rows) < limit:
        body["limit"] = page if limit is None else min(page, limit - len(rows))
        if offset is not None:
            body["offset"] = offset
        result = _call(
            session, conn, "POST", _qdrant_path(collection, "/points/scroll"),
            "read Qdrant", json=body,
        ).json()["result"]  # fmt: skip
        for point in result.get("points") or []:
            row = {id_column: point.get("id")}
            for key, value in (point.get("payload") or {}).items():
                if key not in (id_column, vector_column):
                    row[key] = value
            vector = point.get("vector")
            if with_vectors and isinstance(vector, dict):
                row.update({str(k): v for k, v in vector.items()})
            elif with_vectors:
                row[vector_column] = vector
            rows.append(row)
        offset = result.get("next_page_offset")
        if offset is None or not result.get("points"):
            break
    return _frame(
        rows, [id_column, *(fields or [])], [vector_column] if with_vectors else ()
    )


def _point_id(value, column, row):
    if isinstance(value, bool):
        value = None
    if isinstance(value, float) and value.is_integer():
        value = int(value)
    if isinstance(value, int) and value >= 0:
        return value
    if (
        isinstance(value, str)
        and _INTEGER_TEXT.fullmatch(value)
        and not value.startswith("-")
    ):
        return int(value)
    if isinstance(value, str) and _UUID_TEXT.fullmatch(value):
        return value.lower()
    raise ValueError(
        f"row {row}: column '{column}' — invalid Qdrant point id (positive integer or "
        "UUID expected)"
    )


def qdrant_write(conn, df, collection, id_column, vector_column, dimension,
                 distance="Cosine", replication_factor=None, mode="upsert", payload=None,
                 batch_size=256):  # fmt: skip
    """Writes the rows as points; creates the collection if absent (`overwrite`: re-creates it).
    Returns the number of points written."""
    _name(id_column, _DATASTORE_NAME, "id column")
    _name(vector_column, _DATASTORE_NAME, "vector column")
    if distance not in ("Cosine", "Euclid", "Dot"):
        raise ValueError(f"Qdrant distance refused: {distance!r}")
    if mode not in ("upsert", "overwrite"):
        raise ValueError(f"Qdrant write mode refused: {mode!r}")
    _require_columns(
        df, [id_column, vector_column, *(payload or [])], "Qdrant write"
    )
    session = _qdrant_session(conn)
    path = _qdrant_path(collection)
    found = _call(session, conn, "GET", path, "collection Qdrant", expected=(200, 404))
    exists = found.status_code == 200
    if exists and mode == "overwrite":
        _call(session, conn, "DELETE", path, "Qdrant collection deletion")
        exists = False
    if exists:
        vectors = found.json()["result"]["config"]["params"].get("vectors") or {}
        size = vectors.get("size") if isinstance(vectors, dict) else None
        if size is not None and int(size) != int(dimension):
            raise ValueError(
                f"Qdrant collection '{collection}': vectors of dimension {size}, "
                f"{int(dimension)} requested"
            )
    else:
        spec = {"vectors": {"size": int(dimension), "distance": distance}}
        if replication_factor is not None:
            spec["replication_factor"] = int(replication_factor)
        _call(session, conn, "PUT", path, "Qdrant collection creation", json=spec)
    keep = [c for c in df.columns if c not in (id_column, vector_column)]
    if payload is not None:
        keep = list(payload)

    def points():
        for row, record in _rows_of(df):
            yield {
                "id": _point_id(record[id_column], id_column, row),
                "vector": _vector(record[vector_column], dimension, vector_column, row),
                "payload": {c: record[c] for c in keep},
            }

    count = 0
    for batch in _batches(points(), max(1, int(batch_size))):
        _call(
            session, conn, "PUT", path + "/points?wait=true", "Qdrant write",
            json={"points": batch},
        )  # fmt: skip
        count += len(batch)
    return count


# ── Milvus (REST v2) ──────────────────────────────────────────────────────────


def _milvus_session(conn):
    if conn["user"]:
        token = f"{conn['user']}:{conn['password']}"
    else:
        token = conn["password"]
    return _session(conn, {"Authorization": f"Bearer {token}"} if token else None)


def _milvus(session, conn, path, body, what):
    document = _call(
        session, conn, "POST", "/v2/vectordb/" + path, what, json=body
    ).json()
    if document.get("code", 0) != 0:
        raise DatastoreError(
            f"{what} (connection {conn['name']}): code {document.get('code')} "
            f"{str(document.get('message'))[:500]}"
        )
    return document.get("data")


def _milvus_literal(value):
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (int, float)):
        if isinstance(value, float) and not math.isfinite(value):
            raise ValueError("Milvus filter: non-finite number")
        return repr(value)
    text = str(value)
    if any(ord(char) < 0x20 or ord(char) == 0x7F for char in text):
        raise ValueError("Milvus filter: control character refused")
    return '"' + text.replace("\\", "\\\\").replace('"', '\\"') + '"'


def milvus_expr(node):
    """The engine's operator tree as a Milvus EXPRESSION: fields revalidated, values
    escaped (`"` and `\\`); `like` = contains (without wildcard in the value)."""
    if node is None:
        return ""
    kind = node["type"]
    if kind in ("and", "or"):
        return "(" + f" {kind} ".join(milvus_expr(c) for c in node["conditions"]) + ")"
    if kind == "not":
        return f"(not {milvus_expr(node['condition'])})"
    field = _name(node["left"], _DATASTORE_NAME, "Milvus filter field")
    values = _right(node)
    operators = {"equal": "==", "not_equal": "!=", "less": "<", "less_or_equal": "<=",
                 "greater": ">", "greater_or_equal": ">="}  # fmt: skip
    if kind in operators:
        return f"({field} {operators[kind]} {_milvus_literal(values[0])})"
    if kind == "in":
        return f"({field} in [{', '.join(_milvus_literal(v) for v in values)}])"
    if kind == "between":
        low, high = (_milvus_literal(v) for v in values[:2])
        return f"({field} >= {low} and {field} <= {high})"
    if kind == "not_null":
        return f"({field} is not null)"
    if kind == "like":
        text = str(node["right"])
        if "%" in text or "_" in text:
            raise ValueError(
                "Milvus 'like' filter: neither '%' nor '_' in the value"
            )
        return f"({field} like {_milvus_literal('%' + text + '%')})"
    raise ValueError(f"Milvus filter: unknown operator {kind!r}")


def _milvus_primary(session, conn, collection):
    """Name of the primary key of a collection (`collections/describe`), in CLOSED form: it goes
    into the pagination expression."""
    data = _milvus(session, conn, "collections/describe", {"collectionName": collection},
                   "Milvus collection description") or {}  # fmt: skip
    keys = [f.get("name") for f in data.get("fields") or [] if f.get("primaryKey")]
    if len(keys) != 1:
        raise DatastoreError(
            f"Milvus collection {collection} (connection {conn['name']}): primary key not found"
        )
    return _name(keys[0], _DATASTORE_NAME, "Milvus primary key")


def milvus_read(
    conn, collection, output_fields=None, filter=None, limit=10_000, page=1000
):
    """Entities of a collection (`entities/query`), by pages ON THE PRIMARY KEY: each page
    asks for `key > last key seen`, without `offset`. Milvus returns a bounded query sorted by key
    (merge of the segments by key, like its query iterator); the server's `offset + limit`
    ≤ 16,384 window therefore no longer bounds the read (2026-11-19, before: 16,384 rows at most)."""
    _name(collection, _MILVUS_COLLECTION, "collection Milvus")
    for field in output_fields or []:
        _name(field, _DATASTORE_NAME, "field Milvus")
    limit = max(1, int(limit))
    session = _milvus_session(conn)
    key = _milvus_primary(session, conn, collection)
    expression = milvus_expr(filter)
    fields = list(output_fields) if output_fields else ["*"]
    added = fields != ["*"] and key not in fields
    rows, last = [], None
    while len(rows) < limit:
        size = min(page, limit - len(rows), 16_384)
        after = None if last is None else f"({key} > {_milvus_literal(last)})"
        body = {
            "collectionName": collection,
            "filter": " and ".join(e for e in (expression, after) if e),
            "outputFields": fields + [key] if added else fields,
            "limit": size,
        }
        data = _milvus(session, conn, "entities/query", body, "read Milvus") or []
        rows.extend(data)
        if len(data) < size:
            break
        last = max(row[key] for row in data)
    if added:
        rows = [{k: v for k, v in row.items() if k != key} for row in rows]
    return _frame(rows, list(output_fields or []))


def _milvus_id_type(df, id_column):
    import pandas as pd

    values = [v for v in df[id_column].tolist() if not _missing(v)]
    if values and pd.api.types.is_integer_dtype(df[id_column].dtype):
        return "Int64"
    if values and all(isinstance(_plain(v), int) for v in values):
        return "Int64"
    return "VarChar"


def milvus_write(conn, df, collection, id_column, vector_column, dimension, metric="COSINE",
                 index="AUTOINDEX", mode="upsert", batch_size=500):  # fmt: skip
    """Writes the rows (key `id_column`, vector `vector_column`, other columns as dynamic
    field); creates and loads the collection if absent (`overwrite`: re-creates it)."""
    _name(collection, _MILVUS_COLLECTION, "collection Milvus")
    _name(id_column, _DATASTORE_NAME, "id column")
    _name(vector_column, _DATASTORE_NAME, "vector column")
    if metric not in ("COSINE", "L2", "IP") or index not in ("AUTOINDEX", "HNSW"):
        raise ValueError("Milvus metric or index refused")
    if mode not in ("upsert", "insert", "overwrite"):
        raise ValueError(f"Milvus write mode refused: {mode!r}")
    _require_columns(df, [id_column, vector_column], "Milvus write")
    session = _milvus_session(conn)
    name = {"collectionName": collection}
    exists = (
        _milvus(session, conn, "collections/has", name, "collection Milvus") or {}
    ).get("has")
    if exists and mode == "overwrite":
        _milvus(session, conn, "collections/drop", name, "suppression Milvus")
        exists = False
    id_type = _milvus_id_type(df, id_column)
    if not exists:
        id_field = {"fieldName": id_column, "dataType": id_type, "isPrimary": True}
        if id_type == "VarChar":
            id_field["elementTypeParams"] = {"max_length": 512}
        params = {"index_type": index}
        if index == "HNSW":
            params.update(M=16, efConstruction=200)
        body = {
            **name,
            # Read right after the write (next job): the default consistency of Milvus
            # ("Bounded") returned an empty collection (measured on 2.5.10). REST v2 ignores
            # `consistencyLevel` in a request: the collection is what carries it.
            "params": {"consistencyLevel": "Strong"},
            "schema": {
                "autoId": False,
                "enableDynamicField": True,
                "fields": [
                    id_field,
                    {
                        "fieldName": vector_column,
                        "dataType": "FloatVector",
                        "elementTypeParams": {"dim": int(dimension)},
                    },
                ],
            },
            "indexParams": [
                {
                    "fieldName": vector_column,
                    "indexName": vector_column,
                    "metricType": metric,
                    "params": params,
                }
            ],
        }
        _milvus(session, conn, "collections/create", body, "Milvus creation")
    _milvus(session, conn, "collections/load", name, "Milvus load")
    deadline = time.monotonic() + DATASTORE_TIMEOUT * 2
    while True:
        state = _milvus(
            session, conn, "collections/get_load_state", name, "Milvus load"
        )
        if (state or {}).get("loadState") == "LoadStateLoaded":
            break
        if time.monotonic() > deadline:
            raise DatastoreError(f"Milvus collection '{collection}' not loaded")
        time.sleep(1)

    def entities():
        for row, record in _rows_of(df):
            key = record[id_column]
            if key is None:
                raise ValueError(f"row {row}: column '{id_column}' — null id")
            entity = {
                k: v
                for k, v in record.items()
                if k not in (id_column, vector_column) and v is not None
            }
            entity[id_column] = int(key) if id_type == "Int64" else str(key)
            entity[vector_column] = _vector(
                record[vector_column], dimension, vector_column, row
            )
            yield entity

    action = "entities/insert" if mode == "insert" else "entities/upsert"
    if mode == "overwrite":
        action = "entities/insert"
    count = 0
    for batch in _batches(entities(), max(1, int(batch_size))):
        _milvus(session, conn, action, {**name, "data": batch}, "Milvus write")
        count += len(batch)
    return count


# ── OpenSearch ────────────────────────────────────────────────────────────────


def opensearch_query(node):
    """The engine's operator tree as a `bool` query (equality = `term`, exact)."""
    if node is None:
        return {"match_all": {}}
    kind = node["type"]
    if kind == "and":
        return {"bool": {"filter": [opensearch_query(c) for c in node["conditions"]]}}
    if kind == "or":
        return {
            "bool": {
                "should": [opensearch_query(c) for c in node["conditions"]],
                "minimum_should_match": 1,
            }
        }
    if kind == "not":
        return {"bool": {"must_not": [opensearch_query(node["condition"])]}}
    field = _name(node["left"], _DATASTORE_FIELD, "OpenSearch filter field")
    values = _right(node)
    if kind == "equal":
        return {"term": {field: values[0]}}
    if kind == "not_equal":
        return {"bool": {"must_not": [{"term": {field: values[0]}}]}}
    if kind == "in":
        return {"terms": {field: values}}
    if kind == "like":
        text = re.sub(r"([\\*?])", r"\\\1", str(node["right"]))
        return {"wildcard": {field: {"value": f"*{text}*"}}}
    if kind == "not_null":
        return {"exists": {"field": field}}
    if kind in _RANGE:
        return {"range": {field: {_RANGE[kind]: values[0]}}}
    if kind == "between":
        return {"range": {field: {"gte": values[0], "lte": values[1]}}}
    raise ValueError(f"OpenSearch filter: unknown operator {kind!r}")


def _opensearch_index(index):
    return "/" + quote(_name(index, _OPENSEARCH_INDEX, "index OpenSearch"), safe="")


def opensearch_read(conn, index, fields=None, filter=None, limit=None, id_column=None,
                    page=1000):  # fmt: skip
    """Documents of an index (`_search`, `_id` sort, pages by `search_after`): the `_source`
    (fields `fields`, otherwise all of it), plus `_id` in `id_column` if requested."""
    for field in fields or []:
        _name(field, _DATASTORE_FIELD, "field OpenSearch")
    if id_column is not None:
        _name(id_column, _DATASTORE_NAME, "id column")
    session = _session(conn, basic=True)
    path = _opensearch_index(index) + "/_search"
    body = {
        "query": opensearch_query(filter),
        "sort": [{"_id": "asc"}],
        "_source": list(fields) if fields else True,
        "track_total_hits": False,
    }
    rows, after = [], None
    while limit is None or len(rows) < limit:
        body["size"] = page if limit is None else min(page, limit - len(rows))
        if after is not None:
            body["search_after"] = after
        hits = _call(
            session, conn, "POST", path, "read OpenSearch", json=body
        ).json()["hits"]["hits"]
        for hit in hits:
            row = {}
            if id_column is not None:
                row[id_column] = hit.get("_id")
            for key, value in (hit.get("_source") or {}).items():
                if key != id_column:
                    row[key] = value
            rows.append(row)
        if len(hits) < body["size"]:
            break
        after = hits[-1]["sort"]
    columns = ([id_column] if id_column else []) + list(fields or [])
    return _frame(rows, columns)


def opensearch_write(conn, df, index, id_column=None, mode="index", vector_column=None,
                     dimension=None, batch_size=500):  # fmt: skip
    """`_bulk` in batches then `_refresh`. Index created if absent: strings as `keyword` (exact
    filters), `<field>.text` sub-field as `text` (full-text search), `knn_vector` on
    `vector_column`. Returns the number of documents written; a failed item raises."""
    if mode not in ("index", "create", "upsert"):
        raise ValueError(f"OpenSearch write mode refused: {mode!r}")
    if mode == "upsert" and id_column is None:
        raise ValueError("OpenSearch 'upsert' write: id_column required")
    for column in (id_column, vector_column):
        if column is not None:
            _name(column, _DATASTORE_NAME, "OpenSearch column")
    _require_columns(df, [id_column, vector_column], "OpenSearch write")
    session = _session(conn, basic=True)
    path = _opensearch_index(index)
    found = _call(session, conn, "HEAD", path, "index OpenSearch", expected=(200, 404))
    if found.status_code == 404:
        mappings = {
            "dynamic_templates": [
                {
                    "strings": {
                        "match_mapping_type": "string",
                        "mapping": {
                            "type": "keyword",
                            # Beyond that, the term exceeds the Lucene limit (32,766 bytes)
                            # and the WHOLE document is refused: the string is then only indexed
                            # in `.text` (8,191 characters × 4 UTF-8 bytes at most).
                            "ignore_above": 8191,
                            "fields": {"text": {"type": "text"}},
                        },
                    }
                }
            ]
        }
        spec = {"mappings": mappings}
        if vector_column is not None:
            spec["settings"] = {"index": {"knn": True}}
            mappings["properties"] = {
                vector_column: {"type": "knn_vector", "dimension": int(dimension)}
            }
        _call(session, conn, "PUT", path, "OpenSearch index creation", json=spec)

    def lines():
        for row, record in _rows_of(df):
            document = dict(
                record
            )  # `id_column` also stays in `_source` (filterable)
            if vector_column is not None:
                document[vector_column] = _vector(
                    record[vector_column], dimension, vector_column, row
                )
            meta = {"_index": index}
            if id_column is not None:
                if record[id_column] is None:
                    raise ValueError(f"row {row}: column '{id_column}' — null id")
                meta["_id"] = str(record[id_column])
            if mode == "upsert":
                yield {"update": meta}, {"doc": document, "doc_as_upsert": True}
            else:
                yield {mode: meta}, document

    count = 0
    for batch in _batches(lines(), max(1, int(batch_size))):
        payload = "".join(
            json.dumps(action, ensure_ascii=False) + "\n"
            + json.dumps(source, ensure_ascii=False) + "\n"
            for action, source in batch
        )  # fmt: skip
        result = _call(
            session, conn, "POST", "/_bulk", "OpenSearch write",
            data=payload.encode("utf-8"),
            headers={"Content-Type": "application/x-ndjson"},
        ).json()  # fmt: skip
        if result.get("errors"):
            failed = [
                item
                for entry in result.get("items") or []
                for item in entry.values()
                if item.get("error")
            ]
            first = (failed[0].get("error") or {}) if failed else {}
            raise DatastoreError(
                f"OpenSearch write (connection {conn['name']}): {len(failed)} document(s) "
                f"refused, including {first.get('type')}: {str(first.get('reason'))[:300]}"
            )
        count += len(batch)
    _call(session, conn, "POST", path + "/_refresh", "OpenSearch refresh")
    return count


# ── Neo4j (Query API HTTP, `POST /db/{base}/query/v2`) ────────────────────────


def _cypher(name, what):
    """Cypher identifier: allow list, THEN between backticks (backtick doubled)."""
    return "`" + _name(name, _DATASTORE_NAME, what).replace("`", "``") + "`"


def _neo4j(session, conn, database, statement, parameters=None):
    _name(database, _NEO4J_DATABASE, "base Neo4j")
    document = _call(
        session, conn, "POST", f"/db/{quote(database, safe='')}/query/v2", "Neo4j query",
        expected=(200, 202), json={"statement": statement, "parameters": parameters or {}},
    ).json()  # fmt: skip
    if document.get("errors"):
        error = document["errors"][0]
        raise DatastoreError(
            f"Neo4j query (connection {conn['name']}): {error.get('code')} "
            f"{str(error.get('message'))[:500]}"
        )
    data = document.get("data") or {}
    fields = data.get("fields") or []
    return [dict(zip(fields, values)) for values in data.get("values") or []]


def _neo4j_session(conn):
    return _session(conn, {"Content-Type": "application/json"}, basic=True)


def neo4j_read(conn, database="neo4j", mode="nodes", label=None, relationship=None,
               from_label=None, from_key=None, to_label=None, to_key=None, properties=None,
               limit=None, page=10_000):  # fmt: skip
    """`nodes`: the properties of the `label` nodes (`properties`, otherwise all of them);
    `relationships`: `source` (= `from_key` of the start node), `target` (= `to_key` of the end
    node), then the properties of the relationship. Paginated (`ORDER BY elementId`, `SKIP`/`LIMIT`)."""
    session = _neo4j_session(conn)
    if mode == "nodes":
        match = f"MATCH (n:{_cypher(label, 'label Neo4j')})"
        entity, head = "n", ""
        columns = list(properties or [])
    elif mode == "relationships":
        match = (
            f"MATCH (a:{_cypher(from_label, 'label Neo4j')})"
            f"-[r:{_cypher(relationship, 'Neo4j relationship type')}]->"
            f"(b:{_cypher(to_label, 'label Neo4j')})"
        )
        entity = "r"
        head = (
            f"a.{_cypher(from_key, 'Neo4j property')} AS source, "
            f"b.{_cypher(to_key, 'Neo4j property')} AS target, "
        )
        columns = ["source", "target", *(properties or [])]
    else:
        raise ValueError(f"Neo4j mode refused: {mode!r}")
    if properties:
        projection = head + ", ".join(
            f"{entity}.{_cypher(p, 'Neo4j property')} AS {_cypher(p, 'Neo4j property')}"
            for p in properties
        )
    else:
        projection = head + f"properties({entity}) AS _properties"
    statement = f"{match} RETURN {projection} ORDER BY elementId({entity}) SKIP $skip LIMIT $limit"
    rows = []
    while limit is None or len(rows) < limit:
        size = page if limit is None else min(page, limit - len(rows))
        batch = _neo4j(
            session, conn, database, statement, {"skip": len(rows), "limit": size}
        )
        for record in batch:
            flat = dict(record.pop("_properties", None) or {})
            if mode == "relationships":
                flat = {k: v for k, v in flat.items() if k not in ("source", "target")}
            rows.append({**record, **flat})
        if len(batch) < size:
            break
    return _frame(rows, columns)


def _neo4j_property(value):
    """Neo4j stores neither maps nor heterogeneous lists: a map becomes its JSON text."""
    if isinstance(value, dict):
        return json.dumps(value, ensure_ascii=False)
    if isinstance(value, list) and any(
        isinstance(item, (dict, list)) for item in value
    ):
        return json.dumps(value, ensure_ascii=False)
    return value


def neo4j_write(conn, df, database="neo4j", mode="nodes", label=None, relationship=None,
                from_label=None, from_key=None, to_label=None, to_key=None, properties=None,
                key=None, source_column=None, target_column=None, batch_size=1000,
                create_constraint=False):  # fmt: skip
    """`MERGE`, parameterized, in batches (`UNWIND $rows`): nodes by `key`, or relationships between two
    existing nodes (`MATCH` by `from_key`/`to_key`). Returns the number of merged elements; a
    relationship with a missing end is not created (warning)."""
    session = _neo4j_session(conn)
    if mode == "nodes":
        keys = [key]
        statement = (
            f"UNWIND $rows AS r MERGE (n:{_cypher(label, 'Neo4j label')} "
            f"{{{_cypher(key, 'Neo4j key')}: r.key}}) SET n += r.props RETURN count(n) AS merged"
        )
        constraints = [(label, key)]
    elif mode == "relationships":
        source_column = source_column or "source"
        target_column = target_column or "target"
        keys = [source_column, target_column]
        statement = (
            f"UNWIND $rows AS r "
            f"MATCH (a:{_cypher(from_label, 'Neo4j label')} "
            f"{{{_cypher(from_key, 'Neo4j property')}: r.source}}) "
            f"MATCH (b:{_cypher(to_label, 'Neo4j label')} "
            f"{{{_cypher(to_key, 'Neo4j property')}: r.target}}) "
            f"MERGE (a)-[e:{_cypher(relationship, 'Neo4j relationship type')}]->(b) "
            "SET e += r.props RETURN count(e) AS merged"
        )
        constraints = [(from_label, from_key), (to_label, to_key)]
    else:
        raise ValueError(f"Neo4j mode refused: {mode!r}")
    for column in keys:
        _name(column, _DATASTORE_NAME, "Neo4j column")
    _require_columns(df, keys + list(properties or []), "Neo4j write")
    if create_constraint:
        for node_label, node_key in constraints:
            name = _cypher(f"graal_{node_label}_{node_key}"[:120], "Neo4j constraint")
            _neo4j(
                session, conn, database,
                f"CREATE CONSTRAINT {name} IF NOT EXISTS FOR (n:{_cypher(node_label, 'label')}) "
                f"REQUIRE n.{_cypher(node_key, 'property')} IS UNIQUE",
            )  # fmt: skip
    keep = (
        [c for c in df.columns if c not in keys] if properties is None else properties
    )
    for column in keep:
        _name(str(column), _DATASTORE_NAME, "Neo4j property")

    def rows():
        for row, record in _rows_of(df):
            for column in keys:
                if record[column] is None:
                    raise ValueError(
                        f"row {row}: column '{column}' — null key (MERGE impossible)"
                    )
            props = {
                c: _neo4j_property(record[c]) for c in keep if record[c] is not None
            }
            if mode == "nodes":
                yield {"key": record[key], "props": props}
            else:
                yield {
                    "source": record[source_column],
                    "target": record[target_column],
                    "props": props,
                }

    count = 0
    for batch in _batches(rows(), max(1, int(batch_size))):
        result = _neo4j(session, conn, database, statement, {"rows": batch})
        merged = int(result[0]["merged"]) if result else 0
        if merged < len(batch):
            _warn(
                f"neo4j: {len(batch) - merged} relationship(s) with no endpoint found, ignored"
            )
        count += merged
    return count


__all__ = [
    "DatastoreError",
    "HostKeyMismatchError",
    "PgOutputDecoder",
    "QualityCheckError",
    "cdc_frame",
    "cdc_read",
    "conform",
    "connection",
    "expect",
    "http_read",
    "iceberg_read",
    "iceberg_write",
    "json_safe",
    "lineage_event",
    "milvus_expr",
    "milvus_read",
    "milvus_write",
    "neo4j_read",
    "neo4j_write",
    "observe",
    "opensearch_query",
    "opensearch_read",
    "opensearch_write",
    "preview",
    "qdrant_filter",
    "qdrant_read",
    "qdrant_write",
    "quality_report",
    "read_sas",
    "sftp_connect",
    "sftp_storage",
    "spark_from_pandas",
    "spark_to_pandas",
    "sql_connect_args",
    "ssh_fingerprint",
    "start",
    "to_vector",
]
