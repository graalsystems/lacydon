# SPDX-License-Identifier: Apache-2.0
"""Verrou de conteneur : création exclusive, reprise conditionnelle, repli journalisé."""

from __future__ import annotations

import errno
import json
import logging
import threading
from typing import Any

import pytest
from botocore.exceptions import ClientError
from s3fs.errors import translate_boto_error

from graal_corpus.runtime import LOCK_TTL_SECONDS, LockedError, Runtime
from graal_corpus.storage import ConditionalWriteUnsupported, Store
from tests.conftest import T0, Env, StepClock

LOCK_KEY = "state/confluence/ENG.lock"


def runtime(env: Env, **kwargs: Any) -> Runtime:
    return env.runtime("confluence", "ENG", **kwargs)


def write_lock(
    rt: Runtime, run_id: str, expires_at: float, stage: str = "load"
) -> None:
    rt.store.write_json(
        LOCK_KEY, {"run_id": run_id, "stage": stage, "expires_at": expires_at}
    )


# Stockage local ------------------------------------------------------------------------------


def test_two_concurrent_takes_on_local_storage_one_wins(env: Env) -> None:
    runtimes = [runtime(env, clock=StepClock()) for _ in range(8)]
    barrier = threading.Barrier(len(runtimes))
    attempted = threading.Semaphore(0)
    winners: list[str] = []
    losers: list[str] = []

    def take(rt: Runtime) -> None:
        barrier.wait()
        try:
            with rt.container_lock("extract"):
                winners.append(rt.run_id)
                for _ in range(
                    len(runtimes) - 1
                ):  # tient jusqu'à ce que les autres aient essayé
                    attempted.acquire(timeout=10)
        except LockedError:
            losers.append(rt.run_id)
            attempted.release()

    threads = [threading.Thread(target=take, args=(rt,)) for rt in runtimes]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=30)
    assert len(winners) == 1 and len(losers) == len(runtimes) - 1
    assert not runtimes[0].store.exists(LOCK_KEY)  # libéré


def test_live_lock_of_another_run_raises_locked(env: Env) -> None:
    rt = runtime(env)
    write_lock(rt, "autre-run", T0 + 600)
    with pytest.raises(LockedError, match="autre-run"):
        with rt.container_lock("acl_refresh"):
            raise AssertionError("ne doit pas entrer")
    assert rt.store.read_json(LOCK_KEY)["run_id"] == "autre-run"  # intact


def test_expired_lock_is_taken_over_and_released(env: Env) -> None:
    rt = runtime(env)
    write_lock(rt, "mort-depuis-longtemps", T0 - 1)
    with rt.container_lock("extract"):
        held = rt.store.read_json(LOCK_KEY)
        assert held["run_id"] == rt.run_id and held["stage"] == "extract"
        assert held["expires_at"] == T0 + LOCK_TTL_SECONDS  # durée et format inchangés
        assert set(held) == {"run_id", "stage", "expires_at"}
    assert not rt.store.exists(LOCK_KEY)


def test_lock_retaken_by_a_rival_during_the_takeover_is_not_overwritten(
    env: Env,
) -> None:
    """Le remplacement est conditionnel : un rival qui reprend le verrou avant nous le garde."""
    rt = runtime(env)
    write_lock(rt, "mort", T0 - 1)
    real = rt.store.read_versioned

    def read_then_rival_wins(key: str) -> tuple[bytes, str] | None:
        out = real(key)
        write_lock(rt, "rival", T0 + 3600)  # entre notre lecture et notre écriture
        return out

    rt.store.read_versioned = read_then_rival_wins  # type: ignore[method-assign]
    with pytest.raises(LockedError, match="rival"):
        with rt.container_lock("extract"):
            raise AssertionError("ne doit pas entrer")
    assert rt.store.read_json(LOCK_KEY)["run_id"] == "rival"


def test_release_leaves_a_lock_that_another_run_took_over(env: Env) -> None:
    rt = runtime(env)
    with rt.container_lock("extract"):
        write_lock(
            rt, "repreneur", T0 + 99
        )  # repris après expiration, pendant notre run
    assert rt.store.read_json(LOCK_KEY)["run_id"] == "repreneur"


