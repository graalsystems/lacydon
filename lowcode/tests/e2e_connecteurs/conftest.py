# SPDX-License-Identifier: Apache-2.0
"""E2E des connecteurs du lot L07 (preuves F1.1, F1.3, F1.4, F1.5, F1.6, F1.7) : le code généré
par la vraie route (`POST /tasks/actions`) est extrait comme dans `/workspace` d'un pod, puis
exécuté (`python src/code.py`) contre de vraies bases et de vrais serveurs (Testcontainers).

Jamais collecté par défaut (`testpaths = ["tests/unit"]`) ; marqueur `connecteurs` :

    uv run --group e2e --group spark pytest tests/e2e_connecteurs -m connecteurs -v

PySpark : PySpark local du groupe `spark` + JDK 17 (`$HOME/.local/opt/jdk-17`, ou
`GRAAL_LOWCODE_JDK`). Les pilotes JDBC sont téléchargés UNE fois de Maven Central dans
`~/.cache/graal-lowcode/jars`, sha256 vérifié, et passés par `--jars` du TEST (variable
`PYSPARK_SUBMIT_ARGS`) : jamais par le code généré, qui ne télécharge rien.
"""

import hashlib
import importlib.util
import json
import os
import shutil
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router
from tests.unit.dag.codegen_checks import write_archive

JDK = Path(os.environ.get("GRAAL_LOWCODE_JDK", Path.home() / ".local/opt/jdk-17"))
JARS_DIR = Path.home() / ".cache" / "graal-lowcode" / "jars"
MAVEN = "https://repo1.maven.org/maven2/"
# sha256 relevés le 2026-10-10 sur les jars dont le sha1 égale le `.sha1` de Maven Central.
JARS = {
    "postgresql": (
        "org/postgresql/postgresql/42.7.13/postgresql-42.7.13.jar",
        "6e0e4cc2d8cae902084f8a2b18728b073a6fd9d1f87c9d8bff8f298c18185b93",
    ),
    "mariadb": (
        "org/mariadb/jdbc/mariadb-java-client/3.5.6/mariadb-java-client-3.5.6.jar",
        "a129703efd7b0f334564d46753de999f09b3a361489a2eb647e6020390981cc9",
    ),
    "sqlserver": (
        "com/microsoft/sqlserver/mssql-jdbc/12.10.1.jre11/mssql-jdbc-12.10.1.jre11.jar",
        "d0b614f17f3dece1e813ae534d3037f6e5a65868832b6d23fba07249b14a21d2",
    ),
    "oracle": (
        "com/oracle/database/jdbc/ojdbc11/23.9.0.25.07/ojdbc11-23.9.0.25.07.jar",
        "f52e9335276cd3999c23bb5a364fa01a628f3468945444d03cb7f92271bca1da",
    ),
}
JARS["mysql"] = JARS["mariadb"]


def pytest_collection_modifyitems(items):
    for item in items:
        if "e2e_connecteurs" in str(item.fspath):
            item.add_marker(pytest.mark.connecteurs)


def spark_skip_reason():
    if importlib.util.find_spec("pyspark") is None:
        return "pyspark absent : uv run --group e2e --group spark pytest …"
    if not (JDK / "bin" / "java").exists():
        return f"JDK 17 absent ({JDK})"
    return None


def jar(dbms: str) -> Path:
    """Le jar JDBC du SGBD, téléchargé une fois, sha256 vérifié (sinon : échec du test)."""
    path, digest = JARS[dbms]
    target = JARS_DIR / Path(path).name
    if not target.exists():
        JARS_DIR.mkdir(parents=True, exist_ok=True)
        partial = target.with_suffix(".part")
        urllib.request.urlretrieve(MAVEN + path, partial)
        partial.rename(target)
    found = hashlib.sha256(target.read_bytes()).hexdigest()
    assert found == digest, f"sha256 inattendu pour {target.name} : {found}"
    return target


@pytest.fixture(scope="session")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def generate(client, dag: dict, language: str) -> bytes:
    response = client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": dag}
    )
    assert response.status_code == 200, response.text[:800]
    return response.content


class Run:
    def __init__(self, completed):
        self.returncode = completed.returncode
        self.stdout = completed.stdout
        self.stderr = completed.stderr
        self.lines = {}
        for line in completed.stdout.splitlines():
            prefix, _, payload = line.partition(" ")
            if prefix.startswith("GRAAL_") and payload.startswith("{"):
                self.lines[prefix] = json.loads(payload)

    def summary(self) -> str:
        """Les lignes d'erreur (Java comprises), sans les piles `at …`."""
        lines = [
            line
            for line in self.stderr.splitlines()
            if ("Error" in line or "Exception" in line or "error" in line)
            and not line.strip().startswith("at ")
        ]
        return "\n".join(lines[:15]) + "\n…\n" + self.stderr[-1500:]

    def ok(self):
        assert self.returncode == 0, self.summary()
        return self


def execute(
    client, dag: dict, language: str, workdir: Path, env=None, jars=(), timeout=900
) -> Run:
    """Génère, extrait dans `workdir/archive`, exécute `python src/code.py` (cwd = racine)."""
    root = workdir / f"archive-{language}-{time.monotonic_ns()}"
    write_archive(generate(client, dag, language), root)
    environment = {
        **os.environ,
        "GRAAL_TENANT": "acme",
        "GRAAL_JOB": dag["id"],
        "GRAAL_RUN": "8d1c5c38-55a4-4f0b-9b8e-0c5f2d6a7e01",
        **(env or {}),
    }
    if language == "pyspark":
        environment["JAVA_HOME"] = str(JDK)
        environment["PATH"] = f"{JDK / 'bin'}{os.pathsep}{environment['PATH']}"
        environment["PYSPARK_PYTHON"] = sys.executable
        arguments = ["--master", "local[1]", "--conf", "spark.ui.enabled=false"]
        arguments += ["--conf", "spark.sql.shuffle.partitions=1"]
        if jars:
            arguments += ["--jars", ",".join(str(j) for j in jars)]
        environment["PYSPARK_SUBMIT_ARGS"] = " ".join(arguments + ["pyspark-shell"])
    completed = subprocess.run(
        [sys.executable, "src/code.py"],
        cwd=root,
        env=environment,
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )
    return Run(completed)


def wait_for(probe, timeout=300, every=2.0, what="service"):
    """Rejoue `probe()` jusqu'à ce qu'elle ne lève plus ; rend sa valeur."""
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        try:
            return probe()
        except Exception as error:  # le service démarre encore
            last = error
            time.sleep(every)
    raise TimeoutError(f"{what} indisponible après {timeout} s : {last!r}")


def docker_available() -> bool:
    if shutil.which("docker") is None:
        return False
    return (
        subprocess.run(["docker", "info"], capture_output=True, check=False).returncode
        == 0
    )


def image_present(image: str) -> bool:
    return (
        subprocess.run(
            ["docker", "image", "inspect", image], capture_output=True, check=False
        ).returncode
        == 0
    )


LANGUAGES = [
    pytest.param("pandas", id="pandas"),
    pytest.param(
        "pyspark",
        id="pyspark",
        marks=pytest.mark.skipif(
            spark_skip_reason() is not None, reason=str(spark_skip_reason())
        ),
    ),
]
