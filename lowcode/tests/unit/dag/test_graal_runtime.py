# SPDX-License-Identifier: Apache-2.0
"""The embedded runtime module (`src/etl/dag/runtime/graal_runtime.py`, lot L07), function by
function, without Docker: pgoutput decoder on constructed frames, lineage resolution,
Pandas quality checks, JSON-safe preview, paginated REST API against a local server, TLS options
of the drivers, SSH fingerprint, sas7bdat, Iceberg (local pyiceberg SQL catalog, if installed).
"""

import base64
import datetime as dt
import hashlib
import importlib.util
import json
import re
import ssl
import struct
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import numpy as np
import pandas as pd
import pytest

RUNTIME = Path(__file__).resolve().parents[3] / "src/etl/dag/runtime/graal_runtime.py"
RESOURCES = Path(__file__).resolve().parents[1] / "resources"


@pytest.fixture
def gr():
    """A FRESH copy of the module (its state is global to the run process)."""
    spec = importlib.util.spec_from_file_location("graal_runtime_sub_test", RUNTIME)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    # Neither atexit nor excepthook in the pytest process: `_finish` is called by hand.
    module.install = lambda: None
    return module


def test_import_has_no_side_effect(gr):
    import sys

    assert gr._STATE.get("installed") is None
    assert sys.excepthook is not gr._excepthook


def test_runtime_is_python_3_10_compatible():
    """spark-py image: Python 3.10 (Ubuntu 22.04). No newer syntax."""
    import ast

    tree = ast.parse(RUNTIME.read_text(), feature_version=(3, 10))
    assert tree


# ── pgoutput ──────────────────────────────────────────────────────────────────


def cstr(text):
    return text.encode() + b"\x00"


def relation(relid=16384):
    columns = [(1, "id", 23), (0, "nom", 25), (0, "price", 701), (0, "active", 16)]
    body = struct.pack("!I", relid) + cstr("public") + cstr("products") + b"d"
    body += struct.pack("!h", len(columns))
    for flags, name, oid in columns:
        body += struct.pack("!b", flags) + cstr(name) + struct.pack("!Ii", oid, -1)
    return b"R" + body


def tuple_data(*values):
    out = struct.pack("!h", len(values))
    for value in values:
        if value is None:
            out += b"n"
        elif value is ...:
            out += b"u"
        else:
            raw = value.encode()
            out += b"t" + struct.pack("!i", len(raw)) + raw
    return out


def begin(ts_us=0):
    return b"B" + struct.pack("!QqI", 0x16B3748, ts_us, 742)


def commit(end):
    return b"C" + struct.pack("!bQQq", 0, end - 8, end, 0)


def test_pgoutput_decoder_on_built_frames(gr):
    decoder = gr.PgOutputDecoder()
    ts = 789_000_000_000_000  # µs since 2000-01-01
    assert decoder.feed(begin(ts)) == []
    assert decoder.in_transaction
    assert decoder.feed(relation()) == []
    insert = decoder.feed(
        b"I"
        + struct.pack("!I", 16384)
        + b"N"
        + tuple_data("1", "Côte d'Azur", "12.5", "t"),
        100,
    )
    update = decoder.feed(
        b"U" + struct.pack("!I", 16384) + b"O" + tuple_data("1", "x", "1", "f")
        + b"N" + tuple_data("1", None, "13", ...), 200
    )  # fmt: skip
    delete = decoder.feed(
        b"D" + struct.pack("!I", 16384) + b"K" + tuple_data("1", None, None, None), 300
    )
    truncate = decoder.feed(b"T" + struct.pack("!ibI", 1, 0, 16384), 400)
    done = decoder.feed(commit(0x16B3800))
    assert not decoder.in_transaction
    assert insert[0]["op"] == "c"
    assert insert[0]["values"] == {
        "id": 1,
        "nom": "Côte d'Azur",
        "price": 12.5,
        "active": True,
    }
    assert insert[0]["commit_ts"] == dt.datetime(
        2000, 1, 1, tzinfo=dt.timezone.utc
    ) + dt.timedelta(microseconds=ts)
    assert update[0]["op"] == "u" and update[0]["values"] == {
        "id": 1,
        "nom": None,
        "price": 13.0,
        "active": None,
    }
    assert delete[0]["op"] == "d" and delete[0]["values"]["id"] == 1
    assert truncate[0]["kind"] == "truncate"
    assert done == [{"kind": "commit", "lsn": 0x16B3800 - 8, "end_lsn": 0x16B3800}]
    frame = gr.cdc_frame(
        insert + update + delete + truncate,
        ["id", "nom", "price", "active"],
        "public",
        "products",
    )
    assert list(frame.columns) == [
        "id",
        "nom",
        "price",
        "active",
        "_op",
        "_lsn",
        "_commit_ts",
        "_table",
    ]
    assert frame["_op"].tolist() == ["c", "u", "d", "t"]
    assert frame["_lsn"].tolist() == ["0/64", "0/C8", "0/12C", "0/190"]
    assert frame["_table"].unique().tolist() == ["public.products"]
    assert frame["_commit_ts"][0].endswith("Z")


def test_pgoutput_ignores_origin_type_message_and_rejects_garbage(gr):
    decoder = gr.PgOutputDecoder()
    assert decoder.feed(b"O" + struct.pack("!Q", 1) + cstr("origin")) == []
    assert decoder.feed(b"Y" + struct.pack("!I", 7) + cstr("public") + cstr("t")) == []
    assert decoder.feed(b"M" + b"\x00" * 9) == []
    with pytest.raises(ValueError):
        decoder.feed(b"Z")
    with pytest.raises(ValueError):
        decoder.feed(b"B\x00")


def test_lsn_round_trip(gr):
    assert gr.parse_lsn("16/B374D848") == (0x16 << 32) + 0xB374D848
    assert gr.format_lsn(gr.parse_lsn("16/B374D848")) == "16/B374D848"


# ── Lineage ───────────────────────────────────────────────────────────────────


