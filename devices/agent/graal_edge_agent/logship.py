# SPDX-License-Identifier: Apache-2.0
"""Run logs: reading the pod log, splitting into ``log`` batches, ``GRAAL_RUN_RESULTS`` results.

Protocol §4.2: ``{run_id, seq, lines: [{t, s, l}]}`` or ``{run_id, seq, enc: "gzip+base64", data}``,
``seq`` increasing per run. Beyond 4 KiB of serialized lines, the batch is compressed: ``data`` =
base64(gzip(JSON of the ``lines`` array)). Cap per run (default 10,000 lines, §6): the last
allowed line becomes a truncation notice.
"""

from __future__ import annotations

import base64
import calendar
import gzip
import json
import re
import time
from dataclasses import dataclass
from typing import Any

COMPRESS_ABOVE = 4096
MAX_LINES_PER_BATCH = 500
MAX_BATCH_BYTES = 64 * 1024
MAX_LINE_CHARS = 16 * 1024
STREAM = (
    "stdout"  # a container's log mixes stdout and stderr: Kubernetes does not distinguish them
)
TRUNCATED = "[graal-edge-agent] log truncated: cap of {n} lines reached for this run"

RESULTS_MARKER = "GRAAL_RUN_RESULTS "
RESULTS_MAX_BYTES = 65536
RESULTS_TAIL_LINES = 400

_TS = re.compile(r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:\d{2})$")


def parse_ts(text: str) -> tuple[int, int] | None:
    """RFC 3339 kubelet timestamp → (seconds, nanoseconds). kubelet strips trailing zeros:
    comparing the strings would be wrong (".1234Z" > ".12345Z")."""
    m = _TS.match(text)
    if not m:
        return None
    seconds = calendar.timegm(time.strptime(m.group(1), "%Y-%m-%dT%H:%M:%S"))
    if m.group(3) != "Z":
        sign = 1 if m.group(3)[0] == "+" else -1
        hours, minutes = int(m.group(3)[1:3]), int(m.group(3)[4:6])
        seconds -= sign * (hours * 3600 + minutes * 60)
    nanos = int((m.group(2) or "0").ljust(9, "0"))
    return seconds, nanos


def split_line(raw: str) -> tuple[tuple[int, int] | None, str]:
    """``"<ts> <line>"`` (``timestamps=true``) → (key, line)."""
    head, sep, rest = raw.partition(" ")
    key = parse_ts(head) if sep else None
    return (key, rest) if key else (None, raw)


@dataclass
class Cursor:
    sec: int = 0
    nanos: int = 0
    dups: int = 0  # lines already sent that carry exactly the timestamp (sec, nanos)

    @classmethod
    def load(cls, data: dict[str, Any] | None) -> Cursor:
        if not data:
            return cls()
        return cls(int(data.get("sec", 0)), int(data.get("nanos", 0)), int(data.get("dups", 0)))

    def dump(self) -> dict[str, int]:
        return {"sec": self.sec, "nanos": self.nanos, "dups": self.dups}

    @property
    def empty(self) -> bool:
        return self.sec == 0 and self.nanos == 0


def new_lines(journal: str, cursor: Cursor) -> tuple[list[dict[str, Any]], Cursor]:
    """The lines after the cursor, in the protocol format, and the new cursor."""
    out: list[dict[str, Any]] = []
    key_now = (cursor.sec, cursor.nanos)
    dups_seen = 0
    sec, nanos, dups = cursor.sec, cursor.nanos, cursor.dups
    for raw in journal.splitlines():
        key, line = split_line(raw)
        if key is None:
            continue  # a line without a timestamp is not a kubelet line
        if key < key_now:
            continue
        if key == key_now and not cursor.empty:
            dups_seen += 1
            if dups_seen <= cursor.dups:
                continue
        if len(line) > MAX_LINE_CHARS:
            line = line[:MAX_LINE_CHARS] + "…"
        out.append({"t": key[0] * 1000 + key[1] // 1_000_000, "s": STREAM, "l": line})
        if (key[0], key[1]) == (sec, nanos):
            dups += 1
        else:
            sec, nanos, dups = key[0], key[1], 1
    return out, Cursor(sec, nanos, dups)


def cap(lines: list[dict[str, Any]], already: int, limit: int) -> tuple[list[dict[str, Any]], bool]:
    """Applies the per-run cap; ``True`` if the cap has just been reached."""
    room = limit - already
    if room <= 0:
        return [], False
    if len(lines) < room:
        return lines, False
    kept = lines[: room - 1]
    t = lines[room - 1]["t"]
    kept.append({"t": t, "s": "agent", "l": TRUNCATED.format(n=limit)})
    return kept, True


def batches(lines: list[dict[str, Any]]) -> list[list[dict[str, Any]]]:
    out: list[list[dict[str, Any]]] = []
    current: list[dict[str, Any]] = []
    size = 0
    for line in lines:
        n = len(line["l"].encode("utf-8")) + 40
        if current and (len(current) >= MAX_LINES_PER_BATCH or size + n > MAX_BATCH_BYTES):
            out.append(current)
            current, size = [], 0
        current.append(line)
        size += n
    if current:
        out.append(current)
    return out


def log_body(run_id: str, seq: int, lines: list[dict[str, Any]]) -> dict[str, Any]:
    raw = json.dumps(lines, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    if len(raw) <= COMPRESS_ABOVE:
        return {"run_id": run_id, "seq": seq, "lines": lines}
    data = base64.b64encode(gzip.compress(raw, mtime=0)).decode("ascii")
    return {"run_id": run_id, "seq": seq, "enc": "gzip+base64", "data": data}


def decode_log_body(body: dict[str, Any]) -> list[dict[str, Any]]:
    """The inverse of ``log_body`` (what the platform does); used by the tests."""
    if body.get("enc") == "gzip+base64":
        return json.loads(gzip.decompress(base64.b64decode(body["data"])))
    return body["lines"]


def parse_results(journal: str) -> dict[str, Any] | None:
    """Same rule as ``RunResults.parse`` on the platform side: the LAST marked line wins;
    too large, not an object or invalid JSON → no result."""
    for raw in reversed(journal.splitlines()):
        _key, line = split_line(raw.rstrip("\r"))
        at = line.find(RESULTS_MARKER)
        if at < 0:
            continue
        payload = line[at + len(RESULTS_MARKER) :].strip()
        if len(payload) > RESULTS_MAX_BYTES or not payload.startswith("{"):
            return None
        try:
            value = json.loads(payload)
        except ValueError:
            return None
        return value if isinstance(value, dict) else None
    return None
