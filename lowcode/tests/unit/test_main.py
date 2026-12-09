# SPDX-License-Identifier: Apache-2.0
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from etl import main


@pytest.fixture(scope="module")
def low_code_test_app() -> FastAPI:
    """Create a Low-code test app."""

    with TestClient(main.app) as client:
        yield client
