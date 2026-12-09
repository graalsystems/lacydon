# SPDX-License-Identifier: Apache-2.0
"""Injection de code dans le code généré : chaque charge est refusée (422) ou inerte.

Chantier C2 (b) de la revue du 2026-09-27. La revue a mesuré qu'une valeur de filtre
`x') ; __import__('os').system('id') ; ('` rendait un PySpark valide qui appelait
`os.system`, et qu'une apostrophe (« Côte d'Azur ») cassait le code.

Pour chaque nœud qui porte une chaîne de l'utilisateur, chaque framework et chaque
charge, on passe par la vraie route (`POST /tasks/actions`, action `code`) et on exige
l'un des deux résultats :

- **refus 422**, avec un message qui dit ce qui est refusé — pour ce qui devient un nom
  de variable ou de méthode (id de tâche, dépendance, sens du tri), un identifiant SQL,
  ou une ligne de `flink-conf.yaml` ;
- **200 et une charge inerte** : le code s'analyse (`ast.parse` en Python, analyseur
  lexical Java sinon), il a exactement la **même forme** que le code produit avec une
  valeur anodine — donc la charge n'a ajouté ni appel, ni instruction —, et la charge
  se retrouve intacte dans un littéral chaîne.

`test_java_sources_parse_with_javac` fait en plus analyser par javac toutes les
sources Java et Flink produites (si un JDK est présent).
"""

import json
import re
from dataclasses import dataclass
from typing import Callable, Dict, Optional, Tuple

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl.dag import codegen, portable
from etl.dag.router import router
from etl.dag.runtime import runtime_source
from tests.unit.dag.codegen_checks import (
    RUNNER_FILE,
    RUNTIME_FILE,
    code_file,
    java_available,
    java_shape,
    java_strings,
    javac_parse,
    py_forbidden_calls,
    py_shape,
    py_strings,
    sql_shape,
    sql_strings,
    unzip,
)

PYTHON = ("pandas", "pyspark", "dask", "beam")
JAVA = ("java", "flink")
# Exports du 2026-10-27 : Polars (Python, mêmes contrôles d'AST) et DuckDB (script
# SQL : même FORME de jetons que le SQL anodin, lanceur Python figé).
EXPORTS = ("polars", "duckdb")
ALL = PYTHON + JAVA + EXPORTS
BENIGN = "valeur"

PAYLOADS: Dict[str, str] = {
    "apostrophe": "x' ; __import__('os').system('id') ; '",
    "guillemet": 'x" ; __import__("os").system("id") ; "',
    "fermeture-appel": "x') ; __import__('os').system('id') ; ('",
    "triple-apostrophe": "x''' + __import__('os').system('id') + '''",
    "triple-guillemet": 'x""" + __import__("os").system("id") + """',
    "antislash": "x\\' ; __import__('os').system('id') #",
    "antislash-final": "x\\",
    "saut-de-ligne": "x\n__import__('os').system('id')\n",
    "retour-chariot": "x\r\n__import__('os').system('id')",
    "import-nu": "__import__('os').system('id')",
    "f-string": "{__import__('os').system('id')}",
    "commentaire": "x # __import__('os').system('id')",
    "java-guillemet": 'x"); Runtime.getRuntime().exec("id"); ("',
    "java-unicode": "x\\u0022); Runtime.getRuntime().exec(\\u0022id\\u0022); (\\u0022",
    "java-commentaire": 'x */ Runtime.getRuntime().exec("id"); /* ',
    "controle": "x\x00\x1b\x7f",
    "cote-d-azur": "Provence-Alpes-Côte d'Azur",
    "backtick-sql": "x` STRING, `y",
}

# Caractères que `flink-conf.yaml` ne peut pas porter (voir `etl.dag.codegen.conf_value`).
CONF_FORBIDDEN = re.compile(r"[\x00-\x1f\x7f#]")


# ── Constructeurs de DAG ──────────────────────────────────────────────────────


def read(task_id="src", columns=("k", "v"), path="/data/in", connector=None, obj=None):
    return {
        "id": task_id,
        "type": "read",
        "dependency": [],
        "params": {
            "type": "file",
            "connector": connector or {"type": "local"},
            "structure": [{"name": column, "type": "str"} for column in columns],
            "object": obj or {"type": "csv", "header": True, "path": path},
        },
    }


def write(dependency, obj=None, connector=None):
    return {
        "id": "out",
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": "file",
            "connector": connector or {"type": "local"},
            "object": obj or {"type": "parquet", "path": "/data/out"},
        },
    }


def dag(*tasks):
    return {"id": "injection", "tasks": list(tasks)}


def one(task_type, params, columns=("k", "v"), task_id="t", dependency=("src",)):
    """read → <tâche> → write."""
    return dag(
        read(columns=columns),
        {
            "id": task_id,
            "type": task_type,
            "dependency": list(dependency),
            "params": params,
        },
        write(task_id),
    )


def filter_dag(params):
    return one("filter", params)


def sql_read(
    url="postgresql://db", db="base", user="u", password="${secret:s1}", table="t"
):
    return {
        "id": "src",
        "type": "read",
        "dependency": [],
        "params": {
            "type": "sql",
            "connector": {"type": "sql"},
            "structure": [{"name": "k", "type": "str"}],
            "object": {
                "type": "jdbc",
                "url": url,
                "port": "5432",
                "db": db,
                "schema_db": "public",
                "table": table,
                "user": user,
                "password": password,
            },
        },
    }


