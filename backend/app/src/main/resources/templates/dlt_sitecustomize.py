# Capture of the dlt traces of a graal run (ADR 0110). Written by dlt.run.sh.ftl under the name
# `sitecustomize.py` in a platform folder placed AT THE HEAD of PYTHONPATH: Python imports it at interpreter
# start-up, before the customer's code, which is not modified. A sitecustomize.py of the customer's
# repository, further down PYTHONPATH, is therefore not read (deviation documented in the ADR).
#
# The hook is the one dlt itself offers to its tracking modules: `dlt.pipeline.trace.TRACKING_MODULES`
# (on_start_trace, on_start_trace_step, on_end_trace_step, on_end_trace), called for EVERY `pipeline.run()`,
# `extract()`, `normalize()`, `load()`, and each call of which is protected by dlt (`suppress_and_warn`): an
# error here never makes the pipeline fail. dlt is not imported in advance (one second of import): a
# `sys.meta_path` finder waits for the customer's code to import the `dlt.pipeline` package — which is what
# REPLACES the list (`trace.TRACKING_MODULES = [track, platform]`, dlt 1.29) — then adds the tracking to it,
# once the package has executed.
#
# Each step end writes ONE JSON line into $GRAAL_DLT_TRACES (append): pipeline, step, times, exception
# (truncated), and what dlt says about it — items per table (extract), rows per table (normalize), load
# packages, failed jobs, written tables and destination (load). The destination is read back from
# `destination_displayable_credentials`, where dlt already masks the password; only scheme, host,
# port, database and path are kept — never the user. The run's log sees none of it: dlt_results.py and
# dlt_openlineage.py read this file after the program.
#
# A program that fails BEFORE any pipeline.run() writes no trace: a `sys.excepthook` hook (chained to the
# previous one, which still prints the Python trace) writes into $GRAAL_DLT_EXCEPTION only the LAST line of
# the uncaught exception ("Type: first line of the message"), never the stack or the variables. dlt_results.py
# redacts and truncates it before turning it into the failed step of the report. A `sys.exit(n)` does not go
# through it (SystemExit).
import os
import sys

_STEPS = ("extract", "normalize", "load", "run")
_MAX_MESSAGE = 1000
_MAX_TABLES = 2000


def _iso(value):
    try:
        return value.isoformat()
    except Exception:
        return None


def _seconds(start, end):
    try:
        return round((end - start).total_seconds(), 3)
    except Exception:
        return None


def _text(value):
    if value is None:
        return None
    text = str(value)
    return text if len(text) <= _MAX_MESSAGE else text[:_MAX_MESSAGE - 3] + "..."


def _destination(info):
    """Scheme, host, port, database, path of the destination; neither user nor password."""
    from urllib.parse import urlsplit
    raw = getattr(info, "destination_displayable_credentials", None)
    out = {"name": getattr(info, "destination_name", None),
           "type": getattr(info, "destination_type", None),
           "dataset": getattr(info, "dataset_name", None)}
    if not raw:
        return out
    try:
        parts = urlsplit(str(raw))
        out["scheme"] = parts.scheme or None
        out["host"] = parts.hostname
        out["port"] = parts.port
        path = parts.path or ""
        if parts.scheme in ("duckdb", "motherduck", "sqlite", "file") or parts.hostname is None:
            # duckdb:////tmp/x.duckdb: urlsplit returns "//tmp/x.duckdb"
            out["path"] = "/" + path.lstrip("/") if path.startswith("/") else path
        else:
            out["database"] = path.lstrip("/").split("/")[0] or None
            if parts.scheme in ("s3", "gs", "gcs", "az", "abfss"):
                out["bucket"] = parts.hostname
                out["path"] = path
    except Exception:
        pass
    return out


def _counts(rows, key):
    counts = {}
    for row in rows or []:
        name = row.get(key)
        if name is None:
            continue
        counts[name] = counts.get(name, 0) + int(row.get("items_count") or 0)
        if len(counts) >= _MAX_TABLES:
            break
    return counts


def _columns(columns):
    return [{"name": c.get("name"), "type": c.get("data_type")} for c in (columns or {}).values() if c.get("name")]


def _schema_of(pipeline, name):
    """The pipeline's dlt schema `name` (the package's), otherwise its default schema; None if none."""
    try:
        if name:
            return pipeline.schemas[name]
    except Exception:
        pass
    try:
        return pipeline.default_schema
    except Exception:
        return None


