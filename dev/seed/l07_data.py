# SPDX-License-Identifier: Apache-2.0
"""Proofs of lot L07 by REAL low-code runs on k3d (connections, SQL, quality, lineage, preview, CDC, SFTP).

What the script does, on the local stack (graal-api of the branch, low-code engine, python and
spark-py images of the branch imported into the k3d cluster):

1. ``sources``: a disposable SOURCE PostgreSQL database (``wal_level=logical``, table ``ventes``) and a
   disposable SFTP server (``atmoz/sftp:alpine``, one CSV) on the Docker network of the k3d cluster;
2. ``connections``: the secrets (randomly generated password, labels ``graal.systems/project`` and
   ``lowcode-host``), ``Secret Reader`` for the job identity, then the data connections of the project
   (PostgreSQL, SFTP) — test, pinning of the SFTP host key, inspection (tables, columns, rows);
3. ``sql``: a pandas low-code job ``SQL read → quality checks → aggregation → Parquet on S3``:
   run ``complete``, quality report, OpenLineage events of the run, column graph, table in the catalog;
4. ``pyspark``: the same DAG in PySpark (JDBC driver of the spark-py image);
5. ``preview``: the preview of the "aggregation" step on an ephemeral run, down to its rows;
6. ``cdc``: a CDC job (pgoutput logical replication) to Iceberg in ``merge``: two runs, with inserts,
   updates and deletes in the source between them; the second run applies ONLY the
   delta;
7. ``sftp``: read of a CSV over SFTP (pinned host key) → Parquet on S3;
8. ``hdfs``: a real HDFS 3.4.3 (namenode + datanode, one container): CSV read → filter → JSON
   write into HDFS, in Pandas (WebHDFS) and in PySpark (RPC);
9. ``http``: a disposable REST API (JSON ``{"data": [...]}``) → Parquet on S3.

No secret value is written to disk or printed. The outputs (run identifiers, durations,
states) are printed line by line, to be copied into the gaps register.

Usage: uv run --project dev/seed python dev/seed/l07_data.py --api URL [--cluster k3d-graal]
       [--steps sources,connections,sql,pyspark,preview,cdc,sftp,hdfs,http]
Prerequisites: seed.py (tenant, project, identity, bucket, infrastructure), stack A of the branch.
"""

from __future__ import annotations

import argparse
import base64
import json
import secrets
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from graal_seed import config  # noqa: E402
from graal_seed.steps import (  # noqa: E402
    STEPS,
    PROJECT_LABEL,
    INFRA_NAME,
    JOB_NAME,
    ROLE_SECRET_READER,
    Options,
    assign_if_permission_missing,
    build,
    execute,
)

TERMINAL_STATES = {"complete", "completed", "failed", "error", "killed", "cancelled"}
SRC_PG = "l07-src-pg"
SRC_SFTP = "l07-src-sftp"
SRC_HDFS = "l07-src-hdfs"
SRC_HTTP = "l07-src-http"
IMAGE_HDFS = "graal-rt-test/hadoop:3.4.3"
IMAGE_HTTP = "graal-rt-test/python:l07"
HDFS_CONF = {
    "core-site.xml": "<configuration><property><name>fs.defaultFS</name><value>hdfs://l07-src-hdfs:8020</value></property>"
                     "<property><name>hadoop.tmp.dir</name><value>/tmp/hadoop</value></property></configuration>",
    "hdfs-site.xml": "<configuration><property><name>dfs.replication</name><value>1</value></property>"
                     "<property><name>dfs.permissions.enabled</name><value>false</value></property>"
                     "<property><name>dfs.namenode.rpc-bind-host</name><value>0.0.0.0</value></property>"
                     "<property><name>dfs.namenode.http-bind-host</name><value>0.0.0.0</value></property></configuration>",
}
ROLE_CATALOG_CONTRIBUTOR = "0000-0000-0000-0048"
STATE = Path(__file__).resolve().parent.parent / "data" / "l07-etat.json"


