# SPDX-License-Identifier: Apache-2.0
"""HDFS (lot L07 §3, proof F1.4) against a real HDFS 3.4.3 (`graal-rt-test/hadoop:3.4.3`, local
image): namenode + datanode in ONE container, ports published identically (9870, 9864, 8020,
9866) and datanode advertised as `localhost`, so that the WebHDFS redirect (Pandas) and the
block transfer (PySpark, RPC) reach the datanode from the host (Docker Desktop: the container
IPs are not reachable). Skipped, with the reason stated, if the image is missing.
"""

import io
import time

import pandas as pd
import pytest
import requests
from testcontainers.core.container import DockerContainer

from tests.e2e_connectors.conftest import LANGUAGES, execute, image_present, wait_for

IMAGE = "graal-rt-test/hadoop:3.4.3"
PORTS = (9870, 9864, 8020, 9866)
CORE = """<configuration>
<property><name>fs.defaultFS</name><value>hdfs://localhost:8020</value></property>
<property><name>hadoop.tmp.dir</name><value>/tmp/hadoop</value></property>
</configuration>"""
HDFS = """<configuration>
<property><name>dfs.replication</name><value>1</value></property>
<property><name>dfs.permissions.enabled</name><value>false</value></property>
<property><name>dfs.namenode.rpc-bind-host</name><value>0.0.0.0</value></property>
<property><name>dfs.namenode.http-bind-host</name><value>0.0.0.0</value></property>
<property><name>dfs.datanode.hostname</name><value>localhost</value></property>
<property><name>dfs.datanode.use.datanode.hostname</name><value>true</value></property>
<property><name>dfs.client.use.datanode.hostname</name><value>true</value></property>
</configuration>"""
WEBHDFS = "http://localhost:9870/webhdfs/v1"

pytestmark = pytest.mark.skipif(
    not image_present(IMAGE), reason=f"image {IMAGE} missing (runtime-images/hadoop)"
)


@pytest.fixture(scope="module")
def hdfs(tmp_path_factory):
    conf = tmp_path_factory.mktemp("hadoop-conf")
    (conf / "core-site.xml").write_text(CORE)
    (conf / "hdfs-site.xml").write_text(HDFS)
    conf.chmod(0o755)
    container = DockerContainer(IMAGE).with_env("HADOOP_CONF_DIR", "/conf")
    container = container.with_volume_mapping(str(conf), "/conf", "ro")
    for port in PORTS:
        container = container.with_bind_ports(port, port)
    container = container.with_command(
        "bash -c 'hdfs namenode -format -force -nonInteractive >/tmp/format.log 2>&1 && "
        "(hdfs namenode >/tmp/namenode.log 2>&1 &) && exec hdfs datanode'"
    )
    container.start()

    def ready():
        live = requests.get(
            "http://localhost:9870/jmx?qry=Hadoop:service=NameNode,name=FSNamesystemState",
            timeout=5,
        ).json()["beans"][0]["NumLiveDataNodes"]
        assert live >= 1
        safe = requests.get(f"{WEBHDFS}/?op=LISTSTATUS&user.name=graal", timeout=5)
        safe.raise_for_status()

    wait_for(ready, timeout=180, what="HDFS")
    put("/data/input.csv", "id,ville,price\n1,Nice,10\n2,Toulon,20\n3,Rennes,2\n")
    yield
    container.stop()


def put(path, text):
    def attempt():
        first = requests.put(
            f"{WEBHDFS}{path}?op=CREATE&overwrite=true&user.name=graal",
            allow_redirects=False, timeout=10,
        )  # fmt: skip
        response = requests.put(
            first.headers["Location"], data=text.encode(), timeout=10
        )
        response.raise_for_status()

    wait_for(attempt, timeout=60, what="HDFS write (leaving safe mode)")


def get(path):
    response = requests.get(f"{WEBHDFS}{path}?op=OPEN&user.name=graal", timeout=10)
    response.raise_for_status()
    return response.text


def listing(path):
    response = requests.get(
        f"{WEBHDFS}{path}?op=LISTSTATUS&user.name=graal", timeout=10
    )
    response.raise_for_status()
    return [s["pathSuffix"] for s in response.json()["FileStatuses"]["FileStatus"]]


def hdfs_dag(language):
    connector = {"type": "hdfs", "options": {"namenode": "localhost", "user": "graal"}}
    return {
        "id": f"e2e-hdfs-{language}",
        "tasks": [
            {
                "id": "read",
                "type": "read",
                "params": {
                    "type": "file",
                    "connector": connector,
                    "object": {"type": "csv", "header": True, "path": "/data/input"},
                },
            },
            {
                "id": "filter",
                "type": "filter",
                "dependency": ["read"],
                "params": {"type": "greater", "left": "price", "right": "5"},
            },
            {
                "id": "write",
                "type": "write",
                "dependency": ["filter"],
                "params": {
                    "type": "file",
                    "connector": connector,
                    "object": {"type": "json", "path": f"/data/output-{language}"},
                },
            },
        ],
    }


@pytest.mark.parametrize("language", LANGUAGES)
def test_read_and_write_hdfs(client, hdfs, language, tmp_path):
    run = execute(client, hdfs_dag(language), language, tmp_path).ok()
    target = f"/data/output-{language}.json"
    if language == "pandas":
        text = get(target)
    else:  # Spark writes a directory of part-* files
        time.sleep(1)
        text = "".join(
            get(f"{target}/{name}")
            for name in listing(target)
            if name.startswith("part-")
        )
    out = pd.read_json(io.StringIO(text), lines=True)
    assert sorted(out["ville"].tolist()) == ["Nice", "Toulon"]
    event = run.lines["GRAAL_OPENLINEAGE"]
    assert event["inputs"][0]["namespace"] == "hdfs://localhost:8020"
    assert event["inputs"][0]["name"] == "/data/input.csv"