def test_unreadable_lock_is_treated_as_expired(env: Env) -> None:
    rt = runtime(env)
    rt.store.write(LOCK_KEY, b"{pas du json")
    with rt.container_lock("extract"):
        assert rt.store.read_json(LOCK_KEY)["run_id"] == rt.run_id


def test_create_exclusive_on_local_storage(env: Env) -> None:
    store = runtime(env).store
    assert store.create_exclusive("state/x/y.lock", b"un") is True
    assert store.create_exclusive("state/x/y.lock", b"deux") is False
    assert store.read("state/x/y.lock") == b"un"
    assert [k for k in store.list("state/x") if k.endswith(".tmp")] == []
    data, token = store.read_versioned("state/x/y.lock") or (b"", "")
    assert data == b"un"
    assert store.replace_if_unchanged("state/x/y.lock", b"trois", token) is True
    assert store.replace_if_unchanged("state/x/y.lock", b"quatre", token) is False
    assert store.read("state/x/y.lock") == b"trois"


# Stockage objet simulé -----------------------------------------------------------------------


def s3_error(code: str, condition: str | None, status: int) -> OSError:
    """L'erreur que s3fs lève vraiment, par sa propre traduction d'une erreur botocore."""
    body = {"Code": code, "Message": "refusé"}
    if condition:
        body["Condition"] = condition
    client_error = ClientError(
        {"Error": body, "ResponseMetadata": {"HTTPStatusCode": status}}, "PutObject"
    )
    return translate_boto_error(client_error)


class FakeObjectFs:
    """Un `fs` minimal qui parle comme s3fs : `mode="create"`, `IfMatch`, ETag, erreurs traduites."""

    def __init__(self, *, conditional: bool = True) -> None:
        self.objects: dict[str, tuple[bytes, str]] = {}
        self.conditional = conditional
        self.puts: list[dict[str, Any]] = []
        self.n = 0

    def _etag(self) -> str:
        self.n += 1
        return f'"etag-{self.n}"'

    def pipe_file(
        self, path: str, data: bytes, mode: str = "overwrite", **kw: Any
    ) -> None:
        self.puts.append({"path": path, "mode": mode, **kw})
        if (mode == "create" or "IfMatch" in kw) and not self.conditional:
            raise s3_error("NotImplemented", None, 501)
        if mode == "create" and path in self.objects:
            raise s3_error("PreconditionFailed", "If-None-Match", 412)
        if "IfMatch" in kw and (
            path not in self.objects or self.objects[path][1] != kw["IfMatch"]
        ):
            raise s3_error("PreconditionFailed", "If-Match", 412)
        self.objects[path] = (data, self._etag())

    def info(self, path: str, refresh: bool = False) -> dict[str, Any]:
        if path not in self.objects:
            raise FileNotFoundError(path)
        return {"ETag": self.objects[path][1]}

    def cat_file(self, path: str) -> bytes:
        if path not in self.objects:
            raise FileNotFoundError(path)
        return self.objects[path][0]

    def exists(self, path: str) -> bool:
        return path in self.objects

    def rm_file(self, path: str) -> None:
        self.objects.pop(path, None)


def object_runtime(env: Env, fs: FakeObjectFs, **kwargs: Any) -> Runtime:
    rt = runtime(env, **kwargs)
    store = Store("memory://corpus-lock-test")
    store.fs, store.root, store.local = fs, "bucket/corpus", False
    rt.store = store
    return rt


def test_object_storage_uses_conditional_puts_and_never_a_blind_one(env: Env) -> None:
    fs = FakeObjectFs()
    first = object_runtime(env, fs)
    other = object_runtime(env, fs)
    with first.container_lock("extract"):
        assert fs.puts == [{"path": "bucket/corpus/" + LOCK_KEY, "mode": "create"}]
        with pytest.raises(LockedError):
            with other.container_lock("load"):
                raise AssertionError("ne doit pas entrer")
    assert fs.objects == {}
    # Un verrou expiré est repris avec `If-Match` sur l'ETag lu, jamais par un PUT aveugle.
    path = "bucket/corpus/" + LOCK_KEY
    fs.objects[path] = (
        json.dumps({"run_id": "mort", "stage": "x", "expires_at": T0 - 1}).encode(),
        '"etag-mort"',
    )
    fs.puts.clear()
    with other.container_lock("load"):
        assert fs.puts[0]["mode"] == "create"
        assert fs.puts[1] == {
            "path": path,
            "mode": "overwrite",
            "IfMatch": '"etag-mort"',
        }
        assert json.loads(fs.objects[path][0])["run_id"] == other.run_id
    assert all(p["mode"] == "create" or "IfMatch" in p for p in fs.puts)