def docker(*args: str, check: bool = True) -> str:
    out = subprocess.run(["docker", *args], capture_output=True, text=True)
    if check and out.returncode != 0:
        raise RuntimeError(f"docker {' '.join(args[:3])}… → {out.stderr.strip()[:300]}")
    return out.stdout.strip()


def ip_on(container_spec: str, network: str) -> str:
    return docker("inspect", container_spec, "-f", "{{(index .NetworkSettings.Networks \"" + network + "\").IPAddress}}")


def load_state() -> dict:
    return json.loads(STATE.read_text()) if STATE.exists() else {}


def keep_state(state: dict) -> None:
    STATE.parent.mkdir(parents=True, exist_ok=True)
    STATE.write_text(json.dumps(state, indent=2))
    STATE.chmod(0o600)


def psql(sql: str, state: dict) -> str:
    return docker("exec", "-e", f"PGPASSWORD={state['pg_password']}", SRC_PG,
                  "psql", "-U", "postgres", "-d", "source", "-tAc", sql)


# ── 1. sources ───────────────────────────────────────────────────────────────────────────────────

def sources(args, state: dict) -> None:
    network = f"k3d-{args.cluster.removeprefix('k3d-')}"
    if not docker("ps", "-q", "-f", f"name=^{SRC_PG}$"):
        state["pg_password"] = secrets.token_urlsafe(18)
        docker("rm", "-f", SRC_PG, check=False)
        docker("run", "-d", "--name", SRC_PG, "--network", network, "-e", f"POSTGRES_PASSWORD={state['pg_password']}",
               "-e", "POSTGRES_DB=source", "postgres:16-alpine", "-c", "wal_level=logical", "-c", "max_replication_slots=8")
        for _ in range(60):
            if subprocess.run(["docker", "exec", SRC_PG, "pg_isready", "-U", "postgres"], capture_output=True).returncode == 0:
                break
            time.sleep(1)
        time.sleep(2)
        psql("create table ventes(id int primary key, region text not null, amount double precision, day date)", state)
        psql("insert into ventes values (1,'Bretagne',12.5,'2026-10-01'),(2,'Bretagne',3.0,'2026-10-02'),"
             "(3,'Occitanie',7.25,'2026-10-01'),(4,'Grand Est',3.0,'2026-10-03')", state)
        psql("create table clients(id int primary key, nom text, ville text)", state)
        psql("insert into clients values (1,'Ada','Brest'),(2,'Blaise','Clermont')", state)
    state["pg_ip"] = ip_on(SRC_PG, network)
    print(f"✔ source PostgreSQL {SRC_PG} on {network} : {state['pg_ip']}:5432 (wal_level=logical)")

    if not docker("ps", "-q", "-f", f"name=^{SRC_SFTP}$"):
        state["sftp_password"] = secrets.token_urlsafe(18)
        docker("rm", "-f", SRC_SFTP, check=False)
        docker("run", "-d", "--name", SRC_SFTP, "--network", network, "atmoz/sftp:alpine", f"graal:{state['sftp_password']}:1001")
        time.sleep(3)
        csv = "id,region,amount\n1,Bretagne,4.5\n2,Normandie,8.0\n3,Bretagne,1.5\n"
        subprocess.run(["docker", "exec", "-i", SRC_SFTP, "sh", "-c", "mkdir -p /home/graal/data && cat > /home/graal/data/ventes.csv"],
                       input=csv, text=True, check=True)
    state["sftp_ip"] = ip_on(SRC_SFTP, network)
    print(f"✔ source SFTP {SRC_SFTP} : {state['sftp_ip']}:22")

    if "hdfs" in args.steps and not docker("ps", "-q", "-f", f"name=^{SRC_HDFS}$"):
        # Real HDFS 3.4.3, namenode + datanode in ONE container; the datanode advertises itself by its IP
        # on the k3d network, which the run pods reach (egress 9864/9866 opened by graal-api).
        docker("rm", "-f", SRC_HDFS, check=False)
        script = " && ".join(f"printf '%s' '{xml}' > /tmp/conf/{item_name}" for item_name, xml in HDFS_CONF.items())
        docker("run", "-d", "--name", SRC_HDFS, "--hostname", SRC_HDFS, "--network", network, "-e", "HADOOP_CONF_DIR=/tmp/conf",
               "--entrypoint", "bash", IMAGE_HDFS, "-c",
               f"mkdir -p /tmp/conf && {script} && hdfs namenode -format -force -nonInteractive >/tmp/format.log 2>&1"
               " && (hdfs namenode >/tmp/namenode.log 2>&1 &) && exec hdfs datanode")
        for _ in range(90):
            ok = subprocess.run(["docker", "exec", "-e", "HADOOP_CONF_DIR=/tmp/conf", SRC_HDFS, "hdfs", "dfsadmin", "-safemode", "get"],
                                capture_output=True, text=True)
            if "OFF" in ok.stdout:
                break
            time.sleep(2)
        csv = "id,ville,price\n1,Nice,10\n2,Toulon,20\n3,Rennes,2\n"
        subprocess.run(["docker", "exec", "-i", "-e", "HADOOP_CONF_DIR=/tmp/conf", SRC_HDFS, "bash", "-c",
                        "hdfs dfs -mkdir -p /data && hdfs dfs -put -f - /data/input.csv"], input=csv, text=True, check=True)
    if "hdfs" in args.steps:
        state["hdfs_ip"] = ip_on(SRC_HDFS, network)
        print(f"✔ HDFS source {SRC_HDFS}: {state['hdfs_ip']}:9870 (WebHDFS) and :8020 (RPC)")

    if "http" in args.steps and not docker("ps", "-q", "-f", f"name=^{SRC_HTTP}$"):
        docker("rm", "-f", SRC_HTTP, check=False)
        body = json.dumps({"data": [{"id": 1, "nom": "Ada", "pays": "FR"}, {"id": 2, "nom": "Blaise", "pays": "FR"},
                                     {"id": 3, "nom": "Carl", "pays": "DE"}]})
        docker("run", "-d", "--name", SRC_HTTP, "--network", network, "--entrypoint", "sh", IMAGE_HTTP, "-c",
               f"mkdir -p /tmp/api/v1 && printf '%s' '{body}' > /tmp/api/v1/clients && cd /tmp/api && exec python -m http.server 8080")
        time.sleep(2)
    if "http" in args.steps:
        state["http_ip"] = ip_on(SRC_HTTP, network)
        print(f"✔ API REST {SRC_HTTP} : http://{state['http_ip']}:8080/v1/clients")