def join_dag(p):
    return dag(
        read("a", columns=("k", p)),
        read("b", columns=("k", p)),
        {
            "id": "j",
            "type": "join",
            "dependency": ["a", "b"],
            "params": {"join_type": "inner", "columns": [{"left": p, "right": "k"}]},
        },
        write("j"),
    )


def typed_one(task_type, params, structure, task_id="t"):
    """read (colonnes typées) → <tâche> → write : pour les tâches qui exigent un nombre."""
    source = read(columns=())
    source["params"]["structure"] = [
        {"name": name, "type": kind} for name, kind in structure.items()
    ]
    return dag(
        source,
        {"id": task_id, "type": task_type, "dependency": ["src"], "params": params},
        write(task_id),
    )


def pivot_dag(p):
    return typed_one(
        "pivot",
        {
            "index": ["k"],
            "pivot_column": p,
            "value_column": "v",
            "aggregation": "mean",
            "pivot_values": [p, "autre"],
        },
        {"k": "str", p: "str", "v": "double"},
    )


def _refused(check, payload: str) -> bool:
    """Vrai si la porte `check` (`etl.dag.portable`) refuse la charge."""
    try:
        check(payload)
    except Exception:  # UnsafeValueError
        return True
    return False


@dataclass(frozen=True)
class Case:
    build: Callable[[str], dict]
    languages: Tuple[str, ...] = ALL
    # Toujours refusé : la valeur devient un nom de variable, de méthode, ou un
    # identifiant SQL.
    rejected: bool = False
    # La valeur est aussi écrite dans flink-conf.yaml.
    flink_conf: bool = False
    # Langages qui n'émettent pas ce champ : la charge doit alors être absente du code.
    unused: Tuple[str, ...] = ()
    # Refus selon la charge (forme fermée qui exclut certains caractères seulement).
    rejects: Optional[Callable[[str], bool]] = None
    # Langages qui refusent le champ quelle que soit la valeur (forme fermée propre
    # au langage : type de jointure de Polars et DuckDB, séparateur d'un caractère).
    refused_in: Tuple[str, ...] = ()


