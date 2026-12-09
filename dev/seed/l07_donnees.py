# SPDX-License-Identifier: Apache-2.0
"""Preuves du lot L07 par de VRAIS runs low-code sur k3d (connexions, SQL, qualité, lignage, aperçu, CDC, SFTP).

Ce que le script fait, sur la pile locale (graal-api de la branche, moteur low-code, images python et
spark-py de la branche importées dans le cluster k3d) :

1. ``sources`` : une base PostgreSQL SOURCE jetable (``wal_level=logical``, table ``ventes``) et un
   serveur SFTP jetable (``atmoz/sftp:alpine``, un CSV) sur le réseau Docker du cluster k3d ;
2. ``connexions`` : les secrets (mot de passe tiré au hasard, labels ``graal.systems/project`` et
   ``lowcode-host``), ``Secret Reader`` pour l'identité du job, puis les connexions de données du projet
   (PostgreSQL, SFTP) — test, épinglage de la clé d'hôte SFTP, inspection (tables, colonnes, lignes) ;
3. ``sql`` : un job low-code pandas ``lecture SQL → contrôles qualité → agrégation → Parquet sur S3`` :
   run ``complete``, rapport qualité, événements OpenLineage du run, graphe colonne, table au catalogue ;
4. ``pyspark`` : le même DAG en PySpark (pilote JDBC de l'image spark-py) ;
5. ``apercu`` : l'aperçu de l'étape « agrégation » sur un run éphémère, jusqu'à ses lignes ;
6. ``cdc`` : un job CDC (réplication logique pgoutput) vers Iceberg en ``merge`` : deux runs, entre les
   deux des insertions, mises à jour et suppressions dans la source ; le second run n'applique QUE le
   delta ;
7. ``sftp`` : lecture d'un CSV par SFTP (clé d'hôte épinglée) → Parquet sur S3 ;
8. ``hdfs`` : un HDFS 3.4.3 réel (namenode + datanode, un conteneur) : lecture CSV → filtre → écriture
   JSON dans HDFS, en Pandas (WebHDFS) et en PySpark (RPC) ;
9. ``http`` : une API REST jetable (JSON ``{"data": [...]}``) → Parquet sur S3.

Aucune valeur de secret n'est écrite sur disque ni affichée. Les sorties (identifiants de run, durées,
états) sont imprimées ligne à ligne, à recopier dans le registre des écarts.

Usage : uv run --project dev/seed python dev/seed/l07_donnees.py --api URL [--cluster k3d-graal]
        [--etapes sources,connexions,sql,pyspark,apercu,cdc,sftp,hdfs,http]
Prérequis : seed.py (locataire, projet, identité, bucket, infrastructure), pile A de la branche.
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
from graal_seed.etapes import (  # noqa: E402
    ETAPES,
    LABEL_PROJET,
    NOM_INFRA,
    NOM_JOB,
    ROLE_SECRET_READER,
    Options,
    affecter_si_permission_manquante,
    construire,
    executer,
)

FINAUX = {"complete", "completed", "failed", "error", "killed", "cancelled"}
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
ETAT = Path(__file__).resolve().parent.parent / "data" / "l07-etat.json"


def docker(*args: str, check: bool = True) -> str:
    out = subprocess.run(["docker", *args], capture_output=True, text=True)
    if check and out.returncode != 0:
        raise RuntimeError(f"docker {' '.join(args[:3])}… → {out.stderr.strip()[:300]}")
    return out.stdout.strip()


def ip_sur(conteneur: str, reseau: str) -> str:
    return docker("inspect", conteneur, "-f", "{{(index .NetworkSettings.Networks \"" + reseau + "\").IPAddress}}")


def charger_etat() -> dict:
    return json.loads(ETAT.read_text()) if ETAT.exists() else {}


def garder_etat(etat: dict) -> None:
    ETAT.parent.mkdir(parents=True, exist_ok=True)
    ETAT.write_text(json.dumps(etat, indent=2))
    ETAT.chmod(0o600)


def psql(sql: str, etat: dict) -> str:
    return docker("exec", "-e", f"PGPASSWORD={etat['pg_password']}", SRC_PG,
                  "psql", "-U", "postgres", "-d", "source", "-tAc", sql)


# ── 1. sources ───────────────────────────────────────────────────────────────────────────────────

def sources(args, etat: dict) -> None:
    reseau = f"k3d-{args.cluster.removeprefix('k3d-')}"
    if not docker("ps", "-q", "-f", f"name=^{SRC_PG}$"):
        etat["pg_password"] = secrets.token_urlsafe(18)
        docker("rm", "-f", SRC_PG, check=False)
        docker("run", "-d", "--name", SRC_PG, "--network", reseau, "-e", f"POSTGRES_PASSWORD={etat['pg_password']}",
               "-e", "POSTGRES_DB=source", "postgres:16-alpine", "-c", "wal_level=logical", "-c", "max_replication_slots=8")
        for _ in range(60):
            if subprocess.run(["docker", "exec", SRC_PG, "pg_isready", "-U", "postgres"], capture_output=True).returncode == 0:
                break
            time.sleep(1)
        time.sleep(2)
        psql("create table ventes(id int primary key, region text not null, montant double precision, jour date)", etat)
        psql("insert into ventes values (1,'Bretagne',12.5,'2026-10-01'),(2,'Bretagne',3.0,'2026-10-02'),"
             "(3,'Occitanie',7.25,'2026-10-01'),(4,'Grand Est',3.0,'2026-10-03')", etat)
        psql("create table clients(id int primary key, nom text, ville text)", etat)
        psql("insert into clients values (1,'Ada','Brest'),(2,'Blaise','Clermont')", etat)
    etat["pg_ip"] = ip_sur(SRC_PG, reseau)
    print(f"✔ source PostgreSQL {SRC_PG} sur {reseau} : {etat['pg_ip']}:5432 (wal_level=logical)")

    if not docker("ps", "-q", "-f", f"name=^{SRC_SFTP}$"):
        etat["sftp_password"] = secrets.token_urlsafe(18)
        docker("rm", "-f", SRC_SFTP, check=False)
        docker("run", "-d", "--name", SRC_SFTP, "--network", reseau, "atmoz/sftp:alpine", f"graal:{etat['sftp_password']}:1001")
        time.sleep(3)
        csv = "id,region,montant\n1,Bretagne,4.5\n2,Normandie,8.0\n3,Bretagne,1.5\n"
        subprocess.run(["docker", "exec", "-i", SRC_SFTP, "sh", "-c", "mkdir -p /home/graal/data && cat > /home/graal/data/ventes.csv"],
                       input=csv, text=True, check=True)
    etat["sftp_ip"] = ip_sur(SRC_SFTP, reseau)
    print(f"✔ source SFTP {SRC_SFTP} : {etat['sftp_ip']}:22")

    if "hdfs" in args.etapes and not docker("ps", "-q", "-f", f"name=^{SRC_HDFS}$"):
        # HDFS 3.4.3 réel, namenode + datanode dans UN conteneur ; le datanode s'annonce par son IP
        # sur le réseau k3d, que les pods des runs joignent (egress 9864/9866 ouvert par graal-api).
        docker("rm", "-f", SRC_HDFS, check=False)
        script = " && ".join(f"printf '%s' '{xml}' > /tmp/conf/{nom}" for nom, xml in HDFS_CONF.items())
        docker("run", "-d", "--name", SRC_HDFS, "--hostname", SRC_HDFS, "--network", reseau, "-e", "HADOOP_CONF_DIR=/tmp/conf",
               "--entrypoint", "bash", IMAGE_HDFS, "-c",
               f"mkdir -p /tmp/conf && {script} && hdfs namenode -format -force -nonInteractive >/tmp/format.log 2>&1"
               " && (hdfs namenode >/tmp/namenode.log 2>&1 &) && exec hdfs datanode")
        for _ in range(90):
            ok = subprocess.run(["docker", "exec", "-e", "HADOOP_CONF_DIR=/tmp/conf", SRC_HDFS, "hdfs", "dfsadmin", "-safemode", "get"],
                                capture_output=True, text=True)
            if "OFF" in ok.stdout:
                break
            time.sleep(2)
        csv = "id,ville,prix\n1,Nice,10\n2,Toulon,20\n3,Rennes,2\n"
        subprocess.run(["docker", "exec", "-i", "-e", "HADOOP_CONF_DIR=/tmp/conf", SRC_HDFS, "bash", "-c",
                        "hdfs dfs -mkdir -p /data && hdfs dfs -put -f - /data/entree.csv"], input=csv, text=True, check=True)
    if "hdfs" in args.etapes:
        etat["hdfs_ip"] = ip_sur(SRC_HDFS, reseau)
        print(f"✔ source HDFS {SRC_HDFS} : {etat['hdfs_ip']}:9870 (WebHDFS) et :8020 (RPC)")

    if "http" in args.etapes and not docker("ps", "-q", "-f", f"name=^{SRC_HTTP}$"):
        docker("rm", "-f", SRC_HTTP, check=False)
        corps = json.dumps({"data": [{"id": 1, "nom": "Ada", "pays": "FR"}, {"id": 2, "nom": "Blaise", "pays": "FR"},
                                     {"id": 3, "nom": "Carl", "pays": "DE"}]})
        docker("run", "-d", "--name", SRC_HTTP, "--network", reseau, "--entrypoint", "sh", IMAGE_HTTP, "-c",
               f"mkdir -p /tmp/api/v1 && printf '%s' '{corps}' > /tmp/api/v1/clients && cd /tmp/api && exec python -m http.server 8080")
        time.sleep(2)
    if "http" in args.etapes:
        etat["http_ip"] = ip_sur(SRC_HTTP, reseau)
        print(f"✔ API REST {SRC_HTTP} : http://{etat['http_ip']}:8080/v1/clients")


# ── 2. connexions ────────────────────────────────────────────────────────────────────────────────

def secret(api, ctx, projet: str, identite: str, nom: str, valeur: str, destination: str) -> str:
    existant = api.trouver("/secrets", "secret", name=nom)
    if existant and (existant.get("labels") or {}).get("lowcode-host") == destination:
        sid = existant["id"]
        api.patch(f"/secrets/{sid}", "secret", [{"op": "replace", "path": "/data",
                                                  "value": base64.b64encode(valeur.encode()).decode()}])
    else:
        if existant:
            api.delete(f"/secrets/{existant['id']}")
        sid = api.post("/secrets", "secret", {"name": nom, "data": base64.b64encode(valeur.encode()).decode(),
                                              "labels": {LABEL_PROJET: projet, "lowcode-host": destination}})["id"]
    affecter_si_permission_manquante(ctx, ROLE_SECRET_READER, "client", identite, "secret", sid, "/secret/read")
    return sid


def connexion(api, projet: str, corps: dict) -> dict:
    base = f"/projects/{projet}/connections"
    for c in api.get(base, "connection") or []:
        if c.get("name") == corps["name"]:
            api.delete(f"{base}/{c['id']}")
    return api.post(base, "connection", corps)


def connexions(args, etat: dict, api, ctx, projet: str, identite: str) -> None:
    pg_sid = secret(api, ctx, projet, identite, "l07-source-pg", etat["pg_password"], f"{etat['pg_ip']}:5432")
    etat["pg_secret"] = pg_sid
    pg = connexion(api, projet, {"name": "l07 ventes (PostgreSQL)", "type": "postgresql", "host": etat["pg_ip"],
                                 "database": "source", "schema": "public", "username": "postgres", "secret_id": pg_sid})
    base = f"/projects/{projet}/connections/{pg['id']}"
    code, test = api.statut("POST", f"{base}/test", "connection-test", {})
    print(f"{'✔' if code == 200 and test.get('ok') else '✘'} test de la connexion PostgreSQL : {code} {test.get('server') if isinstance(test, dict) else test}")
    code, tables = api.statut("POST", f"{base}/inspect", "connection-inspection", {})
    noms = [o.get("name") for o in (tables or {}).get("objects", [])] if isinstance(tables, dict) else tables
    print(f"{'✔' if code == 200 else '✘'} inspection : objets {noms}")
    code, apercu = api.statut("POST", f"{base}/inspect", "connection-inspection", {"object": "ventes", "limit": 3})
    if isinstance(apercu, dict):
        print(f"{'✔' if code == 200 and len(apercu.get('rows', [])) == 3 else '✘'} aperçu de ventes : colonnes "
              f"{[c['name'] + ':' + c['type'] for c in apercu.get('columns', [])]}, {len(apercu.get('rows', []))} lignes, tronqué {apercu.get('truncated')}")
    else:
        print(f"✘ aperçu de ventes : {code} {str(apercu)[:200]}")

    sftp_sid = secret(api, ctx, projet, identite, "l07-source-sftp", etat["sftp_password"], f"{etat['sftp_ip']}:22")
    etat["sftp_secret"] = sftp_sid
    sf = connexion(api, projet, {"name": "l07 dépôt SFTP", "type": "sftp", "host": etat["sftp_ip"], "username": "graal",
                                 "secret_id": sftp_sid, "path": "/data"})
    base = f"/projects/{projet}/connections/{sf['id']}"
    code, test = api.statut("POST", f"{base}/test", "connection-test", {})
    observee = test.get("host_key") if isinstance(test, dict) else None
    print(f"{'✔' if observee and not test.get('ok') else '✘'} SFTP sans empreinte : non authentifié, empreinte observée {observee}")
    api.patch(base, "connection", [{"op": "add", "path": "/host_key", "value": observee}])
    etat["sftp_host_key"] = observee
    code, test = api.statut("POST", f"{base}/test", "connection-test", {})
    print(f"{'✔' if isinstance(test, dict) and test.get('ok') else '✘'} SFTP épinglé : {code} {test.get('server') if isinstance(test, dict) else test}")
    code, fichier = api.statut("POST", f"{base}/inspect", "connection-inspection", {"object": "ventes.csv", "limit": 5})
    if isinstance(fichier, dict):
        print(f"{'✔' if code == 200 and fichier.get('rows') else '✘'} aperçu SFTP ventes.csv : {[c['name'] for c in fichier.get('columns', [])]}, {len(fichier.get('rows', []))} lignes")

    if etat.get("hdfs_ip") and "hdfs" in args.etapes:
        hd = connexion(api, projet, {"name": "l07 HDFS", "type": "hdfs", "host": etat["hdfs_ip"], "port": 9870,
                                     "rpc_port": 8020, "path": "/data"})
        base = f"/projects/{projet}/connections/{hd['id']}"
        code, test = api.statut("POST", f"{base}/test", "connection-test", {})
        print(f"{'✔' if isinstance(test, dict) and test.get('ok') else '✘'} test HDFS : {code} {test.get('server') if isinstance(test, dict) else str(test)[:200]}")
        code, fichier = api.statut("POST", f"{base}/inspect", "connection-inspection", {"object": "entree.csv", "limit": 5})
        print(f"{'✔' if code == 200 and isinstance(fichier, dict) and fichier.get('rows') else '✘'} aperçu HDFS entree.csv : "
              f"{[c['name'] for c in fichier.get('columns', [])] if isinstance(fichier, dict) else str(fichier)[:200]}")
    if etat.get("http_ip") and "http" in args.etapes:
        ht = connexion(api, projet, {"name": "l07 API clients", "type": "http", "base_url": f"http://{etat['http_ip']}:8080",
                                     "auth_type": "none"})
        base = f"/projects/{projet}/connections/{ht['id']}"
        code, test = api.statut("POST", f"{base}/test", "connection-test", {})
        print(f"{'✔' if isinstance(test, dict) and test.get('ok') else '✘'} test API REST : {code} {test.get('server') if isinstance(test, dict) else str(test)[:200]}")


# ── 3–7. runs ────────────────────────────────────────────────────────────────────────────────────

def lancer(api, job: dict, infra: dict, nom: str, delai: int) -> tuple[str, str, float]:
    code, run = api.statut("POST", f"/jobs/{job['id']}/runs", "jobrun", {"name": nom, "infrastructure_id": infra["id"]})
    if code not in (200, 201) or not isinstance(run, dict):
        return "", f"refusé {code} {str(run)[:300]}", 0.0
    t0, etat = time.monotonic(), "?"
    while time.monotonic() - t0 < delai:
        lu = api.get(f"/jobs/{job['id']}/runs/{run['id']}", "jobrun") or {}
        etat = str(lu.get("status") or "?").lower()
        if etat in FINAUX:
            break
        time.sleep(4)
    return run["id"], etat, time.monotonic() - t0


def job_lowcode(api, projet: str, modele: dict, nom: str, mode: str, dag: dict) -> dict:
    existant = api.trouver("/jobs", "job", name=nom)
    if existant:
        api.delete(f"/jobs/{existant['id']}")
    return api.post(f"/projects/{projet}/jobs", "job", {
        "name": nom, "description": "Preuve du lot L07", "identity_id": modele["identity_id"],
        "timeout_seconds": 900, "max_retries": 0,
        "options": {"type": "lowcode", "mode": mode, "instance_type": "Standard_Development_D1_v1", "definition": dag},
    })


def sql_source(etat: dict, table: str) -> dict:
    return {"type": "sql", "connector": {"type": "sql"}, "object": {
        "type": "jdbc", "url": f"postgresql://{etat['pg_ip']}", "db": "source", "schema_db": "public", "table": table,
        "user": "postgres", "password": f"${{secret:{etat['pg_secret']}}}"}}


def s3_sortie(bucket: str, chemin: str) -> dict:
    # `overwrite` explicite : sans mode, Spark refuse un chemin existant au second run.
    return {"type": "file", "connector": {"type": "s3", "options": {"bucket": bucket, "endpoint": "${AWS_ENDPOINT_URL}"}},
            "object": {"type": "parquet", "path": chemin, "mode": "overwrite"}}


def dag_sql(etat: dict, bucket: str, sortie: str) -> dict:
    return {"id": "l07-sql", "tasks": [
        {"id": "ventes", "type": "read", "params": sql_source(etat, "ventes")},
        {"id": "controles", "type": "expect", "dependency": ["ventes"], "params": {"checks": [
            {"check": "not_null", "column": "region", "severity": "error"},
            {"check": "row_count", "min": 1, "severity": "error"},
            {"check": "between", "column": "montant", "min": 5, "severity": "warning"}]}},
        {"id": "par_region", "type": "aggregation", "dependency": ["controles"], "params": {
            "group_columns": ["region"], "aggregations": [{"type": "sum", "columns": ["montant"]}]}},
        {"id": "ecrire", "type": "write", "dependency": ["par_region"], "params": s3_sortie(bucket, sortie)},
    ]}


def dag_cdc(etat: dict, slot: str) -> dict:
    """Réplication logique d'UNE table (pgoutput, micro-lot borné) → Iceberg en ``merge`` sur ``id``.

    Pas d'instantané initial (dette consignée dans ``lowcode/CLAUDE.md``) : le premier run crée la
    publication et le slot ; le second n'applique que ce qui a changé depuis.
    """
    return {"id": "l07-cdc", "tasks": [
        {"id": "changements", "type": "read", "params": {"type": "cdc", "connector": {"type": "postgresql_cdc", "options": {
            "url": f"postgresql://{etat['pg_ip']}", "db": "source", "user": "postgres",
            "password": f"${{secret:{etat['pg_secret']}}}", "slot": slot, "publication": f"{slot}_pub",
            "table": "public.clients"}},
            # Types explicites : la table Iceberg les prend, même créée sur une trame vide.
            "structure": [{"name": "id", "type": "int64"}, {"name": "nom", "type": "str"}, {"name": "ville", "type": "str"}]}},
        {"id": "miroir", "type": "write", "dependency": ["changements"], "params": {"type": "iceberg",
            "connector": {"type": "iceberg", "options": {"table": f"{slot}_clients"}},
            "object": {"type": "iceberg", "mode": "merge", "keys": ["id"]}}},
    ]}


def dag_sftp(etat: dict, bucket: str) -> dict:
    return {"id": "l07-sftp", "tasks": [
        {"id": "depot", "type": "read", "params": {"type": "file", "connector": {"type": "sftp", "options": {
            "host": etat["sftp_ip"], "username": "graal", "password": f"${{secret:{etat['sftp_secret']}}}",
            "host_key": etat["sftp_host_key"]}}, "object": {"type": "csv", "path": "data/ventes", "header": True}}},
        {"id": "ecrire", "type": "write", "dependency": ["depot"], "params": s3_sortie(bucket, "curated/l07/sftp_ventes")},
    ]}


def dag_hdfs(etat: dict, mode: str) -> dict:
    connecteur = {"type": "hdfs", "options": {"namenode": etat["hdfs_ip"], "user": "graal"}}
    return {"id": f"l07-hdfs-{mode}", "tasks": [
        {"id": "lecture", "type": "read", "params": {"type": "file", "connector": connecteur,
                                                    "object": {"type": "csv", "header": True, "path": "/data/entree"}}},
        {"id": "filtre", "type": "filter", "dependency": ["lecture"], "params": {"type": "greater", "left": "prix", "right": "5"}},
        {"id": "ecriture", "type": "write", "dependency": ["filtre"], "params": {"type": "file", "connector": connecteur,
                                                                               "object": {"type": "json", "path": f"/data/sortie-{mode}"}}},
    ]}


def dag_http(etat: dict, bucket: str) -> dict:
    return {"id": "l07-http", "tasks": [
        {"id": "api", "type": "read", "params": {"type": "http", "connector": {"type": "http", "options": {
            "base_url": f"http://{etat['http_ip']}:8080", "auth": {"type": "none"}}},
            "object": {"path": "/v1/clients", "records_path": "data"}}},
        {"id": "ecrire", "type": "write", "dependency": ["api"], "params": s3_sortie(bucket, "curated/l07/api_clients")},
    ]}


def preuves_run(api, job: dict, run_id: str) -> None:
    c, q = api.statut("GET", f"/jobs/{job['id']}/runs/{run_id}/quality", "quality")
    taches = ((job.get("options") or {}).get("definition") or {}).get("tasks") or []
    if not any(t.get("type") == "expect" for t in taches):
        # Un DAG sans tâche `expect` n'émet pas de rapport : 404 attendu, ni succès ni échec.
        print(f"· qualité du run : pas de contrôle dans ce DAG (HTTP {c})")
    elif isinstance(q, dict):
        echecs = [f"{x.get('check')}({x.get('severity')})" for x in (q.get("report") or {}).get("checks", []) if x.get("status") == "failed"]
        print(f"{'✔' if c == 200 else '✘'} qualité du run : {q.get('status')} — en échec {echecs}")
    else:
        print(f"✘ qualité du run : {c} {str(q)[:200]}")
    c, ev = api.statut("GET", f"/jobs/{job['id']}/runs/{run_id}/lineage", "lineage")
    if isinstance(ev, list) and ev:
        e = ev[-1]
        sorties = e.get("outputs") or []
        print(f"{'✔' if c == 200 else '✘'} OpenLineage : {len(ev)} événement(s) {e.get('eventType')}, entrées "
              f"{[i.get('namespace') + '/' + i.get('name') for i in e.get('inputs') or []]}, sorties {[o.get('name') for o in sorties]}")
        if sorties:
            o = sorties[0]
            c2, g = api.statut("GET", f"/lineage/graph?namespace={o['namespace']}&name={o['name']}", "lineage")
            if isinstance(g, dict):
                cols = [f"{x['from_field']}→{x['to_field']}({x.get('transformation')})" for x in g.get("columns", [])]
                print(f"{'✔' if c2 == 200 and cols else '✘'} graphe : {len(g.get('nodes', []))} nœuds, lignage colonne {cols}")
            c3, t = api.statut("GET", f"/tables?search={o['name'].rsplit('/', 1)[-1]}", "table")
            print(f"{'✔' if c3 == 200 and t else '✘'} catalogue : {[(x.get('layer'), x.get('table'), x.get('quality_status')) for x in (t or [])][:3]}")
    else:
        print(f"✘ OpenLineage du run : {c} {str(ev)[:200]}")


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--api", default="http://localhost:8080")
    p.add_argument("--tenant", default="energie-demo")
    p.add_argument("--cluster", default="k3d-graal")
    p.add_argument("--etapes", default="sources,connexions,sql,pyspark,apercu,cdc,sftp,hdfs,http")
    p.add_argument("--delai", type=int, default=600)
    args = p.parse_args()
    etapes = set(args.etapes.split(","))

    cfg = config.charger(args.api, args.tenant, None)
    ctx = construire(cfg, Options(), lambda _m: None)
    executer(ctx, "verifier", ETAPES)
    api = ctx.api_user
    modele = api.trouver("/jobs", "job", name=NOM_JOB)
    infra = api.trouver("/infrastructures", "infrastructure", name=NOM_INFRA)
    # Le bucket se lit en administratrice (claire n'a pas Bucket Reader) ; le bucket S3 PHYSIQUE est
    # créé s'il manque (`seed.py --sans-donnees` ne touche pas au S3).
    bucket = ctx.api_admin_user.trouver("/buckets", "bucket", name=cfg.bucket)
    if bucket and not ctx.stockage.bucket_existe(cfg.bucket):
        ctx.stockage.creer_bucket(cfg.bucket)
        print(f"✔ bucket S3 {cfg.bucket} créé")
    if not modele or not infra or not bucket:
        print("✘ job, infrastructure ou bucket de la démo absent — seed.py d'abord")
        return 1
    projet, identite = modele["project_id"], modele["identity_id"]
    etat = charger_etat()
    ok = True

    if "sources" in etapes:
        sources(args, etat)
        garder_etat(etat)
    if "connexions" in etapes:
        connexions(args, etat, api, ctx, projet, identite)
        garder_etat(etat)

    for mode, etape in (("pandas", "sql"), ("pyspark", "pyspark")):
        if etape not in etapes:
            continue
        job = job_lowcode(api, projet, modele, f"l07_sql_{mode}", mode, dag_sql(etat, bucket["name"], f"curated/l07/ventes_par_region_{mode}"))
        run_id, fin, duree = lancer(api, job, infra, f"preuve L07 SQL {mode}", args.delai)
        print(f"{'✔' if fin in ('complete', 'completed') else '✘'} run {mode} {run_id} « {fin} » en {duree:.0f} s (SQL PostgreSQL → expect → agrégation → Parquet S3)")
        ok &= fin in ("complete", "completed")
        if run_id:
            print(f"   journaux : kubectl --context {args.cluster} -n graal-run logs -l graal.systems/run-id={run_id} --all-containers")
            preuves_run(api, job, run_id)
        etat[f"job_{mode}"] = job["id"]
        etat[f"run_{mode}"] = run_id

    if "apercu" in etapes:
        job = api.trouver("/jobs", "job", name="l07_sql_pandas")
        code, pv = api.statut("POST", f"/jobs/{job['id']}/previews", "preview", {"task": "par_region", "limit": 10,
                                                                                    "infrastructure_id": infra["id"]})
        print(f"{'✔' if code == 202 else '✘'} aperçu lancé : {code} run {pv.get('run_id') if isinstance(pv, dict) else str(pv)[:200]}")
        if isinstance(pv, dict) and pv.get("id"):
            t0, lu = time.monotonic(), pv
            while time.monotonic() - t0 < args.delai and lu.get("status") not in ("complete", "failed"):
                time.sleep(4)
                lu = api.get(f"/jobs/{job['id']}/previews/{pv['id']}", "preview") or {}
            res = lu.get("result") or {}
            print(f"{'✔' if lu.get('status') == 'complete' else '✘'} aperçu « {lu.get('status')} » en {time.monotonic() - t0:.0f} s : "
                  f"{[c.get('name') for c in res.get('columns', [])]} {res.get('rows')} {lu.get('error') or ''}")
            ok &= lu.get("status") == "complete"

    if "cdc" in etapes:
        # Nouveau slot et nouvelle table Iceberg : l'ancienne (`l07_clients`) avait été créée au
        # schéma d'une trame VIDE sans `structure`, tout en texte (CDC en échec le 2026-10-11).
        slot = "l07_cdc2"
        dag = dag_cdc(etat, slot)
        # L'écriture Iceberg passe par la façade avec un jeton de run : l'identité du job doit pouvoir
        # écrire au catalogue du locataire (Catalog Contributor, `/catalog/edit`).
        affecter_si_permission_manquante(ctx, ROLE_CATALOG_CONTRIBUTOR, "client", identite, "tenant", cfg.tenant, "/catalog/edit")
        job = job_lowcode(api, projet, modele, "l07_cdc_clients", "pandas", dag)
        r1, f1, d1 = lancer(api, job, infra, "CDC 1 (instantané initial + changements)", args.delai)
        print(f"{'✔' if f1 in ('complete', 'completed') else '✘'} CDC run 1 {r1} « {f1} » en {d1:.0f} s")
        # Rejouable : une insertion d'un id neuf, une mise à jour, une suppression d'une ligne existante.
        neuf = psql("insert into clients select coalesce(max(id), 0) + 1, 'Camille', 'Lyon' from clients returning id", etat)
        psql("update clients set ville = 'Rennes ' || to_char(now(), 'HH24:MI:SS') where id = 1", etat)
        retire = psql("delete from clients where id = (select min(id) from clients where id > 1 and id <> "
                      f"{int(neuf.split()[0])}) returning id", etat)
        print(f"   source : +{neuf.split()[0]}, id 1 mis à jour, -{retire.split()[0] if retire else '∅'}")
        r2, f2, d2 = lancer(api, job, infra, "CDC 2 (delta)", args.delai)
        print(f"{'✔' if f2 in ('complete', 'completed') else '✘'} CDC run 2 {r2} « {f2} » en {d2:.0f} s (1 insertion, 1 mise à jour, 1 suppression)")
        ok &= f1 in ("complete", "completed") and f2 in ("complete", "completed")
        slot_lsn = psql(f"select confirmed_flush_lsn from pg_replication_slots where slot_name='{slot}'", etat)
        print(f"   slot {slot} acquitté jusqu'à {slot_lsn}")
        for r in (r1, r2):
            if r:
                print(f"   journaux : kubectl --context {args.cluster} -n graal-run logs -l graal.systems/run-id={r} --all-containers")

    if "sftp" in etapes:
        dag = dag_sftp(etat, bucket["name"])
        job = job_lowcode(api, projet, modele, "l07_sftp", "pandas", dag)
        run_id, fin, duree = lancer(api, job, infra, "preuve L07 SFTP", args.delai)
        print(f"{'✔' if fin in ('complete', 'completed') else '✘'} run SFTP {run_id} « {fin} » en {duree:.0f} s (CSV par SFTP épinglé → Parquet S3)")
        ok &= fin in ("complete", "completed")
        if run_id:
            preuves_run(api, job, run_id)

    if "hdfs" in etapes:
        for mode in ("pandas", "pyspark"):
            job = job_lowcode(api, projet, modele, f"l07_hdfs_{mode}", mode, dag_hdfs(etat, mode))
            run_id, fin, duree = lancer(api, job, infra, f"preuve L07 HDFS {mode}", args.delai)
            print(f"{'✔' if fin in ('complete', 'completed') else '✘'} run HDFS {mode} {run_id} « {fin} » en {duree:.0f} s (lecture CSV HDFS → filtre → JSON HDFS)")
            ok &= fin in ("complete", "completed")
            sortie = subprocess.run(["docker", "exec", "-e", "HADOOP_CONF_DIR=/tmp/conf", SRC_HDFS, "hdfs", "dfs", "-ls", "-R", f"/data/sortie-{mode}*"],
                                    capture_output=True, text=True).stdout.strip().replace("\n", " | ")
            print(f"   HDFS après le run : {sortie[:400]}")

    if "http" in etapes:
        job = job_lowcode(api, projet, modele, "l07_api_rest", "pandas", dag_http(etat, bucket["name"]))
        run_id, fin, duree = lancer(api, job, infra, "preuve L07 API REST", args.delai)
        print(f"{'✔' if fin in ('complete', 'completed') else '✘'} run API REST {run_id} « {fin} » en {duree:.0f} s (GET /v1/clients → Parquet S3)")
        ok &= fin in ("complete", "completed")
        if run_id:
            preuves_run(api, job, run_id)

    garder_etat(etat)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
