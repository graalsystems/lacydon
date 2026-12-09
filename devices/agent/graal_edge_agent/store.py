# SPDX-License-Identifier: Apache-2.0
"""État local de l'agent : une base SQLite sur le PVC (protocole §6).

- ``outbox`` : les événements signés, rejoués dans l'ordre (priorité, puis ordre d'arrivée), purgés
  au PUBACK. Une ligne « en vol » au redémarrage repart : la plateforme est idempotente par ``id``.
- ``seen`` : les ``id`` de commande déjà traités (idempotence, §4).
- ``runs`` : chaque ``run_id`` connu (idempotence par ``run_id``), sa spec, son statut, le curseur
  de ses logs.
- ``kv`` : ``generation_applied`` et quelques horodatages.

Toutes les écritures passent par le fil principal de l'agent : une seule connexion, pas de verrou.
"""

from __future__ import annotations

import json
import sqlite3
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .protocol import PRIORITY, TERMINAL

SCHEMA = """
CREATE TABLE IF NOT EXISTS outbox (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    prio INTEGER NOT NULL,
    kind TEXT NOT NULL,
    msg_id TEXT NOT NULL,
    run_id TEXT,
    data BLOB NOT NULL,
    created_ms INTEGER NOT NULL,
    inflight INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS outbox_order ON outbox (inflight, prio, seq);
CREATE TABLE IF NOT EXISTS seen (
    msg_id TEXT PRIMARY KEY,
    kind TEXT NOT NULL,
    seen_ms INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS runs (
    run_id TEXT PRIMARY KEY,
    source TEXT NOT NULL,            -- 'run' (commande) ou 'desired' (service continu)
    mode TEXT NOT NULL,              -- 'batch' ou 'service'
    status TEXT NOT NULL,            -- pending, applied, running, complete, failed, killed
    spec TEXT NOT NULL,              -- EdgeRunSpec reçue (JSON)
    digest TEXT NOT NULL,
    job_id TEXT,
    project_id TEXT,
    not_after INTEGER,
    created_ms INTEGER NOT NULL,
    updated_ms INTEGER NOT NULL,
    log_seq INTEGER NOT NULL DEFAULT 0,
    log_lines INTEGER NOT NULL DEFAULT 0,
    log_cursor TEXT,                 -- {"pod":…, "ts":…, "dups":[…]}
    apply_error TEXT
);
CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL);
"""


@dataclass
class Run:
    run_id: str
    source: str
    mode: str
    status: str
    spec: dict[str, Any]
    digest: str
    job_id: str | None
    project_id: str | None
    not_after: int | None
    created_ms: int
    updated_ms: int
    log_seq: int
    log_lines: int
    log_cursor: dict[str, Any] | None
    apply_error: str | None

    @property
    def terminal(self) -> bool:
        return self.status in TERMINAL


@dataclass(frozen=True)
class OutboxRow:
    seq: int
    prio: int
    kind: str
    msg_id: str
    run_id: str | None
    data: bytes


