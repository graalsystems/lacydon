# SPDX-License-Identifier: Apache-2.0
"""SFTP (lot L07 §3 et §4, preuves F1.3, F1.5) contre `atmoz/sftp:alpine` : lecture CSV et
sas7bdat sur SFTP → écriture CSV sur SFTP, en Pandas (clé privée) et en PySpark (mot de passe, par
Pandas sur le driver). L'empreinte de la clé d'hôte est relevée sur le conteneur ; une mauvaise
empreinte fait échouer le run AVANT toute authentification (le journal de sshd n'en garde aucune).
"""

import importlib.util
import io
import secrets
import subprocess
import time
from pathlib import Path

import pandas as pd
import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ed25519
from testcontainers.core.container import DockerContainer

from tests.e2e_connecteurs.conftest import LANGUAGES, execute, wait_for

RUNTIME = Path(__file__).resolve().parents[2] / "src/etl/dag/runtime/graal_runtime.py"
RESOURCES = Path(__file__).resolve().parents[1] / "unit" / "resources"
PASSWORD = secrets.token_hex(12)  # tiré à chaque session : aucun littéral


def runtime():
    spec = importlib.util.spec_from_file_location("graal_runtime_e2e", RUNTIME)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.fixture(scope="module")
def server(tmp_path_factory):
    keys = tmp_path_factory.mktemp("cles")
    private = ed25519.Ed25519PrivateKey.generate()
    pem = private.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.OpenSSH,
        serialization.NoEncryption(),
    ).decode()
    public = private.public_key().public_bytes(
        serialization.Encoding.OpenSSH, serialization.PublicFormat.OpenSSH
    )
    (keys / "graal.pub").write_bytes(public + b" graal-e2e\n")
    (keys / "graal.pub").chmod(0o644)
    keys.chmod(0o755)
    container = (
        DockerContainer("atmoz/sftp:alpine")
        .with_exposed_ports(22)
        .with_volume_mapping(str(keys), "/home/graal/.ssh/keys", "ro")
        .with_command(f"graal:{PASSWORD}:1001::upload")
    )
    container.start()
    host = container.get_container_host_ip()
    host = "localhost" if host in ("localhost", "127.0.0.1", "0.0.0.0") else host
    port = int(container.get_exposed_port(22))
    name = container.get_wrapped_container().name

    def fingerprint():
        out = subprocess.run(
            ["docker", "exec", name, "ssh-keygen", "-lf", "/etc/ssh/ssh_host_ed25519_key.pub"],
            capture_output=True, text=True, check=True,
        ).stdout  # fmt: skip
        return out.split()[1]

    host_key = wait_for(fingerprint, timeout=120, what="clé d'hôte")
    gr = runtime()
    client = wait_for(
        lambda: gr.sftp_connect(host, port, "graal", host_key, password=PASSWORD),
        timeout=120,
        what="sshd",
    )
    with client.open("/upload/entree.csv", "w") as handle:
        handle.write(
            "id,ville,prix\n1,Nice,10\n2,Toulon,20\n3,L'Isle-sur-la-Sorgue,6\n4,Rennes,2\n"
        )
    client.put(str(RESOURCES / "airline.sas7bdat"), "/upload/airline.sas7bdat")
    yield {
        "host": host,
        "port": port,
        "host_key": host_key,
        "private_key": pem,
        "client": client,
        "container": name,
    }
    client.close()
    container.stop()


def connector(server, language, host_key=None):
    options = {
        "host": server["host"],
        "port": server["port"],
        "username": "graal",
        "host_key": host_key or server["host_key"],
    }
    if language == "pandas":
        options["private_key"] = "${secret:sftp-key}"
    else:
        options["password"] = "${secret:sftp-pass}"
    return {"type": "sftp", "options": options}


def sftp_dag(server, language, source, target, host_key=None, filtered=True):
    tasks = [
        {
            "id": "lecture",
            "type": "read",
            "params": {
                "type": "file",
                "connector": connector(server, language, host_key),
                "object": source,
            },
        }
    ]
    last = "lecture"
    if filtered:
        tasks.append(
            {
                "id": "filtre",
                "type": "filter",
                "dependency": ["lecture"],
                "params": {"type": "greater", "left": "prix", "right": "5"},
            }
        )
        last = "filtre"
    tasks.append(
        {
            "id": "ecriture",
            "type": "write",
            "dependency": [last],
            "params": {
                "type": "file",
                "connector": connector(server, language, host_key),
                "object": {"type": "csv", "header": True, "path": target},
            },
        }
    )
    return {"id": f"e2e-sftp-{language}", "tasks": tasks}


def env(server):
    return {
        "LOWCODE_SECRET_SFTP_KEY": server["private_key"],
        "LOWCODE_SECRET_SFTP_PASS": PASSWORD,
    }


def remote_csv(server, path):
    with server["client"].open(path, "r") as handle:
        return pd.read_csv(io.StringIO(handle.read().decode()))


def auth_log_lines(server):
    logs = subprocess.run(
        ["docker", "logs", server["container"]],
        capture_output=True,
        text=True,
        check=True,
    )
    text = logs.stdout + logs.stderr
    return [
        line
        for line in text.splitlines()
        if "Accepted" in line or "Failed" in line or "authentication" in line.lower()
    ]


@pytest.mark.parametrize("language", LANGUAGES)
def test_csv_over_sftp(client, server, language, tmp_path):
    target = f"/upload/sortie-{language}"
    dag = sftp_dag(
        server,
        language,
        {"type": "csv", "header": True, "path": "/upload/entree"},
        target,
    )
    execute(client, dag, language, tmp_path, env(server)).ok()
    out = remote_csv(server, target + ".csv").sort_values("id")
    assert out["ville"].tolist() == ["Nice", "Toulon", "L'Isle-sur-la-Sorgue"]


@pytest.mark.parametrize("language", LANGUAGES)
def test_sas7bdat_over_sftp(client, server, language, tmp_path):
    target = f"/upload/airline-{language}"
    source = {"type": "sas7bdat", "path": "/upload/airline"}
    dag = sftp_dag(server, language, source, target, filtered=False)
    run = execute(client, dag, language, tmp_path, env(server)).ok()
    out = remote_csv(server, target + ".csv")
    expected = pd.read_csv(RESOURCES / "airline.csv")
    assert list(out.columns) == list(expected.columns) and len(out) == 32
    assert (out["Y"] - expected["Y"]).abs().max() < 1e-6
    names = [d["namespace"] for d in run.lines["GRAAL_OPENLINEAGE"]["inputs"]]
    assert names == [f"sftp://{server['host']}:{server['port']}"]


def test_wrong_host_key_fails_before_authentication(client, server, tmp_path):
    before = auth_log_lines(server)
    assert before, (
        "sshd doit journaliser les authentifications réussies (sinon la preuve est vide)"
    )
    wrong = "SHA256:" + "A" * 43
    dag = sftp_dag(
        server, "pandas", {"type": "csv", "header": True, "path": "/upload/entree"},
        "/upload/jamais", host_key=wrong,
    )  # fmt: skip
    run = execute(client, dag, "pandas", tmp_path, env(server))
    assert run.returncode != 0
    assert "HostKeyMismatchError" in run.stderr
    assert "aucune authentification tentée" in run.stderr
    assert run.lines["GRAAL_OPENLINEAGE"]["eventType"] == "FAIL"
    time.sleep(1)
    assert auth_log_lines(server) == before
    with pytest.raises(FileNotFoundError):
        server["client"].stat("/upload/jamais.csv")
