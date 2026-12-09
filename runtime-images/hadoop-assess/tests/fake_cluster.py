# SPDX-License-Identifier: Apache-2.0
"""Un faux cluster Hadoop : un serveur HTTP local qui rend, par chemin, les réponses des API REST de
ResourceManager 3.x, JobHistory, Oozie 5.x, WebHDFS et Ranger 2.x (formes relevées dans leurs documentations)."""

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

DAY_MS = 86_400_000
NOW_MS = 1_793_000_000_000


def app(i, name, kind, queue="default", user="etl", vcore_s=3600, mem_s=4 * 1024 * 3600, status="SUCCEEDED"):
    return {"id": f"application_1_{i:04d}", "name": name, "applicationType": kind, "queue": queue, "user": user,
            "state": "FINISHED", "finalStatus": status, "startedTime": NOW_MS - DAY_MS, "elapsedTime": 120_000,
            "vcoreSeconds": vcore_s, "memorySeconds": mem_s, "amContainerLogs": "http://nm:8042/secret-path"}


APPS = [
    app(1, "spark-daily-agg-2026-10-27", "SPARK", queue="prod"),
    app(2, "spark-daily-agg-2026-10-28", "SPARK", queue="prod", status="FAILED"),
    app(3, "wordcount", "MAPREDUCE"),
    app(4, "orders.jar", "MAPREDUCE", user="sqoop"),
    app(5, "HIVE-0c1f-4b2d", "TEZ", queue="bi"),
    app(6, "PigLatin:clean.pig", "MAPREDUCE"),
    app(7, "oozie:launcher:T=spark:W=daily:A=agg:ID=0000001-x", "MAPREDUCE"),
    app(8, "livy-session-3", "SPARK"),
    app(9, "llap0", "yarn-service"),
    app(10, "dshell", "YARN"),
]

ROUTES = {
    "/ws/v1/cluster/info": {"clusterInfo": {"hadoopVersion": "3.1.1.7.1.7.0-551", "haState": "ACTIVE",
                                            "resourceManagerVersion": "3.1.1.7.1.7.0-551"}},
    "/ws/v1/cluster/metrics": {"clusterMetrics": {"activeNodes": 12, "totalMB": 1_572_864, "totalVirtualCores": 384}},
    "/ws/v1/cluster/apps": {"apps": {"app": APPS}},
    "/ws/v1/history/mapreduce/jobs": {"jobs": {"job": [
        {"id": "job_1_0003", "name": "wordcount", "queue": "default", "user": "etl", "state": "SUCCEEDED",
         "startTime": NOW_MS - DAY_MS, "finishTime": NOW_MS, "mapsTotal": 10, "reducesTotal": 2}]}},
    "/oozie/v2/jobs?jobtype=wf": {"workflows": [
        {"id": "0000003-oozie-W", "appName": "daily", "status": "SUCCEEDED", "user": "etl"},
        {"id": "0000002-oozie-W", "appName": "daily", "status": "SUCCEEDED", "user": "etl"},
        {"id": "0000001-oozie-W", "appName": "legacy-pig", "status": "KILLED", "user": "etl"}]},
    "/oozie/v2/jobs?jobtype=coordinator": {"coordinatorjobs": [
        {"coordJobName": "daily-coord", "status": "RUNNING", "frequency": "1", "timeUnit": "DAY"}]},
    "/oozie/v2/jobs?jobtype=bundle": {"bundlejobs": []},
    "/oozie/v2/job/0000003-oozie-W": {"actions": [
        {"name": ":start:", "type": ":START:"}, {"name": "agg", "type": "spark"},
        {"name": "load", "type": "hive2"}, {"name": "end", "type": ":END:"}]},
    "/oozie/v2/job/0000001-oozie-W": {"actions": [
        {"name": "clean", "type": "pig"}, {"name": "ship", "type": "ssh"}, {"name": "copy", "type": "fs"}]},
    "/webhdfs/v1/data?op=GETCONTENTSUMMARY": {"ContentSummary": {
        "length": 3 * 1024 ** 4, "fileCount": 120_000, "directoryCount": 40, "spaceConsumed": 9 * 1024 ** 4}},
    "/webhdfs/v1/data?op=LISTSTATUS": {"FileStatuses": {"FileStatus": [
        {"pathSuffix": "raw", "type": "DIRECTORY"}, {"pathSuffix": "README", "type": "FILE"},
        {"pathSuffix": "curated", "type": "DIRECTORY"}]}},
    "/webhdfs/v1/data/raw?op=GETCONTENTSUMMARY": {"ContentSummary": {
        "length": 2 * 1024 ** 4, "fileCount": 100_000, "directoryCount": 30, "spaceConsumed": 6 * 1024 ** 4}},
    "/webhdfs/v1/data/curated?op=GETCONTENTSUMMARY": {"ContentSummary": {
        "length": 1024 ** 4, "fileCount": 20_000, "directoryCount": 9, "spaceConsumed": 3 * 1024 ** 4}},
    "/service/public/v2/api/policy": [
        {"service": "cm_hive", "serviceType": "hive", "name": "ventes-lecture", "isEnabled": True,
         "resources": {"database": {"values": ["ventes"]}, "table": {"values": ["*"]}},
         "policyItems": [{"users": ["alice"], "groups": ["analystes"], "accesses": [{"type": "select"}]}]},
        {"service": "cm_hdfs", "serviceType": "hdfs", "name": "data-rw", "isEnabled": True,
         "resources": {"path": {"values": ["/data"]}},
         "policyItems": [{"users": ["etl"], "groups": [], "accesses": [{"type": "read"}, {"type": "write"}]}],
         "denyPolicyItems": [{"users": ["stagiaire"]}]}],
}


class FakeCluster:
    """``routes`` : chemin (avec, au besoin, le paramètre discriminant ``jobtype`` ou ``op``) → JSON ou statut."""

    def __init__(self, routes=None, require_user=None):
        self.routes = dict(ROUTES if routes is None else routes)
        self.require_user = require_user
        self.requests = []
        owner = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                parsed = urlparse(self.path)
                query = parse_qs(parsed.query)
                owner.requests.append((self.command, self.path, dict(self.headers)))
                key = parsed.path
                for discriminant in ("jobtype", "op"):
                    if discriminant in query:
                        key += f"?{discriminant}={query[discriminant][0]}"
                if owner.require_user and query.get("user.name", [None])[0] != owner.require_user:
                    return self.reply(401, {"RemoteException": {"message": "user.name absent"}})
                body = owner.routes.get(key)
                if body is None:
                    return self.reply(404, {"error": "not found"})
                if isinstance(body, int):
                    return self.reply(body, {"error": "status"})
                return self.reply(200, body)

            def reply(self, status, body):
                data = json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    @property
    def url(self):
        return f"http://127.0.0.1:{self.server.server_address[1]}"

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.server.shutdown()
        self.server.server_close()