class Store:
    def __init__(self, path: str | Path, *, readonly: bool = False):
        """``readonly`` : pour ``graal-edge-agent status`` pendant que l'agent tourne — ni schéma, ni
        remise à zéro des envois en vol (ce serait renvoyer ce que l'agent attend d'acquitter)."""
        self.path = str(path)
        if readonly:
            self.db = sqlite3.connect(f"file:{self.path}?mode=ro", uri=True, isolation_level=None)
            self.db.row_factory = sqlite3.Row
            return
        if self.path != ":memory:":
            Path(self.path).parent.mkdir(parents=True, exist_ok=True)
        self.db = sqlite3.connect(self.path, isolation_level=None)
        self.db.row_factory = sqlite3.Row
        if self.path != ":memory:":
            self.db.execute("PRAGMA journal_mode=WAL")
        # FULL : un événement acquis (ack accepted) ne se perd pas sur une coupure de courant.
        self.db.execute("PRAGMA synchronous=FULL")
        self.db.executescript(SCHEMA)
        # Au démarrage, rien n'est en vol : la bibliothèque MQTT a perdu sa mémoire.
        self.db.execute("UPDATE outbox SET inflight = 0 WHERE inflight = 1")

    def close(self) -> None:
        self.db.close()

    @contextmanager
    def tx(self) -> Iterator[None]:
        self.db.execute("BEGIN IMMEDIATE")
        try:
            yield
        except BaseException:
            self.db.execute("ROLLBACK")
            raise
        else:
            self.db.execute("COMMIT")

    # ── outbox ────────────────────────────────────────────────────────────────

    def enqueue(
        self, kind: str, msg_id: str, data: bytes, now_ms: int, run_id: str | None = None
    ) -> int:
        if kind == "presence":
            # Seule la dernière présence compte : pas d'arriéré de présences après une coupure.
            self.db.execute("DELETE FROM outbox WHERE kind = 'presence' AND inflight = 0")
        cur = self.db.execute(
            "INSERT INTO outbox (prio, kind, msg_id, run_id, data, created_ms) VALUES (?,?,?,?,?,?)",
            (PRIORITY[kind], kind, msg_id, run_id, data, now_ms),
        )
        return int(cur.lastrowid or 0)

    def next_to_send(self, limit: int) -> list[OutboxRow]:
        rows = self.db.execute(
            "SELECT seq, prio, kind, msg_id, run_id, data FROM outbox WHERE inflight = 0 "
            "ORDER BY prio, seq LIMIT ?",
            (limit,),
        ).fetchall()
        return [
            OutboxRow(r["seq"], r["prio"], r["kind"], r["msg_id"], r["run_id"], r["data"])
            for r in rows
        ]

    def mark_inflight(self, seq: int) -> None:
        self.db.execute("UPDATE outbox SET inflight = 1 WHERE seq = ?", (seq,))

    def release_inflight(self, seq: int) -> None:
        self.db.execute("UPDATE outbox SET inflight = 0 WHERE seq = ?", (seq,))

    def delivered(self, seq: int) -> None:
        self.db.execute("DELETE FROM outbox WHERE seq = ?", (seq,))

    def outbox_counts(self) -> dict[str, int]:
        rows = self.db.execute("SELECT kind, COUNT(*) AS n FROM outbox GROUP BY kind").fetchall()
        return {r["kind"]: r["n"] for r in rows}

    def outbox_all(self) -> list[OutboxRow]:
        rows = self.db.execute(
            "SELECT seq, prio, kind, msg_id, run_id, data FROM outbox ORDER BY prio, seq"
        ).fetchall()
        return [
            OutboxRow(r["seq"], r["prio"], r["kind"], r["msg_id"], r["run_id"], r["data"])
            for r in rows
        ]

    # ── idempotence par id ────────────────────────────────────────────────────

    def seen(self, msg_id: str) -> bool:
        return (
            self.db.execute("SELECT 1 FROM seen WHERE msg_id = ?", (msg_id,)).fetchone() is not None
        )

    def mark_seen(self, msg_id: str, kind: str, now_ms: int) -> None:
        self.db.execute(
            "INSERT OR IGNORE INTO seen (msg_id, kind, seen_ms) VALUES (?,?,?)",
            (msg_id, kind, now_ms),
        )

    def purge(self, before_ms: int) -> None:
        """Au-delà de la session persistante (7 j) et de ``not_after``, le broker ne rejoue plus rien."""
        self.db.execute("DELETE FROM seen WHERE seen_ms < ?", (before_ms,))
        self.db.execute(
            "DELETE FROM runs WHERE status IN ('complete','failed','killed') AND updated_ms < ?",
            (before_ms,),
        )

    # ── runs ──────────────────────────────────────────────────────────────────

    def _run(self, row: sqlite3.Row | None) -> Run | None:
        if row is None:
            return None
        return Run(
            run_id=row["run_id"],
            source=row["source"],
            mode=row["mode"],
            status=row["status"],
            spec=json.loads(row["spec"]),
            digest=row["digest"],
            job_id=row["job_id"],
            project_id=row["project_id"],
            not_after=row["not_after"],
            created_ms=row["created_ms"],
            updated_ms=row["updated_ms"],
            log_seq=row["log_seq"],
            log_lines=row["log_lines"],
            log_cursor=json.loads(row["log_cursor"]) if row["log_cursor"] else None,
            apply_error=row["apply_error"],
        )

    def get_run(self, run_id: str) -> Run | None:
        return self._run(
            self.db.execute("SELECT * FROM runs WHERE run_id = ?", (run_id,)).fetchone()
        )

    def runs(self, *, active: bool | None = None, source: str | None = None) -> list[Run]:
        query, args = "SELECT * FROM runs WHERE 1=1", []
        if active is True:
            query += " AND status NOT IN ('complete','failed','killed')"
        elif active is False:
            query += " AND status IN ('complete','failed','killed')"
        if source:
            query += " AND source = ?"
            args.append(source)
        rows = self.db.execute(query + " ORDER BY created_ms", args).fetchall()
        return [r for r in (self._run(row) for row in rows) if r is not None]

    def insert_run(
        self,
        run_id: str,
        *,
        source: str,
        mode: str,
        spec: dict[str, Any],
        digest: str,
        now_ms: int,
        job_id: str | None = None,
        project_id: str | None = None,
        not_after: int | None = None,
    ) -> None:
        self.db.execute(
            "INSERT INTO runs (run_id, source, mode, status, spec, digest, job_id, project_id, "
            "not_after, created_ms, updated_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            (
                run_id,
                source,
                mode,
                "pending",
                json.dumps(spec),
                digest,
                job_id,
                project_id,
                not_after,
                now_ms,
                now_ms,
            ),
        )

    def update_spec(self, run_id: str, spec: dict[str, Any], digest: str, now_ms: int) -> None:
        self.db.execute(
            "UPDATE runs SET spec = ?, digest = ?, status = 'pending', updated_ms = ? WHERE run_id = ?",
            (json.dumps(spec), digest, now_ms, run_id),
        )

    def set_status(self, run_id: str, status: str, now_ms: int, error: str | None = None) -> None:
        self.db.execute(
            "UPDATE runs SET status = ?, updated_ms = ?, apply_error = ? WHERE run_id = ?",
            (status, now_ms, error, run_id),
        )

    def set_log_cursor(
        self, run_id: str, seq: int, lines: int, cursor: dict[str, Any] | None
    ) -> None:
        self.db.execute(
            "UPDATE runs SET log_seq = ?, log_lines = ?, log_cursor = ? WHERE run_id = ?",
            (seq, lines, json.dumps(cursor) if cursor is not None else None, run_id),
        )

    def run_counts(self) -> dict[str, int]:
        rows = self.db.execute("SELECT status, COUNT(*) AS n FROM runs GROUP BY status").fetchall()
        return {r["status"]: r["n"] for r in rows}

    # ── kv ────────────────────────────────────────────────────────────────────

    def get(self, key: str, default: str | None = None) -> str | None:
        row = self.db.execute("SELECT v FROM kv WHERE k = ?", (key,)).fetchone()
        return row["v"] if row else default

    def put(self, key: str, value: str) -> None:
        self.db.execute(
            "INSERT INTO kv (k, v) VALUES (?, ?) ON CONFLICT(k) DO UPDATE SET v = excluded.v",
            (key, value),
        )

    @property
    def generation_applied(self) -> int:
        return int(self.get("generation_applied", "0") or 0)

    @generation_applied.setter
    def generation_applied(self, value: int) -> None:
        self.put("generation_applied", str(value))