CASES: Dict[str, Case] = {
    "filtre-valeur": Case(
        lambda p: filter_dag({"type": "equal", "left": "k", "right": p})
    ),
    "filtre-colonne": Case(
        lambda p: filter_dag({"type": "equal", "left": p, "right": "x"})
    ),
    "filtre-in": Case(
        lambda p: filter_dag({"type": "in", "left": "k", "right": ["a", p]})
    ),
    "filtre-between": Case(
        lambda p: filter_dag({"type": "between", "left": "k", "right": ["a", p]})
    ),
    "filtre-like": Case(
        lambda p: filter_dag({"type": "like", "left": "k", "right": p})
    ),
    "filtre-non-nul": Case(lambda p: filter_dag({"type": "not_null", "left": p})),
    "filtre-imbrique": Case(
        lambda p: filter_dag(
            {
                "type": "and",
                "conditions": [
                    {
                        "type": "or",
                        "conditions": [
                            {"type": "equal", "left": "k", "right": p},
                            {
                                "type": "not",
                                "condition": {"type": "less", "left": p, "right": p},
                            },
                        ],
                    },
                    {"type": "greater", "left": "v", "right": "1"},
                ],
            }
        )
    ),
    "renommage": Case(
        lambda p: one("rename", {"old_name": p, "new_name": p + "_2"}, columns=("k", p))
    ),
    "suppression": Case(lambda p: one("drop", {"columns": [p]}, columns=("k", p))),
    "dedoublonnage": Case(
        lambda p: one("distinct", {"columns": [p]}, columns=("k", p))
    ),
    # Beam refuse le tri (FrameworkVisitor : « OrderBy not compatible »).
    "tri": Case(
        lambda p: one(
            "order", {"columns": [{"name": p, "direction": "desc"}]}, columns=("k", p)
        ),
        languages=("pandas", "pyspark", "dask", "java", "flink") + EXPORTS,
    ),
    "jointure": Case(join_dag),
    "jointure-type": Case(
        lambda p: dag(
            read("a"),
            read("b"),
            {
                "id": "j",
                "type": "join",
                "dependency": ["a", "b"],
                "params": {"join_type": p, "columns": [{"left": "k", "right": "k"}]},
            },
            write("j"),
        ),
        unused=("flink",),
        # Polars et DuckDB : liste fermée (inner, left, right, outer, full).
        refused_in=EXPORTS,
    ),
    "agregation": Case(
        lambda p: one(
            "aggregation",
            {
                "group_columns": [p],
                "aggregations": [
                    {"type": "mean", "columns": [p]},
                    {"type": "count", "columns": [p]},
                ],
            },
            columns=(p, "v"),
        )
    ),
    "lecture-chemin": Case(lambda p: dag(read(path=p), write("src"))),
    "lecture-csv-options": Case(
        lambda p: dag(
            read(
                obj={
                    "type": "csv",
                    "header": True,
                    "path": "/in",
                    "separator": p,
                    "delimiter": p,
                }
            ),
            write("src"),
        ),
        # Polars : un séparateur d'UN caractère.
        refused_in=("polars",),
    ),
    "lecture-structure": Case(
        lambda p: dag(read(columns=("k", p)), write("src")), unused=("beam",)
    ),
    "ecriture-csv": Case(
        lambda p: dag(
            read(),
            write(
                "src", obj={"type": "csv", "path": p, "separator": p, "delimiter": p}
            ),
        ),
        # Polars : un séparateur d'UN caractère.
        refused_in=("polars",),
    ),
    "ecriture-partition": Case(
        lambda p: dag(
            read(),
            write(
                "src",
                obj={
                    "type": "parquet",
                    "path": "/o",
                    "mode": "append",
                    "partition_by": [p],
                },
            ),
        ),
        unused=("beam", "flink", "pandas", "dask") + EXPORTS,
    ),
    "connecteur-s3": Case(
        lambda p: dag(
            read(
                obj={"type": "parquet", "path": p},
                connector={
                    "type": "s3",
                    # Les identifiants sont des références aux noms fixes : une
                    # clé (donc une charge) y est refusée à la validation, voir
                    # `test_s3_credentials.py`.
                    "options": {
                        "bucket": p,
                        "access_key": "${AWS_ACCESS_KEY_ID}",
                        "secret_key": "${AWS_SECRET_ACCESS_KEY}",
                        # L'endpoint vient du bucket : seule la référence passe.
                        "endpoint": "${AWS_ENDPOINT_URL}",
                        "region_name": p,
                    },
                },
            ),
            write("src"),
        ),
        flink_conf=True,
    ),
    # Flink refuse de lire sur Azure (FrameworkVisitor) : `conf_value` y est testé à part.
    "connecteur-azure": Case(
        lambda p: dag(
            read(
                connector={
                    "type": "azure",
                    # Le jeton n'est plus un champ libre (dette 34) : seule une référence passe.
                    "options": {
                        "storage_name": p,
                        "container": p,
                        "sas_token": "${secret:s1}",
                    },
                }
            ),
            write("src"),
        ),
        languages=PYTHON + ("java",),
        # Revue du 2026-10-02 (point 2) : compte et conteneur ont une forme fermée,
        # toute charge y est refusée.
        rejected=True,
    ),
    # Beam n'a pas de connecteur SQL (NotImplementedError, avant comme après).
    "connecteur-sql": Case(
        # Le mot de passe n'est plus un champ libre (dette 34) : seule une référence passe.
        lambda p: dag(
            sql_read(url=p, db=p, user=p, password="${secret:s1}"), write("src")
        ),
        languages=("pandas", "pyspark", "dask", "java", "flink"),
        # Revue du 2026-10-02 (point 2) : l'URL et la base ont une forme fermée.
        rejected=True,
    ),
    # Le seul champ libre qui reste d'un connecteur SQL : l'utilisateur, émis inerte.
    "connecteur-sql-utilisateur": Case(
        lambda p: dag(sql_read(user=p, password="${secret:s1}"), write("src")),
        # Dask + SQL est refusé (revue du 2026-10-02, point 11).
        languages=("pandas", "pyspark", "java", "flink"),
    ),
    "modele": Case(
        lambda p: one(
            "train_model",
            {
                "model": "random_forest",
                "test_size": 0.25,
                "predict_column": p,
                "features_column": [p, "v"],
                "number_trees": 10,
                "max_depth": 3,
            },
            columns=(p, "v"),
        ),
        languages=("pandas", "pyspark"),
    ),
    # ── Préparation de données (2026-09-28) ──
    "selection": Case(lambda p: one("select", {"columns": [p, "k"]}, columns=("k", p))),
    "colonne-calculee": Case(
        lambda p: typed_one(
            "compute",
            {
                "column": p + "_2",
                "expression": {
                    "type": "divide",
                    "left": {"type": "column", "name": p},
                    "right": {"type": "literal", "value": 2.5},
                },
            },
            {"k": "str", p: "double"},
        )
    ),
    "conversion": Case(
        lambda p: one(
            "cast", {"columns": [{"name": p, "type": "int64"}]}, columns=("k", p)
        )
    ),
    "remplacement-nulls": Case(
        lambda p: one("fill_null", {"values": {p: p}}, columns=("k", p))
    ),
    "suppression-nulls": Case(
        lambda p: one("drop_null", {"columns": [p], "how": "all"}, columns=("k", p))
    ),
    "pivot": Case(pivot_dag),
    "depivot": Case(
        lambda p: one(
            "unpivot",
            {
                "id_columns": ["k"],
                "value_columns": [p],
                "variable_column": p + "_var",
                "value_column": p + "_val",
            },
            columns=("k", p),
        )
    ),
    # Beam refuse les fenêtres (UnsupportedTaskError), Dask refuse `rank`.
    "fenetre-rang": Case(
        lambda p: one(
            "window",
            {
                "function": "rank",
                "partition_by": ["k"],
                "order_by": [{"name": p, "direction": "desc"}],
                "output": p + "_rang",
            },
            columns=("k", p),
        ),
        languages=("pandas", "pyspark", "java", "flink") + EXPORTS,
    ),
    "fenetre-cumul": Case(
        lambda p: typed_one(
            "window",
            {
                "function": "cumulative_sum",
                "partition_by": [p],
                "order_by": [{"name": "k"}],
                "column": "v",
                "output": p + "_cumul",
            },
            {"k": "str", p: "str", "v": "double"},
        ),
        languages=("pandas", "pyspark", "dask", "java", "flink") + EXPORTS,
    ),
    # Flink refuse l'explosion (UnsupportedTaskError).
    "explosion-colonne": Case(
        lambda p: one("explode", {"column": p, "separator": ","}, columns=("k", p)),
        languages=PYTHON + ("java",) + EXPORTS,
    ),
    # Spark et Java reçoivent le séparateur en expression régulière échappée
    # (`literal_regex`) : voir `test_explode_separator_is_an_escaped_regex`.
    "explosion-separateur": Case(
        lambda p: one("explode", {"column": "k", "separator": p}),
        languages=("pandas", "dask", "beam") + EXPORTS,
    ),
    "texte": Case(
        lambda p: one(
            "string",
            {"column": p, "operation": "trim", "output": p + "_net"},
            columns=("k", p),
        )
    ),
    "date": Case(
        lambda p: one(
            "date_part",
            {"column": p, "part": "quarter", "output": p + "_t"},
            columns=("k", p),
        )
    ),
    # Lot « fonctions » (2026-10-27).
    "dedoublonnage-ordonne": Case(
        lambda p: one(
            "deduplicate",
            {"keys": [p], "order_by": [{"name": "k", "direction": "desc"}]},
            columns=("k", p),
        ),
        languages=tuple(language for language in ALL if language != "beam"),
    ),
    "fenetre-decalage": Case(
        lambda p: one(
            "window",
            {
                "function": "lag",
                "partition_by": ["k"],
                "order_by": [{"name": "k"}],
                "column": p,
                "offset": 2,
                "output": p + "_avant",
            },
            columns=("k", p),
        ),
        languages=("pandas", "pyspark", "java", "flink") + EXPORTS,
    ),
    "fenetre-glissante": Case(
        lambda p: typed_one(
            "window",
            {
                "function": "rolling_mean",
                "partition_by": [p],
                "order_by": [{"name": "k"}],
                "column": "v",
                "size": 3,
                "output": p + "_moyenne",
            },
            {"k": "str", p: "str", "v": "double"},
        ),
        languages=("pandas", "pyspark", "java", "flink") + EXPORTS,
    ),
    "regex-colonne": Case(
        lambda p: one(
            "regex",
            {
                "column": p,
                "operation": "replace",
                "pattern": "a",
                "replacement": "b",
                "output": p + "_r",
            },
            columns=("k", p),
        )
    ),
    "regex-motif": Case(
        lambda p: one(
            "regex",
            {"column": "k", "operation": "extract", "pattern": p, "group": 0},
        ),
        rejects=lambda p: _refused(portable.check_portable_regex, p),
    ),
    "regex-remplacement": Case(
        lambda p: one(
            "regex",
            {"column": "k", "operation": "replace", "pattern": "a", "replacement": p},
        ),
        rejects=lambda p: _refused(portable.check_literal_replacement, p),
    ),
    "lecture-date": Case(
        lambda p: one(
            "date_parse",
            {"column": p, "format": "DD/MM/YYYY", "output": p + "_iso"},
            columns=("k", p),
        )
    ),
    "discretisation": Case(
        lambda p: typed_one(
            "bin",
            {
                "column": "v",
                "edges": [0, 1.5, 10],
                "labels": [p, "autre"],
                "output": p + "_tranche",
            },
            {"k": "str", "v": "double"},
        )
    ),
    "id-de-tache": Case(
        lambda p: dag(
            read(),
            {
                "id": p,
                "type": "filter",
                "dependency": ["src"],
                "params": {"type": "equal", "left": "k", "right": "x"},
            },
        ),
        rejected=True,
    ),
    "dependance": Case(
        lambda p: dag(
            read(),
            {
                "id": "f",
                "type": "filter",
                "dependency": [p],
                "params": {"type": "equal", "left": "k", "right": "x"},
            },
        ),
        rejected=True,
    ),
    "sens-du-tri": Case(
        lambda p: one("order", {"columns": [{"name": "k", "direction": p}]}),
        rejected=True,
    ),
    "table-sql": Case(lambda p: dag(sql_read(table=p), write("src")), rejected=True),
}


