# SPDX-License-Identifier: Apache-2.0
"""Jeu de données et cas des tâches de préparation (2026-09-28) — un outil, pas une suite.

Chaque cas est un DAG `lecture CSV → tâche(s) → écriture CSV`, le schéma que la
vérification doit inférer pour la tâche, et les lignes attendues à l'exécution. Les
mêmes cas servent :

- à la génération dans les six langages (`test_prep_generation.py`) : code analysable,
  ou refus NOMMÉ quand le langage ne sait pas porter la tâche (`REFUSED`) ;
- à l'exécution réelle du code généré (`test_prep_execution.py`) : Pandas toujours,
  Dask, PySpark et Beam quand ils sont installés.

Les données portent volontairement une apostrophe (« Côte d'Azur »), un séparateur qui
est un métacaractère d'expression régulière (« | ») et des nulls.
"""

import csv
import glob
import math
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple

PACA = "Provence-Alpes-Côte d'Azur"
BZH = "Bretagne"

STRUCTURE = [
    {"name": "region", "type": "str"},
    {"name": "ville", "type": "str"},
    {"name": "mois", "type": "str"},
    {"name": "produit", "type": "str"},
    {"name": "qte", "type": "double"},
    {"name": "prix", "type": "double"},
    {"name": "tags", "type": "str"},
    # 2026-10-27 : une date au format français (dont une impossible et une mal formée)
    # et une référence de commande, pour les boîtes `date_parse` et `regex`.
    {"name": "date_fr", "type": "str"},
    {"name": "ref", "type": "str"},
]
HEADER = [column["name"] for column in STRUCTURE]
# `qte` est lue en double : une colonne entière avec un null n'a pas de type pandas
# non nullable, et le lecteur Pandas généré impose `dtype`.
ROWS = [
    [
        PACA,
        "Nice",
        "2024-01-15",
        "pomme",
        "3",
        "1.5",
        "bio|local",
        "15/01/2024",
        "CMD-0042/A",
    ],
    [
        PACA,
        "Nice",
        "2024-02-10",
        "poire",
        "1",
        "2.0",
        "local",
        "10/02/2024",
        "CMD-0007/B",
    ],
    [PACA, "Toulon", "2024-01-20", "pomme", "5", "1.5", "", "31/02/2024", ""],
    [BZH, "Rennes", "2024-03-05", "pomme", "2", "1.25", "bio", "5/3/2024", "REF 12"],
    [BZH, "Rennes", "2024-03-05", "poire", "", "2.5", "bio|promo", "", "cmd-0099/C"],
]

LANGUAGES = ("pandas", "pyspark", "dask", "beam", "java", "flink", "polars", "duckdb")
# Exports du 2026-10-27 : code généré, exécuté et comparé à Pandas ici, sans runtime de run.
EXPORTS = ("polars", "duckdb")


def normalize(value):
    """Une cellule CSV, quel que soit le moteur : null → None, `3.0` → 3, `1.50` → 1.5."""
    if value is None:
        return None
    text = str(value).strip()
    if text in ("", "nan", "NaN", "<NA>", "None", "null"):
        return None
    try:
        number = float(text)
    except ValueError:
        return text
    if math.isfinite(number) and number == int(number):
        return int(number)
    return number


def write_input(folder: Path, header: bool = True) -> Path:
    with (folder / "entree.csv").open("w", newline="", encoding="utf-8") as handle:
        writer = csv.writer(handle)
        if header:
            writer.writerow(HEADER)
        writer.writerows(ROWS)
    return folder / "entree"


# ── Construction des DAG ──────────────────────────────────────────────────────


def read(task_id: str, path: str, structure=None, header: bool = True) -> dict:
    return {
        "id": task_id,
        "type": "read",
        "params": {
            "type": "file",
            "connector": {"type": "local"},
            "structure": structure or STRUCTURE,
            "object": {"type": "csv", "header": header, "path": path},
        },
    }


def write(task_id: str, dependency: str, path: str, header: bool = True) -> dict:
    return {
        "id": task_id,
        "type": "write",
        "dependency": [dependency],
        "params": {
            "type": "file",
            "connector": {"type": "local"},
            "object": {"type": "csv", "header": header, "path": path},
        },
    }


def step(task_id: str, task_type: str, dependency, params: dict) -> dict:
    if isinstance(dependency, str):
        dependency = [dependency]
    return {
        "id": task_id,
        "type": task_type,
        "dependency": dependency,
        "params": params,
    }


