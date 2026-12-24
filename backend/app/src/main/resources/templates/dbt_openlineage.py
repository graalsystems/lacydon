# OpenLineage lineage of a dbt run (2026-11-04), written by dbt.run.sh.ftl into /tmp/graal-dbt and launched
# AFTER the commands: it only reads files (manifest.json, each command's run_results.json,
# catalog.json if it exists, profiles.yml), opens no connection and only prints
# `GRAAL_OPENLINEAGE {RunEvent}` lines — the channel of low-code runs (ADR 0072), read back by
# RunEventWatcher at the end of the Job. No token, no network, no package: only PyYAML and Jinja2, which
# dbt-core brings. This is intended: a dbt job often runs in the CUSTOMER'S IMAGE (option project_dir), where
# graal installs nothing.
#
# Datasets are named like openlineage-dbt 1.55 (DbtArtifactProcessor): namespace taken from the profile
# (`postgres://<host>:<port>`, `trino://<host>:<port>`…), name `<database>.<schema>.<alias>` for a
# model or a snapshot, `<database>.<schema>.<identifier>` for a source; same selection
# (executed models and snapshots, one test event per tested model or source, one per singular
# test). Deviations, intended and bounded: only the TERMINAL event of each node is printed (the START
# carries the same datasets, and graal bounds events per run); no column lineage (it would take
# openlineage-sql); a "skipped" test is not counted as failed; a parent event (the graal
# run: job = GRAAL_JOB, run = GRAAL_RUN) frames the nodes, like the parent job of the openlineage-dbt command.
#
# A failure here NEVER makes the run fail: every error is caught, logged in one line, and the
# script exits 0. The run's exit code remains that of dbt.
import datetime
import json
import os
import sys
import uuid

PRODUCER = "https://graal.systems/runtime/dbt"
RUN_EVENT = "https://openlineage.io/spec/2-0-2/OpenLineage.json#/$defs/RunEvent"
FACETS = "https://openlineage.io/spec/facets/"
SCHEMAS = {
    "schema": "1-2-0/SchemaDatasetFacet.json#/$defs/SchemaDatasetFacet",
    "dataSource": "1-0-1/DatasourceDatasetFacet.json#/$defs/DatasourceDatasetFacet",
    "documentation": "1-1-0/DocumentationDatasetFacet.json#/$defs/DocumentationDatasetFacet",
    "ownership": "1-0-1/OwnershipDatasetFacet.json#/$defs/OwnershipDatasetFacet",
    "outputStatistics": "1-0-2/OutputStatisticsOutputDatasetFacet.json#/$defs/OutputStatisticsOutputDatasetFacet",
    "dataQualityAssertions": "1-1-0/DataQualityAssertionsDatasetFacet.json#/$defs/DataQualityAssertionsDatasetFacet",
    "jobType": "2-0-4/JobTypeJobFacet.json#/$defs/JobTypeJobFacet",
    "sql": "1-1-0/SQLJobFacet.json#/$defs/SQLJobFacet",
    "processing_engine": "1-1-1/ProcessingEngineRunFacet.json#/$defs/ProcessingEngineRunFacet",
    "parent": "1-2-0/ParentRunFacet.json#/$defs/ParentRunFacet",
    "test": "1-0-1/TestRunFacet.json#/$defs/TestRunFacet",
}
# Bounds: graal keeps 500 events per run (RunArtifacts) and ignores an event over 1 MiB.
MAX_EVENTS = 400
MAX_EVENT_BYTES = 1_000_000
MAX_SQL = 20_000
COMMANDS = ("run", "build", "test", "seed", "snapshot")
TARGET = os.environ.get("DBT_TARGET_PATH") or "target"
WORK = "/tmp/graal-dbt"


def facet(key, body):
    body = dict(body)
    body["_producer"] = PRODUCER
    body["_schemaURL"] = FACETS + SCHEMAS[key]
    return body


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def load(path):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def run_uuid(value, *parts):
    """The graal run identifier if it is a UUID; otherwise (and for a node) a stable UUID v5."""
    if not parts:
        try:
            return str(uuid.UUID(value))
        except (TypeError, ValueError):
            pass
    return str(uuid.uuid5(uuid.NAMESPACE_URL, "graal:" + ":".join([value or ""] + list(parts))))


# ── Profile: the datasets' namespace ───────────────────────────────────────────────────────────

def env_var(name, default=None):
    if name in os.environ:
        return os.environ[name]
    if default is not None:
        return default
    raise KeyError("missing environment variable: " + name)


