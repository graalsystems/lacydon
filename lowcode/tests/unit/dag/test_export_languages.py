# SPDX-License-Identifier: Apache-2.0
"""Exports Polars et DuckDB (2026-10-27) : générés, EXÉCUTÉS, et comparés à Pandas.

La référence de sens est Pandas : pour chaque DAG, l'archive Pandas et l'archive de l'export
passent par la vraie route (`POST /tasks/actions`, action `code`), chacune est extraite et
lancée (`python src/code.py` ; DuckDB : le lanceur exécute `src/pipeline.sql`) sur le même
petit CSV, et les deux sorties doivent porter les MÊMES lignes (ordre indifférent).

Couvre les tâches historiques (filtres de chaque opérateur, jointures des quatre types avec
clés de même nom ou non et colonnes en double, agrégation, tri, renommage, suppression,
dédoublonnage, affichage) ; les tâches de préparation le sont par `test_prep_execution.py`
(mêmes cas, lignes attendues écrites à la main). Puis : contenu des archives, S3 sans clé
littérale, et refus NOMMÉS de ce que ces exports ne savent pas traduire.
"""

import importlib.util
import zipfile
from io import BytesIO
from pathlib import Path

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag.router import router
from tests.unit.dag import prep_cases
from tests.unit.dag.codegen_checks import (
    RUNNER_FILE,
    SQL_FILE,
    run_archive,
    sql_strings,
    sql_tokens,
    unzip,
)

EXPORTS = prep_cases.EXPORTS
pytestmark = pytest.mark.skipif(
    not all(importlib.util.find_spec(name) for name in EXPORTS),
    reason="polars et duckdb : groupe dev (uv sync)",
)


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def post(client, dag: dict, language: str, action: str = "code"):
    return client.post(
        "/tasks/actions", json={"type": action, "language": language, "dag": dag}
    )


def run(client, tmp_path: Path, tasks, language: str, extra_reads=()):
    """Lance le DAG `lecture → tasks → écriture` ; rend (en-tête, lignes)."""
    folder = tmp_path / language
    folder.mkdir()
    source = prep_cases.write_input(folder)
    reads = [prep_cases.read(name, str(source)) for name in ("src", *extra_reads)]
    body = {
        "id": "export",
        "tasks": reads
        + tasks
        + [prep_cases.write("out", tasks[-1]["id"], str(folder / "sortie"))],
    }
    response = post(client, body, language)
    assert response.status_code == 200, response.text[:500]
    completed = run_archive(response.content, folder)
    assert completed.returncode == 0, completed.stderr[-3000:]
    return prep_cases.read_output(folder / "sortie")


def step(task_id, task_type, dependency, params):
    return prep_cases.step(task_id, task_type, dependency, params)


def filter_step(condition):
    return [step("t", "filter", "src", condition)]


# Les tâches historiques, comparées à Pandas. Bornes ENTIÈRES : Pandas compare un décimal
# saisi (« 1.5 ») comme un texte et échoue (`py_value`, legacy) ; Polars et DuckDB typent le
# littéral selon la colonne. Les filtres portent des valeurs à apostrophe
# et des nulls (« qte » de Rennes, poire).
CLASSIC = {
    "filtre-egal": filter_step(
        {"type": "equal", "left": "region", "right": prep_cases.PACA}
    ),
    "filtre-different": filter_step(
        {"type": "not_equal", "left": "ville", "right": "Nice"}
    ),
    "filtre-superieur": filter_step({"type": "greater", "left": "qte", "right": "2"}),
    "filtre-superieur-egal": filter_step(
        {"type": "greater_or_equal", "left": "prix", "right": "2"}
    ),
    "filtre-inferieur": filter_step({"type": "less", "left": "prix", "right": "2"}),
    "filtre-inferieur-egal": filter_step(
        {"type": "less_or_equal", "left": "qte", "right": "3"}
    ),
    "filtre-entre": filter_step(
        {"type": "between", "left": "prix", "right": ["1", "2"]}
    ),
    "filtre-dans": filter_step(
        {"type": "in", "left": "ville", "right": ["Nice", "Rennes"]}
    ),
    "filtre-non-nul": filter_step({"type": "not_null", "left": "qte"}),
    # Sur une colonne SANS null : `str.contains` de Pandas rend NaN pour un null et le
    # masque échoue (legacy).
    "filtre-motif": filter_step({"type": "like", "left": "ville", "right": "^R"}),
    "filtre-et-ou": filter_step(
        {
            "type": "and",
            "conditions": [
                {
                    "type": "or",
                    "conditions": [
                        {"type": "equal", "left": "produit", "right": "pomme"},
                        {"type": "greater", "left": "prix", "right": "2"},
                    ],
                },
                {"type": "not_null", "left": "qte"},
            ],
        }
    ),
    "tri": [
        step(
            "t",
            "order",
            "src",
            {
                "columns": [
                    {"name": "region", "direction": "asc"},
                    {"name": "prix", "direction": "desc"},
                ]
            },
        )
    ],
    "renommage": [
        step("t", "rename", "src", {"old_name": "ville", "new_name": "commune"})
    ],
    "suppression": [step("t", "drop", "src", {"columns": ["tags", "ref"]})],
    "dedoublonnage": [
        step("t0", "select", "src", {"columns": ["region", "produit"]}),
        step("t", "distinct", "t0", {}),
    ],
    "agregation": [
        step(
            "t",
            "aggregation",
            "src",
            {
                "group_columns": ["region", "produit"],
                "aggregations": [
                    {"type": "sum", "columns": ["qte"]},
                    {"type": "mean", "columns": ["prix"]},
                    {"type": "min", "columns": ["prix"]},
                    {"type": "max", "columns": ["mois"]},
                    {"type": "count", "columns": ["qte"]},
                ],
            },
        )
    ],
    "affichage": [
        step("p", "print", "src", {"number_of_lines": 2}),
        step("t", "select", "src", {"columns": ["ville"]}),
    ],
}


