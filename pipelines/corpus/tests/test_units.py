# SPDX-License-Identifier: Apache-2.0
"""Briques simples : réglages, client HTTP, stockage, échéance, doublons, ligne de commande."""

from __future__ import annotations

import base64
import json
import random
from pathlib import Path

import httpx
import pytest

from graal_corpus import extract
from graal_corpus.deadline import Deadline
from graal_corpus.dedupe import Fingerprint, find_duplicates, hamming, simhash
from graal_corpus.httpapi import Api, ApiError, AuthError, retry_after_seconds
from graal_corpus.settings import ConfigError, Settings, merge_params, read_binding
from graal_corpus.storage import Store
from graal_corpus.util import safe_name

BASE = {"CORPUS_STORAGE_URL": "file:///tmp/x"}


# Réglages ------------------------------------------------------------------------------------


def test_parameters_merge_env_then_workflow_json_then_command_line() -> None:
    env = {
        **BASE,
        "CORPUS_CONTAINER": "FROM_ENV",
        "GRAAL_WORKFLOW_PARAMETERS": json.dumps(
            {"container": "FROM_JSON", "source": "sharepoint"}
        ),
    }
    merged = merge_params(["container=FROM_ARGS"], env)
    assert (
        merged["CORPUS_CONTAINER"] == "FROM_ARGS"
        and merged["CORPUS_SOURCE"] == "sharepoint"
    )


def test_target_parameter_splits_source_and_container() -> None:
    settings = Settings.from_env(["target=sharepoint/site,guid,guid/b!drive"], BASE)
    assert (
        settings.source == "sharepoint"
        and settings.container == "site,guid,guid/b!drive"
    )


def test_s3_binding_gives_the_storage_url_and_credentials() -> None:
    env = {
        "STORE_URL": "s3://bucket/corpus",
        "STORE_ENDPOINT_URL": "http://minio:9000",
        "STORE_ACCESS_KEY_ID": "AK",
        "STORE_SECRET_ACCESS_KEY": "SK",  # gitleaks:allow
        "STORE_REGION": "eu-west-1",
    }
    settings = Settings.from_env(env=env)
    assert settings.storage_url == "s3://bucket/corpus"
    assert settings.storage_options["endpoint_url"] == "http://minio:9000"
    assert settings.storage_options["key"] == "AK"
    assert settings.storage_options["client_kwargs"] == {"region_name": "eu-west-1"}


def test_http_binding_auth_variants() -> None:
    basic = read_binding(
        {"P_BASE_URL": "https://x/", "P_USER": "u", "P_PASSWORD": "p"}, "P"
    )
    assert basic is not None
    assert (
        basic.headers["Authorization"] == "Basic " + base64.b64encode(b"u:p").decode()
    )
    ready = read_binding(
        {"P_BASE_URL": "https://x", "P_AUTH_HEADER": "Bearer abc"}, "P"
    )
    assert ready is not None and ready.headers == {"Authorization": "Bearer abc"}
    named = read_binding(
        {
            "P_BASE_URL": "https://x",
            "P_TOKEN": "abc",
            "P_AUTH_HEADER_NAME": "X-Api-Key",
        },
        "P",
    )
    assert named is not None and named.headers == {"X-Api-Key": "abc"}
    oauth = read_binding(
        {"P_BASE_URL": "https://x", "P_TOKEN": "t", "P_TOKEN_EXPIRES_AT": "1796003600"},
        "P",
    )
    assert oauth is not None and oauth.token_expires_at == 1796003600.0
    assert read_binding({}, "P") is None


def test_ecphoria_binding_needs_a_key_and_sends_the_tenant() -> None:
    env = {
        **BASE,
        "ECPHORIA_BASE_URL": "http://e:8432",
        "ECPHORIA_API_KEY": "k",
        "ECPHORIA_TENANT": "t9",
    }
    binding = Settings.from_env(env=env).ecphoria_binding()
    assert binding.headers == {"Authorization": "Bearer k", "X-Ecphoria-Tenant": "t9"}
    with pytest.raises(ConfigError):
        Settings.from_env(
            env={**BASE, "ECPHORIA_BASE_URL": "http://e"}
        ).ecphoria_binding()


def test_batch_limits_are_clamped_to_the_contract() -> None:
    s = Settings.from_env(
        env={**BASE, "CORPUS_LOAD_BATCH_DOCS": "900", "CORPUS_LOAD_BATCH_MB": "64"}
    )
    assert s.batch_docs == 200 and s.batch_bytes == 8 * 1024 * 1024


# Client HTTP ---------------------------------------------------------------------------------