@dataclass
class Case:
    """`tasks(src)` : les tâches entre la lecture `src` et l'écriture ; la dernière est
    celle dont le schéma est vérifié et le résultat écrit."""

    tasks: Callable[[str], List[dict]]
    schema: List[Tuple[str, str]]
    rows: Optional[List[tuple]] = None
    # Vérification alternative quand le résultat n'est pas déterministe.
    check: Optional[Callable[[List[str], List[tuple]], None]] = None
    extra_reads: Tuple[str, ...] = ()
    # Langages qui ne comparent pas les lignes (le code tourne, le résultat diffère
    # d'une façon documentée) : aucun aujourd'hui, la place est gardée pour le dire.
    loose: Tuple[str, ...] = field(default=())

    def dag(self, input_path: str, output_path: str, header: bool = True) -> dict:
        """`header=False` pour Flink : il n'écrit pas d'en-tête CSV (FrameworkVisitor)."""
        tasks = self.tasks("src")
        reads = [
            read(name, input_path, header=header) for name in ("src", *self.extra_reads)
        ]
        return {
            "id": "preparation",
            "tasks": reads
            + tasks
            + [write("out", tasks[-1]["id"], output_path, header)],
        }


def input_rows() -> List[tuple]:
    return [tuple(normalize(value) for value in row) for row in ROWS]


def expect_subset(size: int):
    def check(header, rows):
        assert header == HEADER
        assert len(rows) == size, rows
        assert set(rows) <= set(input_rows()), rows

    return check