def join_case(how: str, right_key: str):
    """Jointure de `src` avec un résumé par ville (renommé si `right_key` diffère) : clé de
    même nom ou non, et une colonne en double (« produit ») suffixée `_x`/`_y`."""
    summary = [
        step(
            "s1",
            "filter",
            "src2",
            {"type": "equal", "left": "produit", "right": "pomme"},
        ),
        step("s2", "select", "s1", {"columns": ["ville", "produit", "prix"]}),
        step("s3", "rename", "s2", {"old_name": "prix", "new_name": "prix_pomme"}),
    ]
    if right_key != "ville":
        summary.append(
            step("s4", "rename", "s3", {"old_name": "ville", "new_name": right_key})
        )
    right = summary[-1]["id"]
    left = [
        step(
            "l1",
            "filter",
            "src",
            {"type": "not_equal", "left": "ville", "right": "Toulon"},
        )
    ]
    return (
        left
        + summary
        + [
            {
                "id": "t",
                "type": "join",
                "dependency": ["l1", right],
                "params": {
                    "join_type": how,
                    "columns": [{"left": "ville", "right": right_key}],
                },
            }
        ]
    )


for how in ("inner", "left", "right", "outer"):
    CLASSIC[f"jointure-{how}"] = join_case(how, "ville")
    CLASSIC[f"jointure-{how}-noms-differents"] = join_case(how, "commune")

PARAMS = [
    pytest.param(name, language, id=f"{name}-{language}")
    for name in CLASSIC
    for language in EXPORTS
]


@pytest.mark.parametrize("name, language", PARAMS)
def test_export_matches_pandas(client, tmp_path, name, language):
    tasks = CLASSIC[name]
    extra = ("src2",) if any("src2" in t.get("dependency", []) for t in tasks) else ()
    reference = run(client, tmp_path, tasks, "pandas", extra)
    header, rows = run(client, tmp_path, tasks, language, extra)
    assert header == reference[0]
    assert sorted(rows, key=prep_cases.sort_key) == sorted(
        reference[1], key=prep_cases.sort_key
    )
    assert rows, "le cas doit rendre au moins une ligne"


PREP = [
    pytest.param(name, language, id=f"{name}-{language}")
    for name in prep_cases.CASES
    for language in EXPORTS
    if (name, language) not in prep_cases.REFUSED
    and prep_cases.CASES[name].rows is not None
]


@pytest.mark.parametrize("name, language", PREP)
def test_preparation_matches_pandas(client, tmp_path, name, language):
    """Les cas de préparation, comparés à la SORTIE Pandas (et non seulement aux lignes
    écrites à la main de `prep_cases`)."""
    case = prep_cases.CASES[name]
    tasks = case.tasks("src")
    reference = run(client, tmp_path, tasks, "pandas", case.extra_reads)
    header, rows = run(client, tmp_path, tasks, language, case.extra_reads)
    assert header == reference[0]
    assert sorted(rows, key=prep_cases.sort_key) == sorted(
        reference[1], key=prep_cases.sort_key
    )


# ── Archives ──────────────────────────────────────────────────────────────────


def archive(client, language, dag=None):
    body = dag or prep_cases.CASES["select"].dag("/data/entree", "/data/sortie")
    response = post(client, body, language)
    assert response.status_code == 200, response.text[:300]
    return unzip(response.content)


def test_polars_archive(client):
    files = archive(client, "polars")
    assert sorted(files) == ["pyproject.toml", "requirements.txt", "src/code.py"]
    assert files["requirements.txt"].splitlines() == ["polars>=1.30,<2"]
    assert files["src/code.py"].startswith("import polars as pl")