def test_lineage_resolves_columns_through_rules(gr):
    gr.start(
        "d",
        [
            {"id": "a", "type": "read", "inputs": [], "dataset": {"namespace": "s3://b", "name": "a.csv"}},
            {"id": "b", "type": "read", "inputs": [], "dataset": {"namespace": "postgres://h:5432", "name": "db.public.b"}},
            {"id": "j", "type": "join", "inputs": ["a", "b"], "mode": "join"},
            {"id": "r", "type": "rename", "inputs": ["j"], "map": {"amount": [[0, "price"]]}},
            {"id": "g", "type": "aggregation", "inputs": ["r"], "map": {"sum_amount": [[0, "amount"], [0, "ville"]]}},
            {"id": "w", "type": "write", "inputs": ["g"], "dataset": {"namespace": "file", "name": "/o.parquet"}},
        ],
    )  # fmt: skip
    gr.observe("a", pd.DataFrame(columns=["k", "price", "nom"]))
    gr.observe("b", pd.DataFrame(columns=["k", "ville", "nom"]))
    gr.observe("j", pd.DataFrame(columns=["k", "price", "nom_x", "ville", "nom_y"]))
    gr.observe("r", pd.DataFrame(columns=["k", "amount", "nom_x", "ville", "nom_y"]))
    gr.observe(
        "g", pd.DataFrame({"ville": ["x"], "sum_amount": [1.0], "nom_x": ["y"]})
    )
    gr.observe(
        "w", pd.DataFrame({"ville": ["x"], "sum_amount": [1.0], "nom_x": ["y"]})
    )
    event = gr.lineage_event("COMPLETE")
    assert [d["name"] for d in event["inputs"]] == ["a.csv", "db.public.b"]
    fields = event["outputs"][0]["facets"]["columnLineage"]["fields"]
    simple = {
        k: [(f["name"], f["field"]) for f in v["inputFields"]]
        for k, v in fields.items()
    }
    assert simple == {
        "ville": [("db.public.b", "ville")],
        "sum_amount": [("a.csv", "price"), ("db.public.b", "ville")],
        "nom_x": [("a.csv", "nom")],
    }
    schema = event["outputs"][0]["facets"]["schema"]["fields"]
    assert schema == [
        {"name": "ville", "type": "object"},
        {"name": "sum_amount", "type": "float64"},
        {"name": "nom_x", "type": "object"},
    ]
    assert event["job"]["name"] == "d"


def test_lineage_without_observation_has_no_outputs(gr, monkeypatch):
    monkeypatch.delenv("GRAAL_RUN", raising=False)
    gr.start(
        "d",
        [
            {
                "id": "w",
                "type": "write",
                "inputs": ["x"],
                "dataset": {"namespace": "file", "name": "/o"},
            }
        ],
    )
    event = gr.lineage_event("FAIL")
    assert event["eventType"] == "FAIL" and event["outputs"] == []
    assert len(event["run"]["runId"]) == 36


# ── Quality checks ────────────────────────────────────────────────────────────


def frame():
    now = dt.datetime.now(dt.timezone.utc)
    return pd.DataFrame(
        {
            "id": [1, 2, 2, 4],
            "ville": ["Nice", None, "Toulon", "nice"],
            "price": [10.0, 20.0, np.nan, 500.0],
            "maj": [
                (now - dt.timedelta(seconds=s)).isoformat() for s in (10, 20, 30, 40)
            ],
        }
    )


@pytest.mark.parametrize(
    "check, failed, observed",
    [
        ({"check": "not_null", "column": "ville"}, True, {"rows": 4, "nulls": 1}),
        ({"check": "unique", "columns": ["id"]}, True, {"rows": 4, "duplicate_rows": 1}),
        ({"check": "between", "column": "price", "min": 0, "max": 100}, True,
         {"rows": 4, "out_of_range": 1, "min": 10.0, "max": 500.0}),
        ({"check": "regex", "column": "ville", "pattern": "[A-Z][a-z]+"}, True, {"rows": 4, "mismatches": 1}),
        ({"check": "row_count", "min": 1, "max": 4}, False, {"rows": 4}),
        ({"check": "in_set", "column": "ville", "values": ["Nice", "Toulon"]}, True, {"rows": 4, "outside": 1}),
        ({"check": "not_null", "column": "absent"}, True, {}),
    ],
)  # fmt: skip
def test_pandas_checks(gr, check, failed, observed):
    gr.expect("q", frame(), [{**check, "severity": "warning"}])
    (entry,) = gr._STATE["checks"]
    assert entry["status"] == ("failed" if failed else "passed")
    assert entry["observed"] == observed
    assert gr.quality_report()["status"] == ("warning" if failed else "passed")


def test_freshness_and_error_policy(gr):
    gr.expect(
        "q", frame(), [{"check": "freshness", "column": "maj", "max_age_seconds": 3600}]
    )
    entry = gr._STATE["checks"][0]
    assert entry["status"] == "passed" and 9 < entry["observed"]["age_seconds"] < 60
    with pytest.raises(gr.QualityCheckError, match="not_null"):
        gr.expect(
            "q2",
            frame(),
            [
                {"check": "not_null", "column": "ville"},
                {"check": "row_count", "min": 1},
            ],
        )
    # All the checks of the task are evaluated before the refusal.
    assert [c["check"] for c in gr._STATE["checks"]] == [
        "freshness",
        "not_null",
        "row_count",
    ]
    report = gr.quality_report()
    assert report["status"] == "failed"
    assert "Toulon" not in json.dumps(report) and "Nice" not in json.dumps(report)


def test_finish_writes_one_line_of_each(gr, capsys, tmp_path, monkeypatch):
    monkeypatch.setenv("GRAAL_LINEAGE_FILE", str(tmp_path / "ol.json"))
    gr.start("d", [{"id": "q", "type": "expect", "inputs": []}])
    gr.expect("q", frame(), [{"check": "row_count", "min": 1}])
    gr._finish()
    gr._finish()
    lines = capsys.readouterr().out.splitlines()
    assert [line.split(" ")[0] for line in lines] == [
        "GRAAL_QUALITY_REPORT",
        "GRAAL_OPENLINEAGE",
    ]
    assert json.loads(lines[1].split(" ", 1)[1]) == json.loads(
        (tmp_path / "ol.json").read_text()
    )


# ── Preview ───────────────────────────────────────────────────────────────────


def test_preview_is_json_safe_and_bounded(gr, capsys):
    df = pd.DataFrame(
        {
            "n": [1, 2, 3],
            "x": [1.5, np.nan, np.inf],
            "t": [
                pd.Timestamp("2026-10-10T12:00:00Z"),
                pd.NaT,
                pd.Timestamp("2026-01-01"),
            ],
            "s": ["a" * 2000, None, "c"],
            "b": [b"\x00\x01", b"", None],
            "d": [dt.date(2026, 1, 2), None, None],
        }
    )
    gr.preview("upstream", df, limit=2)
    (line,) = capsys.readouterr().out.splitlines()
    prefix, payload = line.split(" ", 1)
    assert prefix == "GRAAL_PREVIEW"
    data = json.loads(payload)
    assert data["version"] == 1 and data["task_id"] == "upstream"
    assert data["row_count_sampled"] == 2 and data["truncated"] is True
    assert [c["name"] for c in data["columns"]] == ["n", "x", "t", "s", "b", "d"]
    first, second = data["rows"]
    assert (
        first[0] == 1 and first[1] == 1.5 and first[2].startswith("2026-10-10T12:00:00")
    )
    assert len(first[3]) == 1024 and first[4] == base64.b64encode(b"\x00\x01").decode()
    assert first[5] == "2026-01-02"
    assert second[1] is None and second[2] is None and second[3] is None


