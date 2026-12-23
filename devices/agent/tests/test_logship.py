# SPDX-License-Identifier: Apache-2.0
"""Logs: kubelet timestamps, cursor without duplicates, cap, batches, gzip+base64, GRAAL_RUN_RESULTS."""

from __future__ import annotations

import json

from graal_edge_agent import logship
from graal_edge_agent.logship import Cursor


def test_kubelet_timestamp_without_trailing_zeros():
    # kubelet writes .1234Z and .12345Z: string comparison would reverse the order
    a = logship.parse_ts("2026-10-19T10:00:00.1234Z")
    b = logship.parse_ts("2026-10-19T10:00:00.12345Z")
    assert a < b
    assert logship.parse_ts("2026-10-19T12:00:00+02:00") == logship.parse_ts("2026-10-19T10:00:00Z")
    assert logship.parse_ts("not a date") is None


def journal(*lines):
    return "\n".join(f"2026-10-19T10:00:{s:02d}.{n}Z {text}" for s, n, text in lines)


def test_cursor_without_duplicate_or_loss():
    j1 = journal((1, 1, "a"), (2, 5, "b"), (2, 5, "c"))
    lines, cur = logship.new_lines(j1, Cursor())
    assert [x["l"] for x in lines] == ["a", "b", "c"]
    assert cur.dups == 2
    # overlapping reread (since_seconds): only the new lines come out
    j2 = journal((2, 5, "b"), (2, 5, "c"), (2, 5, "d"), (3, 0, "e"))
    lines, cur = logship.new_lines(j2, cur)
    assert [x["l"] for x in lines] == ["d", "e"]
    lines, _ = logship.new_lines(j2, cur)
    assert lines == []


def test_line_format():
    (line,), _ = logship.new_lines("2026-10-19T10:00:00.5Z bonjour", Cursor())
    assert line == {"t": 1792404000500, "s": "stdout", "l": "bonjour"}


def test_cap_with_truncation_notice():
    lines = [{"t": i, "s": "stdout", "l": str(i)} for i in range(50)]
    kept, capped = logship.cap(lines, already=9_980, limit=10_000)
    assert len(kept) == 20 and capped
    assert kept[-1]["s"] == "agent" and "10000" in kept[-1]["l"]
    assert logship.cap(lines, already=10_000, limit=10_000) == ([], False)
    kept, capped = logship.cap(lines[:5], already=0, limit=10_000)
    assert kept == lines[:5] and not capped


def test_bounded_batches():
    short = [{"t": i, "s": "stdout", "l": "x"} for i in range(1200)]
    assert [len(b) for b in logship.batches(short)] == [500, 500, 200]
    long = [{"t": i, "s": "stdout", "l": "x" * 1000} for i in range(200)]
    out = logship.batches(long)
    assert all(sum(len(x["l"]) for x in b) <= logship.MAX_BATCH_BYTES for b in out)
    assert len(out) == 4 and [x for b in out for x in b] == long  # nothing lost, order kept


def test_small_batch_plain_large_batch_compressed():
    small = [{"t": 1, "s": "stdout", "l": "ok"}]
    body = logship.log_body("r", 1, small)
    assert body == {"run_id": "r", "seq": 1, "lines": small}
    big = [{"t": i, "s": "stdout", "l": f"line {i} " + "y" * 80} for i in range(100)]
    body = logship.log_body("r", 2, big)
    assert body["enc"] == "gzip+base64" and "lines" not in body
    assert len(json.dumps(body)) < len(json.dumps(big))
    assert logship.decode_log_body(body) == big


def test_results_last_marked_line():
    j = "\n".join(
        [
            '2026-10-19T10:00:00Z GRAAL_RUN_RESULTS {"type":"faux"}',
            "2026-10-19T10:00:01Z other chose",
            '2026-10-19T10:00:02Z GRAAL_RUN_RESULTS {"type":"dask","result":42}\r',
        ]
    )
    assert logship.parse_results(j) == {"type": "dask", "result": 42}


def test_invalid_results():
    assert logship.parse_results("") is None
    assert logship.parse_results("rien") is None
    assert logship.parse_results("GRAAL_RUN_RESULTS {not json") is None
    assert logship.parse_results("GRAAL_RUN_RESULTS [1,2,3]") is None
    big = 'GRAAL_RUN_RESULTS {"x":"' + "a" * logship.RESULTS_MAX_BYTES + '"}'
    assert logship.parse_results(big) is None
    # the LAST marked one wins, even invalid (like RunResults.parse)
    assert logship.parse_results('GRAAL_RUN_RESULTS {"a":1}\nGRAAL_RUN_RESULTS nope') is None