def renderer():
    import jinja2
    env = jinja2.Environment(extensions=["jinja2.ext.do"])
    env.globals["env_var"] = env_var
    # dbt declares them; openlineage-dbt returns them as is (as_number: identity).
    env.filters.update({"as_number": lambda x: x, "as_text": lambda x: x, "as_bool": lambda x: x,
                        "as_native": lambda x: x})
    return env


def rendered(env, value):
    if isinstance(value, str) and ("{{" in value or "{%" in value):
        return env.from_string(value).render()
    return value


def profile(project_dir, profiles_dir, target):
    """The profile's output, returning ONLY the keys useful for the namespace (never a password)."""
    import yaml
    env = renderer()
    with open(os.path.join(project_dir, "dbt_project.yml"), encoding="utf-8") as f:
        name = rendered(env, (yaml.safe_load(f) or {}).get("profile"))
    with open(os.path.join(profiles_dir, "profiles.yml"), encoding="utf-8") as f:
        profiles = yaml.safe_load(f) or {}
    entry = profiles.get(name) or {}
    target = target or rendered(env, entry.get("target"))
    output = (entry.get("outputs") or {}).get(target)
    if not isinstance(output, dict):
        raise KeyError("profile " + str(name) + ", target " + str(target) + ": missing from profiles.yml")
    keys = ("type", "host", "port", "server", "path", "database", "dbname")
    return {k: str(rendered(env, output[k])) for k in keys if output.get(k) is not None}


def namespace(p):
    """Like DbtArtifactProcessor.extract_namespace (openlineage-dbt 1.55), for the common adapters."""
    kind = p.get("type", "").lower()
    if kind in ("postgres", "redshift", "clickhouse", "trino", "presto"):
        if not p.get("host") or not p.get("port"):
            raise KeyError("profile " + kind + " without host or port")
        return kind + "://" + p["host"] + ":" + p["port"]
    if kind == "duckdb" and p.get("path"):
        return "duckdb://" + p["path"]
    if kind == "sqlserver" and p.get("server") and p.get("port"):
        return "mssql://" + p["server"] + ":" + p["port"]
    if kind == "bigquery":
        return "bigquery"
    raise KeyError("dbt adapter not supported for lineage: " + (kind or "unknown"))


# ── Datasets and events ────────────────────────────────────────────────────────────────────────

def dataset_name(database, schema, table):
    return ".".join([p for p in (database, schema, table) if p])


def without(value, prefix):
    return value[len(prefix):] if value.startswith(prefix) else value


