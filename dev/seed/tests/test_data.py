# SPDX-License-Identifier: Apache-2.0
"""The seven traps of the dataset, one test each — on synthetic tables, without network.

Each test builds the trap as observed on ODRÉ (docs/strategy/demo-scenario-v0.md §1),
checks that the function neutralizes it, AND that the `Piege` assertion fires when it does not:
a check that cannot fail proves nothing.
"""

from __future__ import annotations

import datetime as dt

import pyarrow as pa
import pyarrow.compute as pc
import pytest

from graal_seed import data as d


def _table_eco2mix(lines: list[dict]) -> pa.Table:
    """Table in the ODRÉ export format: date/heure as text, date_heure UTC, eolien as text."""
    cols = {
        "code_insee_region": pa.array([r["code"] for r in lines], pa.string()),
        "libelle_region": pa.array([d.REGIONS.get(r["code"], "Other") for r in lines], pa.string()),
        "nature": pa.array([r.get("nature", d.NATURE_DEFINITIVE) for r in lines], pa.string()),
        "date": pa.array([r["date"] for r in lines], pa.string()),
        "heure": pa.array([r["heure"] for r in lines], pa.string()),
        "date_heure": pa.array([r["utc"] for r in lines], pa.timestamp("ms", tz="UTC")),
        "consommation": pa.array([r.get("conso", 100) for r in lines], pa.int64()),
        "eolien": pa.array([r.get("eolien", "10") for r in lines], pa.string()),
    }
    for measurement in d.MEASURE_COLUMNS:
        cols.setdefault(measurement, pa.array([1] * len(lines), pa.int64()))
    return pa.table(cols)


def _row(code: str, date: str, hour: str, utc: dt.datetime, **extra) -> dict:
    return {"code": code, "date": date, "heure": hour, "utc": utc, **extra}


UTC = dt.UTC


# ── trap 1: `;` CSV + BOM ───────────────────────────────────────────────────────────────────────
def test_pitfall_1_csv_bom_and_semicolon():
    csv = "﻿code_insee_region;libelle_region;eolien\n53;Bretagne;ND\n11;Île-de-France;42\n".encode()
    table = d.read_raw_csv(csv)
    assert table.column_names == ["code_insee_region", "libelle_region", "eolien"]
    assert table["eolien"].to_pylist() == ["ND", "42"]  # ND stays text: trap 2 handles it
    assert pa.types.is_string(table.schema.field("eolien").type)


def test_pitfall_1_without_correct_separator_the_pitfall_triggers():
    csv = b"code_insee_region,libelle_region\n53,Bretagne\n"  # comma: a single column with `;`
    with pytest.raises(d.Pitfall) as info:
        d.read_raw_csv(csv)
    assert info.value.number == 1


# ── trap 2: eolien as text with ND ──────────────────────────────────────────────────────────────
def test_pitfall_2_wind_nd_becomes_null_and_rest_is_kept():
    table = _table_eco2mix(
        [
            _row("53", "2019-01-01", "00:00", dt.datetime(2018, 12, 31, 23, 0, tzinfo=UTC), eolien="ND"),
            _row("53", "2019-01-01", "00:30", dt.datetime(2018, 12, 31, 23, 30, tzinfo=UTC), eolien="149"),
            _row("53", "2019-01-01", "01:00", dt.datetime(2019, 1, 1, 0, 0, tzinfo=UTC), eolien=None),
        ]
    )
    castee, nd = d.cast_wind(table)
    assert nd == 1
    assert pa.types.is_int64(castee.schema.field("eolien").type)
    assert castee["eolien"].to_pylist() == [None, 149, None]


def test_pitfall_2_already_numeric_left_as_is():
    table = pa.table({"eolien": pa.array([1, 2], pa.int64())})
    castee, nd = d.cast_wind(table)
    assert nd == 0 and castee["eolien"].to_pylist() == [1, 2]