def test_duckdb_archive(client):
    files = archive(client, "duckdb")
    assert sorted(files) == [
        "pyproject.toml",
        "requirements.txt",
        RUNNER_FILE,
        SQL_FILE,
    ]
    assert files["requirements.txt"].splitlines() == ["duckdb>=1.1,<2"]
    sql = files[SQL_FILE]
    assert sql.startswith("-- Pipeline généré par graal")
    # Une instruction par tâche, chacune une vue (ou un COPY pour l'écriture).
    assert sql.count("CREATE OR REPLACE TEMP VIEW") == 2
    assert "COPY (SELECT * FROM \"df_t\") TO '/data/sortie.csv'" in sql
    assert "USES_S3 = False" in files[RUNNER_FILE]
    sql_tokens(sql)


def test_duckdb_sql_runs_without_the_runner(client, tmp_path):
    """Le script se rejoue sans le lanceur (fichiers locaux) : la CLI `duckdb` suffit."""
    import duckdb

    source = prep_cases.write_input(tmp_path)
    body = prep_cases.CASES["pivot"].dag(str(source), str(tmp_path / "sortie"))
    sql = unzip(post(client, body, "duckdb").content)[SQL_FILE]
    duckdb.connect().execute(sql)
    header, rows = prep_cases.read_output(tmp_path / "sortie")
    prep_cases.assert_result(prep_cases.CASES["pivot"], header, rows)


S3 = {
    "type": "s3",
    "options": {
        "bucket": "ventes",
        "access_key": "${AWS_ACCESS_KEY_ID}",
        "secret_key": "${AWS_SECRET_ACCESS_KEY}",
        "session_token": "${AWS_SESSION_TOKEN}",
        "endpoint": "${AWS_ENDPOINT_URL}",
        "region_name": "eu-west-3",
    },
}


def s3_dag():
    dag = prep_cases.CASES["select"].dag("brut/entree", "propre/sortie")
    dag["tasks"][0]["params"]["connector"] = S3
    dag["tasks"][-1]["params"]["connector"] = S3
    return dag


def test_polars_s3_reads_credentials_from_the_environment(client):
    code = archive(client, "polars", s3_dag())["src/code.py"]
    assert "pl.scan_csv('s3://ventes/brut/entree.csv'" in code
    assert "os.environ['AWS_ACCESS_KEY_ID']" in code
    assert "os.environ['AWS_SESSION_TOKEN']" in code
    assert "os.environ['AWS_ENDPOINT_URL']" in code
    assert "'aws_region': 'eu-west-3'" in code
    assert "${" not in code


def test_duckdb_s3_secret_is_built_at_run_time(client):
    files = archive(client, "duckdb", s3_dag())
    assert "read_csv('s3://ventes/brut/entree.csv'" in files[SQL_FILE]
    assert "AWS_" not in files[SQL_FILE]
    runner = files[RUNNER_FILE]
    assert "USES_S3 = True" in runner
    assert "S3_REGION = 'eu-west-3'" in runner
    assert 'os.environ["AWS_SECRET_ACCESS_KEY"]' in runner


def test_duckdb_runner_never_downloads_and_reads_the_image_directory(monkeypatch):
    """Le lanceur coupe l'autoinstallation et lit le répertoire d'extensions de l'image
    polars-duckdb (GRAAL_DUCKDB_EXTENSION_DIRECTORY) : aucun téléchargement pendant un run."""
    from etl.dag.visitors.languages.duckdb.main_visitor import RUNNER

    namespace: dict = {}
    exec(  # noqa: S102 — le lanceur FIGÉ, sous test
        compile(
            RUNNER.replace("{uses_s3}", "False").replace("{region}", "None"),
            "runner",
            "exec",
        ),
        namespace,
    )
    monkeypatch.delenv("GRAAL_DUCKDB_EXTENSION_DIRECTORY", raising=False)
    assert namespace["configuration"]() == {"autoinstall_known_extensions": False}
    monkeypatch.setenv("GRAAL_DUCKDB_EXTENSION_DIRECTORY", "/opt/duckdb/extensions")
    assert namespace["configuration"]() == {
        "autoinstall_known_extensions": False,
        "extension_directory": "/opt/duckdb/extensions",
    }