# ── API REST ──────────────────────────────────────────────────────────────────


class Api(BaseHTTPRequestHandler):
    items = [{"id": i, "nom": f"n{i}", "meta": {"z": i}} for i in range(1, 8)]

    def log_message(self, *args):
        pass

    def reply(self, status, body=None, headers=()):
        self.send_response(status)
        for key, value in headers:
            self.send_header(key, value)
        data = json.dumps(body).encode() if body is not None else b""
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        url = urlsplit(self.path)
        query = {k: v[0] for k, v in parse_qs(url.query).items()}
        if self.headers.get("Authorization") != "Bearer token":
            return self.reply(401, {"error": "auth"})
        if url.path == "/page":
            page, size = int(query.get("p", 1)), int(query.get("n", 3))
            chunk = self.items[(page - 1) * size : page * size]
            return self.reply(200, {"data": {"items": chunk}})
        if url.path == "/cursor":
            start = int(query.get("c", 0))
            chunk = self.items[start : start + 3]
            following = start + 3 if start + 3 < len(self.items) else None
            return self.reply(200, {"items": chunk, "next": following})
        if url.path == "/link":
            start = int(query.get("o", 0))
            chunk = self.items[start : start + 4]
            headers = []
            if start + 4 < len(self.items):
                headers = [("Link", f'</link?o={start + 4}>; rel="next"')]
            return self.reply(200, chunk, headers)
        if url.path == "/evil-link":
            return self.reply(
                200, self.items[:1], [("Link", '<http://evil.example/x>; rel="next"')]
            )
        if url.path == "/redirect":
            return self.reply(302, None, [("Location", "http://evil.example/steal")])
        if url.path == "/loop":
            return self.reply(200, {"items": [{"id": 1}], "next": "always"})
        return self.reply(404, {"error": "absent"})


@pytest.fixture(scope="module")
def api():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Api)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    yield f"http://127.0.0.1:{server.server_address[1]}"
    server.shutdown()


AUTH = {"type": "bearer", "token": "token"}


def test_http_page_pagination(gr, api):
    records = gr.http_read(
        api, "/page", {}, AUTH, "data.items",
        {"type": "page", "param": "p", "start": 1, "size_param": "n", "size": 3},
    )  # fmt: skip
    assert [r["id"] for r in records] == list(range(1, 8))
    flat = pd.json_normalize(records)
    assert "meta.z" in flat.columns


def test_http_cursor_and_link_pagination(gr, api):
    cursor = gr.http_read(
        api,
        "/cursor",
        {},
        AUTH,
        "items",
        {"type": "cursor", "param": "c", "cursor_path": "next"},
    )
    assert [r["id"] for r in cursor] == list(range(1, 8))
    link = gr.http_read(api, "/link", {}, AUTH, None, {"type": "link"})
    assert [r["id"] for r in link] == list(range(1, 8))


def test_http_link_to_another_host_stops(gr, api, capsys):
    records = gr.http_read(api, "/evil-link", {}, AUTH, None, {"type": "link"})
    assert len(records) == 1
    assert "another host" in capsys.readouterr().err


def test_http_redirect_to_another_host_is_refused(gr, api):
    with pytest.raises(RuntimeError, match="redirect to another host refused"):
        gr.http_read(api, "/redirect", {}, AUTH)


def test_http_max_pages_and_auth(gr, api, capsys):
    records = gr.http_read(
        api,
        "/cursor",
        {},
        AUTH,
        "items",
        {"type": "cursor", "param": "c", "cursor_path": "next"},
        max_pages=2,
    )
    assert len(records) == 6 and "max_pages" in capsys.readouterr().err
    loop = gr.http_read(
        api,
        "/loop",
        {},
        AUTH,
        "items",
        {"type": "cursor", "param": "c", "cursor_path": "next"},
    )
    assert len(loop) == 2  # the same cursor twice: stop
    import requests

    with pytest.raises(requests.HTTPError):
        gr.http_read(api, "/page", {}, {"type": "none"}, "data.items")


# ── Divers ────────────────────────────────────────────────────────────────────


def test_ssh_fingerprint_matches_openssh(gr):
    blob = b"\x00\x00\x00\x0bssh-ed25519" + b"\x00\x00\x00\x20" + bytes(range(32))
    expected = "SHA256:" + base64.b64encode(
        hashlib.sha256(blob).digest()
    ).decode().rstrip("=")
    assert gr.ssh_fingerprint(blob) == expected
    assert len(expected) == len("SHA256:") + 43


def test_sql_connect_args_are_fixed(gr):
    assert gr.sql_connect_args("postgresql", None) == {}
    assert gr.sql_connect_args("postgresql", "verify") == {
        "sslmode": "verify-full",
        "sslrootcert": "system",
    }
    assert gr.sql_connect_args("mysql", "disable") == {"ssl_disabled": True}
    # Oracle: a whole descriptor that says tcps (the `protocol` argument alone connected in clear).
    descriptor = (
        "(DESCRIPTION=(ADDRESS=(PROTOCOL=tcps)(HOST=db)(PORT=2484))"
        "(CONNECT_DATA=(SERVICE_NAME=base)))"
    )
    require = gr.sql_connect_args("oracle", "require", "db", 2484, "base")
    assert require["dsn"] == descriptor
    assert require["ssl_server_dn_match"] is False
    assert require["ssl_context"].verify_mode == ssl.CERT_NONE
    assert gr.sql_connect_args("oracle", "verify", "db", 2484, "base") == {
        "dsn": descriptor,
        "ssl_server_dn_match": True,
    }
    with pytest.raises(ValueError):
        gr.sql_connect_args("oracle", "require")
    with pytest.raises(ValueError):
        gr.sql_connect_args("sqlserver", "require")


def test_conform_and_sas7bdat(gr):
    df = gr.read_sas(str(RESOURCES / "airline.sas7bdat"))
    expected = pd.read_csv(RESOURCES / "airline.csv")
    assert list(df.columns) == list(expected.columns) and len(df) == 32
    assert np.allclose(df["Y"], expected["Y"])
    typed = gr.conform(
        df,
        [
            {"name": "YEAR", "type": "int64"},
            {"name": "absent", "type": "str"},
            {"name": "Y", "type": "double"},
        ],
    )
    assert list(typed.columns) == ["YEAR", "absent", "Y"]
    assert typed["YEAR"].iloc[0] == 1948 and typed["absent"].isna().all()


