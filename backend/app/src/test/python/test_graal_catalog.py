# SPDX-License-Identifier: Apache-2.0
"""Tests du module `graal` (templates/graal_catalog.py), le catalogue Iceberg des runs Python par le NOM.

Hors Maven (aucun Python dans `mvnw verify`). Depuis la racine du dépôt :

    uv run --no-project --python 3.12 \
      --with 'pyiceberg[pyarrow,sql-sqlite]==0.12.0' --with 'dask[dataframe,distributed]==2026.8.0' \
      --with pandas==3.0.6 --with pyarrow==25.0.1 --with pytest \
      python -m pytest -q backend/app/src/test/python

Le catalogue est un catalogue SQL pyiceberg sur SQLite, sous un répertoire temporaire : le module ne
connaît que les `properties` de iceberg.json, il ne voit pas la différence avec la façade REST. Le
chemin REST (jeton de run, signature S3 déportée) est prouvé sur k3d (docs/handoff/catalogue-moteurs.md).
"""

from __future__ import annotations

import importlib.util
import json
import os
import pathlib
import sys

import pandas as pd
import pyarrow as pa
import pytest

TEMPLATES = pathlib.Path(__file__).resolve().parents[2] / "main" / "resources" / "templates"


@pytest.fixture(scope="session")
def package_dir(tmp_path_factory):
    """Le module tel que le run l'écrit : /tmp/graal-catalog/python/graal/__init__.py."""
    root = tmp_path_factory.mktemp("python")
    (root / "graal").mkdir()
    (root / "graal" / "__init__.py").write_text((TEMPLATES / "graal_catalog.py").read_text(encoding="utf-8"))
    return root