# ── 2. connections ────────────────────────────────────────────────────────────────────────────────

def secret(api, ctx, project: str, identity: str, item_name: str, value: str, destination: str) -> str:
    existing = api.find("/secrets", "secret", name=item_name)
    if existing and (existing.get("labels") or {}).get("lowcode-host") == destination:
        sid = existing["id"]
        api.patch(f"/secrets/{sid}", "secret", [{"op": "replace", "path": "/data",
                                                  "value": base64.b64encode(value.encode()).decode()}])
    else:
        if existing:
            api.delete(f"/secrets/{existing['id']}")
        sid = api.post("/secrets", "secret", {"name": item_name, "data": base64.b64encode(value.encode()).decode(),
                                              "labels": {PROJECT_LABEL: project, "lowcode-host": destination}})["id"]
    assign_if_permission_missing(ctx, ROLE_SECRET_READER, "client", identity, "secret", sid, "/secret/read")
    return sid


def connection(api, project: str, body: dict) -> dict:
    base = f"/projects/{project}/connections"
    for c in api.get(base, "connection") or []:
        if c.get("name") == body["name"]:
            api.delete(f"{base}/{c['id']}")
    return api.post(base, "connection", body)


def connections(args, state: dict, api, ctx, project: str, identity: str) -> None:
    pg_sid = secret(api, ctx, project, identity, "l07-source-pg", state["pg_password"], f"{state['pg_ip']}:5432")
    state["pg_secret"] = pg_sid
    pg = connection(api, project, {"name": "l07 ventes (PostgreSQL)", "type": "postgresql", "host": state["pg_ip"],
                                 "database": "source", "schema": "public", "username": "postgres", "secret_id": pg_sid})
    base = f"/projects/{project}/connections/{pg['id']}"
    code, test = api.status("POST", f"{base}/test", "connection-test", {})
    print(f"{'✔' if code == 200 and test.get('ok') else '✘'} PostgreSQL connection test: {code} {test.get('server') if isinstance(test, dict) else test}")
    code, tables = api.status("POST", f"{base}/inspect", "connection-inspection", {})
    names = [o.get("name") for o in (tables or {}).get("objects", [])] if isinstance(tables, dict) else tables
    print(f"{'✔' if code == 200 else '✘'} inspection: objects {names}")
    code, preview = api.status("POST", f"{base}/inspect", "connection-inspection", {"object": "ventes", "limit": 3})
    if isinstance(preview, dict):
        print(f"{'✔' if code == 200 and len(preview.get('rows', [])) == 3 else '✘'} preview of ventes: columns "
              f"{[c['name'] + ':' + c['type'] for c in preview.get('columns', [])]}, {len(preview.get('rows', []))} rows, truncated {preview.get('truncated')}")
    else:
        print(f"✘ preview of ventes: {code} {str(preview)[:200]}")

    sftp_sid = secret(api, ctx, project, identity, "l07-source-sftp", state["sftp_password"], f"{state['sftp_ip']}:22")
    state["sftp_secret"] = sftp_sid
    sf = connection(api, project, {"name": "l07 SFTP upload", "type": "sftp", "host": state["sftp_ip"], "username": "graal",
                                 "secret_id": sftp_sid, "path": "/data"})
    base = f"/projects/{project}/connections/{sf['id']}"
    code, test = api.status("POST", f"{base}/test", "connection-test", {})
    observed = test.get("host_key") if isinstance(test, dict) else None
    print(f"{'✔' if observed and not test.get('ok') else '✘'} SFTP without fingerprint: not authenticated, observed fingerprint {observed}")
    api.patch(base, "connection", [{"op": "add", "path": "/host_key", "value": observed}])
    state["sftp_host_key"] = observed
    code, test = api.status("POST", f"{base}/test", "connection-test", {})
    print(f"{'✔' if isinstance(test, dict) and test.get('ok') else '✘'} pinned SFTP: {code} {test.get('server') if isinstance(test, dict) else test}")
    code, file_path = api.status("POST", f"{base}/inspect", "connection-inspection", {"object": "ventes.csv", "limit": 5})
    if isinstance(file_path, dict):
        print(f"{'✔' if code == 200 and file_path.get('rows') else '✘'} SFTP preview ventes.csv: {[c['name'] for c in file_path.get('columns', [])]}, {len(file_path.get('rows', []))} rows")

    if state.get("hdfs_ip") and "hdfs" in args.steps:
        hd = connection(api, project, {"name": "l07 HDFS", "type": "hdfs", "host": state["hdfs_ip"], "port": 9870,
                                     "rpc_port": 8020, "path": "/data"})
        base = f"/projects/{project}/connections/{hd['id']}"
        code, test = api.status("POST", f"{base}/test", "connection-test", {})
        print(f"{'✔' if isinstance(test, dict) and test.get('ok') else '✘'} test HDFS : {code} {test.get('server') if isinstance(test, dict) else str(test)[:200]}")
        code, file_path = api.status("POST", f"{base}/inspect", "connection-inspection", {"object": "input.csv", "limit": 5})
        print(f"{'✔' if code == 200 and isinstance(file_path, dict) and file_path.get('rows') else '✘'} HDFS preview input.csv: "
              f"{[c['name'] for c in file_path.get('columns', [])] if isinstance(file_path, dict) else str(file_path)[:200]}")
    if state.get("http_ip") and "http" in args.steps:
        ht = connection(api, project, {"name": "l07 API clients", "type": "http", "base_url": f"http://{state['http_ip']}:8080",
                                     "auth_type": "none"})
        base = f"/projects/{project}/connections/{ht['id']}"
        code, test = api.status("POST", f"{base}/test", "connection-test", {})
        print(f"{'✔' if isinstance(test, dict) and test.get('ok') else '✘'} test API REST : {code} {test.get('server') if isinstance(test, dict) else str(test)[:200]}")


