# SPDX-License-Identifier: Apache-2.0
"""The agent keeps its enrollment code on a transient failure, gives it up on a refusal."""

from __future__ import annotations

import pytest

from graal_edge_agent import cli
from graal_edge_agent import enroll as enroll_mod


class Stop(Exception):
    pass


def _cfg(config):
    config.api_url = "https://api.graal.test"
    return config


def test_transient_outage_retries_with_the_same_code(config, monkeypatch):
    monkeypatch.setenv("GRAAL_EDGE_ENROLL_CODE", "ABCD-EF23")
    seen: list[str] = []
    sentinel = object()

    def fake_enroll(cfg, api, code):
        seen.append(code)
        if len(seen) < 3:
            raise OSError("[Errno -2] Name or service not known")
        return (sentinel, True)

    sleeps: list[float] = []
    monkeypatch.setattr(enroll_mod, "enroll", fake_enroll)
    monkeypatch.setattr(cli, "_heartbeat", lambda: None)
    assert cli._wait_for_identity(_cfg(config), sleep=sleeps.append) is sentinel
    assert seen == ["ABCD-EF23"] * 3
    assert sleeps == [10, 20]


def test_refusal_abandons_the_code(config, monkeypatch):
    monkeypatch.setenv("GRAAL_EDGE_ENROLL_CODE", "ABCD-EF23")
    calls: list[str] = []

    def fake_enroll(cfg, api, code):
        calls.append(code)
        raise enroll_mod.EnrollRefused("enrollment refused (ENROLLMENT_REFUSED)")

    def stop_after_first_wait(_s):
        raise Stop

    monkeypatch.setattr(enroll_mod, "enroll", fake_enroll)
    monkeypatch.setattr(cli, "_heartbeat", lambda: None)
    with pytest.raises(Stop):
        cli._wait_for_identity(_cfg(config), sleep=stop_after_first_wait)
    assert calls == ["ABCD-EF23"]


@pytest.mark.parametrize(
    ("exc", "reason"),
    [
        (enroll_mod.EnrollRefused("x"), "REFUSED"),
        (OSError("Tunnel connection failed: 407 Proxy Authentication Required"), "PROXY"),
        (OSError("[SSL: CERTIFICATE_VERIFY_FAILED] certificate verify failed"), "TLS"),
        (OSError("[Errno -2] Name or service not known"), "DNS"),
        (enroll_mod.EnrollError("enrollment: unexpected HTTP response 503"), "NETWORK"),
    ],
)
def test_raison_stable(exc, reason):
    assert cli._enroll_reason(exc) == reason
