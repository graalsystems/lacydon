# Lignage OpenLineage d'un run dbt (2026-11-04), écrit par dbt.run.sh.ftl dans /tmp/graal-dbt et lancé
# APRÈS les commandes : il ne lit que des fichiers (manifest.json, run_results.json de chaque commande,
# catalog.json s'il existe, profiles.yml), n'ouvre aucune connexion et n'imprime que des lignes
# `GRAAL_OPENLINEAGE {RunEvent}` — le canal des runs low-code (ADR 0072), relu par RunEventWatcher à la fin
# du Job. Aucun jeton, aucun réseau, aucun paquet : seuls PyYAML et Jinja2, que dbt-core apporte. C'est
# voulu : un job dbt tourne souvent dans l'IMAGE DU CLIENT (option project_dir), où graal n'installe rien.
#
# Les jeux sont nommés comme openlineage-dbt 1.55 (DbtArtifactProcessor) : namespace tiré du profil
# (`postgres://<hôte>:<port>`, `trino://<hôte>:<port>`…), nom `<database>.<schema>.<alias>` pour un
# modèle ou un snapshot, `<database>.<schema>.<identifier>` pour une source ; même sélection
# (modèles et snapshots exécutés, un événement de tests par modèle ou source testé, un par test
# singulier). Écarts, voulus et bornés : seul l'événement TERMINAL de chaque nœud est imprimé (le START
# porte les mêmes jeux, et graal borne les événements par run) ; pas de lignage colonne (il faudrait
# openlineage-sql) ; un test « skipped » n'est pas compté comme échoué ; un événement parent (le run
# graal : job = GRAAL_JOB, run = GRAAL_RUN) encadre les nœuds, comme le job parent de la commande d'openlineage-dbt.
#
# Un échec ici ne fait JAMAIS échouer le run : toute erreur est rattrapée, journalisée en une ligne, et le
# script sort en 0. Le code de sortie du run reste celui de dbt.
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
# Bornes : graal garde 500 événements par run (RunArtifacts) et ignore un événement de plus de 1 Mio.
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
    """L'identifiant du run graal s'il est un UUID ; sinon (et pour un nœud) un UUID v5 stable."""
    if not parts:
        try:
            return str(uuid.UUID(value))
        except (TypeError, ValueError):
            pass
    return str(uuid.uuid5(uuid.NAMESPACE_URL, "graal:" + ":".join([value or ""] + list(parts))))


# ── Profil : le namespace des jeux ─────────────────────────────────────────────────────────────

def env_var(name, default=None):
    if name in os.environ:
        return os.environ[name]
    if default is not None:
        return default
    raise KeyError("variable d'environnement absente : " + name)


def renderer():
    import jinja2
    env = jinja2.Environment(extensions=["jinja2.ext.do"])
    env.globals["env_var"] = env_var
    # dbt les déclare ; openlineage-dbt les rend tels quels (as_number : identité).
    env.filters.update({"as_number": lambda x: x, "as_text": lambda x: x, "as_bool": lambda x: x,
                        "as_native": lambda x: x})
    return env


def rendered(env, value):
    if isinstance(value, str) and ("{{" in value or "{%" in value):
        return env.from_string(value).render()
    return value


def profile(project_dir, profiles_dir, target):
    """La sortie du profil, ses SEULES clés utiles au namespace rendues (jamais un mot de passe)."""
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
        raise KeyError("profil " + str(name) + ", cible " + str(target) + " : absente de profiles.yml")
    keys = ("type", "host", "port", "server", "path", "database", "dbname")
    return {k: str(rendered(env, output[k])) for k in keys if output.get(k) is not None}


def namespace(p):
    """Comme DbtArtifactProcessor.extract_namespace (openlineage-dbt 1.55), pour les adaptateurs courants."""
    kind = p.get("type", "").lower()
    if kind in ("postgres", "redshift", "clickhouse", "trino", "presto"):
        if not p.get("host") or not p.get("port"):
            raise KeyError("profil " + kind + " sans host ou port")
        return kind + "://" + p["host"] + ":" + p["port"]
    if kind == "duckdb" and p.get("path"):
        return "duckdb://" + p["path"]
    if kind == "sqlserver" and p.get("server") and p.get("port"):
        return "mssql://" + p["server"] + ":" + p["port"]
    if kind == "bigquery":
        return "bigquery"
    raise KeyError("adaptateur dbt non pris en charge pour le lignage : " + (kind or "inconnu"))


# ── Jeux et événements ─────────────────────────────────────────────────────────────────────────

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
        """Modèles et snapshots exécutés : COMPLETE (jeu écrit) ou FAIL (sans sortie), comme parse_execution."""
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
        """Un événement par modèle ou source testé (assertions), un par test singulier, comme parse_test."""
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
                continue  # comme openlineage-dbt : les assertions sur une seed ne sortent pas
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
    """Le JSON d'un événement, sous MAX_EVENT_BYTES : sans SQL, puis sans schémas ; None sinon."""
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
        print("dbt : lignage OpenLineage non émis (manifest.json absent)", flush=True)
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
    print("dbt : lignage OpenLineage, %d événement(s), namespace %s%s" % (
        len(lines), lineage.ns, (", %d non émis (plafond)" % dropped) if dropped else ""), flush=True)


if __name__ == "__main__":
    try:
        main(sys.argv[1:])
    except Exception as e:  # jamais un échec du run
        print("dbt : lignage OpenLineage non émis (%s : %s)" % (type(e).__name__, str(e)[:200]), flush=True)
    sys.exit(0)