def test_spark_from_pandas(gr):
    pytest.importorskip("pyspark")
    import shutil

    if shutil.which("java") is None:
        pytest.skip("no java")
    from pyspark.sql import SparkSession

    spark = (
        SparkSession.builder.master("local[1]")
        .config("spark.ui.enabled", "false")
        .getOrCreate()
    )
    pdf = pd.DataFrame({"a": [1, None], "b": ["x", None], "c": [[1], {"k": 2}]})
    sdf = gr.spark_from_pandas(spark, pdf)
    assert sdf.dtypes == [("a", "double"), ("b", "string"), ("c", "string")]
    assert sdf.collect()[1]["b"] is None
    empty = gr.spark_from_pandas(spark, pdf.iloc[:0], [{"name": "a", "type": "int64"}])
    assert empty.dtypes == [("a", "bigint")] and empty.count() == 0


@pytest.mark.parametrize(
    ("config", "expected_value"),
    [
        (  # rest mode (ADR 0087): Polaris, the run token as credential, never the facade's uri
            {
                "uri": "http://api/iceberg/acme",
                "token": "run-token",
                "namespace": "t_acme",
                "properties": {
                    "type": "rest",
                    "uri": "http://polaris:8181/api/catalog",
                    "credential": "run-token",
                    "warehouse": "graal",
                },
            },
            {
                "uri": "http://polaris:8181/api/catalog",
                "credential": "run-token",
                "warehouse": "graal",
            },
        ),
        (  # iceberg.json from before `properties`: the facade and the token
            {"uri": "http://api/iceberg/acme", "token": "run-token"},
            {"uri": "http://api/iceberg/acme", "token": "run-token"},
        ),
    ],
)
def test_iceberg_catalog_from_properties(gr, tmp_path, monkeypatch, config, expected_value):
    pytest.importorskip("pyiceberg.catalog.rest")
    import pyiceberg.catalog.rest as rest

    seen_keys = []
    monkeypatch.setattr(
        rest, "RestCatalog", lambda name, **props: seen_keys.append((name, props))
    )
    (tmp_path / "iceberg.json").write_text(json.dumps(config))
    monkeypatch.setenv("GRAAL_ICEBERG_CONFIG", str(tmp_path / "iceberg.json"))
    gr._iceberg_catalog()
    assert seen_keys == [("graal", expected_value)]


def test_iceberg_append_overwrite_merge(gr, tmp_path, monkeypatch):
    pytest.importorskip("pyiceberg.catalog.sql")
    config = {
        "type": "sql",
        "uri": f"sqlite:///{tmp_path}/cat.db",
        "warehouse": f"file://{tmp_path}/wh",
        "namespace": "t_acme",
    }
    (tmp_path / "iceberg.json").write_text(json.dumps(config))
    monkeypatch.setenv("GRAAL_ICEBERG_CONFIG", str(tmp_path / "iceberg.json"))
    gr.iceberg_write(pd.DataFrame({"id": [1, 2], "v": ["a", "b"]}), None, "t", "append")
    gr.iceberg_write(pd.DataFrame({"id": [3], "v": ["c"]}), None, "t", "append")
    assert sorted(gr.iceberg_read(None, "t")["id"]) == [1, 2, 3]
    changes = pd.DataFrame(
        {"id": [2, 4, 1, 4], "v": ["b2", "d", None, "d2"], "_op": ["u", "c", "d", "u"]}
    )
    gr.iceberg_write(changes, None, "t", "merge", ["id"])
    state = gr.iceberg_read(None, "t").sort_values("id")
    assert state.to_dict("records") == [
        {"id": 2, "v": "b2"}, {"id": 3, "v": "c"}, {"id": 4, "v": "d2"},
    ]  # fmt: skip
    gr.iceberg_write(pd.DataFrame({"id": [9], "v": ["z"]}), "t_acme", "t", "overwrite")
    assert gr.iceberg_read(None, "t")["id"].tolist() == [9]
    gr.start(
        "d",
        [
            {
                "id": "r",
                "type": "read",
                "inputs": [],
                "dataset": {"iceberg": {"namespace": None, "table": "t"}},
            }
        ],
    )
    gr.observe("r", gr.iceberg_read(None, "t"))
    assert gr.lineage_event("COMPLETE")["inputs"][0]["name"] == "t_acme.t"


# ── Non-SQL managed data stores (ADR 0120, 2026-11-14) ────────────────────────
# A single local HTTP server simulates the four APIs (Qdrant, Milvus REST v2, OpenSearch, Neo4j
# Query API) with in-memory state, and checks the authentication of each one. The secrets are
# drawn at each session (no literal).

import secrets as _secrets  # noqa: E402

UUID = "0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061"
PREFIX = "LOWCODE_CONN_0E1D3C4B5A6947889A0B1C2D3E4F5061"
STORE_USER = "graal_rw"
STORE_SECRET = _secrets.token_hex(12)