# ── 3–7. runs ────────────────────────────────────────────────────────────────────────────────────

def launch(api, job: dict, infra: dict, item_name: str, timeout_s: int) -> tuple[str, str, float]:
    code, run = api.status("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": item_name, "infrastructure_id": infra["id"]})
    if code not in (200, 201) or not isinstance(run, dict):
        return "", f"refused {code} {str(run)[:300]}", 0.0
    t0, state = time.monotonic(), "?"
    while time.monotonic() - t0 < timeout_s:
        lu = api.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
        state = str(lu.get("status") or "?").lower()
        if state in TERMINAL_STATES:
            break
        time.sleep(4)
    return run["id"], state, time.monotonic() - t0


def job_lowcode(api, project: str, model: dict, item_name: str, mode: str, dag: dict) -> dict:
    existing = api.find("/jobs", "job", name=item_name)
    if existing:
        api.delete(f"/jobs/{existing['id']}")
    return api.post(f"/projects/{project}/jobs", "job", {
        "name": item_name, "description": "Proof of lot L07", "identity_id": model["identity_id"],
        "timeout_seconds": 900, "max_retries": 0,
        "options": {"type": "lowcode", "mode": mode, "instance_type": "Standard_Development_D1_v1", "definition": dag},
    })


def sql_source(state: dict, table: str) -> dict:
    return {"type": "sql", "connector": {"type": "sql"}, "object": {
        "type": "jdbc", "url": f"postgresql://{state['pg_ip']}", "db": "source", "schema_db": "public", "table": table,
        "user": "postgres", "password": f"${{secret:{state['pg_secret']}}}"}}


