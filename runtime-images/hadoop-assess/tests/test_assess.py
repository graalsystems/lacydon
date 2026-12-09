# SPDX-License-Identifier: Apache-2.0
import json
import socket

import pytest

from graal_hadoop_assess import __main__ as entry
from graal_hadoop_assess import report
from graal_hadoop_assess.classify import classify_application, classify_oozie_action, family
from graal_hadoop_assess.fetch import Fetcher, FetchError, url

from fake_cluster import NOW_MS, ROUTES, FakeCluster


def config_for(base, **overrides):
    config = {
        "kerberos": False, "window_days": 30, "max_applications": 1000, "hdfs_paths": ["/data"],
        "sources": {name: {"url": base} for name in ("resource_manager", "job_history", "oozie", "ranger")},
    }
    config["sources"]["webhdfs"] = {"url": base, "user": "hdfs"}
    config.update(overrides)
    return config


def run(config):
    lines = []
    code = entry.run(config, now_ms=NOW_MS, out=lines.append)
    marked = {}
    for line in lines:
        for marker in ("GRAAL_RUN_REPORT ", "GRAAL_RUN_RESULTS "):
            if line.startswith(marker):
                marked[marker.strip()] = json.loads(line[len(marker):])
    return code, marked, "\n".join(lines)


def test_full_assessment_classifies_and_measures():
    with FakeCluster(require_user=None) as cluster:
        code, marked, log = run(config_for(cluster.url))
    assert code == 0
    results = marked["GRAAL_RUN_RESULTS"]
    assert {s: v["status"] for s, v in results["sources"].items()} == {
        "resource_manager": "ok", "job_history": "ok", "oozie": "ok", "webhdfs": "ok", "ranger": "ok"}
    assert results["cluster"]["distribution"] == "CDP 7.1.7"
    assert results["cluster"]["nodes"] == 12
    by_class = results["applications"]["by_class"]
    # Spark (2 exécutions, une famille), wordcount ; sqoop, tez ; pig, dshell ; livy, llap. Le lanceur Oozie à part.
    assert by_class["bridge"]["families"] == 2 and by_class["bridge"]["runs"] == 3
    assert by_class["native"]["families"] == 2
    assert by_class["rewrite"]["families"] == 2
    assert by_class["out_of_scope"]["families"] == 2
    assert results["applications"]["oozie_launchers"] == 1
    assert results["oozie"] == {"workflow_runs": 3, "workflows": 2, "fully_translatable": 1, "coordinators": 1,
                                "bundles": 0, "estimate": results["oozie"]["estimate"]}
    assert results["hdfs"]["bytes"] == 3 * 1024 ** 4 and results["hdfs"]["paths"][0]["small_files"] is False
    assert results["ranger"]["policies"] == 2 and results["ranger"]["deny_policies"] == 1
    assert [w["families"] for w in results["waves"]] == [2, 2, 2, 2]

    steps = {s["id"]: s for s in marked["GRAAL_RUN_REPORT"]["steps"]}
    assert steps["source.resource_manager"]["outcome"] == "success"
    spark = steps["app.bridge.spark-daily-agg-#-#-#"]
    assert spark["rows_affected"] == 2 and spark["failures"] == 1 and "SPARK → spark" in spark["message"]
    assert steps["oozie.legacy-pig"]["outcome"] == "warning" and "pig" in steps["oozie.legacy-pig"]["message"]
    assert steps["hdfs./data/raw"]["rows_affected"] == 100_000
    assert steps["ranger.cm_hive"]["rows_affected"] == 1
    # Le rapport ne recopie jamais une URL de journal de conteneur ni un argument.
    assert "secret-path" not in json.dumps(marked) and "secret-path" not in log
    assert "# Évaluation du parc Hadoop" in log


def test_get_only_and_window_and_user_name():
    with FakeCluster(require_user=None) as cluster:
        run(config_for(cluster.url))
        requests = cluster.requests
    assert {method for method, _, _ in requests} == {"GET"}
    apps = next(path for _, path, _ in requests if path.startswith("/ws/v1/cluster/apps"))
    assert f"startedTimeBegin={NOW_MS - 30 * 86_400_000}" in apps and "limit=1000" in apps
    hdfs = [path for _, path, _ in requests if path.startswith("/webhdfs/")]
    assert hdfs and all("user.name=hdfs" in p for p in hdfs)


def test_partial_report_names_missing_and_failing_sources():
    with FakeCluster(routes={k: v for k, v in ROUTES.items() if k.startswith("/ws/v1/cluster")}) as cluster:
        config = config_for(cluster.url)
        del config["sources"]["oozie"]
        config["sources"]["ranger"] = {"url": cluster.url}
        code, marked, _ = run(config)
    assert code == 0
    sources = marked["GRAAL_RUN_RESULTS"]["sources"]
    assert sources["resource_manager"]["status"] == "ok"
    assert sources["oozie"] == {"status": "absent", "message": "source non désignée dans le job"}
    assert sources["ranger"]["status"] == "failed" and sources["ranger"]["message"].startswith("not_found")
    assert sources["webhdfs"]["status"] == "ok"  # /data absent : averti, pas en échec
    steps = {s["id"]: s for s in marked["GRAAL_RUN_REPORT"]["steps"]}
    assert steps["source.oozie"]["outcome"] == "skipped"
    assert steps["source.ranger"]["outcome"] == "failure"
    assert steps["source.webhdfs"]["outcome"] == "warning" and "/data : absent" in steps["source.webhdfs"]["message"]
    assert marked["GRAAL_RUN_RESULTS"]["oozie"] is None