class Lineage:
    def __init__(self, ns, tenant, job, run, manifest, catalog, adapter):
        self.ns = ns
        self.tenant = tenant
        self.job = job
        self.run = run
        self.manifest = manifest
        self.catalog = catalog or {}
        self.adapter = adapter
        self.nodes = {k: v for k, v in (manifest.get("nodes") or {}).items()
                      if k.startswith(("model.", "test.", "snapshot."))}
        self.sources = manifest.get("sources") or {}
        self.parents = manifest.get("parent_map") or {}
        self.version = (manifest.get("metadata") or {}).get("dbt_version")

    def dataset(self, node, kind, with_facets):
        table = (node.get("identifier") or node.get("name")) if kind == "source" else node.get("alias") or node.get("name")
        d = {"namespace": self.ns, "name": dataset_name(node.get("database"), node.get("schema"), table), "facets": {}}
        if not with_facets:
            return d
        f = d["facets"]
        f["dataSource"] = facet("dataSource", {"name": self.ns, "uri": self.ns})
        if node.get("description"):
            f["documentation"] = facet("documentation", {"description": node["description"]})
        section = "sources" if kind == "source" else "nodes"
        known = ((self.catalog.get(section) or {}).get(node.get("unique_id")) or {}).get("columns")
        columns = node.get("columns") or {}
        if known:
            fields = [{"name": c.get("name"), "type": c.get("type"),
                       "description": (columns.get(c.get("name")) or {}).get("description")} for c in known.values()]
        else:
            fields = [{"name": c.get("name"), "type": c.get("data_type"), "description": c.get("description")}
                      for c in columns.values()]
        fields = [{k: v for k, v in x.items() if v} for x in fields if x.get("name")]
        if fields:
            f["schema"] = facet("schema", {"fields": fields})
        owner = (node.get("meta") or {}).get("owner")
        if owner:
            names = owner if isinstance(owner, list) else [owner]
            f["ownership"] = facet("ownership", {"owners": [{"name": str(n)} for n in names]})
        return d

    def run_facets(self, extra=None):
        facets = {"parent": facet("parent", {"run": {"runId": run_uuid(self.run)},
                                             "job": {"namespace": self.tenant, "name": self.job}})}
        if self.version:
            facets["processing_engine"] = facet("processing_engine", {"name": "dbt", "version": self.version})
        facets.update(extra or {})
        return facets

    def event(self, state, at, run_id, job_name, job_type, inputs, outputs, sql=None, run_facets=None):
        job_facets = {"jobType": facet("jobType", {"jobType": job_type, "integration": "DBT", "processingType": "BATCH"})}
        if sql and len(sql) <= MAX_SQL:
            job_facets["sql"] = facet("sql", {"query": sql, "dialect": self.adapter})
        return {"eventType": state, "eventTime": at, "producer": PRODUCER, "schemaURL": RUN_EVENT,
                "run": {"runId": run_id, "facets": self.run_facets(run_facets)},
                "job": {"namespace": self.tenant, "name": job_name, "facets": job_facets},
                "inputs": inputs, "outputs": outputs}

    def execution(self, command, results):
        """Executed models and snapshots: COMPLETE (dataset written) or FAIL (no output), like parse_execution."""
        events = []
        for r in results:
            uid = str(r.get("unique_id") or "")
            if not uid.startswith(("model.", "snapshot.")) or uid not in self.nodes:
                continue
            status = "success" if r.get("status") == "warn" else r.get("status")
            if status not in ("success", "error"):
                continue
            node = self.nodes[uid]
            kind = "snapshot" if uid.startswith("snapshot.") else "model"
            if kind == "snapshot":
                suffix = ".build.snapshot" if command == "build" else ".snapshot"
            else:
                suffix = ".build.run" if command == "build" else ""
            job_name = dataset_name(node.get("database"), node.get("schema"), without(uid, kind + ".")) + suffix
            inputs = []
            for parent in self.parents.get(uid) or []:
                if parent.startswith("model.") and parent in self.nodes:
                    inputs.append(self.dataset(self.nodes[parent], "model", True))
                elif parent.startswith("source.") and parent in self.sources:
                    inputs.append(self.dataset(self.sources[parent], "source", True))
            outputs = []
            if status == "success":
                out = self.dataset(node, kind, True)
                rows = (r.get("adapter_response") or {}).get("rows_affected")
                if isinstance(rows, int) and rows > 0:
                    out["outputFacets"] = {"outputStatistics": facet("outputStatistics", {"rowCount": rows})}
                outputs.append(out)
            at = now()
            for t in r.get("timing") or []:
                if t.get("name") == "execute" and t.get("completed_at"):
                    at = t["completed_at"]
            events.append(self.event("COMPLETE" if status == "success" else "FAIL", at,
                                     run_uuid(self.run, command, uid), job_name, kind.upper(), inputs, outputs,
                                     sql=node.get("compiled_code") or r.get("compiled_code")))
        return events

    def tests(self, command, results):
        """One event per tested model or source (assertions), one per singular test, like parse_test."""
        assertions = {}
        singular = []
        for r in results:
            uid = str(r.get("unique_id") or "")
            if not uid.startswith("test.") or uid not in self.nodes or r.get("status") == "skipped":
                continue
            node = self.nodes[uid]
            target = None
            for parent in self.parents.get(uid) or []:
                if parent.startswith(("model.", "source.", "seed.")):
                    target = parent
            meta = node.get("test_metadata")
            config = node.get("config") or {}
            severity = (config.get("severity") or "").lower() or None
            a = {"assertion": meta["name"] if meta else node.get("name"), "name": node.get("name"),
                 "success": r.get("status") == "pass", "severity": severity}
            column = ((meta or {}).get("kwargs") or {}).get("column_name") or node.get("column_name")
            if column:
                a["column"] = column
            if r.get("failures") is not None:
                a["actual"] = str(r["failures"])
                a["expected"] = expected(config, severity)
            if target:
                assertions.setdefault(target, []).append(a)
            if not meta:
                singular.append((r, node, a))
        events = []
        suffix = ".build.test" if command == "build" else ".test"
        for uid, items in assertions.items():
            if uid.startswith("model."):
                node, kind = self.nodes.get(uid), "model"
            elif uid.startswith("source."):
                node, kind = self.sources.get(uid), "source"
            else:
                continue  # like openlineage-dbt: assertions on a seed are not emitted
            if not node:
                continue
            quality = facet("dataQualityAssertions", {"assertions": items})
            d = self.dataset(node, kind, False)
            d["facets"]["dataQualityAssertions"] = quality
            d["inputFacets"] = {"dataQualityAssertions": quality}
            ok = all(x["success"] or x.get("severity") == "warn" for x in items)
            job_name = dataset_name(node.get("database"), node.get("schema"), without(uid, "model.")) + suffix
            events.append(self.event("COMPLETE" if ok else "FAIL", now(), run_uuid(self.run, command, uid, "test"),
                                     job_name, "TEST", [d], []))
        for r, node, a in singular:
            uid = node.get("unique_id")
            inputs = []
            for parent in self.parents.get(uid) or []:
                if parent.startswith("source.") and parent in self.sources:
                    inputs.append(self.dataset(self.sources[parent], "source", False))
                elif parent.startswith(("model.", "seed.")) and parent in (self.manifest.get("nodes") or {}):
                    inputs.append(self.dataset(self.manifest["nodes"][parent], "model", False))
            test = {"name": uid, "status": "pass" if a["success"] else "fail",
                    "severity": a.get("severity") or "error"}
            if "actual" in a:
                test["actual"], test["expected"] = a["actual"], a["expected"]
            ok = r.get("status") in ("pass", "warn")
            events.append(self.event("COMPLETE" if ok else "FAIL", now(), run_uuid(self.run, command, uid), uid, "TEST",
                                     inputs, [], run_facets={"test": facet("test", {"tests": [test]})}))
        return events