def s3_output(bucket: str, file_or_url_path: str) -> dict:
    # Explicit `overwrite`: without a mode, Spark refuses an existing path on the second run.
    return {"type": "file", "connector": {"type": "s3", "options": {"bucket": bucket, "endpoint": "${AWS_ENDPOINT_URL}"}},
            "object": {"type": "parquet", "path": file_or_url_path, "mode": "overwrite"}}


def dag_sql(state: dict, bucket: str, output: str) -> dict:
    return {"id": "l07-sql", "tasks": [
        {"id": "ventes", "type": "read", "params": sql_source(state, "ventes")},
        {"id": "checks", "type": "expect", "dependency": ["ventes"], "params": {"checks": [
            {"check": "not_null", "column": "region", "severity": "error"},
            {"check": "row_count", "min": 1, "severity": "error"},
            {"check": "between", "column": "amount", "min": 5, "severity": "warning"}]}},
        {"id": "by_region", "type": "aggregation", "dependency": ["checks"], "params": {
            "group_columns": ["region"], "aggregations": [{"type": "sum", "columns": ["amount"]}]}},
        {"id": "write", "type": "write", "dependency": ["by_region"], "params": s3_output(bucket, output)},
    ]}


def dag_cdc(state: dict, slot: str) -> dict:
    """Logical replication of ONE table (pgoutput, bounded micro-batch) → Iceberg in ``merge`` on ``id``.

    No initial snapshot (debt recorded in ``lowcode/CLAUDE.md``): the first run creates the
    publication and the slot; the second applies only what has changed since.
    """
    return {"id": "l07-cdc", "tasks": [
        {"id": "changes", "type": "read", "params": {"type": "cdc", "connector": {"type": "postgresql_cdc", "options": {
            "url": f"postgresql://{state['pg_ip']}", "db": "source", "user": "postgres",
            "password": f"${{secret:{state['pg_secret']}}}", "slot": slot, "publication": f"{slot}_pub",
            "table": "public.clients"}},
            # Explicit types: the Iceberg table takes them, even when created on an empty frame.
            "structure": [{"name": "id", "type": "int64"}, {"name": "nom", "type": "str"}, {"name": "ville", "type": "str"}]}},
        {"id": "mirror", "type": "write", "dependency": ["changes"], "params": {"type": "iceberg",
            "connector": {"type": "iceberg", "options": {"table": f"{slot}_clients"}},
            "object": {"type": "iceberg", "mode": "merge", "keys": ["id"]}}},
    ]}