def test_authentication_required_is_named():
    with FakeCluster(routes={"/service/public/v2/api/policy": 401}) as cluster:
        code, marked, _ = run({"sources": {"ranger": {"url": cluster.url}}})
    assert code == 1
    assert marked["GRAAL_RUN_RESULTS"]["sources"]["ranger"]["message"] == \
        "refused : HTTP 401 (la source exige une authentification)"


def test_no_source_is_exit_2():
    code, marked, _ = run({"sources": {}})
    assert code == 2 and all(s["status"] == "absent" for s in marked["GRAAL_RUN_RESULTS"]["sources"].values())


def test_unexpected_shape_fails_the_source_not_the_run():
    with FakeCluster(routes={"/ws/v1/cluster/info": {"clusterInfo": {}}, "/ws/v1/cluster/metrics": {},
                             "/ws/v1/cluster/apps": {"apps": {"app": "pas une liste"}}}) as cluster:
        code, marked, _ = run({"sources": {"resource_manager": {"url": cluster.url}}})
    assert code == 1
    assert marked["GRAAL_RUN_RESULTS"]["sources"]["resource_manager"]["message"].startswith("réponse inattendue")


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def test_fetch_errors():
    with pytest.raises(FetchError) as e:
        Fetcher(timeout=5).get_json(f"http://127.0.0.1:{free_port()}/x")
    assert e.value.kind == "unreachable"
    with FakeCluster(routes={"/big": {"x": "a" * 5000}, "/text": 500}) as cluster:
        with pytest.raises(FetchError) as e:
            Fetcher(max_bytes=1000).get_json(cluster.url + "/big")
        assert e.value.kind == "too_large"
        with pytest.raises(FetchError) as e:
            Fetcher().get_json(cluster.url + "/text")
        assert e.value.kind == "error" and e.value.status == 500


def test_kerberos_uses_spnego_from_the_ticket_cache_and_no_redirect():
    cmd = Fetcher(kerberos=True).command("http://rm:8088/ws/v1/cluster/info", "/tmp/out")
    assert cmd[cmd.index("--negotiate") + 1:cmd.index("--negotiate") + 3] == ["--user", ":"]
    assert "--location" not in cmd and "-L" not in cmd
    assert cmd[cmd.index("--proto") + 1] == "=http,https"
    assert cmd[-2:] == ["--", "http://rm:8088/ws/v1/cluster/info"]
    assert "--negotiate" not in Fetcher().command("http://x", "/tmp/out")


def test_url_encodes_each_segment():
    assert url("http://nn:9870/", "webhdfs/v1/data/a b", {"op": "LISTSTATUS", "user.name": "x&y"}) == \
        "http://nn:9870/webhdfs/v1/data/a%20b?op=LISTSTATUS&user.name=x%26y"
    assert url("http://nn:9870", "webhdfs/v1/data/q?x#y") == "http://nn:9870/webhdfs/v1/data/q%3Fx%23y"


@pytest.mark.parametrize("app,expected", [
    ({"applicationType": "SPARK", "name": "job"}, ("bridge", "spark")),
    ({"applicationType": "SPARK", "name": "Thrift JDBC/ODBC Server"}, ("native", "trino")),
    ({"applicationType": "MAPREDUCE", "name": "INSERT OVERWRITE TABLE t ...(Stage-1)"}, ("native", "hive")),
    ({"applicationType": "MAPREDUCE", "name": "QueryResult.jar"}, ("native", "apachesqoop")),
    ({"applicationType": "Apache Flink", "name": "stream"}, ("native", "flink")),
    ({"applicationType": "", "name": "x"}, ("rewrite", None)),
])
def test_classification(app, expected):
    assert classify_application(app)[:2] == expected


def test_oozie_actions_and_family():
    assert classify_oozie_action(":START:") is None
    assert classify_oozie_action("decision") is None
    assert classify_oozie_action("hive2") == (True, "hive")
    assert classify_oozie_action("pig") == (False, None)
    assert classify_oozie_action("custom-action") == (False, None)
    assert family("load_2026-10-29_v2") == "load_#-#-#_v#"


def test_bounds_hold_on_a_huge_park():
    apps = [{"name": f"famille-{chr(65 + i % 26)}{i}-x" * 3, "class": "bridge", "type": "SPARK", "target": "spark",
             "reason": "r" * 200, "runs": 1, "failed": 0, "vcore_hours": 1.0, "gb_hours": 1.0, "mean_seconds": 1.0,
             "queues": ["q"] * 3, "users": []} for i in range(20000)]
    steps = report.steps({}, apps, [], [], {})
    line = report.bounded_report(steps)
    doc = json.loads(line)
    assert len(line.encode()) <= report.REPORT_MAX
    assert doc["invocations"][0]["truncated"] is True
    assert [s["id"] for s in doc["steps"][:5]] == ["source." + s for s in report.SOURCES]
    summary, _ = report.build({"window_days": 30}, {})
    summary["applications"]["queues"] = ["q" * 2000] * 50
    assert len(report.bounded_results(summary).encode()) <= report.RESULTS_MAX