def test_pitfall_2_dash_as_nd_and_whole_year_as_text():
    # ODRÉ 2025 file (2026-11-08): `eolien` as text, `-` for absence; 2024 as integers.
    text_value = pa.table({"eolien": pa.array(["12", "-", "ND"], pa.string()), "conso": pa.array([1, 2, 3], pa.int64())})
    integers = pa.table({"eolien": pa.array([7, None], pa.int64()), "conso": pa.array([4, 5], pa.int64())})
    concat = d.concatener([integers, text_value])
    assert pa.types.is_string(concat.schema.field("eolien").type)
    assert pa.types.is_int64(concat.schema.field("conso").type)  # a column without conflict keeps its type
    castee, nd = d.cast_wind(concat)
    assert nd == 2
    assert castee["eolien"].to_pylist() == [7, None, 12, None, None]


def test_pitfall_2_an_unknown_value_triggers_the_pitfall():
    table = pa.table({"eolien": pa.array(["12", "n/a"], pa.string())})
    with pytest.raises((d.Pitfall, pa.ArrowInvalid)):
        d.cast_wind(table)


# ── trap 3: date_heure UTC vs local date ────────────────────────────────────────────────────────
def test_pitfall_3_day_comes_from_local_date_not_utc_date_heure():
    # 2019-01-01 00:00 local (CET) = 2018-12-31T23:00Z: aggregating on UTC would put this row on 31/12.
    lines = [
        _row("53", "2019-01-01", "00:00", dt.datetime(2018, 12, 31, 23, 0, tzinfo=UTC), conso=100),
        _row("53", "2019-01-01", "00:30", dt.datetime(2018, 12, 31, 23, 30, tzinfo=UTC), conso=300),
        _row("53", "2019-01-02", "00:00", dt.datetime(2019, 1, 1, 23, 0, tzinfo=UTC), conso=500),
    ]
    table, _ = d.cast_wind(_table_eco2mix(lines))
    assert d.rows_changing_day_if_utc(table) == 3  # the trap is real on these three rows
    day = d.aggregate_by_day(table)
    assert day["date"].to_pylist() == [dt.date(2019, 1, 1), dt.date(2019, 1, 2)]
    assert day["consommation"].to_pylist() == [200.0, 500.0]
    assert day["nb_mesures"].to_pylist() == [2, 1]


# ── trap 4: nature definitive / consolidated ────────────────────────────────────────────────────
def test_pitfall_4_definitive_wins_over_consolidated_and_duplicates_vanish():
    t0 = dt.datetime(2025, 6, 1, 10, 0, tzinfo=UTC)
    lines = [
        _row("53", "2025-06-01", "12:00", t0, nature=d.CONSOLIDATED_KIND, conso=999),
        _row("53", "2025-06-01", "12:00", t0, nature=d.NATURE_DEFINITIVE, conso=100),
        _row("11", "2025-06-01", "12:00", t0, nature=d.CONSOLIDATED_KIND, conso=50),
    ]
    table, duplicates = d.dedoublonner_nature(_table_eco2mix(lines))
    assert duplicates == 1
    assert table.num_rows == 2
    bretagne = table.filter(pc.equal(table["code_insee_region"], "53"))
    assert bretagne["nature"].to_pylist() == [d.NATURE_DEFINITIVE]
    assert bretagne["consommation"].to_pylist() == [100]


# ── trap 5: column_30 ───────────────────────────────────────────────────────────────────────────
def test_pitfall_5_column_30_is_removed():
    table = pa.table({"code_insee_region": ["53"], "column_30": pa.array([None], pa.string())})
    cleaned, retirees = d.drop_residual_columns(table)
    assert retirees == ["column_30"]
    assert cleaned.column_names == ["code_insee_region"]


def test_pitfall_5_produced_schema_equals_declared_schema():
    lines = [_row(code, "2019-01-01", "00:00", dt.datetime(2018, 12, 31, 23, 0, tzinfo=UTC)) for code in d.REGIONS]
    table = _table_eco2mix(lines)
    day, _ = d.preparer_eco2mix(table)
    assert [(f.name, str(f.type)) for f in day.schema] == [
        (n, t) for n, t, *_ in d.SCHEMA_ECO2MIX_DAY if n in day.column_names
    ]
    with pytest.raises(d.Pitfall) as info:
        d.check_schema(day.drop_columns(["nb_mesures"]), d.SCHEMA_ECO2MIX_DAY)
    assert info.value.number == 5