class Stores(BaseHTTPRequestHandler):
    state = {}
    seen = []

    def log_message(self, *args):
        pass

    def reply(self, status, body=None, headers=()):
        data = b"" if body is None else json.dumps(body).encode()
        self.send_response(status)
        for key, value in headers:
            self.send_header(key, value)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def body(self):
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length).decode() if length else ""

    def basic_ok(self):
        token = base64.b64encode(f"{STORE_USER}:{STORE_SECRET}".encode()).decode()
        return self.headers.get("Authorization") == f"Basic {token}"

    def handle_any(self):
        url = urlsplit(self.path)
        path, raw = url.path, self.body()
        Stores.seen.append((self.command, self.path, dict(self.headers), raw))
        if path == "/redirect":
            return self.reply(302, None, [("Location", "http://evil.example/")])
        if path.startswith("/collections/"):
            return self.qdrant(path, raw)
        if path.startswith("/v2/vectordb/"):
            return self.milvus(path, json.loads(raw or "{}"))
        if path.startswith("/db/"):
            return self.neo4j(path, json.loads(raw or "{}"))
        return self.opensearch(path, raw)

    do_GET = do_PUT = do_POST = do_DELETE = do_HEAD = handle_any

    # Qdrant
    def qdrant(self, path, raw):
        if self.headers.get("api-key") != STORE_SECRET:
            return self.reply(401, {"status": {"error": "clé"}})
        collections = Stores.state.setdefault("qdrant", {})
        parts = path.split("/")
        name = parts[2]
        if len(parts) == 3:
            if self.command == "GET":
                if name not in collections:
                    return self.reply(404, {"status": {"error": "absent"}})
                spec = collections[name]["spec"]
                return self.reply(200, {"result": {"config": {"params": spec}}})
            if self.command == "PUT":
                collections[name] = {"spec": json.loads(raw), "points": {}}
                return self.reply(200, {"result": True})
            if self.command == "DELETE":
                collections.pop(name, None)
                return self.reply(200, {"result": True})
        points = collections[name]["points"]
        if parts[3] == "points" and len(parts) == 4:
            for point in json.loads(raw)["points"]:
                points[point["id"]] = point
            return self.reply(200, {"result": {"status": "completed"}})
        if parts[4] == "scroll":
            body = json.loads(raw)
            ordered = sorted(points.values(), key=lambda p: str(p["id"]))
            start = body.get("offset") or 0
            chunk = ordered[start : start + body["limit"]]
            following = (
                start + body["limit"] if start + body["limit"] < len(ordered) else None
            )
            out = []
            for point in chunk:
                item = {"id": point["id"], "payload": point["payload"]}
                if body.get("with_vector"):
                    item["vector"] = point["vector"]
                out.append(item)
            return self.reply(
                200, {"result": {"points": out, "next_page_offset": following}}
            )
        return self.reply(404, {})

    # Milvus
    def milvus(self, path, body):
        if self.headers.get("Authorization") != f"Bearer {STORE_USER}:{STORE_SECRET}":
            return self.reply(200, {"code": 1800, "message": "auth"})
        collections = Stores.state.setdefault("milvus", {})
        action = path[len("/v2/vectordb/") :]
        name = body.get("collectionName")
        if action == "collections/has":
            return self.reply(200, {"code": 0, "data": {"has": name in collections}})
        if action == "collections/drop":
            collections.pop(name, None)
            return self.reply(200, {"code": 0, "data": {}})
        if action == "collections/create":
            collections[name] = {"spec": body, "rows": {}}
            return self.reply(200, {"code": 0, "data": {}})
        if action == "collections/load":
            return self.reply(200, {"code": 0, "data": {}})
        if action == "collections/get_load_state":
            return self.reply(
                200, {"code": 0, "data": {"loadState": "LoadStateLoaded"}}
            )
        if name not in collections:
            return self.reply(200, {"code": 100, "message": "collection not found"})
        rows = collections[name]["rows"]
        key = collections[name]["spec"]["schema"]["fields"][0]["fieldName"]
        if action in ("entities/insert", "entities/upsert"):
            for row in body["data"]:
                if action == "entities/insert" and row[key] in rows:
                    return self.reply(200, {"code": 1100, "message": "duplicate"})
                rows[row[key]] = row
            return self.reply(
                200, {"code": 0, "data": {"insertCount": len(body["data"])}}
            )
        if action == "collections/describe":
            fields = collections[name]["spec"]["schema"]["fields"]
            return self.reply(200, {"code": 0, "data": {"fields": [
                {"name": f["fieldName"], "primaryKey": bool(f.get("isPrimary"))} for f in fields]}})  # fmt: skip
        if action == "entities/query":
            # Like Milvus: no window beyond 16,384, results sorted by key; the pagination
            # filter `(<key> > <value>)` is applied, the rest of the filter is read back by the test.
            assert "offset" not in body and body["limit"] <= 16_384
            after = re.search(r"\(" + key + r" > (\d+|\"[^\"]*\")\)", body["filter"])
            ordered = [rows[k] for k in sorted(rows)]
            if after:
                bound = json.loads(after.group(1))
                ordered = [r for r in ordered if r[key] > bound]
            fields = body["outputFields"]
            chunk = [
                r if fields == ["*"] else {f: r.get(f) for f in fields}
                for r in ordered[: body["limit"]]
            ]
            return self.reply(200, {"code": 0, "data": chunk})
        return self.reply(404, {})

    # OpenSearch
    def opensearch(self, path, raw):
        if not self.basic_ok():
            return self.reply(401, {"error": "auth"})
        indices = Stores.state.setdefault("opensearch", {})
        if path == "/_bulk":
            lines = [json.loads(line) for line in raw.splitlines() if line]
            items, errors = [], False
            for action, source in zip(lines[::2], lines[1::2]):
                ((kind, meta),) = action.items()
                docs = indices.setdefault(meta["_index"], {"spec": None, "docs": {}})[
                    "docs"
                ]
                doc_id = meta.get("_id") or str(len(docs) + 1)
                if kind == "create" and doc_id in docs:
                    errors = True
                    items.append({kind: {"error": {"type": "version_conflict",
                                                   "reason": "exists"}}})  # fmt: skip
                    continue
                if kind == "update":
                    docs[doc_id] = {**docs.get(doc_id, {}), **source["doc"]}
                else:
                    docs[doc_id] = source
                items.append({kind: {"result": "created"}})
            return self.reply(200, {"errors": errors, "items": items})
        name, _, action = path.strip("/").partition("/")
        if action == "":
            if self.command == "HEAD":
                return self.reply(200 if name in indices else 404)
            if self.command == "PUT":
                indices[name] = {"spec": json.loads(raw), "docs": {}}
                return self.reply(200, {"acknowledged": True})
        if action == "_refresh":
            return self.reply(200, {})
        if action == "_search":
            body = json.loads(raw)
            docs = indices[name]["docs"]
            ordered = sorted(docs)
            after = (body.get("search_after") or [None])[0]
            if after is not None:
                ordered = [d for d in ordered if d > after]
            hits = [
                {"_id": d, "_source": docs[d], "sort": [d]}
                for d in ordered[: body["size"]]
            ]
            return self.reply(200, {"hits": {"hits": hits}})
        return self.reply(404, {})

    # Neo4j
    def neo4j(self, path, body):
        if not self.basic_ok():
            return self.reply(
                401, {"errors": [{"code": "Unauthorized", "message": "x"}]}
            )
        statement, params = body["statement"], body.get("parameters") or {}
        graph = Stores.state.setdefault("neo4j", {"nodes": [], "statements": []})
        graph["statements"].append(statement)
        if statement.startswith("CREATE CONSTRAINT"):
            return self.reply(202, {"data": {"fields": [], "values": []}})
        if statement.startswith("UNWIND"):
            merged = len(params["rows"])
            if "MATCH (a" in statement:
                merged = sum(1 for r in params["rows"] if r["target"] != "absent")
            else:
                graph["nodes"].extend(
                    {"id": r["key"], **r["props"]} for r in params["rows"]
                )
            return self.reply(
                202, {"data": {"fields": ["merged"], "values": [[merged]]}}
            )
        if statement.startswith("MATCH"):
            chunk = graph["nodes"][params["skip"] : params["skip"] + params["limit"]]
            if "properties(n) AS _properties" in statement:
                return self.reply(
                    202,
                    {
                        "data": {
                            "fields": ["_properties"],
                            "values": [[n] for n in chunk],
                        }
                    },
                )
            return self.reply(
                202,
                {"data": {"fields": ["source", "target", "since"],
                          "values": [[n["id"], n["id"] + 1, 2020] for n in chunk]}},
            )  # fmt: skip
        return self.reply(
            400, {"errors": [{"code": "Neo.ClientError", "message": "?"}]}
        )


@pytest.fixture(scope="module")
def stores():
    server = ThreadingHTTPServer(("127.0.0.1", 0), Stores)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{server.server_address[1]}"
    server.shutdown()