def test_object_storage_takeover_loses_when_the_etag_moved(env: Env) -> None:
    fs = FakeObjectFs()
    rt = object_runtime(env, fs)
    path = "bucket/corpus/" + LOCK_KEY
    rt.store.fs.objects[path] = (b"{}", '"v1"')  # type: ignore[attr-defined]
    data, token = rt.store.read_versioned(LOCK_KEY) or (b"", "")
    fs.objects[path] = (b'{"run_id": "rival"}', '"v2"')  # un rival écrit entre-temps
    assert rt.store.replace_if_unchanged(LOCK_KEY, b"x", token) is False
    assert fs.objects[path][0] == b'{"run_id": "rival"}'


def test_takeover_works_on_a_server_that_compares_the_bare_etag(env: Env) -> None:
    """Ceph RGW 19.2.0 refuse en 412 l'ETag entre guillemets et n'accepte que la valeur nue."""

    class BareEtagFs(FakeObjectFs):
        def pipe_file(
            self, path: str, data: bytes, mode: str = "overwrite", **kw: Any
        ) -> None:
            if "IfMatch" in kw:
                given = kw["IfMatch"]
                kw["IfMatch"] = "refusé" if given.startswith('"') else f'"{given}"'
            super().pipe_file(path, data, mode, **kw)

    fs = BareEtagFs()
    rt = object_runtime(env, fs)
    fs.objects["bucket/corpus/" + LOCK_KEY] = (b"{}", '"v1"')
    assert rt.store.replace_if_unchanged(LOCK_KEY, b"x", '"v0"') is False
    assert rt.store.replace_if_unchanged(LOCK_KEY, b"x", '"v1"') is True


def test_s3fs_errors_are_classified_as_the_real_client_raises_them() -> None:
    fs = FakeObjectFs()
    store = Store("memory://corpus-lock-test")
    store.fs, store.root, store.local = fs, "b", False
    assert store.create_exclusive("k", b"1") is True
    assert store.create_exclusive("k", b"2") is False  # 412 `If-None-Match`
    fs.objects["b/k"] = (b"1", '"e1"')
    assert store.replace_if_unchanged("k", b"3", '"autre"') is False  # 412 `If-Match`
    fs.conditional = False
    with pytest.raises(ConditionalWriteUnsupported):  # 501 `NotImplemented`
        store.create_exclusive("k2", b"1")
    assert isinstance(s3_error("NotImplemented", None, 501), OSError)
    assert s3_error("NotImplemented", None, 501).errno == errno.ENOSYS


def test_storage_refusing_conditions_falls_back_and_warns_once_per_run(
    env: Env, caplog: pytest.LogCaptureFixture
) -> None:
    fs = FakeObjectFs(conditional=False)
    rt = object_runtime(env, fs)
    with caplog.at_level(logging.WARNING, logger="graal_corpus"):
        with rt.container_lock("extract"):
            held = json.loads(fs.objects["bucket/corpus/" + LOCK_KEY][0])
            assert (
                held["run_id"] == rt.run_id
            )  # le comportement d'avant : lu, contrôlé, écrit
        with rt.container_lock("load"):
            pass
    warnings = [r for r in caplog.records if r.levelno == logging.WARNING]
    assert len(warnings) == 1
    message = json.loads(warnings[0].getMessage())
    assert (
        message["event"] == "lock_not_exclusive" and "plus exclusif" in message["risk"]
    )
    assert fs.objects == {}  # libéré
    # Le contrôle d'avant reste : un verrou vivant d'un autre run refuse toujours.
    fs.objects["bucket/corpus/" + LOCK_KEY] = (
        json.dumps({"run_id": "autre", "stage": "x", "expires_at": T0 + 60}).encode(),
        '"e"',
    )
    with pytest.raises(LockedError, match="autre"):
        with rt.container_lock("extract"):
            raise AssertionError("ne doit pas entrer")