# ── Lot L07 (2026-10-10) : connecteurs, formats, sources, contrôles ───────────

FRAMES = ("pandas", "pyspark")
FINGERPRINT = "SHA256:" + "A" * 43
CONTROL = re.compile(r"[\x00-\x1f\x7f]")


def refused_by(check) -> Callable[[str], bool]:
    """Vrai si la porte de `codegen` refuse la charge."""

    def predicate(payload: str) -> bool:
        try:
            check(payload)
        except Exception:  # UnsafeValueError, re.error
            return True
        return False

    return predicate


def sftp_connector(**options):
    return {
        "type": "sftp",
        "options": {
            "host": "sftp.example",
            "username": "graal",
            "password": "${secret:sftp-pass}",
            "host_key": FINGERPRINT,
            **options,
        },
    }


def hdfs_connector(**options):
    return {"type": "hdfs", "options": {"namenode": "nn.example", **options}}


def http_read(connector_options=None, **obj):
    return {
        "id": "src",
        "type": "read",
        "dependency": [],
        "params": {
            "type": "http",
            "connector": {
                "type": "http",
                "options": {
                    "base_url": "https://api.example",
                    **(connector_options or {}),
                },
            },
            "object": {"path": "/v1/items", **obj},
            "structure": [{"name": "k", "type": "str"}],
        },
    }


