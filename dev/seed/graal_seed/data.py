# SPDX-License-Identifier: Apache-2.0
"""The demo data: from ODRÉ (Parquet files of `dev/demo-data/fetch.py`) to `s3://energie-demo/raw/`.

The seven traps of the scenario (`docs/strategy/demo-scenario-v0.md` §1) are handled HERE, off stage,
each by a function and **an assertion** (`Piege`) — the seed stops if a trap is not
actually neutralized, it does not assume.

| # | Trap | Function |
|---|---|---|
| 1 | `;`-separated CSV with UTF-8 BOM | `read_raw_csv` |
| 2 | `eolien` as text, value `ND` (or `-`, and a WHOLE year as text when the others are integers) | `concatener`, `cast_wind` |
| 3 | `date_heure` in UTC, `date`+`heure` in local time | `aggregate_by_day` (key = `date`, never `date_heure`) |
| 4 | `nature` definitive / consolidated | `dedoublonner_nature` |
| 5 | residual column `column_30` | `drop_residual_columns` |
| 6 | wrong description on the portal ("since 2021") | `coverage` (measured, cited in the catalog) |
| 7 | 2.8 M rows at a 30-min step | `aggregate_by_day` + `filter_regions` (4 regions, daily average) |
"""

from __future__ import annotations

import io
import re
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.csv as pacsv
import pyarrow.parquet as pq

# The four regions of the scenario, by INSEE code (labels as RTE writes them).
REGIONS: dict[str, str] = {"11": "Île-de-France", "44": "Grand Est", "53": "Bretagne", "76": "Occitanie"}

# Power columns (MW) averaged per day. The tco_*/tch_* rates are left aside:
# an average of rates has no meaning without weighting, and the demo does not need it.
MEASURE_COLUMNS = (
    "consommation",
    "thermique",
    "nucleaire",
    "eolien",
    "solaire",
    "hydraulique",
    "pompage",
    "bioenergies",
    "ech_physiques",
)

NATURE_DEFINITIVE = "Données définitives"
CONSOLIDATED_KIND = "Données consolidées"
_RESIDUAL_COLUMN = re.compile(r"^column_\d+$")

# EXPECTED schemas of the uploaded tables (it is also what the catalog declares): the seed verifies
# that what it produces matches them, field by field, rather than declaring what it believes it produces.
SCHEMA_ECO2MIX_DAY: list[tuple[str, str, bool, str]] = [
    ("code_insee_region", "string", False, "INSEE code of the region (join key)"),
    ("libelle_region", "string", False, "Name of the region"),
    ("date", "date32[day]", False, "Day in local time (join key; never derived from the UTC date_heure)"),
    ("nature", "string", False, "Final or consolidated data (RTE)"),
    ("consommation", "double", True, "Average consumption of the day, MW"),
    ("thermique", "double", True, "Average thermal generation of the day, MW"),
    ("nucleaire", "double", True, "Average nuclear generation of the day, MW"),
    ("eolien", "double", True, "Average wind generation of the day, MW (ND → null)"),
    ("solaire", "double", True, "Average solar generation of the day, MW"),
    ("hydraulique", "double", True, "Average hydro generation of the day, MW"),
    ("pompage", "double", True, "Average pumping of the day, MW (negative)"),
    ("bioenergies", "double", True, "Average bioenergy generation of the day, MW"),
    ("ech_physiques", "double", True, "Average physical exchanges of the day, MW"),
    ("nb_mesures", "int64", False, "Number of 30 min steps aggregated (48 for a complete day)"),
]
SCHEMA_TEMPERATURE: list[tuple[str, str, bool, str]] = [
    ("id", "string", True, "Identifier Weathernews"),
    ("date", "date32[day]", False, "Day (join key)"),
    ("code_insee_region", "string", False, "INSEE code of the region (join key)"),
    ("region", "string", False, "Name of the region"),
    ("tmin", "double", True, "Minimum temperature of the day, °C"),
    ("tmax", "double", True, "Maximum temperature of the day, °C"),
    ("tmoy", "double", True, "Average temperature of the day, °C"),
]


class Pitfall(AssertionError):
    """A trap of the scenario is NOT neutralized: the number says which one, the message says the measurement."""

    def __init__(self, number: int, message: str) -> None:
        super().__init__(f"trap {number}: {message}")
        self.number = number


@dataclass
class Report:
    """What the preparation measured, for the log and the catalog (trap 6)."""

    input_rows: int = 0
    output_rows: int = 0
    dropped_columns: list[str] = field(default_factory=list)
    wind_nd: int = 0
    duplicates_by_kind: int = 0
    rows_changing_day_if_utc: int = 0
    coverage: tuple[str, str] = ("", "")
    natures: dict[str, int] = field(default_factory=dict)