def expected(config, severity):
    key = "warn_if" if severity == "warn" else "error_if"
    threshold = config.get(key)
    if threshold is None or "".join(str(threshold).split()) == "!=0":
        return "0"
    return str(threshold)


def bounded(event):
    """An event's JSON, under MAX_EVENT_BYTES: without SQL, then without schemas; None otherwise."""
    text = json.dumps(event, separators=(",", ":"))
    if len(text) > MAX_EVENT_BYTES:
        event["job"]["facets"].pop("sql", None)
        text = json.dumps(event, separators=(",", ":"))
    if len(text) > MAX_EVENT_BYTES:
        for d in event.get("inputs", []) + event.get("outputs", []):
            d.get("facets", {}).pop("schema", None)
        text = json.dumps(event, separators=(",", ":"))
    return text if len(text) <= MAX_EVENT_BYTES else None


def main(argv):
    project_dir, profiles_dir, target, exit_code = argv[0], argv[1], argv[2], argv[3]
    slugs = argv[4:]
    tenant = os.environ.get("GRAAL_TENANT") or "graal"
    job = os.environ.get("GRAAL_JOB") or "dbt"
    run = os.environ.get("GRAAL_RUN") or ""
    manifest = load(os.path.join(TARGET, "manifest.json"))
    if not manifest:
        print("dbt: OpenLineage lineage not emitted (manifest.json missing)", flush=True)
        return
    p = profile(project_dir, profiles_dir, target)
    lineage = Lineage(namespace(p), tenant, job, run, manifest, load(os.path.join(TARGET, "catalog.json")),
                      p.get("type", "").lower() or None)
    nodes = []
    for slug in slugs:
        results = load(os.path.join(WORK, slug + ".run_results.json"))
        if not results:
            continue
        command = str((results.get("args") or {}).get("which") or slug)
        if command not in COMMANDS:
            continue
        rows = results.get("results") or []
        if command in ("run", "build", "seed", "snapshot"):
            nodes += lineage.execution(command, rows)
        if command in ("test", "build"):
            nodes += lineage.tests(command, rows)
    parent = {"run": {"runId": run_uuid(run)}, "job": {"namespace": tenant, "name": job,
              "facets": {"jobType": facet("jobType", {"jobType": "JOB", "integration": "DBT", "processingType": "BATCH"})}},
              "producer": PRODUCER, "schemaURL": RUN_EVENT, "inputs": [], "outputs": []}
    started = dict(parent, eventType="START", eventTime=os.environ.get("GRAAL_DBT_STARTED") or now())
    finished = dict(parent, eventType="COMPLETE" if str(exit_code) == "0" else "FAIL", eventTime=now())
    lines, dropped = [], 0
    for event in [started] + nodes + [finished]:
        text = bounded(event)
        if text is None or (len(lines) >= MAX_EVENTS - 1 and event is not finished):
            dropped += 1
            continue
        lines.append(text)
    for text in lines:
        print("GRAAL_OPENLINEAGE " + text, flush=True)
    print("dbt: OpenLineage lineage, %d event(s), namespace %s%s" % (
        len(lines), lineage.ns, (", %d not emitted (cap)" % dropped) if dropped else ""), flush=True)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except Exception as e:  # never a run failure
        print("dbt: OpenLineage lineage not emitted (%s: %s)" % (type(e).__name__, str(e)[:200]), flush=True)
    sys.exit(0)
