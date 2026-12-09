# Capture des traces dlt d'un run graal (ADR 0110). Écrit par dlt.run.sh.ftl sous le nom `sitecustomize.py`
# dans un dossier de la plateforme placé EN TÊTE du PYTHONPATH : Python l'importe au démarrage de l'interpréteur,
# avant le code du client, qui n'est pas modifié. Un sitecustomize.py du dépôt du client, plus loin dans le
# PYTHONPATH, n'est donc pas lu (écart documenté dans l'ADR).
#
# Le crochet est celui que dlt offre lui-même à ses modules de suivi : `dlt.pipeline.trace.TRACKING_MODULES`
# (on_start_trace, on_start_trace_step, on_end_trace_step, on_end_trace), appelé pour CHAQUE `pipeline.run()`,
# `extract()`, `normalize()`, `load()`, et dont chaque appel est protégé par dlt (`suppress_and_warn`) : une erreur
# ici ne fait jamais échouer le pipeline. dlt n'est pas importé d'avance (une seconde d'import) : un chercheur de
# `sys.meta_path` attend que le code du client importe le paquet `dlt.pipeline` — c'est lui qui REMPLACE la liste
# (`trace.TRACKING_MODULES = [track, platform]`, dlt 1.29) — puis y ajoute le suivi, une fois le paquet exécuté.
#
# Chaque fin d'étape écrit UNE ligne JSON dans $GRAAL_DLT_TRACES (append) : pipeline, étape, horaires, exception
# (tronquée), et ce que dlt en dit — éléments par table (extract), lignes par table (normalize), paquets de
# chargement, tâches en échec, tables écrites et destination (load). La destination est relue de
# `destination_displayable_credentials`, où dlt masque déjà le mot de passe ; on n'en garde que schéma, hôte,
# port, base et chemin — jamais l'utilisateur. Le journal du run n'en voit rien : dlt_results.py et
# dlt_openlineage.py lisent ce fichier après le programme.
#
# Un programme qui échoue AVANT tout pipeline.run() n'écrit aucune trace : un crochet `sys.excepthook` (chaîné à
# celui d'avant, qui imprime toujours la trace Python) écrit dans $GRAAL_DLT_EXCEPTION la seule DERNIÈRE ligne de
# l'exception non rattrapée (« Type: première ligne du message »), jamais la pile ni les variables. dlt_results.py la
# caviarde et la tronque avant d'en faire l'étape en échec du rapport. Un `sys.exit(n)` n'y passe pas (SystemExit).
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
    """Schéma, hôte, port, base, chemin de la destination ; ni utilisateur ni mot de passe."""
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
            # duckdb:////tmp/x.duckdb : urlsplit rend « //tmp/x.duckdb »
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
    """Le schéma dlt `name` du pipeline (celui du paquet), sinon son schéma par défaut ; None si aucun."""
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
    """Paquets de chargement et, par table écrite, ses colonnes.

    Les colonnes sont le schéma COMPLET de la table (`Schema.get_table_columns`), pas la seule évolution du
    paquet : `schema_update` ne porte que ce que le chargement a changé, donc rien dès le deuxième run d'une
    table stable, et une seule colonne quand une colonne s'ajoute (mesuré en prod le 2026-11-08 : 1 événement
    dlt sur 102 portait une facette `schema`, celui d'une colonne ajoutée). L'évolution reste le repli quand le
    schéma n'est pas lisible.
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
    """Un module de suivi au sens de dlt (SupportsTracking) : une ligne par fin d'étape."""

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
        except Exception as e:  # le détail manque, la ligne reste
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
    """Attend l'import du paquet `dlt.pipeline` pour ajouter le suivi, sans importer dlt d'avance."""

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
