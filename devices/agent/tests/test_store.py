# SPDX-License-Identifier: Apache-2.0
"""Local queue: priority, order, persistence after restart, purge on PUBACK."""

from __future__ import annotations

from graal_edge_agent.store import Store


def kinds(rows):
    return [(r.kind, r.msg_id) for r in rows]


def test_priority_then_arrival_order(store):
    store.enqueue("log", "l1", b"", 0)
    store.enqueue("presence", "p1", b"", 0)
    store.enqueue("run", "r1", b"", 0)
    store.enqueue("log", "l2", b"", 0)
    store.enqueue("ack", "a1", b"", 0)
    assert kinds(store.next_to_send(10)) == [
        ("run", "r1"),
        ("ack", "a1"),
        ("presence", "p1"),
        ("log", "l1"),
        ("log", "l2"),
    ]
    assert kinds(store.next_to_send(2)) == [("run", "r1"), ("ack", "a1")]


def test_in_flight_not_resent_and_purged_on_puback(store):
    a = store.enqueue("ack", "a1", b"x", 0)
    b = store.enqueue("ack", "a2", b"y", 0)
    store.mark_inflight(a)
    assert kinds(store.next_to_send(10)) == [("ack", "a2")]
    store.delivered(a)
    assert kinds(store.outbox_all()) == [("ack", "a2")]
    store.release_inflight(b)


def test_only_one_pending_presence(store):
    store.enqueue("presence", "p1", b"", 0)
    store.enqueue("presence", "p2", b"", 0)
    assert kinds(store.outbox_all()) == [("presence", "p2")]


def test_persistence_after_restart(tmp_path):
    path = tmp_path / "agent.db"
    s = Store(path)
    s.enqueue("log", "l1", b"L", 0)
    inflight = s.enqueue("run", "r1", b"R", 0)
    s.enqueue("ack", "a1", b"A", 0)
    s.mark_inflight(inflight)
    s.mark_seen("m1", "run", 0)
    s.generation_applied = 7
    s.close()

    s = Store(path)  # restart: what was in flight is sent again, in order
    rows = s.next_to_send(10)
    assert kinds(rows) == [("run", "r1"), ("ack", "a1"), ("log", "l1")]
    assert [r.data for r in rows] == [b"R", b"A", b"L"]
    assert s.seen("m1") and s.generation_applied == 7
    s.close()


def test_purge_of_seen_and_finished_runs(store):
    store.mark_seen("old", "run", 0)
    store.mark_seen("recent", "run", 1000)
    store.insert_run("r1", source="run", mode="batch", spec={}, digest="d", now_ms=0)
    store.set_status("r1", "complete", 0)
    store.insert_run("r2", source="run", mode="batch", spec={}, digest="d", now_ms=0)
    store.purge(before_ms=500)
    assert not store.seen("old") and store.seen("recent")
    assert store.get_run("r1") is None and store.get_run("r2") is not None  # active: kept