# ── trap 6: measured coverage, not the portal record ───────────────────────────
def test_pitfall_6_coverage_measured():
    table = pa.table({"date": pa.array(["2019-03-04", "2013-01-01", "2026-06-30"], pa.string())})
    assert d.coverage(table) == ("2013-01-01", "2026-06-30")
    with pytest.raises(d.Pitfall) as info:
        d.coverage(table.slice(0, 0))
    assert info.value.number == 6


# ── trap 7: 4 regions, daily average ────────────────────────────────────────────────────────────
def test_pitfall_7_four_regions_and_no_more():
    lines = [
        _row(code, "2019-01-01", "12:00", dt.datetime(2019, 1, 1, 11, 0, tzinfo=UTC))
        for code in [*d.REGIONS, "84", "93"]
    ]
    filtered = d.filter_regions(_table_eco2mix(lines))
    assert set(filtered["code_insee_region"].to_pylist()) == set(d.REGIONS)
    with pytest.raises(d.Pitfall) as info:  # one region is missing: the seed refuses rather than serving 3 regions
        d.filter_regions(_table_eco2mix(lines[:2]))
    assert info.value.number == 7


def test_pitfall_7_aggregation_refuses_an_unaggregated_sub_daily_step():
    # 60 measurements on the same day: impossible for a 30-min step (48, +2 on the clock change).
    base = dt.datetime(2019, 1, 1, 0, 0, tzinfo=UTC)
    lines = [
        _row("53", "2019-01-01", f"{i // 2:02d}:{30 * (i % 2):02d}", base + dt.timedelta(minutes=30 * i))
        for i in range(48)
    ]
    table, _ = d.cast_wind(_table_eco2mix(lines))
    day = d.aggregate_by_day(table)
    assert day.num_rows == 1 and day["nb_mesures"].to_pylist() == [48]
    too_many = _table_eco2mix(
        lines + [_row("53", "2019-01-01", "99:99", base + dt.timedelta(minutes=30 * i)) for i in range(48, 60)]
    )
    too_many, _ = d.cast_wind(too_many)
    with pytest.raises(d.Pitfall) as info:
        d.aggregate_by_day(too_many)
    assert info.value.number == 7


def test_prepared_temperature_and_aligned_join_key():
    # In the ODRÉ export, code_insee_region is int64 on the temperature side and string on the éCO2mix side.
    table = pa.table(
        {
            "id": ["a", "b", "c", "d", "e"],
            "date": ["2019-01-01"] * 5,
            "code_insee_region": pa.array([int(c) for c in [*d.REGIONS, "94"]], pa.int64()),
            "region": [*d.REGIONS.values(), "Corse"],
            "tmin": [1.0, 2.0, 3.0, 4.0, 5.0],
            "tmax": [5.0, 6.0, 7.0, 8.0, 9.0],
            "tmoy": [3.0, 4.0, 5.0, 6.0, 7.0],
        }
    )
    prep, report = d.prepare_temperature(table)
    assert prep.num_rows == 4 and report.coverage == ("2019-01-01", "2019-01-01")
    assert str(prep.schema.field("date").type) == "date32[day]"
    assert prep["code_insee_region"].to_pylist() == sorted(d.REGIONS)  # string, on two digits


def test_pitfall_3_partition_by_local_year():
    # 2019-12-31T23:00Z is 2020-01-01 00:00 local: it must end up in year=2020, not 2019.
    lines = [
        _row(code, date, hour, utc)
        for code in d.REGIONS
        for date, hour, utc in [
            ("2019-12-31", "23:30", dt.datetime(2019, 12, 31, 22, 30, tzinfo=UTC)),
            ("2020-01-01", "00:00", dt.datetime(2019, 12, 31, 23, 0, tzinfo=UTC)),
        ]
    ]
    day, _ = d.preparer_eco2mix(_table_eco2mix(lines))
    parts = d.partition_by_year(day)
    assert sorted(parts) == [2019, 2020]
    assert parts[2020]["date"].to_pylist() == [dt.date(2020, 1, 1)] * len(d.REGIONS)


def test_parquet_deterministe():
    table = pa.table({"a": [1, 2, 3]})
    assert d.as_parquet(table) == d.as_parquet(table)