CASES: Dict[str, Case] = {
    "select": Case(
        lambda s: [step("t", "select", s, {"columns": ["produit", "region"]})],
        [("produit", "str"), ("region", "str")],
        rows=[
            ("pomme", PACA),
            ("poire", PACA),
            ("pomme", PACA),
            ("pomme", BZH),
            ("poire", BZH),
        ],
    ),
    "union": Case(
        # La seconde entrée a ses colonnes dans un autre ordre : l'union est PAR NOM.
        lambda s: [
            step("reverse", "select", "src2", {"columns": list(reversed(HEADER))}),
            step("t", "union", [s, "reverse"], {"distinct": False}),
        ],
        [(column["name"], column["type"]) for column in STRUCTURE],
        rows=input_rows() * 2,
        extra_reads=("src2",),
    ),
    "union-distinct": Case(
        lambda s: [step("t", "union", [s, "src2"], {"distinct": True})],
        [(column["name"], column["type"]) for column in STRUCTURE],
        rows=input_rows(),
        extra_reads=("src2",),
    ),
    "limit": Case(
        lambda s: [step("t", "limit", s, {"n": 2})],
        [(column["name"], column["type"]) for column in STRUCTURE],
        check=expect_subset(2),
    ),
    "sample": Case(
        lambda s: [step("t", "sample", s, {"fraction": 1.0, "seed": 7})],
        [(column["name"], column["type"]) for column in STRUCTURE],
        rows=input_rows(),
    ),
    "compute": Case(
        lambda s: [
            step(
                "t",
                "compute",
                s,
                {
                    "column": "montant d'achat",
                    "expression": {
                        "type": "multiply",
                        "left": {"type": "column", "name": "qte"},
                        "right": {
                            "type": "add",
                            "left": {"type": "column", "name": "prix"},
                            "right": {"type": "literal", "value": 1},
                        },
                    },
                },
            ),
            step(
                "t2",
                "compute",
                "t",
                {
                    "column": "demi",
                    "expression": {
                        "type": "divide",
                        "left": {"type": "literal", "value": 5},
                        "right": {"type": "literal", "value": 2},
                    },
                },
            ),
            step(
                "t3", "select", "t2", {"columns": ["ville", "montant d'achat", "demi"]}
            ),
        ],
        [("ville", "str"), ("montant d'achat", "double"), ("demi", "double")],
        rows=[
            ("Nice", 7.5, 2.5),
            ("Nice", 3, 2.5),
            ("Toulon", 12.5, 2.5),
            ("Rennes", 4.5, 2.5),
            ("Rennes", None, 2.5),
        ],
    ),
    "cast": Case(
        lambda s: [
            step(
                "t",
                "cast",
                s,
                {
                    "columns": [
                        {"name": "prix", "type": "int32"},
                        {"name": "qte", "type": "str"},
                    ]
                },
            ),
            step("t2", "select", "t", {"columns": ["ville", "prix", "qte"]}),
        ],
        [("ville", "str"), ("prix", "int32"), ("qte", "str")],
        # `qte` lue en double puis convertie en texte : « 3.0 », normalisé en 3.
        rows=[
            ("Nice", 1, 3),
            ("Nice", 2, 1),
            ("Toulon", 1, 5),
            ("Rennes", 1, 2),
            ("Rennes", 2, None),
        ],
    ),
    "fill-null": Case(
        lambda s: [
            step("t", "fill_null", s, {"values": {"qte": 0, "tags": "aucun"}}),
            step("t2", "select", "t", {"columns": ["produit", "qte", "tags"]}),
        ],
        [("produit", "str"), ("qte", "double"), ("tags", "str")],
        rows=[
            ("pomme", 3, "bio|local"),
            ("poire", 1, "local"),
            ("pomme", 5, "aucun"),
            ("pomme", 2, "bio"),
            ("poire", 0, "bio|promo"),
        ],
    ),
    "drop-null": Case(
        lambda s: [
            step("t", "drop_null", s, {"columns": ["qte", "prix"], "how": "any"})
        ],
        [(column["name"], column["type"]) for column in STRUCTURE],
        rows=[row for row in input_rows() if row[4] is not None],
    ),
    "pivot": Case(
        lambda s: [
            step(
                "t",
                "pivot",
                s,
                {
                    "index": ["region"],
                    "pivot_column": "produit",
                    "value_column": "qte",
                    "aggregation": "sum",
                    "pivot_values": ["pomme", "poire", "kiwi"],
                },
            )
        ],
        [
            ("region", "str"),
            ("pomme", "double"),
            ("poire", "double"),
            ("kiwi", "double"),
        ],
        # (Bretagne, poire) n'a qu'une quantité nulle : null, pas 0 ; kiwi n'existe pas.
        rows=[(PACA, 8, 1, None), (BZH, 2, None, None)],
    ),
    "unpivot": Case(
        lambda s: [
            step(
                "t",
                "unpivot",
                s,
                {
                    "id_columns": ["ville", "produit"],
                    "value_columns": ["qte", "prix"],
                    "variable_column": "mesure",
                    "value_column": "valeur",
                },
            )
        ],
        [("ville", "str"), ("produit", "str"), ("mesure", "str"), ("valeur", "double")],
        rows=[
            ("Nice", "pomme", "qte", 3),
            ("Nice", "poire", "qte", 1),
            ("Toulon", "pomme", "qte", 5),
            ("Rennes", "pomme", "qte", 2),
            ("Rennes", "poire", "qte", None),
            ("Nice", "pomme", "prix", 1.5),
            ("Nice", "poire", "prix", 2),
            ("Toulon", "pomme", "prix", 1.5),
            ("Rennes", "pomme", "prix", 1.25),
            ("Rennes", "poire", "prix", 2.5),
        ],
    ),
    "window-row-number": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "row_number",
                    "partition_by": ["region"],
                    "order_by": [
                        {"name": "mois", "direction": "asc"},
                        {"name": "produit"},
                    ],
                    "output": "rang",
                },
            ),
            step(
                "t2", "select", "t", {"columns": ["region", "mois", "produit", "rang"]}
            ),
        ],
        [("region", "str"), ("mois", "str"), ("produit", "str"), ("rang", "int32")],
        rows=[
            (PACA, "2024-01-15", "pomme", 1),
            (PACA, "2024-01-20", "pomme", 2),
            (PACA, "2024-02-10", "poire", 3),
            (BZH, "2024-03-05", "poire", 1),
            (BZH, "2024-03-05", "pomme", 2),
        ],
    ),
    "window-rank": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "rank",
                    "partition_by": ["region"],
                    "order_by": [{"name": "mois", "direction": "desc"}],
                    "output": "rang",
                },
            ),
            step(
                "t2", "select", "t", {"columns": ["region", "mois", "produit", "rang"]}
            ),
        ],
        [("region", "str"), ("mois", "str"), ("produit", "str"), ("rang", "int32")],
        rows=[
            (PACA, "2024-02-10", "poire", 1),
            (PACA, "2024-01-20", "pomme", 2),
            (PACA, "2024-01-15", "pomme", 3),
            (BZH, "2024-03-05", "poire", 1),
            (BZH, "2024-03-05", "pomme", 1),
        ],
    ),
    "window-dense-rank": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "dense_rank",
                    "order_by": [{"name": "prix", "direction": "desc"}],
                    "output": "rang",
                },
            ),
            step("t2", "select", "t", {"columns": ["ville", "produit", "rang"]}),
        ],
        [("ville", "str"), ("produit", "str"), ("rang", "int32")],
        rows=[
            ("Rennes", "poire", 1),
            ("Nice", "poire", 2),
            ("Nice", "pomme", 3),
            ("Toulon", "pomme", 3),
            ("Rennes", "pomme", 4),
        ],
    ),
    "window-cumulative-sum": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "cumulative_sum",
                    "partition_by": ["region"],
                    "order_by": [{"name": "mois"}, {"name": "produit"}],
                    "column": "prix",
                    "output": "cumul",
                },
            ),
            step(
                "t2", "select", "t", {"columns": ["region", "mois", "produit", "cumul"]}
            ),
        ],
        [("region", "str"), ("mois", "str"), ("produit", "str"), ("cumul", "double")],
        rows=[
            (PACA, "2024-01-15", "pomme", 1.5),
            (PACA, "2024-01-20", "pomme", 3),
            (PACA, "2024-02-10", "poire", 5),
            (BZH, "2024-03-05", "poire", 2.5),
            (BZH, "2024-03-05", "pomme", 3.75),
        ],
    ),
    "explode": Case(
        lambda s: [
            step("t", "explode", s, {"column": "tags", "separator": "|"}),
            step("t2", "select", "t", {"columns": ["ville", "produit", "tags"]}),
        ],
        [("ville", "str"), ("produit", "str"), ("tags", "str")],
        rows=[
            ("Nice", "pomme", "bio"),
            ("Nice", "pomme", "local"),
            ("Nice", "poire", "local"),
            ("Toulon", "pomme", None),
            ("Rennes", "pomme", "bio"),
            ("Rennes", "poire", "bio"),
            ("Rennes", "poire", "promo"),
        ],
    ),
    "string": Case(
        lambda s: [
            step(
                "t",
                "string",
                s,
                {"column": "region", "operation": "upper", "output": "REGION"},
            ),
            step("t2", "string", "t", {"column": "ville", "operation": "lower"}),
            step("t3", "select", "t2", {"columns": ["REGION", "ville"]}),
        ],
        [("REGION", "str"), ("ville", "str")],
        rows=[
            (PACA.upper(), "nice"),
            (PACA.upper(), "nice"),
            (PACA.upper(), "toulon"),
            (BZH.upper(), "rennes"),
            (BZH.upper(), "rennes"),
        ],
    ),
    "date-part": Case(
        lambda s: [
            step(
                "t", "date_part", s, {"column": "mois", "part": "month", "output": "m"}
            ),
            step(
                "t2",
                "date_part",
                "t",
                {"column": "mois", "part": "year", "output": "annee"},
            ),
            step("t3", "select", "t2", {"columns": ["mois", "m", "annee"]}),
        ],
        [("mois", "str"), ("m", "int32"), ("annee", "int32")],
        rows=[
            ("2024-01-15", 1, 2024),
            ("2024-02-10", 2, 2024),
            ("2024-01-20", 1, 2024),
            ("2024-03-05", 3, 2024),
            ("2024-03-05", 3, 2024),
        ],
    ),
    # ── Lot « fonctions » (2026-10-27) ────────────────────────────────────────
    "deduplicate": Case(
        # La ligne la plus RÉCENTE par ville ; Rennes a deux lignes le même jour,
        # départagées par le produit.
        lambda s: [
            step(
                "t",
                "deduplicate",
                s,
                {
                    "keys": ["ville"],
                    "order_by": [
                        {"name": "mois", "direction": "desc"},
                        {"name": "produit", "direction": "asc"},
                    ],
                },
            ),
            step("t2", "select", "t", {"columns": ["ville", "mois", "produit"]}),
        ],
        [("ville", "str"), ("mois", "str"), ("produit", "str")],
        rows=[
            ("Nice", "2024-02-10", "poire"),
            ("Toulon", "2024-01-20", "pomme"),
            ("Rennes", "2024-03-05", "poire"),
        ],
    ),
    "window-lag-lead": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "lag",
                    "partition_by": ["region"],
                    "order_by": [{"name": "mois"}, {"name": "produit"}],
                    "column": "prix",
                    "output": "prix_precedent",
                },
            ),
            step(
                "t2",
                "window",
                "t",
                {
                    "function": "lead",
                    "partition_by": ["region"],
                    "order_by": [{"name": "mois"}, {"name": "produit"}],
                    "column": "qte",
                    "offset": 1,
                    "output": "qte_suivante",
                },
            ),
            step(
                "t3",
                "select",
                "t2",
                {
                    "columns": [
                        "region",
                        "mois",
                        "produit",
                        "prix_precedent",
                        "qte_suivante",
                    ]
                },
            ),
        ],
        [
            ("region", "str"),
            ("mois", "str"),
            ("produit", "str"),
            ("prix_precedent", "double"),
            ("qte_suivante", "double"),
        ],
        rows=[
            (PACA, "2024-01-15", "pomme", None, 5),
            (PACA, "2024-01-20", "pomme", 1.5, 1),
            (PACA, "2024-02-10", "poire", 1.5, None),
            (BZH, "2024-03-05", "poire", None, 2),
            (BZH, "2024-03-05", "pomme", 2.5, None),
        ],
    ),
    "window-rolling": Case(
        lambda s: [
            step(
                "t",
                "window",
                s,
                {
                    "function": "rolling_mean",
                    "partition_by": ["region"],
                    "order_by": [{"name": "mois"}, {"name": "produit"}],
                    "column": "prix",
                    "size": 2,
                    "output": "prix_moyen_2",
                },
            ),
            # Sans partition, sur tout le jeu ; le null de Rennes (poire) est ignoré.
            step(
                "t2",
                "window",
                "t",
                {
                    "function": "rolling_sum",
                    "order_by": [{"name": "mois"}, {"name": "produit"}],
                    "column": "qte",
                    "size": 2,
                    "output": "qte_2",
                },
            ),
            step(
                "t3",
                "select",
                "t2",
                {"columns": ["mois", "produit", "prix_moyen_2", "qte_2"]},
            ),
        ],
        [
            ("mois", "str"),
            ("produit", "str"),
            ("prix_moyen_2", "double"),
            ("qte_2", "double"),
        ],
        rows=[
            ("2024-01-15", "pomme", 1.5, 3),
            ("2024-01-20", "pomme", 1.5, 8),
            ("2024-02-10", "poire", 1.75, 6),
            ("2024-03-05", "poire", 2.5, 1),
            ("2024-03-05", "pomme", 1.875, 2),
        ],
    ),
    "regex-extract": Case(
        # Groupe 2 de la première correspondance, puis toute la correspondance (groupe 0) ;
        # sensible à la casse (« cmd-0099/C » ne correspond pas au premier motif).
        lambda s: [
            step(
                "t",
                "regex",
                s,
                {
                    "column": "ref",
                    "operation": "extract",
                    "pattern": "([A-Z]+)-(\\d+)",
                    "group": 2,
                    "output": "numero",
                },
            ),
            step(
                "t2",
                "regex",
                "t",
                {
                    "column": "ref",
                    "operation": "extract",
                    "pattern": "\\d+",
                    "group": 0,
                    "output": "chiffres",
                },
            ),
            step("t3", "select", "t2", {"columns": ["ref", "numero", "chiffres"]}),
        ],
        [("ref", "str"), ("numero", "str"), ("chiffres", "str")],
        rows=[
            ("CMD-0042/A", "0042", "0042"),
            ("CMD-0007/B", "0007", "0007"),
            (None, None, None),
            ("REF 12", None, "12"),
            ("cmd-0099/C", None, "0099"),
        ],
    ),
    "regex-replace": Case(
        lambda s: [
            step(
                "t",
                "regex",
                s,
                {
                    "column": "ref",
                    "operation": "replace",
                    "pattern": "[0-9]",
                    "replacement": "#",
                    "output": "masquee",
                },
            ),
            step("t2", "select", "t", {"columns": ["ville", "masquee"]}),
        ],
        [("ville", "str"), ("masquee", "str")],
        rows=[
            ("Nice", "CMD-####/A"),
            ("Nice", "CMD-####/B"),
            ("Toulon", None),
            ("Rennes", "REF ##"),
            ("Rennes", "cmd-####/C"),
        ],
    ),
    "date-parse": Case(
        # 31/02 n'existe pas, « 5/3/2024 » n'a pas la forme JJ/MM/AAAA : nulls partout.
        lambda s: [
            step(
                "t",
                "date_parse",
                s,
                {"column": "date_fr", "format": "DD/MM/YYYY", "output": "date_iso"},
            ),
            step(
                "t2",
                "date_part",
                "t",
                {"column": "date_iso", "part": "month", "output": "m"},
            ),
            step("t3", "select", "t2", {"columns": ["date_fr", "date_iso", "m"]}),
        ],
        [("date_fr", "str"), ("date_iso", "str"), ("m", "int32")],
        rows=[
            ("15/01/2024", "2024-01-15", 1),
            ("10/02/2024", "2024-02-10", 2),
            ("31/02/2024", None, None),
            ("5/3/2024", None, None),
            (None, None, None),
        ],
    ),
    "bin": Case(
        lambda s: [
            step(
                "t",
                "bin",
                s,
                {
                    "column": "prix",
                    "edges": [0, 1.5, 2.5, 10],
                    "labels": ["bas", "moyen", "haut"],
                    "output": "gamme",
                },
            ),
            # 5 est hors des bornes [0, 4[ : null ; une quantité nulle aussi.
            step(
                "t2",
                "bin",
                "t",
                {
                    "column": "qte",
                    "edges": [0, 2, 4],
                    "labels": ["peu", "beaucoup"],
                    "output": "volume",
                },
            ),
            step("t3", "select", "t2", {"columns": ["prix", "gamme", "qte", "volume"]}),
        ],
        [("prix", "double"), ("gamme", "str"), ("qte", "double"), ("volume", "str")],
        rows=[
            (1.5, "moyen", 3, "beaucoup"),
            (2.0, "moyen", 1, "peu"),
            (1.5, "moyen", 5, None),
            (1.25, "bas", 2, "beaucoup"),
            (2.5, "haut", None, None),
        ],
    ),
}

