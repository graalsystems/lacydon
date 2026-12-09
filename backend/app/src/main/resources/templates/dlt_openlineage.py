# Lignage OpenLineage d'un run dlt (ADR 0110), lancé par dlt.run.sh.ftl APRÈS le programme du client. Même canal
# que dbt et le low-code (ADR 0072) : des lignes `GRAAL_OPENLINEAGE {RunEvent}` du journal, relues par
# RunEventWatcher à la fin du Job ; ni jeton, ni réseau, ni paquet (stdlib, `python3 -I`).
#
# Il lit les traces du sitecustomize de la plateforme ($GRAAL_DLT_TRACES) et émet, encadrés par START puis
# COMPLETE|FAIL du run graal (job = GRAAL_JOB, run = GRAAL_RUN), UN événement terminal par pipeline.run() :
#   - SORTIES : chaque table chargée (hors tables internes `_dlt_*`), nommée COMME LES SOURCES DE dbt
#     (openlineage-dbt 1.55) pour que dlt rejoigne dbt sur la même base : `postgres://<hôte>:<port>` et
#     `<base>.<dataset>.<table>` (le dataset de dlt est le schéma PostgreSQL) ; duckdb : `duckdb://<fichier>`,
#     `<nom du fichier>.<dataset>.<table>` ; système de fichiers : `s3://<bucket>`, `<chemin>/<dataset>/<table>`.
#     La destination vient de `destination_displayable_credentials` (mot de passe masqué par dlt, utilisateur
#     écarté par le sitecustomize) ; schéma des colonnes quand le chargement l'a fait évoluer, nombre de lignes ;
#   - ENTRÉES : les connexions LIÉES au job avec le rôle `source` (ADR 0109), lues dans l'environnement du
#     conteneur — `<P>_ROLE=source`, `<P>_TYPE`, puis `<P>_BASE_URL` (http : `https://<hôte>`, chemin), `<P>_HOST`,
#     `<P>_PORT`, `<P>_DATABASE`, `<P>_SCHEMA` (base : `postgres://<hôte>:<port>`, `<base>.<schéma>`), `<P>_BUCKET`,
#     `<P>_PATH` (s3). Jamais une valeur secrète (TOKEN, PASSWORD, URL, CREDENTIALS ne sont pas lus).
# Un échec ici n'imprime qu'une ligne et sort en 0 : le code du run reste celui du programme.
import datetime
import json
import os
import sys
import uuid
from urllib.parse import urlsplit

PRODUCER = "https://graal.systems/runtime/dlt"
RUN_EVENT = "https://openlineage.io/spec/2-0-2/OpenLineage.json#/$defs/RunEvent"
FACETS = "https://openlineage.io/spec/facets/"
SCHEMAS = {
    "schema": "1-2-0/SchemaDatasetFacet.json#/$defs/SchemaDatasetFacet",
    "dataSource": "1-0-1/DatasourceDatasetFacet.json#/$defs/DatasourceDatasetFacet",
    "outputStatistics": "1-0-2/OutputStatisticsOutputDatasetFacet.json#/$defs/OutputStatisticsOutputDatasetFacet",
    "jobType": "2-0-4/JobTypeJobFacet.json#/$defs/JobTypeJobFacet",
    "processing_engine": "1-1-1/ProcessingEngineRunFacet.json#/$defs/ProcessingEngineRunFacet",
    "parent": "1-2-0/ParentRunFacet.json#/$defs/ParentRunFacet",
    "errorMessage": "1-0-1/ErrorMessageRunFacet.json#/$defs/ErrorMessageRunFacet",
}
MAX_EVENTS = 400
MAX_EVENT_BYTES = 1_000_000
MAX_LINES = 20000
MAX_MESSAGE = 2000
DEFAULT_PORTS = {"postgres": 5432, "redshift": 5439, "mssql": 1433, "mysql": 3306}
SCHEMES = {"postgresql": "postgres", "postgres": "postgres", "redshift": "redshift", "mssql": "mssql",
           "sqlserver": "mssql", "mysql": "mysql", "mariadb": "mysql", "oracle": "oracle"}
FILESYSTEMS = ("s3", "gs", "gcs", "az", "abfss", "file", "memory")


def facet(key, body):
    body = dict(body)
    body["_producer"] = PRODUCER
    body["_schemaURL"] = FACETS + SCHEMAS[key]
    return body


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def run_uuid(value, *parts):
    """L'identifiant du run graal s'il est un UUID ; sinon (et pour un pipeline.run()) un UUID v5 stable."""
    if not parts:
        try:
            return str(uuid.UUID(value))
        except (TypeError, ValueError):
            pass
    return str(uuid.uuid5(uuid.NAMESPACE_URL, "graal:" + ":".join([value or ""] + list(parts))))


