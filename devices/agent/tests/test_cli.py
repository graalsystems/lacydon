# SPDX-License-Identifier: Apache-2.0
"""CLI: status offline and without secrets, health, enroll without --api."""

from __future__ import annotations

import json

from conftest import DEVICE

from graal_edge_agent import cli, keys
from graal_edge_agent.store import Store


def write_config(tmp_path, config):
    path = tmp_path / "edge-agent.yaml"
    path.write_text(f"state_dir: {config.state_dir}\npolicy_file: {config.policy_file}\n")
    return str(path)


def test_status_non_enrole(tmp_path, config, capsys):
    assert cli.main(["--config", write_config(tmp_path, config), "status"]) == 3
    assert json.loads(capsys.readouterr().out)["enrolled"] is False


def test_enrolled_status_without_secret(tmp_path, config, identity, device_key, capsys):
    config.state_path.mkdir(parents=True)
    identity.save(config.state_path)
    keys.save_private_key(device_key, config.state_path / "device.key")
    s = Store(config.state_path / "agent.db")
    seq = s.enqueue("log", "l1", b"x", 0)
    s.mark_inflight(seq)
    s.generation_applied = 3
    assert cli.main(["--config", write_config(tmp_path, config), "status"]) == 0
    out = capsys.readouterr().out
    data = json.loads(out)
    assert (
        data["device_id"] == DEVICE
        and data["generation_applied"] == 3
        and data["outbox"] == {"log": 1}
    )
    assert "PRIVATE" not in out and "GRAAL-EDGE-V1" not in out
    # status while the agent is running: it does not reset what is in flight
    assert s.next_to_send(10) == []
    s.close()


def test_health(tmp_path, monkeypatch):
    hb = tmp_path / "hb"
    monkeypatch.setattr("graal_edge_agent.agent.HEARTBEAT", hb)
    assert cli.main(["health"]) == 1
    hb.write_text("1")
    assert cli.main(["health"]) == 0


def test_enroll_without_api(tmp_path, config, capsys):
    assert (
        cli.main(["--config", write_config(tmp_path, config), "enroll", "--code", "ABCD-EF23"]) == 2
    )
