# SPDX-License-Identifier: Apache-2.0
"""HDFS (lot L07 §3, preuve F1.4) contre un vrai HDFS 3.4.3 (`graal-rt-test/hadoop:3.4.3`, image
locale) : namenode + datanode dans UN conteneur, ports publiés à l'identique (9870, 9864, 8020,
9866) et datanode annoncé en `localhost`, pour que la redirection WebHDFS (Pandas) et le
transfert de blocs (PySpark, RPC) atteignent le datanode depuis l'hôte (Docker Desktop : les IP
des conteneurs ne sont pas joignables). Sauté, motif dit, si l'image est absente.
"""

import io
import time

import pandas as pd
import pytest
import requests
from testcontainers.core.container import DockerContainer

from tests.e2e_connecteurs.conftest import LANGUAGES, execute, image_present, wait_for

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
    not image_present(IMAGE), reason=f"image {IMAGE} absente (runtime-images/hadoop)"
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
    put("/data/entree.csv", "id,ville,prix\n1,Nice,10\n2,Toulon,20\n3,Rennes,2\n")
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

    wait_for(attempt, timeout=60, what="écriture HDFS (sortie du mode sûr)")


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
                "id": "lecture",
                "type": "read",
                "params": {
                    "type": "file",
                    "connector": connector,
                    "object": {"type": "csv", "header": True, "path": "/data/entree"},
                },
            },
            {
                "id": "filtre",
                "type": "filter",
                "dependency": ["lecture"],
                "params": {"type": "greater", "left": "prix", "right": "5"},
            },
            {
                "id": "ecriture",
                "type": "write",
                "dependency": ["filtre"],
                "params": {
                    "type": "file",
                    "connector": connector,
                    "object": {"type": "json", "path": f"/data/sortie-{language}"},
                },
            },
        ],
    }


@pytest.mark.parametrize("language", LANGUAGES)
def test_read_and_write_hdfs(client, hdfs, language, tmp_path):
    run = execute(client, hdfs_dag(language), language, tmp_path).ok()
    target = f"/data/sortie-{language}.json"
    if language == "pandas":
        text = get(target)
    else:  # Spark écrit un dossier de fichiers part-*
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
    assert event["inputs"][0]["name"] == "/data/entree.csv"
