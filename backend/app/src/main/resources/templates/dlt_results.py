# Résultats et rapport d'un run dlt (ADR 0110), lancés par dlt.run.sh.ftl APRÈS le programme du client, quel que
# soit son code de sortie. Lit les traces écrites par le sitecustomize de la plateforme ($GRAAL_DLT_TRACES, une
# ligne par fin d'étape de chaque pipeline.run()) et imprime :
#   - GRAAL_RUN_RESULTS {json} : lignes chargées par table, total, paquets de chargement, tâches en échec, statut
#     (RunResults, ≤ 60 000 caractères, la dernière ligne l'emporte) ;
#   - GRAAL_RUN_METRICS {json} : les mesures du run (ADR 0111, RunMeasures) — dlt.rows_loaded (total), lignes par
#     table, tables, paquets, tâches en échec, pipeline.run(), durée par phase ; ≤ 200 points, ≤ 64 Kio ;
#   - GRAAL_RUN_REPORT {json} : le rapport de la plateforme (RunReport) — `producer: dlt`, une invocation par
#     pipeline.run(), une étape par table et par phase extract / normalize / load (≤ 900 000 caractères). Un
#     programme qui échoue AVANT tout pipeline.run() (exception de la source au démarrage, sys.exit) a quand même
#     son rapport : une étape `program` en échec, avec la dernière ligne de l'exception (relevée par le crochet
#     sys.excepthook du sitecustomize dans $GRAAL_DLT_EXCEPTION), caviardée puis tronquée.
# Caviardage (scrub) de tout message qui sort : valeurs des secrets du job (unseal.properties), des jetons montés et
# de toute variable au nom de secret, identifiants d'une URL (user:pass@), paramètres de requête au nom de secret,
# en-têtes Bearer/Basic.
# Stdlib seulement, lancé par `python3 -I` : ni PYTHONPATH du client, ni sitecustomize. Un échec ici n'imprime qu'une
# ligne et sort en 0 : le code du run reste celui du programme.
import json
import os
import re
import sys
from datetime import datetime, timezone
from urllib.parse import quote

RESULTS_LIMIT = 60000
REPORT_LIMIT = 900000
MAX_LINES = 20000
MAX_FAILED = 50
PHASES = ("extract", "normalize", "load")
MAX_ERROR = 300
# Bornes de RunMeasures (ADR 0111) : un point hors borne serait écarté par la plateforme, on ne l'émet pas.
METRICS_MAX_POINTS = 200
METRICS_MAX_BYTES = 64 * 1024 - 1024  # marge pour le marqueur et la fin de ligne
METRICS_MAX_DIMENSIONS = 4
METRICS_MAX_DIMENSION_VALUE = 64
METRIC_NAME = re.compile(r"^[a-z][a-z0-9_.]{0,63}$")
OTHER_TABLES = "(autres)"
SECRET_NAME = re.compile(r"PASSWORD|PASSWD|SECRET|TOKEN|CREDENTIAL|AUTH_HEADER|ACCESS_KEY|PRIVATE_KEY|API_KEY|APIKEY"
                         r"|_KEY$|^KEY$|_DSN$|^DSN$", re.I)
SECRETS_FILE = "/workspace/secrets/unseal.properties"
TOKENS_DIR = "/var/run/graal-connection-tokens"
URL_USERINFO = re.compile(r"([A-Za-z][A-Za-z0-9+.-]*://)[^/@\s]+@")
QUERY_SECRET = re.compile(r"([?&;][^=&;\s#]*(?:token|key|secret|password|passwd|signature|sig|auth|code|credential)"
                          r"[^=&;\s#]*=)[^&;\s#]+", re.I)
AUTH_SCHEME = re.compile(r"\b(Bearer|Basic|Token)\s+[A-Za-z0-9._~+/=-]{6,}", re.I)
# Le statut d'une étape traduit en issue de la plateforme (RunReport.OUTCOMES).
OUTCOMES = {"completed": "success", "loaded": "success", "failed": "failure", "partial": "warning",
            "skipped": "skipped"}


def internal(table):
    """Les tables de dlt lui-même (_dlt_loads, _dlt_pipeline_state, _dlt_version) : ni comptées ni montrées."""
    return str(table).startswith("_dlt_")