# ── trap 1 ──────────────────────────────────────────────────────────────────────────────────────
def read_raw_csv(source: Path | bytes) -> pa.Table:
    """Reads the ODRÉ CSV export: `;` separator, leading UTF-8 BOM.

    The BOM is removed BEFORE the parser: otherwise the first column is named `\\ufeffcode_insee_region`
    and can no longer be addressed. `ND` stays text at this stage (it is `cast_wind` that handles it,
    and must see it go by)."""
    byte_count = source if isinstance(source, bytes) else Path(source).read_bytes()
    if byte_count.startswith(b"\xef\xbb\xbf"):
        byte_count = byte_count[3:]
    table = pacsv.read_csv(
        io.BytesIO(byte_count),
        parse_options=pacsv.ParseOptions(delimiter=";"),
        convert_options=pacsv.ConvertOptions(null_values=[""], strings_can_be_null=True),
    )
    first_row = table.column_names[0]
    if first_row != "code_insee_region" or any(item_name.startswith("﻿") for item_name in table.column_names):
        raise Pitfall(1, f"first column '{first_row}': BOM or separator not handled")
    return table


# ── trap 5 ──────────────────────────────────────────────────────────────────────────────────────
def drop_residual_columns(table: pa.Table) -> tuple[pa.Table, list[str]]:
    """Removes any `column_N` column (export artifact: orphan trailing separator)."""
    residual_columns = [item_name for item_name in table.column_names if _RESIDUAL_COLUMN.match(item_name)]
    if residual_columns:
        table = table.drop_columns(residual_columns)
    remaining_ones = [item_name for item_name in table.column_names if _RESIDUAL_COLUMN.match(item_name)]
    if remaining_ones:
        raise Pitfall(5, f"residual columns still present: {remaining_ones}")
    return table, residual_columns


# ── trap 2 ──────────────────────────────────────────────────────────────────────────────────────
# ODRÉ's missing-value markers: `ND`; `-` in the 2025 file (measured on 2026-11-08: 12 rows out of 210,240,
# the whole year typed as text whereas 2019-2024 are integers).
WIND_MISSING = ("ND", "-")


def cast_wind(table: pa.Table) -> tuple[pa.Table, int]:
    """`eolien` is typed as text by the API and contains `ND` (or `-`): explicit cast, marker → null.

    Returns the number of markers encountered; the assertion checks that each marker became a null
    and nothing else (no numeric value lost)."""
    if "eolien" not in table.column_names:
        raise Pitfall(2, "eolien column missing")
    column = table["eolien"]
    if not pa.types.is_string(column.type):
        return table, 0
    nulls_before = column.null_count
    is_nd = pc.is_in(column, value_set=pa.array(WIND_MISSING, pa.string()))
    nd = int(pc.sum(pc.fill_null(is_nd, False)).as_py() or 0)
    cleaned = pc.if_else(pc.fill_null(is_nd, False), pa.scalar(None, pa.string()), column)
    castee = pc.cast(cleaned, pa.int64())
    if castee.null_count != nulls_before + nd:
        raise Pitfall(2, f"{castee.null_count} nulls after cast, expected {nulls_before + nd} ({nd} ND)")
    return table.set_column(table.column_names.index("eolien"), "eolien", castee), nd


# ── trap 7 (a) ──────────────────────────────────────────────────────────────────────────────────
def filter_regions(table: pa.Table, column: str = "code_insee_region") -> pa.Table:
    """Keeps the four regions of the scenario; requires all four to be present."""
    codes = pa.array(list(REGIONS), pa.string())
    filtered = table.filter(pc.is_in(pc.cast(table[column], pa.string()), value_set=codes))
    present = set(pc.unique(pc.cast(filtered[column], pa.string())).to_pylist())
    if present != set(REGIONS):
        raise Pitfall(7, f"regions present {sorted(present)} ≠ expected {sorted(REGIONS)}")
    return filtered