def test_duckdb_runner_quotes_environment_values(monkeypatch):
    """Le lanceur double l'apostrophe d'une valeur d'environnement : le secret ne peut pas
    sortir de son littéral."""
    from etl.dag.visitors.languages.duckdb.main_visitor import RUNNER

    namespace: dict = {}
    exec(  # noqa: S102 — le lanceur FIGÉ, sous test
        compile(
            RUNNER.replace("{uses_s3}", "True").replace("{region}", "None"),
            "runner",
            "exec",
        ),
        namespace,
    )
    executed = []

    class Connection:
        def execute(self, statement):
            executed.append(statement)

    monkeypatch.setenv("AWS_ACCESS_KEY_ID", "cle")
    monkeypatch.setenv("AWS_SECRET_ACCESS_KEY", "se'cret")
    monkeypatch.delenv("AWS_SESSION_TOKEN", raising=False)
    monkeypatch.setenv("AWS_ENDPOINT_URL", "http://minio.local:9000")
    namespace["s3_secret"](Connection())
    assert executed[0] == "LOAD httpfs"
    secret = executed[1]
    assert "SECRET 'se''cret'" in secret
    assert "ENDPOINT 'minio.local:9000'" in secret
    assert "USE_SSL false" in secret
    assert sql_strings(secret)[:2] == ["cle", "se'cret"]


# ── Refus nommés ──────────────────────────────────────────────────────────────


def sql_read():
    return {
        "id": "src",
        "type": "read",
        "params": {
            "type": "sql",
            "connector": {"type": "sql"},
            "structure": [{"name": "k", "type": "str"}],
            "object": {
                "type": "jdbc",
                "url": "postgresql://db",
                "db": "base",
                "table": "t",
                "user": "u",
                "password": "${secret:s1}",
            },
        },
    }


REFUSALS = {
    "sql": ({"id": "r", "tasks": [sql_read()]}, "a SQL database"),
    "azure": (
        {
            "id": "r",
            "tasks": [
                prep_cases.read("src", "/in")
                | {
                    "params": {
                        "type": "file",
                        "connector": {
                            "type": "azure",
                            "options": {
                                "storage_name": "compte",
                                "container": "conteneur",
                                "sas_token": "${secret:s1}",
                            },
                        },
                        "object": {"type": "csv", "path": "in"},
                    }
                }
            ],
        },
        "the 'azure' connector",
    ),
    "json": (
        {
            "id": "r",
            "tasks": [
                prep_cases.read("src", "/in")
                | {
                    "params": {
                        "type": "file",
                        "connector": {"type": "local"},
                        "object": {"type": "json", "path": "/in"},
                    }
                }
            ],
        },
        "the 'json' format",
    ),
    "expect": (
        {
            "id": "r",
            "tasks": [
                prep_cases.read("src", "/in"),
                step(
                    "q",
                    "expect",
                    "src",
                    {"checks": [{"check": "not_null", "column": "ville"}]},
                ),
            ],
        },
        "quality checks",
    ),
    "apercu": (
        {
            "id": "r",
            "tasks": [prep_cases.read("src", "/in"), step("p", "preview", "src", {})],
        },
        "the step preview",
    ),
}


@pytest.mark.parametrize("language", EXPORTS)
@pytest.mark.parametrize("name", list(REFUSALS))
def test_unsupported_is_refused_by_name(client, name, language):
    dag, reason = REFUSALS[name]
    for action in ("verify", "code"):
        response = post(client, dag, language, action)
        assert response.status_code == 400, response.text[:300]
        detail = response.json()["detail"]
        assert detail.startswith("UnsupportedTaskError"), detail
        assert language in detail and reason in detail, detail


@pytest.mark.parametrize("language", EXPORTS)
def test_model_training_is_refused(client, language):
    from tests.unit.dag import test_valid_dags

    dag = test_valid_dags.read_train_model_dag().model_dump(mode="json")
    response = post(client, dag, language, "verify")
    assert response.status_code == 400
    assert "Model training only possible" in response.text


def test_duckdb_refuses_columns_equal_but_for_case(client):
    """`REGION` et `region` : une seule colonne pour DuckDB — refus nommé, pas un résultat
    faux ; Polars, sensible à la casse, les garde."""
    body = prep_cases.CASES["string"].dag("/data/entree", "/data/sortie")
    response = post(client, body, "duckdb", "verify")
    assert response.status_code == 400
    assert "differ only by case" in response.json()["detail"]
    assert post(client, body, "polars", "verify").status_code == 200


def test_frameworks_list_names_the_exports(client):
    body = prep_cases.CASES["window-lag-lead"].dag("/data/entree", "/data/sortie")
    response = client.post("/tasks/actions", json={"type": "verify", "dag": body})
    assert response.status_code == 200
    _, frameworks = response.json()
    assert {"polars", "duckdb"} <= set(frameworks)
    assert "beam" not in frameworks and "dask" not in frameworks


def test_zip_is_valid(client):
    for language in EXPORTS:
        response = post(client, prep_cases.CASES["bin"].dag("/a", "/b"), language)
        assert zipfile.ZipFile(BytesIO(response.content)).testzip() is None