def dag_sftp(state: dict, bucket: str) -> dict:
    return {"id": "l07-sftp", "tasks": [
        {"id": "depot", "type": "read", "params": {"type": "file", "connector": {"type": "sftp", "options": {
            "host": state["sftp_ip"], "username": "graal", "password": f"${{secret:{state['sftp_secret']}}}",
            "host_key": state["sftp_host_key"]}}, "object": {"type": "csv", "path": "data/ventes", "header": True}}},
        {"id": "write", "type": "write", "dependency": ["depot"], "params": s3_output(bucket, "curated/l07/sftp_ventes")},
    ]}


def dag_hdfs(state: dict, mode: str) -> dict:
    connector = {"type": "hdfs", "options": {"namenode": state["hdfs_ip"], "user": "graal"}}
    return {"id": f"l07-hdfs-{mode}", "tasks": [
        {"id": "read", "type": "read", "params": {"type": "file", "connector": connector,
                                                    "object": {"type": "csv", "header": True, "path": "/data/input"}}},
        {"id": "filter", "type": "filter", "dependency": ["read"], "params": {"type": "greater", "left": "price", "right": "5"}},
        {"id": "write", "type": "write", "dependency": ["filter"], "params": {"type": "file", "connector": connector,
                                                                               "object": {"type": "json", "path": f"/data/output-{mode}"}}},
    ]}


def dag_http(state: dict, bucket: str) -> dict:
    return {"id": "l07-http", "tasks": [
        {"id": "api", "type": "read", "params": {"type": "http", "connector": {"type": "http", "options": {
            "base_url": f"http://{state['http_ip']}:8080", "auth": {"type": "none"}}},
            "object": {"path": "/v1/clients", "records_path": "data"}}},
        {"id": "write", "type": "write", "dependency": ["api"], "params": s3_output(bucket, "curated/l07/api_clients")},
    ]}