def _packages(info, pipeline=None):
    """Load packages and, per written table, its columns.

    The columns are the FULL schema of the table (`Schema.get_table_columns`), not just the evolution of the
    package: `schema_update` only carries what the load changed, hence nothing from the second run of a
    stable table, and a single column when a column is added (measured in prod on 2026-11-08: 1 dlt
    event out of 102 carried a `schema` facet, that of an added column). The evolution remains the fallback
     when the
    schema cannot be read.
    """
    packages = []
    tables = {}
    for p in getattr(info, "load_packages", None) or []:
        completed, failed = set(), []
        jobs = getattr(p, "jobs", None) or {}
        for state, items in jobs.items():
            for job in items or []:
                table = getattr(getattr(job, "job_file_info", None), "table_name", None)
                if state == "completed_jobs" and table:
                    completed.add(table)
                elif state == "failed_jobs":
                    failed.append({"table": table, "message": _text(getattr(job, "failed_message", None))})
        packages.append({"load_id": getattr(p, "load_id", None), "state": getattr(p, "state", None),
                         "completed_tables": sorted(completed), "completed_jobs": len(jobs.get("completed_jobs") or []),
                         "failed_jobs": failed[:100], "failed_count": len(failed)})
        schema = _schema_of(pipeline, getattr(p, "schema_name", None)) if pipeline is not None else None
        if schema is not None:
            for name in sorted(completed):
                if name in tables or len(tables) >= _MAX_TABLES:
                    continue
                try:
                    columns = _columns(schema.get_table_columns(name))
                except Exception:
                    columns = []
                if columns:
                    tables[name] = columns
        for update in (getattr(p, "schema_update", None) or {}).values():
            name = update.get("name")
            if name and name not in tables and len(tables) < _MAX_TABLES:
                tables[name] = _columns(update.get("columns"))
    return packages, tables


class _GraalTracking:
    """A tracking module in dlt's sense (SupportsTracking): one line per step end."""

    def __init__(self, path):
        self.path = path

    def on_start_trace(self, trace, step, pipeline):
        pass

    def on_start_trace_step(self, trace, step, pipeline):
        pass

    def on_end_trace(self, trace, pipeline, send_state):
        pass

    def on_end_trace_step(self, trace, step, pipeline, step_info, send_state):
        import json
        if step.step not in _STEPS:
            return
        record = {"trace_id": getattr(trace, "transaction_id", None),
                  "pipeline": getattr(pipeline, "pipeline_name", None),
                  "step": step.step,
                  "started_at": _iso(step.started_at),
                  "finished_at": _iso(step.finished_at),
                  "duration_seconds": _seconds(step.started_at, step.finished_at),
                  "exception": _text(step.step_exception)}
        try:
            import dlt
            record["dlt_version"] = dlt.__version__
        except Exception:
            pass
        info = step_info
        try:
            if step.step == "extract" and info is not None:
                record["tables"] = _counts(info.asdict().get("table_metrics"), "table_name")
            elif step.step == "normalize" and info is not None:
                record["tables"] = {k: int(v) for k, v in list((info.row_counts or {}).items())[:_MAX_TABLES]}
            elif step.step in ("load", "run") and info is not None and hasattr(info, "load_packages"):
                record["destination"] = _destination(info)
                if step.step == "load":
                    record["load_packages"], record["schemas"] = _packages(info, pipeline)
        except Exception as e:  # the detail is missing, the line remains
            record["capture_error"] = _text(type(e).__name__ + ": " + str(e))
        with open(self.path, "a", encoding="utf-8") as f:
            f.write(json.dumps(record, separators=(",", ":"), default=str) + "\n")


def _attach():
    module = sys.modules.get("dlt.pipeline.trace")
    modules = getattr(module, "TRACKING_MODULES", None)
    if modules is None or any(isinstance(m, _GraalTracking) for m in modules):
        return
    modules.append(_GraalTracking(os.environ["GRAAL_DLT_TRACES"]))


class _TraceFinder:
    """Waits for the import of the `dlt.pipeline` package to add the tracking, without importing dlt in advance."""

    def find_spec(self, name, path=None, target=None):
        if name != "dlt.pipeline":
            return None
        for finder in sys.meta_path:
            if finder is self or not hasattr(finder, "find_spec"):
                continue
            spec = finder.find_spec(name, path, target)
            if spec is None or spec.loader is None or not hasattr(spec.loader, "exec_module"):
                continue
            original = spec.loader.exec_module

            def exec_module(module, _original=original):
                _original(module)
                try:
                    _attach()
                except Exception:
                    pass

            spec.loader.exec_module = exec_module
            return spec
        return None


_MAX_EXCEPTION_LINE = 2000


def _exception_line(kind, value):
    name = getattr(kind, "__qualname__", None) or getattr(kind, "__name__", None) or "Exception"
    module = getattr(kind, "__module__", None)
    if module and module not in ("builtins", "__main__"):
        name = module + "." + name
    lines = [line.strip() for line in str(value).splitlines() if line.strip()]
    line = name + ": " + lines[0] if lines else name
    return line[:_MAX_EXCEPTION_LINE]


def _install_excepthook(path):
    previous = sys.excepthook

    def hook(kind, value, tb):
        try:
            import json
            with open(path, "w", encoding="utf-8") as f:
                json.dump({"line": _exception_line(kind, value)}, f)
        except Exception:
            pass
        previous(kind, value, tb)

    sys.excepthook = hook


if os.environ.get("GRAAL_DLT_EXCEPTION"):
    _install_excepthook(os.environ["GRAAL_DLT_EXCEPTION"])

if os.environ.get("GRAAL_DLT_TRACES"):
    if "dlt.pipeline" in sys.modules:
        _attach()
    else:
        sys.meta_path.insert(0, _TraceFinder())