def _api(
    responses: list[httpx.Response | Exception], sleeps: list[float], retries: int = 3
) -> Api:
    queue = list(responses)

    def handler(request: httpx.Request) -> httpx.Response:
        item = queue.pop(0)
        if isinstance(item, Exception):
            raise item
        return item

    return Api(
        httpx.Client(transport=httpx.MockTransport(handler)),
        max_retries=retries,
        sleep=sleeps.append,
    )


def test_retry_after_seconds_and_http_date() -> None:
    assert retry_after_seconds("12") == 12.0
    assert (
        retry_after_seconds(None) is None
        and retry_after_seconds("n'importe quoi") is None
    )
    from datetime import UTC, datetime

    now = datetime(2026, 12, 1, 10, 0, 0, tzinfo=UTC)
    assert retry_after_seconds("Tue, 01 Dec 2026 10:00:30 GMT", now) == 30.0


def test_backoff_is_exponential_and_retry_after_wins() -> None:
    sleeps: list[float] = []
    ok = httpx.Response(200, json={"a": 1})
    api = _api(
        [
            httpx.Response(503),
            httpx.Response(500),
            httpx.Response(429, headers={"Retry-After": "9"}),
            ok,
        ],
        sleeps,
    )
    assert api.get_json("http://x/y") == {"a": 1}
    assert sleeps == [1.0, 2.0, 9.0]


def test_retries_are_capped_then_the_error_surfaces() -> None:
    api = _api([httpx.Response(503)] * 3, [], retries=2)
    with pytest.raises(ApiError) as err:
        api.get_json("http://x/y")
    assert err.value.status == 503


def test_auth_errors_are_never_retried() -> None:
    sleeps: list[float] = []
    api = _api([httpx.Response(401), httpx.Response(200, json={})], sleeps)
    with pytest.raises(AuthError):
        api.get_json("http://x/y")
    assert sleeps == []


def test_network_errors_are_retried() -> None:
    sleeps: list[float] = []
    api = _api(
        [httpx.ConnectError("boom"), httpx.Response(200, json={"ok": True})], sleeps
    )
    assert api.get_json("http://x/y") == {"ok": True} and len(sleeps) == 1


def test_missing_ok_turns_404_into_none() -> None:
    api = _api([httpx.Response(404)], [])
    assert api.get_json("http://x/y", missing_ok=True) is None


# Stockage ------------------------------------------------------------------------------------


def test_store_write_is_atomic_and_leaves_no_temporary_file(tmp_path: Path) -> None:
    store = Store(f"file://{tmp_path}/s")
    store.write("a/b.json", b"1")
    store.write("a/b.json", b"2")
    assert store.read("a/b.json") == b"2"
    assert [p.name for p in (tmp_path / "s" / "a").iterdir()] == ["b.json"]
    assert store.list("a") == ["a/b.json"] and store.list("absent") == []
    store.delete("a/b.json")
    assert not store.exists("a/b.json")


def test_safe_names_are_stable_and_distinct() -> None:
    assert safe_name("ENG") == "ENG"
    a, b = safe_name("site,1/b!x"), safe_name("site,1/b!y")
    assert a != b and all(c.isalnum() or c in "._-" for c in a)
    assert safe_name("site,1/b!x") == a


# Échéance ------------------------------------------------------------------------------------


def test_deadline_by_duration_and_by_token_margin() -> None:
    now = [1000.0]
    d = Deadline(60, clock=lambda: now[0])
    assert not d.expired()
    now[0] = 1061.0
    assert d.expired() and d.reason == "time_box"
    now = [1000.0]
    t = Deadline(0, (1500.0,), token_margin=120, clock=lambda: now[0])
    now[0] = 1379.0
    assert not t.expired()
    now[0] = 1380.0
    assert t.expired() and t.reason == "token_expiring"


# Doublons ------------------------------------------------------------------------------------


def _fp(
    path: str,
    value: int,
    acl: str = "a",
    sha: str | None = None,
    when: str = "2026-01-01T00:00:00Z",
) -> Fingerprint:
    return Fingerprint(path, when, sha or path, value, 1000, acl)


def test_simhash_of_near_texts_is_close_and_of_other_texts_is_far() -> None:
    text = " ".join(f"mot{i % 50} variante{i}" for i in range(300))
    near = text.replace("variante7 ", "variante7bis ", 1)
    other = " ".join(f"autre{i} chose{i * 3}" for i in range(300))
    assert hamming(simhash(text), simhash(near)) <= 3
    assert hamming(simhash(text), simhash(other)) > 10