def secret_values():
    """Les valeurs à ne jamais imprimer : secrets du job, jetons montés, variables au nom de secret (≥ 4 caractères)."""
    names = set()
    try:
        with open(SECRETS_FILE, encoding="utf-8") as f:
            for line in f:
                if "=" in line:
                    names.add(line.split("=", 1)[0].strip())
    except OSError:
        pass
    try:
        names.update(os.listdir(TOKENS_DIR))
    except OSError:
        pass
    values = set()
    for name, value in os.environ.items():
        if name in names or SECRET_NAME.search(name):
            values.add(value)
    for name in names:
        try:
            with open(os.path.join(TOKENS_DIR, name), encoding="utf-8") as f:
                values.add(f.readline().strip())
        except OSError:
            pass
    out = set()
    for v in values:
        v = (v or "").strip()
        if len(v) >= 4:
            out.add(v)
            out.add(quote(v, safe=""))
    return sorted(out, key=len, reverse=True)


def scrub(text, secrets, limit=None):
    """Un message sans secret, puis tronqué ; `None` reste `None`."""
    if text is None:
        return None
    text = str(text)
    for value in secrets:
        text = text.replace(value, "***")
    text = URL_USERINFO.sub(r"\1***@", text)
    text = QUERY_SECRET.sub(r"\1***", text)
    text = AUTH_SCHEME.sub(r"\1 ***", text)
    # un message déjà tronqué en amont (sitecustomize) peut finir sur le DÉBUT d'un secret
    for value in secrets:
        for n in range(min(len(value) - 1, len(text)), 3, -1):
            if text.endswith(value[:n]):
                text = text[:-n] + "***"
                break
    if limit is not None and len(text) > limit:
        text = text[:limit - 3] + "..."
    return text


def last_exception(path):
    """La dernière ligne d'exception du programme (« Type: message »), relevée par le crochet du sitecustomize."""
    if not path:
        return None
    try:
        with open(path, encoding="utf-8") as f:
            record = json.load(f)
    except (OSError, ValueError):
        return None
    line = record.get("line") if isinstance(record, dict) else None
    return line if isinstance(line, str) and line.strip() else None