def internal(table):
    return str(table).startswith("_dlt_")


# ── Sorties : la destination de dlt ────────────────────────────────────────────────────────────

def destination_naming(dest):
    """(namespace, fonction table -> nom) de la destination ; None si elle n'est pas nommable."""
    if not dest:
        return None
    raw = (dest.get("scheme") or "").split("+")[0].lower()
    dataset = dest.get("dataset") or ""
    if raw in SCHEMES and dest.get("host"):
        kind = SCHEMES[raw]
        port = dest.get("port") or DEFAULT_PORTS.get(kind)
        ns = "%s://%s%s" % (kind, dest["host"], ":" + str(port) if port else "")
        database = dest.get("database") or ""
        return ns, lambda table: ".".join(p for p in (database, dataset, table) if p)
    if raw in ("duckdb", "motherduck") and dest.get("path"):
        path = dest["path"]
        stem = os.path.splitext(os.path.basename(path))[0]
        return "duckdb://" + path, lambda table: ".".join(p for p in (stem, dataset, table) if p)
    if raw in FILESYSTEMS:
        base = (dest.get("path") or "").strip("/")
        ns = raw + "://" + (dest.get("bucket") or dest.get("host") or "") if raw != "file" else "file"
        return ns, lambda table: "/".join(p for p in (base, dataset, table) if p)
    if raw and dest.get("host"):
        port = dest.get("port")
        ns = "%s://%s%s" % (raw, dest["host"], ":" + str(port) if port else "")
        database = dest.get("database") or ""
        return ns, lambda table: ".".join(p for p in (database, dataset, table) if p)
    return None


# ── Entrées : les connexions liées en source ───────────────────────────────────────────────────

def source_bindings(environ):
    """Les liaisons `source` (ADR 0109) : `<P><sep>ROLE=source` et `<P><sep>TYPE` présents."""
    found = []
    for key in sorted(environ):
        if not key.endswith("_ROLE") or environ[key] != "source":
            continue
        stem = key[: -len("ROLE")]
        kind = environ.get(stem + "TYPE")
        if not kind:
            continue
        get = lambda suffix, s=stem: environ.get(s + suffix) or ""
        if kind == "http" and get("BASE_URL"):
            parts = urlsplit(get("BASE_URL"))
            if parts.scheme and parts.hostname:
                port = "" if parts.port is None else ":" + str(parts.port)
                found.append({"namespace": "%s://%s%s" % (parts.scheme, parts.hostname, port),
                              "name": parts.path or "/"})
        elif kind == "s3" and get("BUCKET"):
            found.append({"namespace": "s3://" + get("BUCKET"), "name": get("PATH").strip("/") or "/"})
        elif kind in SCHEMES and get("HOST"):
            scheme = SCHEMES[kind]
            port = get("PORT") or str(DEFAULT_PORTS.get(scheme) or "")
            ns = "%s://%s%s" % (scheme, get("HOST"), ":" + port if port else "")
            name = ".".join(p for p in (get("DATABASE"), get("SCHEMA")) if p) or get("HOST")
            found.append({"namespace": ns, "name": name})
    unique = []
    for d in found:
        if d not in unique:
            unique.append(d)
    return unique


# ── Événements ─────────────────────────────────────────────────────────────────────────────────

def read_runs(path, pipeline_name):
    ordered = {}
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
                run = ordered.setdefault(record.get("trace_id") or "?", {"pipeline": record.get("pipeline"), "steps": {}})
                run["steps"][record.get("step")] = record
    except OSError:
        pass
    return [dict(v, trace_id=k) for k, v in ordered.items()]