@pytest.fixture
def conn(gr, stores, monkeypatch):
    Stores.state.clear()
    Stores.seen.clear()
    monkeypatch.setenv(f"{PREFIX}_BASE_URL", stores + "/")
    monkeypatch.setenv(f"{PREFIX}_USER", STORE_USER)
    monkeypatch.setenv(f"{PREFIX}_PASSWORD", STORE_SECRET)
    monkeypatch.setenv(f"{PREFIX}_SSLROOTCERT", "")
    return gr.connection(PREFIX, UUID)


def test_connection_reads_the_binding(gr, conn, stores):
    assert conn["base_url"] == stores and conn["user"] == STORE_USER
    assert conn["host"] == "127.0.0.1" and conn["verify"] is True


def test_connection_missing_variable_names_the_connection(gr, monkeypatch):
    monkeypatch.setenv(f"{PREFIX}_BASE_URL", "https://qdrant.example:6333")
    monkeypatch.delenv(f"{PREFIX}_USER", raising=False)
    monkeypatch.delenv(f"{PREFIX}_PASSWORD", raising=False)
    with pytest.raises(RuntimeError) as error:
        gr.connection(PREFIX, UUID)
    assert UUID in str(error.value) and f"{PREFIX}_PASSWORD" in str(error.value)
    assert f"{PREFIX}_BASE_URL" not in str(error.value)


def test_connection_refuses_bad_prefix_url_and_certificate(gr, monkeypatch, tmp_path):
    with pytest.raises(ValueError):
        gr.connection("lowcode_conn_x", UUID)
    monkeypatch.setenv(f"{PREFIX}_BASE_URL", "file:///etc/passwd")
    monkeypatch.setenv(f"{PREFIX}_USER", "")
    monkeypatch.setenv(f"{PREFIX}_PASSWORD", "")
    with pytest.raises(RuntimeError, match="http"):
        gr.connection(PREFIX, UUID)
    monkeypatch.setenv(f"{PREFIX}_BASE_URL", "https://qdrant.example:6333")
    monkeypatch.setenv(f"{PREFIX}_SSLROOTCERT", str(tmp_path / "absent.pem"))
    with pytest.raises(RuntimeError, match="certificate"):
        gr.connection(PREFIX, UUID)
    pem = tmp_path / "ca.pem"
    pem.write_text("-----BEGIN CERTIFICATE-----\n")
    monkeypatch.setenv(f"{PREFIX}_SSLROOTCERT", str(pem))
    monkeypatch.setenv(f"{PREFIX}_HOST", "qdrant.acme.svc")
    monkeypatch.setenv(f"{PREFIX}_PORT", "6334")
    found = gr.connection(PREFIX, UUID)
    assert found["verify"] == str(pem) and found["host"] == "qdrant.acme.svc"


def test_datastore_lineage_namespace(gr, monkeypatch):
    spec = {"engine": "qdrant", "connection": UUID, "prefix": PREFIX, "name": "docs"}
    for suffix in ("HOST", "PORT", "BASE_URL"):
        monkeypatch.delenv(f"{PREFIX}_{suffix}", raising=False)
    assert gr._datastore_namespace(spec) == f"qdrant://connection-{UUID}"
    monkeypatch.setenv(f"{PREFIX}_BASE_URL", "https://q.example")
    assert gr._datastore_namespace(spec) == "qdrant://q.example:443"
    monkeypatch.setenv(f"{PREFIX}_HOST", "qdrant.acme.svc")
    monkeypatch.setenv(f"{PREFIX}_PORT", "6333")
    assert gr._datastore_namespace(spec) == "qdrant://qdrant.acme.svc:6333"
    gr.start(
        "d", [{"id": "r", "type": "read", "inputs": [], "dataset": {"datastore": spec}}]
    )
    gr.observe("r", pd.DataFrame({"id": [1]}))
    event = gr.lineage_event("COMPLETE")
    assert (event["inputs"][0]["namespace"], event["inputs"][0]["name"]) == (
        "qdrant://qdrant.acme.svc:6333",
        "docs",
    )


def test_redirects_are_not_followed(gr, conn):
    session = gr._session(conn)
    with pytest.raises(gr.DatastoreError, match="HTTP 302"):
        gr._call(session, conn, "GET", "/redirect", "trial")


TREE = {
    "type": "and",
    "conditions": [
        {"type": "equal", "left": "lang", "right": "fr"},
        {"type": "or", "conditions": [
            {"type": "greater_or_equal", "left": "n", "right": "3"},
            {"type": "between", "left": "score", "right": ["0.5", "1"]},
        ]},
        {"type": "not", "condition": {"type": "in", "left": "tag", "right": ["a", "7"]}},
        {"type": "not_null", "left": "titre"},
        {"type": "not_equal", "left": "x", "right": "1.5"},
        {"type": "like", "left": "titre", "right": 'a"b\\c*?'},
    ],
}  # fmt: skip


def test_qdrant_filter_translation(gr):
    found = gr.qdrant_filter(TREE)
    must = found["must"]
    assert must[0] == {"key": "lang", "match": {"value": "fr"}}
    assert must[1]["should"][0] == {"key": "n", "range": {"gte": 3}}
    assert must[1]["should"][1] == {"key": "score", "range": {"gte": 0.5, "lte": 1}}
    assert must[2] == {"must_not": [{"key": "tag", "match": {"any": ["a", 7]}}]}
    assert must[3] == {"must_not": [{"is_empty": {"key": "titre"}}]}
    assert must[4] == {"must_not": [{"key": "x", "range": {"gte": 1.5, "lte": 1.5}}]}
    assert must[5] == {"key": "titre", "match": {"text": 'a"b\\c*?'}}
    assert gr.qdrant_filter({"type": "equal", "left": "k", "right": "v"}) == {
        "must": [{"key": "k", "match": {"value": "v"}}]
    }
    with pytest.raises(ValueError, match="non-numeric"):
        gr.qdrant_filter({"type": "less", "left": "k", "right": "abc"})
    with pytest.raises(ValueError, match="refused"):
        gr.qdrant_filter({"type": "equal", "left": "k') or ('1", "right": "v"})


def test_milvus_expression_escapes_values(gr):
    tree = {**TREE, "conditions": TREE["conditions"][:-1]}
    assert gr.milvus_expr(tree) == (
        '((lang == "fr") and ((n >= 3) or (score >= 0.5 and score <= 1)) and '
        '(not (tag in ["a", 7])) and (titre is not null) and (x != 1.5))'
    )
    hostile = {"type": "equal", "left": "k", "right": 'x" or k != "\\'}
    assert gr.milvus_expr(hostile) == '(k == "x\\" or k != \\"\\\\")'
    assert (
        gr.milvus_expr({"type": "like", "left": "k", "right": "ab"})
        == '(k like "%ab%")'
    )
    for bad in ({"type": "like", "left": "k", "right": "a%"},
                {"type": "equal", "left": "k", "right": "a\nb"},
                {"type": "equal", "left": "k k", "right": "a"}):  # fmt: skip
        with pytest.raises(ValueError):
            gr.milvus_expr(bad)
    assert gr.milvus_expr(None) == ""