def elapsed_since(started):
    try:
        start = datetime.strptime(started, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
        return max(0.0, round((datetime.now(timezone.utc) - start).total_seconds(), 3))
    except (TypeError, ValueError):
        return None


def read_traces(path, pipeline_name):
    records = []
    try:
        with open(path, encoding="utf-8") as f:
            for i, line in enumerate(f):
                if i >= MAX_LINES:
                    break
                try:
                    record = json.loads(line)
                except ValueError:
                    continue
                if pipeline_name and record.get("pipeline") != pipeline_name:
                    continue
                records.append(record)
    except OSError:
        pass
    return records


def runs(records):
    """Les traces groupées par pipeline.run() (trace_id), dans l'ordre d'apparition."""
    ordered = {}
    for r in records:
        ordered.setdefault(r.get("trace_id") or "?", []).append(r)
    out = []
    for trace_id, steps in ordered.items():
        by_step = {}
        for s in steps:
            by_step[s.get("step")] = s  # une étape rejouée (retry) : la dernière l'emporte
        out.append({"trace_id": trace_id, "pipeline": steps[0].get("pipeline"), "steps": by_step})
    return out


def commit():
    try:
        with open("/workspace/.graal-git-commit", encoding="utf-8") as f:
            value = f.read().strip()
        return value if len(value) <= 64 else None
    except OSError:
        return None


def summarize(all_runs, exit_code, secrets=(), error=None):
    tables, packages, failed, destinations = {}, [], [], []
    failed_count = 0
    for run in all_runs:
        steps = run["steps"]
        normalized = (steps.get("normalize") or {}).get("tables") or {}
        load = steps.get("load") or {}
        loaded_tables = set()
        for p in load.get("load_packages") or []:
            loaded_tables.update(p.get("completed_tables") or [])
            failed_count += int(p.get("failed_count") or 0)
            packages.append({"pipeline": run["pipeline"], "load_id": p.get("load_id"), "state": p.get("state"),
                             "completed_jobs": p.get("completed_jobs"), "failed_jobs": p.get("failed_count")})
            for job in p.get("failed_jobs") or []:
                if len(failed) < MAX_FAILED:
                    failed.append({"pipeline": run["pipeline"], "load_id": p.get("load_id"),
                                   "table": job.get("table"), "message": scrub(job.get("message"), secrets)})
        for table, rows in normalized.items():
            if internal(table) or table not in loaded_tables:
                continue
            key = table if len({r["pipeline"] for r in all_runs}) == 1 else run["pipeline"] + "." + table
            tables[key] = tables.get(key, 0) + int(rows or 0)
        dest = load.get("destination") or (steps.get("run") or {}).get("destination")
        if dest:
            entry = {"pipeline": run["pipeline"], "destination": dest.get("name"), "dataset": dest.get("dataset")}
            if entry not in destinations:
                destinations.append(entry)
    errors = [s.get("exception") for run in all_runs for s in run["steps"].values() if s.get("exception")]
    if exit_code != 0 or errors:
        status = "failure"
    elif failed_count:
        status = "warning"
    elif not all_runs:
        status = "no_pipeline"
    else:
        status = "success"
    payload = {"type": "dlt", "status": status, "exit_code": exit_code,
               "pipelines": sorted({r["pipeline"] for r in all_runs if r["pipeline"]}),
               "runs": len(all_runs), "rows_loaded": sum(tables.values()), "tables": tables,
               "load_packages": packages, "failed_jobs": failed, "failed_jobs_count": failed_count,
               "destinations": destinations}
    if error and status == "failure":
        payload["error"] = error
    if commit():
        payload["commit"] = commit()
    return payload


def metric_point(name, value, unit, dimensions=None):
    """Un point aux bornes de RunMeasures : nom valide, valeur finie, ≤ 4 dimensions de 64 caractères (au-delà :
    les premières clés dans l'ordre trié, une valeur coupée à 64)."""
    if not METRIC_NAME.match(name) or value is None:
        return None
    try:
        value = float(value)
    except (TypeError, ValueError):
        return None
    if value != value or value in (float("inf"), float("-inf")):
        return None
    point = {"name": name, "value": int(value) if value.is_integer() else round(value, 3), "unit": unit}
    dims = {}
    for key in sorted(dimensions or {}):
        text = str(dimensions[key])[:METRICS_MAX_DIMENSION_VALUE]
        if text and len(dims) < METRICS_MAX_DIMENSIONS:
            dims[key] = text
    if dims:
        point["dimensions"] = dims
    return point


def metrics(all_runs, payload):
    """Les points du run (ADR 0111). Le total `dlt.rows_loaded` est un nom à lui, SANS dimension : la série d'un job
    SOMME les dimensions d'une unité additive, un même nom porteur du total et des tables compterait deux fois. Les
    tables (`dlt.table.rows_loaded`, dimension `table`, et `pipeline` s'il y en a plusieurs) tiennent dans le reste des
    200 points : les plus grosses d'abord, le reste sommé sous `table=(autres)` — la somme des tables reste le total."""
    if not all_runs:
        return []
    points = [metric_point("dlt.rows_loaded", payload["rows_loaded"], "rows"),
              metric_point("dlt.tables", len(payload["tables"]), "count"),
              metric_point("dlt.load_packages", len(payload["load_packages"]), "count"),
              metric_point("dlt.failed_jobs", payload["failed_jobs_count"], "count"),
              metric_point("dlt.pipeline_runs", payload["runs"], "count")]
    phases = {}
    for run in all_runs:
        for phase in PHASES:
            seconds = (run["steps"].get(phase) or {}).get("duration_seconds")
            if isinstance(seconds, (int, float)):
                phases[phase] = phases.get(phase, 0.0) + seconds
    for phase in PHASES:
        if phase in phases:
            points.append(metric_point("dlt.phase_seconds", round(phases[phase], 3), "seconds", {"phase": phase}))
    points = [p for p in points if p]
    several = len({r["pipeline"] for r in all_runs}) > 1
    rows = {}
    for run in all_runs:
        steps = run["steps"]
        loaded = set()
        for p in (steps.get("load") or {}).get("load_packages") or []:
            loaded.update(p.get("completed_tables") or [])
        for table, n in ((steps.get("normalize") or {}).get("tables") or {}).items():
            if internal(table) or table not in loaded:
                continue
            key = (run["pipeline"] if several else None, str(table)[:METRICS_MAX_DIMENSION_VALUE])
            rows[key] = rows.get(key, 0) + int(n or 0)
    ordered = sorted(rows.items(), key=lambda kv: (-kv[1], kv[0][1], kv[0][0] or ""))
    room = METRICS_MAX_POINTS - len(points)
    if len(ordered) > room:
        kept, rest = ordered[:room - 1], ordered[room - 1:]
        ordered = kept + [((None, OTHER_TABLES), sum(n for _, n in rest))]
    for (pipeline, table), n in ordered:
        dims = {"table": table}
        if pipeline:
            dims["pipeline"] = pipeline
        point = metric_point("dlt.table.rows_loaded", n, "rows", dims)
        if point:
            points.append(point)
    return points


def bounded_metrics(points):
    """La ligne ≤ 64 Kio : au-delà, les tables les plus petites rejoignent `(autres)` (jamais les points fixes)."""
    def render(items):
        return json.dumps({"metrics": items}, separators=(",", ":"), ensure_ascii=False)

    text = render(points)
    while len(text.encode("utf-8")) > METRICS_MAX_BYTES:
        tables = [p for p in points if p["name"] == "dlt.table.rows_loaded"]
        if len(tables) <= 1:
            break
        fixed = [p for p in points if p["name"] != "dlt.table.rows_loaded"]
        keep = tables[: max(1, len(tables) // 2) - 1]
        other = sum(p["value"] for p in tables[len(keep):])
        points = fixed + keep + [metric_point("dlt.table.rows_loaded", other, "rows", {"table": OTHER_TABLES})]
        text = render(points)
    return text


def bounded_results(payload):
    text = json.dumps(payload, separators=(",", ":"))
    while len(text) > RESULTS_LIMIT and (payload["load_packages"] or payload["failed_jobs"] or payload["tables"]):
        for key in ("load_packages", "failed_jobs"):
            payload[key] = payload[key][: len(payload[key]) // 2]
        if len(text) > RESULTS_LIMIT * 2 and payload["tables"]:
            items = sorted(payload["tables"].items(), key=lambda kv: -kv[1])
            payload["tables"] = dict(items[: len(items) // 2])
        payload["truncated"] = True
        text = json.dumps(payload, separators=(",", ":"))
    return text


def phase_steps(run, command):
    """Une étape par table et par phase ; une phase sans table connue (échec avant) : une étape à son nom."""
    out = []
    steps = run["steps"]
    load = steps.get("load") or {}
    completed, failed = set(), {}
    for p in load.get("load_packages") or []:
        completed.update(p.get("completed_tables") or [])
        for job in p.get("failed_jobs") or []:
            entry = failed.setdefault(job.get("table"), {"count": 0, "message": job.get("message")})
            entry["count"] += 1
    normalized = (steps.get("normalize") or {}).get("tables") or {}
    previous = {}
    for phase in PHASES:
        s = steps.get(phase)
        if s is None:
            continue
        error = s.get("exception")
        if phase == "load":
            names = sorted(t for t in set(completed) | set(failed) | set(normalized) if t and not internal(t))
        else:
            names = sorted(t for t in (s.get("tables") or {}) if not internal(t))
        if not names:
            out.append({"id": "%s.%s.%s" % (run["pipeline"], run["trace_id"], phase), "name": phase, "kind": phase,
                        "invocation": command, "status": "failed" if error else "completed",
                        "outcome": "failure" if error else "success",
                        "duration_seconds": s.get("duration_seconds"), "message": error,
                        "depends_on": list(previous.values())[:1]})
            continue
        current = {}
        for table in names:
            step_id = "%s.%s.%s.%s" % (run["pipeline"], run["trace_id"], table, phase)
            step = {"id": step_id, "name": table, "kind": phase, "invocation": command,
                    "duration_seconds": s.get("duration_seconds"), "depends_on": [previous[table]] if table in previous else []}
            if phase == "load":
                if table in failed:
                    status = "partial" if table in completed else "failed"
                    step["failures"] = failed[table]["count"]
                    step["message"] = failed[table]["message"]
                elif table in completed:
                    status = "loaded"
                    if table in normalized:
                        step["rows_affected"] = int(normalized[table])
                else:
                    status = "failed" if error else "skipped"
                    if error:
                        step["message"] = error
            else:
                status = "failed" if error else "completed"
                step["rows_affected"] = int((s.get("tables") or {}).get(table) or 0)
                if error:
                    step["message"] = error
            step["status"] = status
            step["outcome"] = OUTCOMES.get(status, "unknown")
            out.append({k: v for k, v in step.items() if v is not None})
            current[table] = step_id
        previous = current
    return out


def report(all_runs, exit_code=0, secrets=(), error=None, program=None, elapsed=None):
    """Le rapport. Un programme sorti en erreur sans qu'aucune étape de dlt ne le dise (échec AVANT tout pipeline.run(),
    ou après des pipelines réussis) gagne une étape `program` en échec : l'onglet Rapport n'est jamais vide d'un
    échec."""
    invocations, steps = [], []
    for run in all_runs:
        command = "%s run %s" % (run["pipeline"], run["trace_id"])
        whole = run["steps"].get("run")
        if whole is None:  # extract()/normalize()/load() appelés à part : la dernière étape tient lieu de run
            whole = list(run["steps"].values())[-1]
        failed = any(s.get("exception") for s in run["steps"].values())
        invocations.append({"command": command, "exit_code": 1 if failed else 0,
                            "elapsed": whole.get("duration_seconds"), "truncated": False})
        steps.extend(phase_steps(run, command))
    for step in steps:
        if "message" in step:
            step["message"] = scrub(step["message"], secrets)
    if exit_code != 0 and not any(s.get("outcome") == "failure" for s in steps):
        command = program or "python"
        if not all_runs:
            message = error or "le programme est sorti avec le code %d avant tout pipeline.run()" % exit_code
        else:
            message = error or "le programme est sorti avec le code %d après ses pipeline.run()" % exit_code
        invocations.append({"command": command, "exit_code": exit_code, "elapsed": elapsed, "truncated": False})
        step = {"id": "program", "name": command, "kind": "program", "invocation": command, "status": "failed",
                "outcome": "failure", "duration_seconds": elapsed, "message": message,
                "depends_on": [steps[-1]["id"]] if steps else []}
        steps.append({k: v for k, v in step.items() if v is not None})

    def render():
        return json.dumps({"producer": "dlt", "invocations": invocations, "steps": steps}, separators=(",", ":"))

    text = render()
    if len(text) > REPORT_LIMIT:
        for s in steps:
            s.pop("message", None)
        text = render()
    while len(text) > REPORT_LIMIT and steps:
        steps = steps[: len(steps) // 2]
        for i in invocations:
            i["truncated"] = True
        text = render()
    return text


def main(argv):
    exit_code = int(argv[0]) if argv else 0
    path = os.environ.get("GRAAL_DLT_TRACES") or "/tmp/graal-dlt/graal/traces.jsonl"
    all_runs = runs(read_traces(path, os.environ.get("GRAAL_DLT_PIPELINE_NAME") or None))
    secrets = secret_values()
    error = scrub(last_exception(os.environ.get("GRAAL_DLT_EXCEPTION")), secrets, MAX_ERROR) if exit_code != 0 else None
    payload = summarize(all_runs, exit_code, secrets, error)
    print("dlt : %d pipeline.run(), %d ligne(s) chargée(s), statut %s" % (
        payload["runs"], payload["rows_loaded"], payload["status"]), flush=True)
    print("GRAAL_RUN_RESULTS " + bounded_results(payload), flush=True)
    try:
        points = metrics(all_runs, payload)
        if points:
            print("GRAAL_RUN_METRICS " + bounded_metrics(points), flush=True)
    except Exception as e:  # les mesures manquent, le rapport reste
        print("dlt : mesures non émises (%s)" % type(e).__name__, flush=True)
    if all_runs or exit_code != 0:
        program = (os.environ.get("GRAAL_DLT_PROGRAM") or "").strip()[:200] or None
        print("GRAAL_RUN_REPORT " + report(all_runs, exit_code, secrets, error, program,
                                          elapsed_since(os.environ.get("GRAAL_DLT_STARTED"))), flush=True)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except Exception as e:  # jamais un échec du run
        print("dlt : résultats non émis (%s)" % type(e).__name__, flush=True)  # le message pourrait porter un secret
    sys.exit(0)