@pytest.fixture()
def graal(package_dir, monkeypatch):
    monkeypatch.syspath_prepend(str(package_dir))
    # Les workers dask (processus « spawn ») importent `graal` par PYTHONPATH, comme dans le pod.
    monkeypatch.setenv("PYTHONPATH", os.pathsep.join([str(package_dir), os.environ.get("PYTHONPATH", "")]))
    sys.modules.pop("graal", None)
    spec = importlib.util.spec_from_file_location("graal", package_dir / "graal" / "__init__.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules["graal"] = module
    spec.loader.exec_module(module)
    yield module
    sys.modules.pop("graal", None)


JETON = "jeton-du-run-qui-ne-doit-pas-voyager"


@pytest.fixture()
def configured(graal, tmp_path, monkeypatch):
    """iceberg.json au format de l'init-container, sur un catalogue SQL local. Les propriétés portent un
    `token`, comme celles de la façade : pyiceberg le recopie dans les propriétés du FileIO des tables."""
    warehouse = tmp_path / "warehouse"
    warehouse.mkdir()
    config = {
        "catalog": "graal",
        "uri": "sqlite:///" + str(tmp_path / "catalog.db"),
        "namespace": "t_energie_demo",
        "token": JETON,
        "properties": {
            "type": "sql",
            "uri": "sqlite:///" + str(tmp_path / "catalog.db"),
            "warehouse": "file://" + str(warehouse),
            "token": JETON,
        },
    }
    path = tmp_path / "iceberg.json"
    path.write_text(json.dumps(config))
    monkeypatch.setenv("GRAAL_CATALOG_CONFIG", str(path))
    graal.catalog().create_namespace("t_energie_demo")
    return graal


def test_sans_jeton_le_module_le_dit(graal, tmp_path, monkeypatch):
    monkeypatch.setenv("GRAAL_CATALOG_CONFIG", str(tmp_path / "absent.json"))
    with pytest.raises(graal.CatalogUnavailable, match="/catalog/read"):
        graal.read_table("ventes")


def test_les_proprietes_passent_telles_quelles(graal, tmp_path, monkeypatch):
    """Adresse et authentification ne sont lues qu'ici : un catalogue OAuth2 ne change que iceberg.json."""
    seen = {}
    properties = {"type": "rest", "uri": "https://catalogue.example/catalog", "credential": "id:secret",
                  "oauth2-server-uri": "https://kc.example/token", "header.X-Iceberg-Access-Delegation": "vended-credentials"}
    path = tmp_path / "iceberg.json"
    path.write_text(json.dumps({"catalog": "graal", "namespace": "t_x", "properties": properties}))
    monkeypatch.setenv("GRAAL_CATALOG_CONFIG", str(path))
    import pyiceberg.catalog

    monkeypatch.setattr(pyiceberg.catalog, "load_catalog", lambda name, **kw: seen.update(name=name, **kw) or "cat")
    assert graal.catalog() == "cat"
    assert seen == {"name": "graal", **properties}


def test_ancien_format_uri_et_jeton(graal, tmp_path, monkeypatch):
    path = tmp_path / "iceberg.json"
    path.write_text(json.dumps({"uri": "http://graal-api/iceberg/x", "namespace": "t_x", "token": "jeton"}))
    monkeypatch.setenv("GRAAL_CATALOG_CONFIG", str(path))
    assert graal._properties(graal.config()) == {"type": "rest", "uri": "http://graal-api/iceberg/x", "token": "jeton"}


def test_noms_de_table(configured):
    graal = configured
    assert graal.identifier("ventes") == ("t_energie_demo", "ventes")
    assert graal.identifier("autre.ventes") == ("autre", "ventes")
    assert graal.identifier("graal.t_energie_demo.ventes") == ("t_energie_demo", "ventes")
    assert graal.identifier(("a", "b")) == ("a", "b")
    with pytest.raises(ValueError):
        graal.identifier("")


def test_ecrire_puis_relire_par_le_nom(configured):
    graal = configured
    graal.write_table(pd.DataFrame({"id": [1, 2, 3], "grp": ["a", "b", "a"]}), "ventes")
    table = graal.write_table(pa.table({"id": pa.array([4], pa.int64()), "grp": ["b"]}), "ventes")
    assert len(table.history()) == 2
    df = graal.read_table("ventes")
    assert sorted(df["id"]) == [1, 2, 3, 4]
    assert list(graal.read_table("ventes", columns=["grp"]).columns) == ["grp"]
    assert sorted(graal.read_table("ventes", row_filter="id >= 3")["id"]) == [3, 4]
    assert graal.read_arrow("graal.t_energie_demo.ventes").num_rows == 4
    graal.write_table(pd.DataFrame({"id": [9], "grp": ["c"]}), "ventes", mode="overwrite")
    assert graal.read_table("ventes")["id"].tolist() == [9]


def test_colonne_inconnue_refusee(configured):
    graal = configured
    graal.write_table(pd.DataFrame({"id": [1]}), "stricte")
    with pytest.raises(ValueError, match="intrus"):
        graal.write_table(pd.DataFrame({"id": [2], "intrus": ["x"]}), "stricte")
    with pytest.raises(ValueError, match="mode"):
        graal.write_table(pd.DataFrame({"id": [2]}), "stricte", mode="merge")


def test_create_false_exige_la_table(configured):
    from pyiceberg.exceptions import NoSuchTableError

    with pytest.raises(NoSuchTableError):
        configured.write_table(pd.DataFrame({"id": [1]}), "absente", create=False)


def test_dask_une_partition_par_fichier_lue_par_les_workers(configured):
    graal = configured
    from dask.distributed import Client, LocalCluster

    for lot in range(3):  # trois appends = trois fichiers de données
        graal.write_table(pd.DataFrame({"k": [i % 3 for i in range(100)], "v": range(lot * 100, lot * 100 + 100)}), "mesures")
    with LocalCluster(n_workers=2, threads_per_worker=1, processes=True, dashboard_address=None) as cluster, \
            Client(cluster):
        ddf = graal.read_table_dask("mesures")
        assert ddf.npartitions == 3
        assert int(ddf["v"].sum().compute()) == sum(range(300))
        filtered = graal.read_table_dask("mesures", columns=["v"], row_filter="v < 50")
        assert list(filtered.columns) == ["v"]
        assert int(filtered["v"].count().compute()) == 50


def _worker_io_cache_size():
    import graal

    return graal._worker_io.cache_info().currsize


def test_dask_le_jeton_du_run_ne_voyage_pas_dans_le_graphe(configured):
    """Le graphe de tâches (sérialisé vers le scheduler et les workers) ne porte ni le jeton du run ni
    les propriétés du FileIO : chaque worker reconstruit le sien depuis iceberg.json."""
    import cloudpickle
    from dask.distributed import Client, LocalCluster

    graal = configured
    graal.write_table(pd.DataFrame({"v": range(10)}), "secretes")
    graal.write_table(pd.DataFrame({"v": range(10, 20)}), "secretes")
    # Le défaut corrigé : le FileIO du client porte bien le jeton (ce qu'on passait avant aux workers).
    assert JETON in graal.load_table("secretes").io.properties.values()
    ddf = graal.read_table_dask("secretes")
    graph = dict(ddf.__dask_graph__())
    for blob in (cloudpickle.dumps(graph), cloudpickle.dumps(ddf)):
        assert JETON.encode() not in blob
    with LocalCluster(n_workers=2, threads_per_worker=1, processes=True, dashboard_address=None) as cluster, \
            Client(cluster) as client:
        assert int(ddf["v"].sum().compute()) == sum(range(20))
        # Un worker au moins (processus distinct du client) a reconstruit son FileIO depuis le catalogue.
        assert any(client.run(_worker_io_cache_size).values())


def test_dask_table_vide(configured):
    graal = configured
    graal.catalog().create_table(("t_energie_demo", "vide"), schema=pa.schema([("id", pa.int64())]))
    ddf = graal.read_table_dask("vide")
    assert list(ddf.columns) == ["id"] and len(ddf.compute()) == 0


def test_dask_refuse_les_fichiers_de_suppression(configured, monkeypatch):
    graal = configured
    graal.write_table(pd.DataFrame({"id": [1, 2]}), "avec_suppressions")
    from pyiceberg.table import DataScan

    real = DataScan.plan_files

    class Task:
        def __init__(self, task):
            self.file, self.delete_files = task.file, {"positional-delete.parquet"}

    monkeypatch.setattr(DataScan, "plan_files", lambda self: [Task(t) for t in real(self)])
    with pytest.raises(NotImplementedError, match="suppression"):
        graal.read_table_dask("avec_suppressions")


def test_le_fileio_d_un_worker_se_renouvelle(configured, monkeypatch):
    """#447 : des identifiants vendus expirent (1 h) ; le FileIO d'un worker ne vit pas plus d'une tranche
    de REFRESH_SECONDS, sinon ACCESS_DENIED au premier GetObject après l'expiration."""
    graal = configured
    graal.write_table(pd.DataFrame({"x": [1, 2]}), "renouvele")
    ident = graal.identifier("renouvele")
    location = graal.load_table("renouvele").metadata.location
    graal._worker_io.cache_clear()
    appels = []
    vrai = graal.catalog

    def compte():
        appels.append(1)
        return vrai()

    monkeypatch.setattr(graal, "catalog", compte)
    graal._worker_io(ident, location, 0)
    graal._worker_io(ident, location, 0)
    assert len(appels) == 1, "une fois par tranche"
    graal._worker_io(ident, location, 1)
    assert len(appels) == 2, "rechargé à la tranche suivante"
    # La tranche que _read_task passe : l'heure divisée par REFRESH_SECONDS.
    assert "int(time.time() // REFRESH_SECONDS)" in (TEMPLATES / "graal_catalog.py").read_text(encoding="utf-8")