class Lineage:
    def __init__(self, tenant, job, run, inputs):
        self.tenant = tenant
        self.job = job
        self.run = run
        self.inputs = inputs

    def job_facets(self, job_type):
        return {"jobType": facet("jobType", {"jobType": job_type, "integration": "DLT", "processingType": "BATCH"})}

    def run_facets(self, version, error=None):
        facets = {"parent": facet("parent", {"run": {"runId": run_uuid(self.run)},
                                             "job": {"namespace": self.tenant, "name": self.job}})}
        if version:
            facets["processing_engine"] = facet("processing_engine", {"name": "dlt", "version": version})
        if error:
            facets["errorMessage"] = facet("errorMessage", {"message": error[:MAX_MESSAGE], "programmingLanguage": "PYTHON"})
        return facets

    def pipeline_event(self, run):
        steps = run["steps"]
        load = steps.get("load") or {}
        whole = steps.get("run") or load or next(iter(steps.values()))
        version = next((s.get("dlt_version") for s in steps.values() if s.get("dlt_version")), None)
        error = next((s.get("exception") for s in steps.values() if s.get("exception")), None)
        failed_jobs = sum(int(p.get("failed_count") or 0) for p in load.get("load_packages") or [])
        naming = destination_naming(load.get("destination") or whole.get("destination"))
        outputs = []
        if naming:
            ns, name = naming
            normalized = (steps.get("normalize") or {}).get("tables") or {}
            schemas = load.get("schemas") or {}
            completed = set()
            for p in load.get("load_packages") or []:
                completed.update(p.get("completed_tables") or [])
            for table in sorted(t for t in completed if not internal(t)):
                d = {"namespace": ns, "name": name(table),
                     "facets": {"dataSource": facet("dataSource", {"name": ns, "uri": ns})}}
                fields = [{"name": c["name"], "type": c.get("type")} if c.get("type") else {"name": c["name"]}
                          for c in schemas.get(table) or [] if c.get("name")]
                if fields:
                    d["facets"]["schema"] = facet("schema", {"fields": fields})
                rows = normalized.get(table)
                if isinstance(rows, int) and rows > 0:
                    d["outputFacets"] = {"outputStatistics": facet("outputStatistics", {"rowCount": rows})}
                outputs.append(d)
        ok = not error and not failed_jobs
        if not error and failed_jobs:
            error = "%d tâche(s) de chargement en échec" % failed_jobs
        return {"eventType": "COMPLETE" if ok else "FAIL", "eventTime": whole.get("finished_at") or now(),
                "producer": PRODUCER, "schemaURL": RUN_EVENT,
                "run": {"runId": run_uuid(self.run, run["pipeline"] or "", run["trace_id"]),
                        "facets": self.run_facets(version, None if ok else error)},
                "job": {"namespace": self.tenant, "name": run["pipeline"] or "dlt", "facets": self.job_facets("JOB")},
                "inputs": [dict(i) for i in self.inputs], "outputs": outputs}


def bounded(event):
    text = json.dumps(event, separators=(",", ":"))
    if len(text) > MAX_EVENT_BYTES:
        for d in event.get("outputs", []):
            d.get("facets", {}).pop("schema", None)
        text = json.dumps(event, separators=(",", ":"))
    return text if len(text) <= MAX_EVENT_BYTES else None


def main(argv):
    exit_code = argv[0] if argv else "0"
    tenant = os.environ.get("GRAAL_TENANT") or "graal"
    job = os.environ.get("GRAAL_JOB") or "dlt"
    run = os.environ.get("GRAAL_RUN") or ""
    path = os.environ.get("GRAAL_DLT_TRACES") or "/tmp/graal-dlt/graal/traces.jsonl"
    runs = read_runs(path, os.environ.get("GRAAL_DLT_PIPELINE_NAME") or None)
    lineage = Lineage(tenant, job, run, source_bindings(os.environ))
    parent = {"run": {"runId": run_uuid(run)},
              "job": {"namespace": tenant, "name": job, "facets": lineage.job_facets("JOB")},
              "producer": PRODUCER, "schemaURL": RUN_EVENT, "inputs": [], "outputs": []}
    started = dict(parent, eventType="START", eventTime=os.environ.get("GRAAL_DLT_STARTED") or now())
    finished = dict(parent, eventType="COMPLETE" if str(exit_code) == "0" else "FAIL", eventTime=now())
    lines, dropped = [], 0
    for event in [started] + [lineage.pipeline_event(r) for r in runs] + [finished]:
        text = bounded(event)
        if text is None or (len(lines) >= MAX_EVENTS - 1 and event is not finished):
            dropped += 1
            continue
        lines.append(text)
    for text in lines:
        print("GRAAL_OPENLINEAGE " + text, flush=True)
    print("dlt : lignage OpenLineage, %d événement(s)%s" % (
        len(lines), (", %d non émis (plafond)" % dropped) if dropped else ""), flush=True)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except Exception as e:  # jamais un échec du run
        print("dlt : lignage OpenLineage non émis (%s : %s)" % (type(e).__name__, str(e)[:200]), flush=True)
    sys.exit(0)