def run_proofs(api, job: dict, run_id: str) -> None:
    c, q = api.status("GET", f"/jobs/{job['id']}/runs/{run_id}/quality", "quality")
    tasks = ((job.get("options") or {}).get("definition") or {}).get("tasks") or []
    if not any(t.get("type") == "expect" for t in tasks):
        # A DAG without an `expect` task emits no report: 404 expected, neither success nor failure.
        print(f"· run quality: no check in this DAG (HTTP {c})")
    elif isinstance(q, dict):
        failures = [f"{x.get('check')}({x.get('severity')})" for x in (q.get("report") or {}).get("checks", []) if x.get("status") == "failed"]
        print(f"{'✔' if c == 200 else '✘'} run quality: {q.get('status')} — failing {failures}")
    else:
        print(f"✘ run quality: {c} {str(q)[:200]}")
    c, ev = api.status("GET", f"/jobs/{job['id']}/runs/{run_id}/lineage", "lineage")
    if isinstance(ev, list) and ev:
        e = ev[-1]
        outputs = e.get("outputs") or []
        print(f"{'✔' if c == 200 else '✘'} OpenLineage: {len(ev)} event(s) {e.get('eventType')}, inputs "
              f"{[i.get('namespace') + '/' + i.get('name') for i in e.get('inputs') or []]}, outputs {[o.get('name') for o in outputs]}")
        if outputs:
            o = outputs[0]
            c2, g = api.status("GET", f"/lineage/graph?namespace={o['namespace']}&name={o['name']}", "lineage")
            if isinstance(g, dict):
                cols = [f"{x['from_field']}→{x['to_field']}({x.get('transformation')})" for x in g.get("columns", [])]
                print(f"{'✔' if c2 == 200 and cols else '✘'} graph: {len(g.get('nodes', []))} nodes, column lineage {cols}")
            c3, t = api.status("GET", f"/tables?search={o['name'].rsplit('/', 1)[-1]}", "table")
            print(f"{'✔' if c3 == 200 and t else '✘'} catalogue : {[(x.get('layer'), x.get('table'), x.get('quality_status')) for x in (t or [])][:3]}")
    else:
        print(f"✘ OpenLineage of the run: {c} {str(ev)[:200]}")


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8080")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--cluster", default="k3d-graal")
    p.add_argument("--steps", default="sources,connections,sql,pyspark,preview,cdc,sftp,hdfs,http")
    p.add_argument("--timeout-s", type=int, default=600)
    args = p.parse_args()
    steps = set(args.steps.split(","))

    cfg = config.load(args.api, args.tenant, None)
    ctx = build(cfg, Options(), lambda _m: None)
    execute(ctx, "verify", STEPS)
    api = ctx.api_user
    model = api.find("/jobs", "job", name=JOB_NAME)
    infra = api.find("/infrastructures", "infrastructure", name=INFRA_NAME)
    # The bucket is read as the administrator (claire does not have Bucket Reader); the PHYSICAL S3 bucket is
    # created if missing (`seed.py --without-data` does not touch S3).
    bucket = ctx.api_admin_user.find("/buckets", "bucket", name=cfg.bucket)
    if bucket and not ctx.storage.bucket_exists(cfg.bucket):
        ctx.storage.make_bucket(cfg.bucket)
        print(f"✔ S3 bucket {cfg.bucket} created")
    if not model or not infra or not bucket:
        print("✘ job, infrastructure or bucket of the demo missing — run seed.py first")
        return 1
    project, identity = model["project_id"], model["identity_id"]
    state = load_state()
    ok = True

    if "sources" in steps:
        sources(args, state)
        keep_state(state)
    if "connections" in steps:
        connections(args, state, api, ctx, project, identity)
        keep_state(state)

    for mode, step in (("pandas", "sql"), ("pyspark", "pyspark")):
        if step not in steps:
            continue
        job = job_lowcode(api, project, model, f"l07_sql_{mode}", mode, dag_sql(state, bucket["name"], f"curated/l07/sales_by_region_{mode}"))
        run_id, end_at, duration = launch(api, job, infra, f"proof L07 SQL {mode}", args.timeout_s)
        print(f"{'✔' if end_at in ('complete', 'completed') else '✘'} run {mode} {run_id} '{end_at}' in {duration:.0f} s (PostgreSQL SQL → expect → aggregation → S3 Parquet)")
        ok &= end_at in ("complete", "completed")
        if run_id:
            print(f"   logs: kubectl --context {args.cluster} -n graal-run logs -l graal.systems/run-id={run_id} --all-containers")
            run_proofs(api, job, run_id)
        state[f"job_{mode}"] = job["id"]
        state[f"run_{mode}"] = run_id

    if "preview" in steps:
        job = api.find("/jobs", "job", name="l07_sql_pandas")
        code, pv = api.status("POST", f"/jobs/{job['id']}/previews", "preview", {"task": "by_region", "limit": 10,
                                                                                    "infrastructure_id": infra["id"]})
        print(f"{'✔' if code == 202 else '✘'} preview launched: {code} run {pv.get('run_id') if isinstance(pv, dict) else str(pv)[:200]}")
        if isinstance(pv, dict) and pv.get("id"):
            t0, lu = time.monotonic(), pv
            while time.monotonic() - t0 < args.timeout_s and lu.get("status") not in ("complete", "failed"):
                time.sleep(4)
                lu = api.get(f"/jobs/{job['id']}/previews/{pv['id']}", "preview") or {}
            res = lu.get("result") or {}
            print(f"{'✔' if lu.get('status') == 'complete' else '✘'} preview '{lu.get('status')}' in {time.monotonic() - t0:.0f} s: "
                  f"{[c.get('name') for c in res.get('columns', [])]} {res.get('rows')} {lu.get('error') or ''}")
            ok &= lu.get("status") == "complete"

    if "cdc" in steps:
        # New slot and new Iceberg table: the old one (`l07_clients`) had been created with the
        # schema of an EMPTY frame without `structure`, everything as text (CDC failing on 2026-10-11).
        slot = "l07_cdc2"
        dag = dag_cdc(state, slot)
        # The Iceberg write goes through the façade with a run token: the job identity must be able to
        # write to the tenant's catalog (Catalog Contributor, `/catalog/edit`).
        assign_if_permission_missing(ctx, ROLE_CATALOG_CONTRIBUTOR, "client", identity, "tenant", cfg.tenant, "/catalog/edit")
        job = job_lowcode(api, project, model, "l07_cdc_clients", "pandas", dag)
        r1, f1, d1 = launch(api, job, infra, "CDC 1 (initial snapshot + changes)", args.timeout_s)
        print(f"{'✔' if f1 in ('complete', 'completed') else '✘'} CDC run 1 {r1} '{f1}' in {d1:.0f} s")
        # Replayable: an insert of a new id, an update, a delete of an existing row.
        new_row = psql("insert into clients select coalesce(max(id), 0) + 1, 'Camille', 'Lyon' from clients returning id", state)
        psql("update clients set ville = 'Rennes ' || to_char(now(), 'HH24:MI:SS') where id = 1", state)
        retire = psql("delete from clients where id = (select min(id) from clients where id > 1 and id <> "
                      f"{int(new_row.split()[0])}) returning id", state)
        print(f"   source: +{new_row.split()[0]}, id 1 updated, -{retire.split()[0] if retire else '∅'}")
        r2, f2, d2 = launch(api, job, infra, "CDC 2 (delta)", args.timeout_s)
        print(f"{'✔' if f2 in ('complete', 'completed') else '✘'} CDC run 2 {r2} '{f2}' in {d2:.0f} s (1 insert, 1 update, 1 delete)")
        ok &= f1 in ("complete", "completed") and f2 in ("complete", "completed")
        slot_lsn = psql(f"select confirmed_flush_lsn from pg_replication_slots where slot_name='{slot}'", state)
        print(f"   slot {slot} acknowledged up to {slot_lsn}")
        for r in (r1, r2):
            if r:
                print(f"   logs: kubectl --context {args.cluster} -n graal-run logs -l graal.systems/run-id={r} --all-containers")

    if "sftp" in steps:
        dag = dag_sftp(state, bucket["name"])
        job = job_lowcode(api, project, model, "l07_sftp", "pandas", dag)
        run_id, end_at, duration = launch(api, job, infra, "proof L07 SFTP", args.timeout_s)
        print(f"{'✔' if end_at in ('complete', 'completed') else '✘'} SFTP run {run_id} '{end_at}' in {duration:.0f} s (CSV over pinned SFTP → S3 Parquet)")
        ok &= end_at in ("complete", "completed")
        if run_id:
            run_proofs(api, job, run_id)

    if "hdfs" in steps:
        for mode in ("pandas", "pyspark"):
            job = job_lowcode(api, project, model, f"l07_hdfs_{mode}", mode, dag_hdfs(state, mode))
            run_id, end_at, duration = launch(api, job, infra, f"proof L07 HDFS {mode}", args.timeout_s)
            print(f"{'✔' if end_at in ('complete', 'completed') else '✘'} run HDFS {mode} {run_id} '{end_at}' in {duration:.0f} s (read CSV from HDFS → filter → JSON to HDFS)")
            ok &= end_at in ("complete", "completed")
            output = subprocess.run(["docker", "exec", "-e", "HADOOP_CONF_DIR=/tmp/conf", SRC_HDFS, "hdfs", "dfs", "-ls", "-R", f"/data/output-{mode}*"],
                                    capture_output=True, text=True).stdout.strip().replace("\n", " | ")
            print(f"   HDFS after the run: {output[:400]}")

    if "http" in steps:
        job = job_lowcode(api, project, model, "l07_api_rest", "pandas", dag_http(state, bucket["name"]))
        run_id, end_at, duration = launch(api, job, infra, "proof L07 REST API", args.timeout_s)
        print(f"{'✔' if end_at in ('complete', 'completed') else '✘'} REST API run {run_id} '{end_at}' in {duration:.0f} s (GET /v1/clients → Parquet S3)")
        ok &= end_at in ("complete", "completed")
        if run_id:
            run_proofs(api, job, run_id)

    keep_state(state)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