def test_opensearch_query_translation(gr):
    query = gr.opensearch_query(TREE)
    clauses = query["bool"]["filter"]
    assert clauses[0] == {"term": {"lang": "fr"}}
    assert clauses[1]["bool"]["minimum_should_match"] == 1
    assert clauses[1]["bool"]["should"][1] == {
        "range": {"score": {"gte": 0.5, "lte": 1}}
    }
    assert clauses[2] == {"bool": {"must_not": [{"terms": {"tag": ["a", 7]}}]}}
    assert clauses[3] == {"exists": {"field": "titre"}}
    assert clauses[5] == {"wildcard": {"titre": {"value": '*a"b\\\\c\\*\\?*'}}}
    assert gr.opensearch_query(None) == {"match_all": {}}


def test_to_vector_conform_and_plain(gr):
    assert gr.to_vector("[1, 2.5]") == [1.0, 2.5]
    assert gr.to_vector(np.array([1, 2], dtype=np.float32)) == [1.0, 2.0]
    for bad in (None, "abc", '[1, "x"]', [1, float("nan")], 3, [True]):
        assert gr.to_vector(bad) is None
    df = pd.DataFrame({"v": ["[0.1, 0.2]", None, [1, 2]], "k": [1, 2, 3]})
    out = gr.conform(
        df, [{"name": "v", "type": "vector"}, {"name": "k", "type": "str"}]
    )
    assert out["v"].tolist() == [[0.1, 0.2], None, [1.0, 2.0]]
    assert gr._plain(np.array([0.5], dtype=np.float32)) == [0.5]
    assert gr._plain(pd.NaT) is None and gr._plain(np.int64(3)) == 3
    assert gr._plain({"t": pd.Timestamp("2026-11-14T10:00:00")}) == {
        "t": "2026-11-14T10:00:00"
    }
    assert gr._plain("x" * 5000) == "x" * 5000  # never truncated
    assert gr.json_safe(np.array([0.25, 0.5], dtype=np.float32)) == [0.25, 0.5]
    with pytest.raises(ValueError, match="dimension 2, 3 expected"):
        gr._vector([1, 2], 3, "emb", 7)


def test_column_family_detects_vectors(gr):
    df = pd.DataFrame({"v": [None, [0.1, 0.2]], "s": ["a", "b"], "n": [1, 2]})
    assert [gr._column_family(df[c], df[c].dtype) for c in df] == [
        "vector",
        "str",
        "int64",
    ]


def frame_with_vectors():
    return pd.DataFrame(
        {
            "id": [1, 2, 3],
            "titre": ["un", "two", None],
            "emb": [[0.1, 0.2, 0.3], np.array([0.4, 0.5, 0.6]), "[0.7, 0.8, 0.9]"],
        }
    )


def test_qdrant_write_then_read(gr, conn):
    written = gr.qdrant_write(
        conn, frame_with_vectors(), "docs", "id", "emb", 3, distance="Dot",
        replication_factor=2, batch_size=2,
    )  # fmt: skip
    assert written == 3
    spec = Stores.state["qdrant"]["docs"]["spec"]
    assert spec == {"vectors": {"size": 3, "distance": "Dot"}, "replication_factor": 2}
    puts = [s for s in Stores.seen if s[0] == "PUT" and "/points" in s[1]]
    assert len(puts) == 2 and puts[0][1].endswith("?wait=true")
    read = gr.qdrant_read(conn, "docs", with_vectors=True, page=2, vector_column="emb")
    assert read["id"].tolist() == [1, 2, 3] and list(read.columns) == [
        "id",
        "titre",
        "emb",
    ]
    assert read["emb"].iloc[2] == [0.7, 0.8, 0.9] and read["titre"].iloc[0] == "un"
    limited = gr.qdrant_read(conn, "docs", limit=1, filter={"type": "equal", "left": "titre",
                                                            "right": "un"})  # fmt: skip
    assert len(limited) == 1
    scroll = [json.loads(s[3]) for s in Stores.seen if s[1].endswith("/scroll")][-1]
    assert scroll["filter"] == {"must": [{"key": "titre", "match": {"value": "un"}}]}
    with pytest.raises(ValueError, match="dimension 3, 4 requested"):
        gr.qdrant_write(conn, frame_with_vectors(), "docs", "id", "emb", 4)
    wider = pd.DataFrame({"id": [9], "emb": [[1.0, 0.0, 0.0, 0.0]]})
    gr.qdrant_write(conn, wider, "docs", "id", "emb", 4, mode="overwrite")
    assert len(Stores.state["qdrant"]["docs"]["points"]) == 1
    bad = frame_with_vectors().assign(id=["x", 2, 3])
    with pytest.raises(ValueError, match="row 0: column 'id'"):
        gr.qdrant_write(conn, bad, "docs2", "id", "emb", 3)
    uuid_ids = frame_with_vectors().assign(id=[UUID.upper(), UUID[:-1] + "2", "7"])
    assert gr.qdrant_write(conn, uuid_ids, "docs3", "id", "emb", 3) == 3
    assert set(Stores.state["qdrant"]["docs3"]["points"]) == {UUID, UUID[:-1] + "2", 7}


def test_qdrant_refuses_a_bad_key(gr, conn, monkeypatch):
    monkeypatch.setenv(f"{PREFIX}_PASSWORD", "bad")
    wrong = gr.connection(PREFIX, UUID)
    with pytest.raises(gr.DatastoreError, match=f"HTTP 401.*|.*{UUID}.*"):
        gr.qdrant_read(wrong, "docs")


def test_milvus_write_then_read(gr, conn):
    assert gr.milvus_write(conn, frame_with_vectors(), "docs", "id", "emb", 3,
                           metric="L2", index="HNSW", batch_size=2) == 3  # fmt: skip
    spec = Stores.state["milvus"]["docs"]["spec"]
    assert spec["schema"]["fields"][0] == {"fieldName": "id", "dataType": "Int64",
                                           "isPrimary": True}  # fmt: skip
    assert spec["schema"]["fields"][1]["elementTypeParams"] == {"dim": 3}
    assert spec["indexParams"][0]["metricType"] == "L2"
    assert spec["params"] == {"consistencyLevel": "Strong"}
    assert spec["indexParams"][0]["params"] == {"index_type": "HNSW", "M": 16,
                                                "efConstruction": 200}  # fmt: skip
    row = Stores.state["milvus"]["docs"]["rows"][3]
    assert "titre" not in row and row["emb"] == [0.7, 0.8, 0.9]
    read = gr.milvus_read(conn, "docs", ["id", "titre"],
                          {"type": "equal", "left": "titre", "right": "un"}, page=2)  # fmt: skip
    assert read["id"].tolist() == [1, 2, 3]
    query = [json.loads(s[3]) for s in Stores.seen if s[1].endswith("entities/query")][
        0
    ]
    assert query["filter"] == '(titre == "un")' and query["outputFields"] == [
        "id",
        "titre",
    ]
    pages = [json.loads(s[3]) for s in Stores.seen if s[1].endswith("entities/query")]
    assert pages[1]["filter"] == '(titre == "un") and (id > 2)'
    # The key missing from the requested fields is read for pagination, then removed.
    only = gr.milvus_read(conn, "docs", ["titre"], page=2)
    assert list(only.columns) == ["titre"] and len(only) == 3
    with pytest.raises(gr.DatastoreError, match="duplicate"):
        gr.milvus_write(
            conn, frame_with_vectors(), "docs", "id", "emb", 3, mode="insert"
        )
    strings = frame_with_vectors().assign(id=["a", "b", "c"])
    gr.milvus_write(conn, strings, "docs", "id", "emb", 3, mode="overwrite")
    assert (
        Stores.state["milvus"]["docs"]["spec"]["schema"]["fields"][0]["dataType"]
        == "VarChar"
    )