def test_banded_index_finds_every_pair_within_the_distance() -> None:
    rng = random.Random(7)
    for _ in range(300):
        base = rng.getrandbits(64)
        flipped = base
        for bit in rng.sample(range(64), rng.randint(0, 3)):
            flipped ^= 1 << bit
        found = find_duplicates(
            [_fp("a", base, when="2026-02-01T00:00:00Z"), _fp("b", flipped)],
            max_distance=3,
            min_chars=10,
        )
        assert found == {"b": ("a", "near_duplicate")}, (base, flipped)


def test_pairs_beyond_the_distance_are_kept() -> None:
    rng = random.Random(9)
    base = rng.getrandbits(64)
    far = base ^ 0b11111
    assert (
        find_duplicates([_fp("a", base), _fp("b", far)], max_distance=3, min_chars=10)
        == {}
    )


def test_equal_markdown_with_different_acls_is_not_a_duplicate() -> None:
    docs = [_fp("a", 5, acl="x", sha="same"), _fp("b", 5, acl="y", sha="same")]
    assert find_duplicates(docs, max_distance=3, min_chars=10) == {}
    docs = [_fp("a", 5, acl="x", sha="same"), _fp("b", 5, acl="x", sha="same")]
    assert find_duplicates(docs, max_distance=3, min_chars=10) == {
        "b": ("a", "duplicate")
    }


def test_the_most_recent_is_kept_and_ties_break_on_path() -> None:
    docs = [
        _fp("z", 5, sha="s", when="2026-05-01T00:00:00Z"),
        _fp("a", 5, sha="s", when="2026-05-01T00:00:00Z"),
    ]
    assert find_duplicates(docs, max_distance=3, min_chars=10) == {
        "z": ("a", "duplicate")
    }


# Ligne de commande ---------------------------------------------------------------------------


def test_cli_exit_code_2_on_bad_configuration(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    for var in ("CORPUS_STORAGE_URL", "STORE_URL", "CORPUS_SOURCE", "CORPUS_CONTAINER"):
        monkeypatch.delenv(var, raising=False)
    assert extract.main([]) == 2
    assert "stockage absent" in capsys.readouterr().out
    monkeypatch.setenv("CORPUS_STORAGE_URL", "file:///tmp/graal-corpus-cli")
    assert extract.main([]) == 2  # source absente
    assert "CORPUS_SOURCE" in capsys.readouterr().out


def _source_url(source: str, **env: str) -> str:
    return (
        Settings.from_env(
            env={"CORPUS_STORAGE_URL": "file:///tmp/x", "CORPUS_SOURCE": source, **env}
        )
        .source_binding()
        .base_url
    )


def test_graph_version_is_added_to_a_connection_address_without_path() -> None:
    # La plateforme refuse un chemin dans l'adresse d'une connexion http.
    root = "https://graph.microsoft.com/v1.0"
    for given in ("https://graph.microsoft.com", "https://graph.microsoft.com/", root):
        assert _source_url("sharepoint", GRAPH_BASE_URL=given) == root


def test_confluence_scoped_token_goes_through_the_gateway() -> None:
    site = {"CORPUS_CONFLUENCE_SITE_HOST": "acme.atlassian.net"}
    gateway = {"CONFLUENCE_BASE_URL": "https://api.atlassian.com"}
    assert (
        _source_url("confluence", CORPUS_CONFLUENCE_CLOUD_ID="1f-ab", **site, **gateway)
        == "https://api.atlassian.com/ex/confluence/1f-ab"
    )
    assert (
        _source_url("confluence", CONFLUENCE_BASE_URL="https://acme.atlassian.net")
        == "https://acme.atlassian.net"
    )
    with pytest.raises(ConfigError, match="SITE_HOST"):
        _source_url("confluence", CORPUS_CONFLUENCE_CLOUD_ID="1f-ab", **gateway)
    with pytest.raises(ConfigError, match="CLOUD_ID"):
        _source_url("confluence", CORPUS_CONFLUENCE_CLOUD_ID="../x", **site, **gateway)


def test_request_urls_never_reach_the_run_log(caplog: pytest.LogCaptureFixture) -> None:
    """Une adresse de téléchargement SharePoint porte un jeton (`tempauth`) : jamais dans le journal."""
    import logging

    from graal_corpus.runtime import configure_logging

    caplog.set_level(logging.INFO)  # le niveau d'un run
    configure_logging()
    url = "https://contoso.sharepoint.com/_layouts/15/download.aspx?tempauth=SECRET"
    client = httpx.Client(transport=httpx.MockTransport(lambda r: httpx.Response(200)))
    client.get(url)
    assert "tempauth" not in caplog.text
