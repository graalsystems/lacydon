# SPDX-License-Identifier: Apache-2.0
"""Opt-in test against a REAL S3 storage (Ceph RGW, SeaweedFS…): conditional lock and complete pipeline.

Ignored unless `CORPUS_LIVE_S3_ENDPOINT`, `CORPUS_LIVE_S3_BUCKET`, `CORPUS_LIVE_S3_KEY` and
`CORPUS_LIVE_S3_SECRET` are set. The bucket already exists; everything is written under a unique prefix, erased at the end.
"""

from __future__ import annotations

import os
import uuid
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pytest

from graal_corpus.storage import Store
from tests.conftest import Env
from tests.e2e_flow import run_end_to_end

ENDPOINT = os.environ.get("CORPUS_LIVE_S3_ENDPOINT", "")
BUCKET = os.environ.get("CORPUS_LIVE_S3_BUCKET", "")
KEY = os.environ.get("CORPUS_LIVE_S3_KEY", "")
SECRET = os.environ.get("CORPUS_LIVE_S3_SECRET", "")
WRITERS = 12

pytestmark = [
    pytest.mark.live,
    pytest.mark.skipif(
        not (ENDPOINT and BUCKET and KEY and SECRET),
        reason="CORPUS_LIVE_S3_ENDPOINT, _BUCKET, _KEY and _SECRET not set",
    ),
]


@pytest.fixture
def s3_env(tmp_path: Path) -> Iterator[Env]:
    env = Env(tmp_path)
    env.base.pop("CORPUS_STORAGE_URL")
    # The variables that an `s3` binding with prefix STORE hands to the job (ADR 0109).
    env.base.update(
        STORE_URL=f"s3://{BUCKET}/corpus-live-{uuid.uuid4().hex[:8]}",
        STORE_ENDPOINT_URL=ENDPOINT,
        STORE_ACCESS_KEY_ID=KEY,
        STORE_SECRET_ACCESS_KEY=SECRET,
        STORE_REGION="us-east-1",
    )
    yield env
    store = env.runtime("confluence", "ENG").store
    if store.fs.exists(store.root):
        store.fs.rm(store.root, recursive=True)


def _stores(env: Env) -> list[Store]:
    return [env.runtime("confluence", "ENG").store for _ in range(WRITERS)]


def test_only_one_of_many_creates_the_lock(s3_env: Env) -> None:
    stores = _stores(s3_env)
    for turn in range(5):
        key = f"state/x/{turn}.lock"
        with ThreadPoolExecutor(WRITERS) as pool:
            won = list(
                pool.map(
                    lambda i, k=key: stores[i].create_exclusive(k, f"{i}".encode()),
                    range(WRITERS),
                )
            )
        assert won.count(True) == 1
        assert stores[0].read(key) == f"{won.index(True)}".encode()


def test_only_one_of_many_takes_over_an_expired_lock(s3_env: Env) -> None:
    stores = _stores(s3_env)
    for turn in range(5):
        key = f"state/y/{turn}.lock"
        assert stores[0].create_exclusive(key, b"ancien")
        seen = stores[0].read_versioned(key)
        assert seen is not None and seen[0] == b"ancien"
        token = seen[1]
        with ThreadPoolExecutor(WRITERS) as pool:
            won = list(
                pool.map(
                    lambda i, k=key, t=token: stores[i].replace_if_unchanged(
                        k, f"{i}".encode(), t
                    ),
                    range(WRITERS),
                )
            )
        assert won.count(True) == 1
        current = stores[1].read_versioned(key)
        assert current is not None and current[0] == f"{won.index(True)}".encode()
    assert stores[0].replace_if_unchanged("state/y/absent.lock", b"x", token) is False


def test_the_whole_pipeline_runs_on_s3(s3_env: Env) -> None:
    run_end_to_end(s3_env, None, lambda _paths: None)