def test_opensearch_write_then_read(gr, conn):
    frame = frame_with_vectors()
    assert gr.opensearch_write(conn, frame, "docs", id_column="id", vector_column="emb",
                               dimension=3, batch_size=2) == 3  # fmt: skip
    spec = Stores.state["opensearch"]["docs"]["spec"]
    assert spec["settings"] == {"index": {"knn": True}}
    assert spec["mappings"]["properties"] == {
        "emb": {"type": "knn_vector", "dimension": 3}
    }
    strings = spec["mappings"]["dynamic_templates"][0]["strings"]["mapping"]
    assert strings["type"] == "keyword" and strings["ignore_above"] == 8191
    bulk = [s for s in Stores.seen if s[1] == "/_bulk"]
    assert len(bulk) == 2 and bulk[0][2]["Content-Type"] == "application/x-ndjson"
    assert json.loads(bulk[0][3].splitlines()[0]) == {
        "index": {"_index": "docs", "_id": "1"}
    }
    read = gr.opensearch_read(conn, "docs", id_column="doc_id", page=2)
    assert read["doc_id"].tolist() == ["1", "2", "3"] and read["emb"].iloc[0] == [
        0.1,
        0.2,
        0.3,
    ]
    searches = [json.loads(s[3]) for s in Stores.seen if s[1].endswith("/_search")]
    assert searches[1]["search_after"] == ["2"] and searches[0]["sort"] == [
        {"_id": "asc"}
    ]
    gr.opensearch_write(conn, pd.DataFrame({"id": [1], "titre": ["UN"]}), "docs",
                        id_column="id", mode="upsert")  # fmt: skip
    assert Stores.state["opensearch"]["docs"]["docs"]["1"]["titre"] == "UN"
    with pytest.raises(gr.DatastoreError, match="1 document.*version_conflict"):
        gr.opensearch_write(conn, pd.DataFrame({"id": [1]}), "docs", id_column="id",
                            mode="create")  # fmt: skip


def test_neo4j_write_then_read(gr, conn, capsys):
    nodes = pd.DataFrame(
        {"id": [1, 2, 3], "nom": ["a", None, "c"], "meta": [{"x": 1}, None, None]}
    )
    assert gr.neo4j_write(conn, nodes, label="Person", key="id", batch_size=2,
                          create_constraint=True) == 3  # fmt: skip
    statements = Stores.state["neo4j"]["statements"]
    assert statements[0] == (
        "CREATE CONSTRAINT `graal_Person_id` IF NOT EXISTS FOR (n:`Person`) "
        "REQUIRE n.`id` IS UNIQUE"
    )
    assert statements[1] == (
        "UNWIND $rows AS r MERGE (n:`Person` {`id`: r.key}) SET n += r.props "
        "RETURN count(n) AS merged"
    )
    stored = Stores.state["neo4j"]["nodes"]
    assert stored[0] == {"id": 1, "nom": "a", "meta": '{"x": 1}'} and stored[1] == {
        "id": 2
    }
    read = gr.neo4j_read(conn, label="Person", page=2)
    assert read["id"].tolist() == [1, 2, 3]
    match = Stores.state["neo4j"]["statements"][-1]
    assert match == (
        "MATCH (n:`Person`) RETURN properties(n) AS _properties ORDER BY elementId(n) "
        "SKIP $skip LIMIT $limit"
    )
    relations = gr.neo4j_read(conn, mode="relationships", relationship="CONNAIT",
                              from_label="Person", from_key="id", to_label="Person",
                              to_key="id", properties=["since"], limit=2)  # fmt: skip
    assert (
        list(relations.columns) == ["source", "target", "since"] and len(relations) == 2
    )
    assert Stores.state["neo4j"]["statements"][-1].startswith(
        "MATCH (a:`Person`)-[r:`CONNAIT`]->(b:`Person`) RETURN a.`id` AS source, "
        "b.`id` AS target, r.`since` AS `since` ORDER BY elementId(r)"
    )
    edges = pd.DataFrame(
        {"source": [1, 2], "target": [2, "absent"], "since": [2020, 2021]}
    )
    assert gr.neo4j_write(conn, edges, mode="relationships", relationship="CONNAIT",
                          from_label="Person", from_key="id", to_label="Person",
                          to_key="id") == 1  # fmt: skip
    assert "1 relationship(s) with no endpoint" in capsys.readouterr().err
    with pytest.raises(ValueError, match="null key"):
        gr.neo4j_write(conn, pd.DataFrame({"id": [None]}), label="P", key="id")
    with pytest.raises(ValueError, match="refused"):
        gr.neo4j_read(conn, label="P`) DETACH DELETE n //")


def test_spark_from_pandas_with_vectors(gr):
    pytest.importorskip("pyspark")
    import shutil

    if shutil.which("java") is None:
        pytest.skip("no java")
    from pyspark.sql import SparkSession

    spark = (
        SparkSession.builder.master("local[1]")
        .config("spark.ui.enabled", "false")
        .getOrCreate()
    )
    pdf = frame_with_vectors()
    sdf = gr.spark_from_pandas(spark, pdf)
    assert (
        "emb",
        "array<float>",
    ) not in sdf.dtypes  # JSON text in the 3rd row: `str`
    typed = gr.spark_from_pandas(
        spark, pdf, [{"name": "id", "type": "int64"}, {"name": "emb", "type": "vector"}]
    )
    assert typed.dtypes == [("id", "bigint"), ("emb", "array<float>")]
    back = gr.spark_to_pandas(typed)
    assert gr._vector(back["emb"].iloc[2], 3, "emb", 2) == pytest.approx(
        [0.7, 0.8, 0.9]
    )
    lists = gr.spark_from_pandas(spark, pdf.iloc[:2])
    assert ("emb", "array<float>") in lists.dtypes
