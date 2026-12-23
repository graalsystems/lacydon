# SPDX-License-Identifier: Apache-2.0
"""Tests of the `graal` module (templates/graal_catalog.py), the Iceberg catalog of Python runs by NAME.

Outside Maven (no Python in `mvnw verify`). From the repository root:

    uv run --no-project --python 3.12 \
      --with 'pyiceberg[pyarrow,sql-sqlite]==0.12.0' --with 'dask[dataframe,distributed]==2026.8.0' \
      --with pandas==3.0.6 --with pyarrow==25.0.1 --with pytest \
      python -m pytest -q backend/app/src/test/python

The catalog is a pyiceberg SQL catalog on SQLite, under a temporary directory: the module only knows the
`properties` of iceberg.json, it does not see the difference from the REST facade. The
REST path (run token, remote S3 signing) is proven on k3d (docs/handoff/catalogue-moteurs.md).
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
    """The module as the run writes it: /tmp/graal-catalog/python/graal/__init__.py."""
    root = tmp_path_factory.mktemp("python")
    (root / "graal").mkdir()
    (root / "graal" / "__init__.py").write_text((TEMPLATES / "graal_catalog.py").read_text(encoding="utf-8"))
    return root


@pytest.fixture()
def graal(package_dir, monkeypatch):
    monkeypatch.syspath_prepend(str(package_dir))
    # The dask workers ("spawn" processes) import `graal` through PYTHONPATH, as in the pod.
    monkeypatch.setenv("PYTHONPATH", os.pathsep.join([str(package_dir), os.environ.get("PYTHONPATH", "")]))
    sys.modules.pop("graal", None)
    spec = importlib.util.spec_from_file_location("graal", package_dir / "graal" / "__init__.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules["graal"] = module
    spec.loader.exec_module(module)
    yield module
    sys.modules.pop("graal", None)


TOKEN = "run-token-that-must-not-travel"


@pytest.fixture()
def configured(graal, tmp_path, monkeypatch):
    """iceberg.json in the init container's format, on a local SQL catalog. The properties carry a
    `token`, like the facade's: pyiceberg copies it into the properties of the tables' FileIO."""
    warehouse = tmp_path / "warehouse"
    warehouse.mkdir()
    config = {
        "catalog": "graal",
        "uri": "sqlite:///" + str(tmp_path / "catalog.db"),
        "namespace": "t_energie_demo",
        "token": TOKEN,
        "properties": {
            "type": "sql",
            "uri": "sqlite:///" + str(tmp_path / "catalog.db"),
            "warehouse": "file://" + str(warehouse),
            "token": TOKEN,
        },
    }
    path = tmp_path / "iceberg.json"
    path.write_text(json.dumps(config))
    monkeypatch.setenv("GRAAL_CATALOG_CONFIG", str(path))
    graal.catalog().create_namespace("t_energie_demo")
    return graal


def test_without_token_the_module_says_so(graal, tmp_path, monkeypatch):
    monkeypatch.setenv("GRAAL_CATALOG_CONFIG", str(tmp_path / "absent.json"))
    with pytest.raises(graal.CatalogUnavailable, match="/catalog/read"):
        graal.read_table("ventes")


def test_properties_pass_through_unchanged(graal, tmp_path, monkeypatch):
    """Address and authentication are only read here: an OAuth2 catalog only changes iceberg.json."""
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


def test_old_uri_and_token_format(graal, tmp_path, monkeypatch):
    path = tmp_path / "iceberg.json"
    path.write_text(json.dumps({"uri": "http://graal-api/iceberg/x", "namespace": "t_x", "token": "token"}))
    monkeypatch.setenv("GRAAL_CATALOG_CONFIG", str(path))
    assert graal._properties(graal.config()) == {"type": "rest", "uri": "http://graal-api/iceberg/x", "token": "token"}


def test_table_names(configured):
    graal = configured
    assert graal.identifier("ventes") == ("t_energie_demo", "ventes")
    assert graal.identifier("other.ventes") == ("other", "ventes")
    assert graal.identifier("graal.t_energie_demo.ventes") == ("t_energie_demo", "ventes")
    assert graal.identifier(("a", "b")) == ("a", "b")
    with pytest.raises(ValueError):
        graal.identifier("")


def test_write_then_reread_by_name(configured):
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


def test_unknown_column_refused(configured):
    graal = configured
    graal.write_table(pd.DataFrame({"id": [1]}), "strict")
    with pytest.raises(ValueError, match="intrus"):
        graal.write_table(pd.DataFrame({"id": [2], "intrus": ["x"]}), "strict")
    with pytest.raises(ValueError, match="mode"):
        graal.write_table(pd.DataFrame({"id": [2]}), "strict", mode="merge")


def test_create_false_requires_the_table(configured):
    from pyiceberg.exceptions import NoSuchTableError

    with pytest.raises(NoSuchTableError):
        configured.write_table(pd.DataFrame({"id": [1]}), "absent", create=False)


def test_dask_one_partition_per_file_read_by_workers(configured):
    graal = configured
    from dask.distributed import Client, LocalCluster

    for lot in range(3):  # three appends = three data files
        graal.write_table(pd.DataFrame({"k": [i % 3 for i in range(100)], "v": range(lot * 100, lot * 100 + 100)}), "measurements")
    with LocalCluster(n_workers=2, threads_per_worker=1, processes=True, dashboard_address=None) as cluster, \
            Client(cluster):
        ddf = graal.read_table_dask("measurements")
        assert ddf.npartitions == 3
        assert int(ddf["v"].sum().compute()) == sum(range(300))
        filtered = graal.read_table_dask("measurements", columns=["v"], row_filter="v < 50")
        assert list(filtered.columns) == ["v"]
        assert int(filtered["v"].count().compute()) == 50


def _worker_io_cache_size():
    import graal

    return graal._worker_io.cache_info().currsize


def test_dask_run_token_does_not_travel_in_the_graph(configured):
    """The task graph (serialized towards the scheduler and the workers) carries neither the run token nor
    the FileIO properties: each worker rebuilds its own from iceberg.json."""
    import cloudpickle
    from dask.distributed import Client, LocalCluster

    graal = configured
    graal.write_table(pd.DataFrame({"v": range(10)}), "secretes")
    graal.write_table(pd.DataFrame({"v": range(10, 20)}), "secretes")
    # The fixed defect: the client's FileIO does carry the token (what used to be passed to the workers).
    assert TOKEN in graal.load_table("secretes").io.properties.values()
    ddf = graal.read_table_dask("secretes")
    graph = dict(ddf.__dask_graph__())
    for blob in (cloudpickle.dumps(graph), cloudpickle.dumps(ddf)):
        assert TOKEN.encode() not in blob
    with LocalCluster(n_workers=2, threads_per_worker=1, processes=True, dashboard_address=None) as cluster, \
            Client(cluster) as client:
        assert int(ddf["v"].sum().compute()) == sum(range(20))
        # At least one worker (a process distinct from the client) rebuilt its FileIO from the catalog.
        assert any(client.run(_worker_io_cache_size).values())


def test_dask_empty_table(configured):
    graal = configured
    graal.catalog().create_table(("t_energie_demo", "empty"), schema=pa.schema([("id", pa.int64())]))
    ddf = graal.read_table_dask("empty")
    assert list(ddf.columns) == ["id"] and len(ddf.compute()) == 0


def test_dask_refuses_delete_files(configured, monkeypatch):
    graal = configured
    graal.write_table(pd.DataFrame({"id": [1, 2]}), "with_deletions")
    from pyiceberg.table import DataScan

    real = DataScan.plan_files

    class Task:
        def __init__(self, task):
            self.file, self.delete_files = task.file, {"positional-delete.parquet"}

    monkeypatch.setattr(DataScan, "plan_files", lambda self: [Task(t) for t in real(self)])
    with pytest.raises(NotImplementedError, match="suppression"):
        graal.read_table_dask("with_deletions")


def test_worker_fileio_renews_itself(configured, monkeypatch):
    """#447: vended credentials expire (1 h); a worker's FileIO lives no longer than one slice
    of REFRESH_SECONDS, otherwise ACCESS_DENIED at the first GetObject after expiry."""
    graal = configured
    graal.write_table(pd.DataFrame({"x": [1, 2]}), "renouvele")
    ident = graal.identifier("renouvele")
    location = graal.load_table("renouvele").metadata.location
    graal._worker_io.cache_clear()
    calls = []
    true_value = graal.catalog

    def item_count():
        calls.append(1)
        return true_value()

    monkeypatch.setattr(graal, "catalog", item_count)
    graal._worker_io(ident, location, 0)
    graal._worker_io(ident, location, 0)
    assert len(calls) == 1, "once per slice"
    graal._worker_io(ident, location, 1)
    assert len(calls) == 2, "reloaded at the next slice"
    # The slice that _read_task passes: the hour divided by REFRESH_SECONDS.
    assert "int(time.time() // REFRESH_SECONDS)" in (TEMPLATES / "graal_catalog.py").read_text(encoding="utf-8")