# Ce que chaque langage refuse, par un `UnsupportedTaskError` nommé à la vérification.
REFUSED = {
    # 2026-10-27 : DuckDB ne distingue pas « REGION » de « region » (identifiants
    # insensibles à la casse) ; le cas `string` produit les deux.
    ("string", "duckdb"),
    ("deduplicate", "beam"),
    ("window-lag-lead", "beam"),
    ("window-lag-lead", "dask"),
    ("window-rolling", "beam"),
    ("window-rolling", "dask"),
    ("limit", "beam"),
    ("window-row-number", "beam"),
    ("window-rank", "beam"),
    ("window-dense-rank", "beam"),
    ("window-cumulative-sum", "beam"),
    ("window-rank", "dask"),
    ("window-dense-rank", "dask"),
    ("explode", "flink"),
}


# ── Lecture et comparaison des résultats ──────────────────────────────────────


def read_output(
    base: Path, names: Optional[List[str]] = None
) -> Tuple[List[str], List[tuple]]:
    """Le résultat écrit : un fichier (Pandas, Dask), un dossier de parts (Spark, Flink)
    ou des éclats (Beam, `sortie.csv-00000-of-00001`). `names` : sortie sans en-tête."""
    target = Path(f"{base}.csv")
    if target.is_dir():
        files = sorted(glob.glob(str(target / "part-*")))
    elif target.exists():
        files = [str(target)]
    else:
        files = sorted(glob.glob(f"{target}-*"))
    assert files, f"aucune sortie sous {target}"
    header: List[str] = []
    rows: List[tuple] = []
    for name in files:
        with open(name, encoding="utf-8", newline="") as handle:
            reader = list(csv.reader(handle))
        if names is not None:
            header = list(names)
            rows += [tuple(normalize(value) for value in row) for row in reader]
            continue
        if not reader:
            continue
        header = reader[0]
        rows += [tuple(normalize(value) for value in row) for row in reader[1:]]
    return header, rows


def sort_key(row: tuple):
    return tuple("" if value is None else str(value) for value in row)


def assert_result(case: Case, header: List[str], rows: List[tuple]):
    if case.check is not None:
        case.check(header, rows)
        return
    assert header == [name for name, _ in case.schema]
    expected = [tuple(normalize(value) for value in row) for row in case.rows]
    assert sorted(rows, key=sort_key) == sorted(expected, key=sort_key)