# ── trap 4 ──────────────────────────────────────────────────────────────────────────────────────
def dedoublonner_nature(table: pa.Table) -> tuple[pa.Table, int]:
    """A single row per (region, date_heure): "definitive" wins over "consolidated".

    The ODRÉ dataset mixes both natures; if the same time step exists in both, the day's average
    would count it twice. We sort by nature rank then keep the first occurrence."""
    if table.num_rows == 0:
        return table, 0
    rank = pc.if_else(
        pc.equal(table["nature"], NATURE_DEFINITIVE),
        pa.scalar(0, pa.int8()),
        pc.if_else(pc.equal(table["nature"], CONSOLIDATED_KIND), pa.scalar(1, pa.int8()), pa.scalar(2, pa.int8())),
    )
    table = table.append_column("_rank", pc.fill_null(rank, 2))
    table = table.sort_by([("code_insee_region", "ascending"), ("date_heure", "ascending"), ("_rank", "ascending")])
    codes = table["code_insee_region"].to_numpy()
    instants = table["date_heure"].to_numpy()
    keep = np.ones(table.num_rows, dtype=bool)
    keep[1:] = (codes[1:] != codes[:-1]) | (instants[1:] != instants[:-1])
    duplicates = int((~keep).sum())
    table = table.filter(pa.array(keep)).drop_columns(["_rank"])
    keys = table.group_by(["code_insee_region", "date_heure"]).aggregate([("nature", "count")])
    if keys.num_rows != table.num_rows:
        raise Pitfall(4, f"{table.num_rows - keys.num_rows} (region, date_heure) still duplicated")
    return table, duplicates


# ── trap 3 (measurement) ────────────────────────────────────────────────────────────────────────
def rows_changing_day_if_utc(table: pa.Table) -> int:
    """How many rows would change day if the day were derived from `date_heure` (UTC).

    In winter, `heure = 00:00` local ↔ `date_heure = …T23:00Z` the day before: aggregating on the UTC date
    shifts these rows by one day. This count is logged to prove that the trap is real."""
    if table.num_rows == 0:
        return 0
    utc_day = pc.cast(pc.cast(table["date_heure"], pa.timestamp("ms")), pa.date32())
    local_day = pc.cast(table["date"], pa.date32())
    return int(pc.sum(pc.cast(pc.not_equal(utc_day, local_day), pa.int64())).as_py() or 0)


# ── traps 3 and 7 (b) ───────────────────────────────────────────────────────────────────────────
def aggregate_by_day(table: pa.Table) -> pa.Table:
    """Daily average per region, key = `date` (local time), never `date_heure`."""
    measurements = [c for c in MEASURE_COLUMNS if c in table.column_names]
    if not measurements:
        raise Pitfall(7, "no measure column to aggregate")
    base = table.select(["code_insee_region", "libelle_region", "date", "nature", *measurements])
    base = base.set_column(2, "date", pc.cast(base["date"], pa.date32()))
    for c in measurements:
        base = base.set_column(base.column_names.index(c), c, pc.cast(base[c], pa.float64()))
    aggregates = [(c, "mean") for c in measurements] + [("nature", "min"), ("nature", "count")]
    day = base.group_by(["code_insee_region", "libelle_region", "date"]).aggregate(aggregates)
    rename = {f"{c}_mean": c for c in measurements} | {"nature_min": "nature", "nature_count": "nb_mesures"}
    day = day.rename_columns([rename.get(item_name, item_name) for item_name in day.column_names])
    day = day.select([item_name for item_name, *_ in SCHEMA_ECO2MIX_DAY if item_name in day.column_names])
    day = day.sort_by([("code_insee_region", "ascending"), ("date", "ascending")])
    keys = day.group_by(["code_insee_region", "date"]).aggregate([("nb_mesures", "count")])
    if keys.num_rows != day.num_rows:
        raise Pitfall(3, "a (region, day) appears several times after aggregation")
    nb_max = pc.max(day["nb_mesures"]).as_py()
    if nb_max is not None and nb_max > 50:  # 48 steps of 30 min, +2 on the day of the clock change
        raise Pitfall(7, f"{nb_max} measurements on a single day: the aggregation is not daily")
    return day


# ── trap 6 ──────────────────────────────────────────────────────────────────────────────────────
def coverage(table: pa.Table, column: str = "date") -> tuple[str, str]:
    """MEASURED (first day, last day) — this is what the catalog cites, not the portal record."""
    if table.num_rows == 0:
        raise Pitfall(6, "empty table: no measurable coverage")
    bounds = pc.min_max(pc.cast(table[column], pa.date32()))
    return str(bounds["min"].as_py()), str(bounds["max"].as_py())


# ── full chains ─────────────────────────────────────────────────────────────────────────────────
def preparer_eco2mix(table: pa.Table) -> tuple[pa.Table, Report]:
    report = Report(input_rows=table.num_rows)
    table, report.dropped_columns = drop_residual_columns(table)
    table, report.wind_nd = cast_wind(table)
    table = filter_regions(table)
    table, report.duplicates_by_kind = dedoublonner_nature(table)
    report.rows_changing_day_if_utc = rows_changing_day_if_utc(table)
    natures = table.group_by(["nature"]).aggregate([("nature", "count")])
    report.natures = dict(zip(natures["nature"].to_pylist(), natures["nature_count"].to_pylist(), strict=True))
    day = aggregate_by_day(table)
    report.coverage = coverage(day)
    report.output_rows = day.num_rows
    check_schema(day, SCHEMA_ECO2MIX_DAY)
    return day, report


