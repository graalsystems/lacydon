# SPDX-License-Identifier: Apache-2.0
"""Logs : horodatages kubelet, curseur sans doublon, plafond, lots, gzip+base64, GRAAL_RUN_RESULTS."""

from __future__ import annotations

import json

from graal_edge_agent import logship
from graal_edge_agent.logship import Cursor


def test_horodatage_kubelet_sans_zeros_de_fin():
    # kubelet écrit .1234Z et .12345Z : la comparaison de chaînes inverserait l'ordre
    a = logship.parse_ts("2026-10-19T10:00:00.1234Z")
    b = logship.parse_ts("2026-10-19T10:00:00.12345Z")
    assert a < b
    assert logship.parse_ts("2026-10-19T12:00:00+02:00") == logship.parse_ts("2026-10-19T10:00:00Z")
    assert logship.parse_ts("pas une date") is None


def journal(*lines):
    return "\n".join(f"2026-10-19T10:00:{s:02d}.{n}Z {text}" for s, n, text in lines)


def test_curseur_sans_doublon_ni_perte():
    j1 = journal((1, 1, "a"), (2, 5, "b"), (2, 5, "c"))
    lines, cur = logship.new_lines(j1, Cursor())
    assert [x["l"] for x in lines] == ["a", "b", "c"]
    assert cur.dups == 2
    # relecture recouvrante (since_seconds) : seules les lignes nouvelles sortent
    j2 = journal((2, 5, "b"), (2, 5, "c"), (2, 5, "d"), (3, 0, "e"))
    lines, cur = logship.new_lines(j2, cur)
    assert [x["l"] for x in lines] == ["d", "e"]
    lines, _ = logship.new_lines(j2, cur)
    assert lines == []


def test_format_des_lignes():
    (line,), _ = logship.new_lines("2026-10-19T10:00:00.5Z bonjour", Cursor())
    assert line == {"t": 1792404000500, "s": "stdout", "l": "bonjour"}


def test_plafond_avec_avis_de_troncature():
    lines = [{"t": i, "s": "stdout", "l": str(i)} for i in range(50)]
    kept, capped = logship.cap(lines, already=9_980, limit=10_000)
    assert len(kept) == 20 and capped
    assert kept[-1]["s"] == "agent" and "10000" in kept[-1]["l"]
    assert logship.cap(lines, already=10_000, limit=10_000) == ([], False)
    kept, capped = logship.cap(lines[:5], already=0, limit=10_000)
    assert kept == lines[:5] and not capped


def test_lots_bornes():
    short = [{"t": i, "s": "stdout", "l": "x"} for i in range(1200)]
    assert [len(b) for b in logship.batches(short)] == [500, 500, 200]
    long = [{"t": i, "s": "stdout", "l": "x" * 1000} for i in range(200)]
    out = logship.batches(long)
    assert all(sum(len(x["l"]) for x in b) <= logship.MAX_BATCH_BYTES for b in out)
    assert len(out) == 4 and [x for b in out for x in b] == long  # rien de perdu, ordre gardé


def test_petit_lot_en_clair_gros_lot_compresse():
    small = [{"t": 1, "s": "stdout", "l": "ok"}]
    body = logship.log_body("r", 1, small)
    assert body == {"run_id": "r", "seq": 1, "lines": small}
    big = [{"t": i, "s": "stdout", "l": f"ligne {i} " + "y" * 80} for i in range(100)]
    body = logship.log_body("r", 2, big)
    assert body["enc"] == "gzip+base64" and "lines" not in body
    assert len(json.dumps(body)) < len(json.dumps(big))
    assert logship.decode_log_body(body) == big


def test_resultats_derniere_ligne_marquee():
    j = "\n".join(
        [
            '2026-10-19T10:00:00Z GRAAL_RUN_RESULTS {"type":"faux"}',
            "2026-10-19T10:00:01Z autre chose",
            '2026-10-19T10:00:02Z GRAAL_RUN_RESULTS {"type":"dask","result":42}\r',
        ]
    )
    assert logship.parse_results(j) == {"type": "dask", "result": 42}


def test_resultats_invalides():
    assert logship.parse_results("") is None
    assert logship.parse_results("rien") is None
    assert logship.parse_results("GRAAL_RUN_RESULTS {pas du json") is None
    assert logship.parse_results("GRAAL_RUN_RESULTS [1,2,3]") is None
    big = 'GRAAL_RUN_RESULTS {"x":"' + "a" * logship.RESULTS_MAX_BYTES + '"}'
    assert logship.parse_results(big) is None
    # la DERNIÈRE marquée l'emporte, même invalide (comme RunResults.parse)
    assert logship.parse_results('GRAAL_RUN_RESULTS {"a":1}\nGRAAL_RUN_RESULTS nope') is None