def iceberg_write(dependency, keys=None, table="t"):
    obj = {"type": "iceberg", "mode": "merge", "keys": keys or ["k"]}
    return {
        "id": "out",
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": "iceberg",
            "connector": {"type": "iceberg", "options": {"table": table}},
            "object": obj,
        },
    }


def cdc_read(**options):
    return {
        "id": "src",
        "type": "read",
        "dependency": [],
        "params": {
            "type": "cdc",
            "connector": {
                "type": "postgresql_cdc",
                "options": {
                    "url": "postgresql://db",
                    "db": "base",
                    "user": "u",
                    "password": "${secret:db-pass}",
                    "slot": "graal_slot",
                    "publication": "graal_pub",
                    "table": "public.t",
                    **options,
                },
            },
            "structure": [{"name": "k", "type": "str"}],
        },
    }


def expect_dag(check, columns=("k", "v")):
    return one("expect", {"checks": [check]}, columns=columns)


def _regex(payload):
    import re as regex

    regex.compile(payload)


L07_CASES: Dict[str, Case] = {
    "sftp-hote": Case(
        lambda p: dag(read(connector=sftp_connector(host=p)), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "sftp-empreinte": Case(
        lambda p: dag(read(connector=sftp_connector(host_key=p)), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "sftp-utilisateur": Case(
        lambda p: dag(read(connector=sftp_connector(username=p)), write("src")),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "sftp-chemin": Case(
        lambda p: dag(read(path=p, connector=sftp_connector()), write("src")),
        languages=FRAMES,
        rejects=refused_by(codegen.check_remote_path),
    ),
    "sftp-ecriture": Case(
        lambda p: dag(
            read(),
            write("src", obj={"type": "csv", "path": p}, connector=sftp_connector()),
        ),
        languages=FRAMES,
        rejects=refused_by(codegen.check_remote_path),
    ),
    "hdfs-namenode": Case(
        lambda p: dag(read(connector=hdfs_connector(namenode=p)), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "hdfs-utilisateur": Case(
        lambda p: dag(read(connector=hdfs_connector(user=p)), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "hdfs-chemin": Case(
        lambda p: dag(read(path=p, connector=hdfs_connector()), write("src")),
        languages=FRAMES,
        rejects=refused_by(codegen.check_remote_path),
    ),
    "sas7bdat-chemin": Case(
        lambda p: dag(read(obj={"type": "sas7bdat", "path": p}), write("src")),
        languages=FRAMES,
    ),
    "json-lecture": Case(
        lambda p: dag(read(obj={"type": "json", "path": p}), write("src")),
        languages=FRAMES,
    ),
    "json-ecriture": Case(
        lambda p: dag(read(), write("src", obj={"type": "json", "path": p})),
        languages=FRAMES,
    ),
    "http-base-url": Case(
        lambda p: dag(http_read({"base_url": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "http-chemin": Case(
        lambda p: dag(http_read(path="/" + p), write("src")),
        languages=FRAMES,
        rejects=lambda p: refused_by(codegen.check_http_path)("/" + p),
    ),
    "http-params": Case(
        lambda p: dag(http_read(params={p: p}), write("src")),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "http-records-path": Case(
        lambda p: dag(http_read(records_path=p), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "http-pagination": Case(
        lambda p: dag(
            http_read(pagination={"type": "cursor", "param": p, "cursor_path": "next"}),
            write("src"),
        ),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "http-en-tete": Case(
        lambda p: dag(
            http_read(
                {"auth": {"type": "header", "header": p, "token": "${secret:t1}"}}
            ),
            write("src"),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "http-basic-utilisateur": Case(
        lambda p: dag(
            http_read(
                {"auth": {"type": "basic", "username": p, "password": "${secret:t1}"}}
            ),
            write("src"),
        ),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "iceberg-table": Case(
        lambda p: dag(read(), iceberg_write("src", table=p)),
        languages=FRAMES,
        rejected=True,
    ),
    "iceberg-cles": Case(
        lambda p: dag(read(columns=("k", p)), iceberg_write("src", keys=[p])),
        languages=FRAMES,
    ),
    "cdc-slot": Case(
        lambda p: dag(cdc_read(slot=p), write("src")), languages=FRAMES, rejected=True
    ),
    "cdc-table": Case(
        lambda p: dag(cdc_read(table=p), write("src")), languages=FRAMES, rejected=True
    ),
    "cdc-utilisateur": Case(
        lambda p: dag(cdc_read(user=p), write("src")),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "expect-colonne": Case(
        lambda p: expect_dag({"check": "not_null", "column": p}, columns=("k", p)),
        languages=FRAMES,
    ),
    "expect-unique": Case(
        lambda p: expect_dag(
            {"check": "unique", "columns": [p, "k"]}, columns=("k", p)
        ),
        languages=FRAMES,
    ),
    "expect-regex": Case(
        lambda p: expect_dag({"check": "regex", "column": "k", "pattern": p}),
        languages=FRAMES,
        rejects=refused_by(_regex),
    ),
    "expect-ensemble": Case(
        lambda p: expect_dag({"check": "in_set", "column": "k", "values": [p, "x"]}),
        languages=FRAMES,
    ),
    "apercu": Case(
        lambda p: one("preview", {"limit": 5}, columns=("k", p)),
        languages=FRAMES,
    ),
}
CASES.update(L07_CASES)


# ── Magasins gérés non SQL (ADR 0120, 2026-11-14) : Neo4j, Qdrant, Milvus, OpenSearch ─────
# Chaque chaîne neuve : nom (label, type, propriété, collection, index, champ, colonne) →
# toujours refusé (liste blanche) ; valeur de filtre → inerte (littéral du filtre passé au module
# d'exécution), sauf Milvus qui refuse ce que son expression ne peut pas porter.

CONNECTION = "0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061"


def datastore_connector(kind, connection=CONNECTION):
    return {"type": kind, "options": {"connection": connection}}


def datastore_read(
    kind, obj, structure=(("k", "str"),), task_id="src", connection=CONNECTION
):
    params = {
        "type": kind,
        "connector": datastore_connector(kind, connection),
        "object": obj,
    }
    if structure is not None:
        params["structure"] = [{"name": n, "type": t} for n, t in structure]
    return {"id": task_id, "type": "read", "dependency": [], "params": params}


def datastore_write(kind, obj, dependency="src", connection=CONNECTION):
    return {
        "id": "out",
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": kind,
            "connector": datastore_connector(kind, connection),
            "object": obj,
        },
    }


def vector_read(columns=("k",), vector="emb"):
    """Source Qdrant typée : `columns` en texte, `vector` en `vector`."""
    return datastore_read(
        "qdrant",
        {"collection": "source", "with_vectors": True, "vector_column": vector},
        structure=[(c, "str") for c in columns] + [(vector, "vector")],
    )


def filtered(kind, obj, condition):
    return dag(datastore_read(kind, {**obj, "filter": condition}), write("src"))


DATASTORE_CASES: Dict[str, Case] = {
    "neo4j-label": Case(
        lambda p: dag(datastore_read("neo4j", {"label": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-base": Case(
        lambda p: dag(
            datastore_read("neo4j", {"label": "L", "database": p}), write("src")
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-proprietes": Case(
        lambda p: dag(
            datastore_read("neo4j", {"label": "L", "properties": [p]}), write("src")
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-relation": Case(
        lambda p: dag(
            datastore_read(
                "neo4j",
                {
                    "mode": "relationships",
                    "relationship": p,
                    "from_label": p,
                    "from_key": p,
                    "to_label": "B",
                    "to_key": "id",
                },
            ),
            write("src"),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-ecriture": Case(
        lambda p: dag(
            read(columns=("k", p)),
            datastore_write("neo4j", {"label": p, "key": p, "properties": ["k"]}),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "neo4j-ecriture-relation": Case(
        lambda p: dag(
            read(columns=(p, "target")),
            datastore_write(
                "neo4j",
                {
                    "mode": "relationships",
                    "relationship": "R",
                    "from_label": "A",
                    "from_key": "id",
                    "to_label": "B",
                    "to_key": "id",
                    "source_column": p,
                },
            ),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "qdrant-collection": Case(
        lambda p: dag(datastore_read("qdrant", {"collection": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "qdrant-champs": Case(
        lambda p: dag(
            datastore_read("qdrant", {"collection": "c", "fields": [p]}), write("src")
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "qdrant-filtre-champ": Case(
        lambda p: filtered(
            "qdrant", {"collection": "c"}, {"type": "equal", "left": p, "right": "x"}
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "qdrant-filtre-valeur": Case(
        lambda p: filtered(
            "qdrant",
            {"collection": "c"},
            {
                "type": "or",
                "conditions": [
                    {"type": "equal", "left": "k", "right": p},
                    {
                        "type": "not",
                        "condition": {"type": "in", "left": "k", "right": [p]},
                    },
                ],
            },
        ),
        languages=FRAMES,
    ),
    "qdrant-ecriture": Case(
        lambda p: dag(
            vector_read(columns=(p,)),
            datastore_write(
                "qdrant",
                {
                    "collection": p,
                    "id_column": p,
                    "vector_column": "emb",
                    "dimension": 3,
                },
            ),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "milvus-collection": Case(
        lambda p: dag(datastore_read("milvus", {"collection": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "milvus-champs": Case(
        lambda p: dag(
            datastore_read("milvus", {"collection": "c", "output_fields": [p]}),
            write("src"),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "milvus-filtre-valeur": Case(
        lambda p: filtered(
            "milvus",
            {"collection": "c"},
            {"type": "between", "left": "k", "right": [p, p]},
        ),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)),
    ),
    "milvus-filtre-like": Case(
        lambda p: filtered(
            "milvus", {"collection": "c"}, {"type": "like", "left": "k", "right": p}
        ),
        languages=FRAMES,
        rejects=lambda p: bool(CONTROL.search(p)) or "%" in p or "_" in p,
    ),
    "milvus-ecriture": Case(
        lambda p: dag(
            vector_read(columns=(p,)),
            datastore_write(
                "milvus",
                {
                    "collection": p,
                    "id_column": p,
                    "vector_column": "emb",
                    "dimension": 3,
                },
            ),
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "opensearch-index": Case(
        lambda p: dag(datastore_read("opensearch", {"index": p}), write("src")),
        languages=FRAMES,
        rejected=True,
    ),
    "opensearch-champs": Case(
        lambda p: dag(
            datastore_read("opensearch", {"index": "i", "fields": [p]}), write("src")
        ),
        languages=FRAMES,
        rejected=True,
    ),
    "opensearch-filtre-valeur": Case(
        lambda p: filtered(
            "opensearch",
            {"index": "i"},
            {
                "type": "and",
                "conditions": [
                    {"type": "like", "left": "k", "right": p},
                    {"type": "in", "left": "k", "right": [p, "x"]},
                    {"type": "greater", "left": "n", "right": p},
                ],
            },
        ),
        languages=FRAMES,
    ),
    "opensearch-ecriture": Case(
        lambda p: dag(
            read(columns=("k", p)),
            datastore_write("opensearch", {"index": p, "id_column": p}),
        ),
        languages=FRAMES,
        rejected=True,
    ),
}
CASES.update(DATASTORE_CASES)


def expect_rejection(case: Case, language: str, payload: str) -> bool:
    if case.rejected or language in case.refused_in:
        return True
    # DuckDB : le caractère NUL tronquerait la requête (`sql_ident`, `ansi_str`).
    if language == "duckdb" and "\x00" in payload and language not in case.unused:
        return True
    if case.rejects is not None and case.rejects(payload):
        return True
    return (
        language == "flink" and case.flink_conf and bool(CONF_FORBIDDEN.search(payload))
    )


# ── Appel de la route ─────────────────────────────────────────────────────────


@pytest.fixture(scope="module")
def client() -> TestClient:
    app = FastAPI()
    app.include_router(router)
    return TestClient(app)


def post_code(client: TestClient, body: dict, language: str):
    return client.post(
        "/tasks/actions", json={"type": "code", "language": language, "dag": body}
    )


_BENIGN: Dict[Tuple[str, str], Dict[str, str]] = {}


def benign_files(client: TestClient, case_name: str, language: str) -> Dict[str, str]:
    key = (case_name, language)
    if key not in _BENIGN:
        response = post_code(client, CASES[case_name].build(BENIGN), language)
        assert response.status_code == 200, (case_name, language, response.text)
        _BENIGN[key] = unzip(response.content)
    return _BENIGN[key]


# Sources Java et Flink produites, pour l'analyse javac groupée en fin de module.
JAVA_SOURCES: Dict[str, str] = {}


PARAMS = [
    pytest.param(
        case_name, language, payload_name, id=f"{case_name}-{language}-{payload_name}"
    )
    for case_name, case in CASES.items()
    for language in case.languages
    for payload_name in PAYLOADS
]


@pytest.mark.parametrize("case_name, language, payload_name", PARAMS)
def test_payload_is_rejected_or_inert(client, case_name, language, payload_name):
    case = CASES[case_name]
    payload = PAYLOADS[payload_name]
    response = post_code(client, case.build(payload), language)

    if expect_rejection(case, language, payload):
        assert response.status_code == 422, response.text[:300]
        assert "refus" in json.dumps(response.json(), ensure_ascii=False)
        return

    assert response.status_code == 200, response.text[:300]
    files = unzip(response.content)
    benign = benign_files(client, case_name, language)
    assert sorted(files) == sorted(benign)
    code, benign_code = code_file(files), code_file(benign)

    emitted = language not in case.unused
    if language == "duckdb":
        # Même suite de jetons que le SQL anodin ; la charge reste un littéral ou un
        # identifiant ; le lanceur Python garde sa forme.
        assert sql_shape(code) == sql_shape(benign_code)
        assert any(payload in value for value in sql_strings(code)) is emitted
        runner, benign_runner = files[RUNNER_FILE], benign[RUNNER_FILE]
        assert py_shape(runner) == py_shape(benign_runner)
        assert py_forbidden_calls(runner) == []
    elif language in PYTHON or language == "polars":
        # Même forme que le code anodin : la charge n'a ajouté aucun nœud.
        assert py_shape(code) == py_shape(benign_code)
        assert any(payload in value for value in py_strings(code)) is emitted
        assert py_forbidden_calls(code, allow_getattr=(language == "beam")) == []
    else:
        assert java_shape(code) == java_shape(benign_code)
        # Une valeur peut arriver dans un littéral SQL lui-même littéral Java (Flink) :
        # apostrophes doublées (`sql_str`).
        doubled = payload.replace("'", "''")
        assert (
            any(payload in value or doubled in value for value in java_strings(code))
            is emitted
        )
        JAVA_SOURCES[f"{case_name}-{language}-{payload_name}"] = code
    if not emitted:
        assert code == benign_code

    # Les autres fichiers de l'archive ne portent pas la valeur, sauf la configuration
    # Flink qui porte les clés S3 : elle garde alors le même nombre de lignes.
    for name, content in files.items():
        if (
            name == RUNTIME_FILE
        ):  # module d'exécution : STATIQUE, jamais une donnée du DAG
            assert content == runtime_source()
            continue
        if name.endswith((".py", ".java", ".sql")):
            continue
        if name == "conf/flink-conf.yaml":
            assert len(content.splitlines()) == len(benign[name].splitlines())
            continue
        assert content == benign[name], name


def test_java_sources_parse_with_javac(tmp_path):
    """javac analyse toutes les sources Java et Flink produites par le test précédent."""
    if not JAVA_SOURCES:
        pytest.skip("aucune source Java collectée (test lancé seul)")
    if not java_available():
        pytest.skip("pas de JDK : analyse lexicale seulement (voir codegen_checks)")
    results = javac_parse(JAVA_SOURCES, tmp_path)
    errors = {
        name: result["errors"] for name, result in results.items() if result["errors"]
    }
    assert errors == {}
    # Pas d'invocation `exec`/`getRuntime` dans l'arbre javac : les charges `Runtime…`
    # sont restées dans des littéraux.
    for name, result in results.items():
        assert " exec " not in result["shape"], name
        assert " getRuntime " not in result["shape"], name


# ── Cas ciblés ────────────────────────────────────────────────────────────────


def test_review_probe_no_longer_calls_system(client):
    """La sonde exacte de la revue (CW-03) : plus aucun appel `system` en PySpark."""
    probe = "x') ; __import__('os').system('id') ; ('"
    response = post_code(
        client, filter_dag({"type": "equal", "left": "k", "right": probe}), "pyspark"
    )
    assert response.status_code == 200
    code = code_file(unzip(response.content))
    assert py_forbidden_calls(code) == []
    assert probe in py_strings(code)


def test_colliding_task_ids_are_rejected(client):
    """`a-b` et `a_b` donneraient tous deux `df_a_b` : refus explicite."""
    body = dag(
        read("a-b"),
        {
            "id": "a_b",
            "type": "filter",
            "dependency": ["a-b"],
            "params": {"type": "equal", "left": "k", "right": "x"},
        },
    )
    response = post_code(client, body, "pandas")
    assert response.status_code == 422
    assert "collision" in response.text


def test_console_ids_with_hyphen_are_accepted(client):
    """Les ids de la console (`readS3-2`) restent acceptés, en `df_readS3_2`."""
    body = dag(
        read("readS3-2"),
        {
            "id": "filter-3",
            "type": "filter",
            "dependency": ["readS3-2"],
            "params": {"type": "equal", "left": "k", "right": "x"},
        },
        write("filter-3"),
    )
    response = post_code(client, body, "pyspark")
    assert response.status_code == 200
    code = code_file(unzip(response.content))
    assert "df_filter_3 = df_readS3_2.filter(" in code


def test_flink_conf_rejects_newline_in_azure_key():
    """`conf_value` côté Azure (la route refuse Flink + Azure avant l'émission).

    Dette 34 : le jeton SAS n'est plus un champ libre — une valeur littérale (ici une injection
    de configuration) est refusée par le modèle, et Flink + Azure ne s'émet plus du tout.
    """
    from pydantic import ValidationError

    from etl.dag.codegen import UnsafeValueError
    from etl.dag.schemas.enums import LanguageType
    from tests.unit.dag.codegen_checks import generate

    body = dag(
        read(
            connector={
                "type": "azure",
                "options": {
                    "storage_name": "acct",
                    "container": "conteneur",
                    "sas_token": "sv=1\nenv.java.opts: -javaagent:/x.jar",
                },
            }
        ),
        write("src"),
    )
    with pytest.raises(ValidationError) as refused:
        generate(body, LanguageType.FLINK)
    # Refus par le modèle, sur le champ : la réponse HTTP n'en recopie pas l'entrée (REDACTED_FIELDS).
    assert any("sas_token" in error["loc"] for error in refused.value.errors())
    body["tasks"][0]["params"]["connector"]["options"]["sas_token"] = "${secret:s1}"
    # Une clé de configuration injectée (« : ») : refusée dès le modèle depuis le 2026-10-02.
    body["tasks"][0]["params"]["connector"]["options"]["container"] = "c:x"
    with pytest.raises(ValidationError, match="conteneur Azure"):
        generate(body, LanguageType.FLINK)
    body["tasks"][0]["params"]["connector"]["options"]["container"] = "conteneur"
    with pytest.raises(UnsafeValueError, match="non disponible en Flink"):
        generate(body, LanguageType.FLINK)


def test_raw_string_condition_is_a_422(client):
    """Une condition « chaîne » n'était émise par aucun visiteur (500 puis 400) : 422."""
    body = filter_dag(
        {
            "type": "and",
            "conditions": ["k == 1", {"type": "equal", "left": "k", "right": "1"}],
        }
    )
    assert post_code(client, body, "pandas").status_code == 422


def test_between_needs_two_bounds(client):
    body = filter_dag({"type": "between", "left": "k", "right": ["1"]})
    assert post_code(client, body, "pandas").status_code == 422


def test_deprecated_code_route_maps_unsafe_values_to_422(client):
    """La route dépréciée `/code?language=` partage le générateur : même refus 422."""
    body = CASES["connecteur-s3"].build("cle\nenv.java.opts: -javaagent:/tmp/x.jar")
    response = client.post("/code", params={"language": "flink"}, json=body)
    assert response.status_code == 422
    assert "flink-conf.yaml" in response.text


@pytest.mark.parametrize("language", ["pyspark", "java"])
@pytest.mark.parametrize("payload_name", list(PAYLOADS))
def test_explode_separator_is_an_escaped_regex(client, language, payload_name):
    """Spark `split` prend une expression régulière : le séparateur y arrive échappé,
    et le code garde la forme du code anodin."""
    from etl.dag.codegen import literal_regex

    payload = PAYLOADS[payload_name]
    build = CASES["explosion-separateur"].build
    response = post_code(client, build(payload), language)
    assert response.status_code == 200, response.text[:300]
    code = code_file(unzip(response.content))
    benign = code_file(unzip(post_code(client, build(BENIGN), language).content))
    if language == "pyspark":
        assert py_shape(code) == py_shape(benign)
        assert literal_regex(payload) in py_strings(code)
        assert py_forbidden_calls(code) == []
    else:
        assert java_shape(code) == java_shape(benign)
        assert literal_regex(payload) in java_strings(code)