def prepare_temperature(table: pa.Table) -> tuple[pa.Table, Report]:
    report = Report(input_rows=table.num_rows)
    table, report.dropped_columns = drop_residual_columns(table)
    # Type discrepancy observed on 2026-09-25: `code_insee_region` is int64 in the temperature export and
    # string in éCO2mix. A join on different types returns zero rows without saying why:
    # we align here (text, two-digit INSEE code), and `verifier_schema` guarantees it.
    table = table.set_column(
        table.column_names.index("code_insee_region"),
        "code_insee_region",
        pc.utf8_lpad(pc.cast(table["code_insee_region"], pa.string()), 2, "0"),
    )
    table = filter_regions(table)
    table = table.set_column(table.column_names.index("date"), "date", pc.cast(table["date"], pa.date32()))
    for c in ("tmin", "tmax", "tmoy"):
        table = table.set_column(table.column_names.index(c), c, pc.cast(table[c], pa.float64()))
    table = table.select([item_name for item_name, *_ in SCHEMA_TEMPERATURE if item_name in table.column_names])
    table = table.sort_by([("code_insee_region", "ascending"), ("date", "ascending")])
    keys = table.group_by(["code_insee_region", "date"]).aggregate([("tmoy", "count")])
    if keys.num_rows != table.num_rows:
        raise Pitfall(7, f"{table.num_rows - keys.num_rows} duplicate (region, day) in the temperatures")
    report.coverage = coverage(table)
    report.output_rows = table.num_rows
    check_schema(table, SCHEMA_TEMPERATURE)
    return table, report


def check_schema(table: pa.Table, expected_value: list[tuple[str, str, bool, str]]) -> None:
    """The schema produced is the one the catalog declares — field by field, type by type."""
    actual = [(f.name, str(f.type)) for f in table.schema]
    wanted = [(item_name, type_) for item_name, type_, *_ in expected_value]
    if actual != wanted:
        raise Pitfall(5, f"produced schema {actual} ≠ expected {wanted}")


def partition_by_year(table: pa.Table, column: str = "date") -> dict[int, pa.Table]:
    """Splits by LOCAL year of `date`, after aggregation.

    ODRÉ's yearly files are split on `date_heure` (UTC): the 2019 file contains the
    first local hour of 2020 (measured: `coverage` 2019-01-01 → 2020-01-01 on the 2019 file
    alone). Aggregating file by file would give two "2020-01-01" (2 measurements on one side, 46 on
    the other). So we aggregate EVERYTHING then repartition here — this is trap 3 in another form."""
    years = pc.year(pc.cast(table[column], pa.date32()))
    result: dict[int, pa.Table] = {}
    for an in sorted(set(pc.unique(years).to_pylist())):
        result[int(an)] = table.filter(pc.equal(years, an))
    if sum(t.num_rows for t in result.values()) != table.num_rows:
        raise Pitfall(3, "the partitioning by year loses or duplicates rows")
    return result


def concatener(tables: list[pa.Table]) -> pa.Table:
    """Concatenates yearly files whose schemas may differ by nullness (2019 without
    `stockage_batterie`, columns added later): unification by name, type promotion.

    A column that is TEXT in one file and numeric in another (`eolien` in 2025, trap 2) has no
    promotion: it becomes text everywhere, and it is `cast_wind` that makes it numeric."""
    as_text = {f.name for t in tables for f in t.schema if pa.types.is_string(f.type)}
    unifiees = []
    for t in tables:
        for i, f in enumerate(t.schema):
            if f.name in as_text and not pa.types.is_string(f.type) and not pa.types.is_null(f.type):
                t = t.set_column(i, f.name, pc.cast(t[f.name], pa.string()))
        unifiees.append(t)
    return pa.concat_tables(unifiees, promote_options="permissive")


def as_parquet(table: pa.Table) -> bytes:
    """Parquet bytes (zstd) — deterministic for the same table and the same pyarrow version,
    which makes it possible to compare the S3 ETag and send nothing back when nothing has changed."""
    buffer = io.BytesIO()
    pq.write_table(table, buffer, compression="zstd")
    return buffer.getvalue()


def read_parquet(file_or_url_path: Path) -> pa.Table:
    return pq.read_table(file_or_url_path)
