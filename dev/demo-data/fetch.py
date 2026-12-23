#!/usr/bin/env -S uv run
# SPDX-License-Identifier: Apache-2.0
# /// script
# requires-python = ">=3.11"
# dependencies = [
#     "requests>=2.31",
#     "pyarrow>=17.0",
# ]
# ///
"""Downloads graal's demo datasets from ODRÉ (Open Data Réseaux
Énergies, opendatasoft.com) and converts them to Parquet partitioned by year
in dev/data/ (gitignored: never committed).

Datasets (Licence Ouverte v2.0 Etalab, see README.md alongside):
  - eco2mix-regional-cons-def      : regional electricity consumption/production, 30-min step, RTE
  - temperature-quotidienne-regionale : daily min/max/mean temperatures per region, Weathernews France

Usage:
  uv run dev/demo-data/fetch.py
  uv run dev/demo-data/fetch.py --start-year 2022 --end-year 2025
  uv run dev/demo-data/fetch.py --datasets eco2mix-regional-cons-def

Output:
  dev/data/<dataset_id>/year=<YYYY>/data.parquet   (one file per year)
  dev/data/eco2mix-regional-cons-def/raw/eco2mix-regional-cons-def-<RAW_CSV_YEAR>.csv
      (one raw unconverted year, for the ingestion demo: see README.md)
"""

from __future__ import annotations

import argparse
import io
import sys
import time
from dataclasses import dataclass
from pathlib import Path

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.parquet as pq
import requests

BASE_URL = "https://odre.opendatasoft.com/api/v2/catalog/datasets"
USER_AGENT = "graal-relaunch-demo-data-fetch/1.0 (+https://graal.systems)"
OUT_DIR = Path(__file__).resolve().parent.parent / "data"
RAW_CSV_YEAR = 2025  # last fully "final" year as of 2026-09-24; kept raw for the ingestion demo

# Field used to filter by year on the API side (ODSQL): field name + its type.
DATASETS: dict[str, dict] = {
    "eco2mix-regional-cons-def": {
        "date_field": "date_heure",
        "title": "Données éCO2mix régionales consolidées et définitives",
        "publisher": "RTE",
    },
    "temperature-quotidienne-regionale": {
        "date_field": "date",
        "title": "Température quotidienne régionale (depuis janvier 2016)",
        "publisher": "Weathernews France",
    },
}


@dataclass
class YearResult:
    dataset: str
    year: int
    rows: int
    bytes_: int
    expected_rows: int | None = None


def _session() -> requests.Session:
    s = requests.Session()
    s.headers["User-Agent"] = USER_AGENT
    return s


def _where_year(date_field: str, year: int) -> str:
    return f'{date_field} >= "{year}-01-01" and {date_field} < "{year + 1}-01-01"'


def expected_row_count(session: requests.Session, dataset_id: str, date_field: str, year: int) -> int:
    """Queries /records (total_count) to verify the count after download."""
    r = session.get(
        f"{BASE_URL}/{dataset_id}/records",
        params={"where": _where_year(date_field, year), "limit": 1},
        timeout=60,
    )
    r.raise_for_status()
    return r.json()["total_count"]


def fetch_year_parquet(session: requests.Session, dataset_id: str, date_field: str, year: int) -> bytes:
    r = session.get(
        f"{BASE_URL}/{dataset_id}/exports/parquet",
        params={"where": _where_year(date_field, year)},
        timeout=300,
    )
    r.raise_for_status()
    return r.content


def fetch_year_csv(session: requests.Session, dataset_id: str, date_field: str, year: int) -> bytes:
    r = session.get(
        f"{BASE_URL}/{dataset_id}/exports/csv",
        params={"where": _where_year(date_field, year)},
        timeout=300,
    )
    r.raise_for_status()
    return r.content


def clean_table(table: pa.Table) -> pa.Table:
    """Cleans the known artifacts of the Opendatasoft export:
    - entirely null 'column_N' columns (orphan trailing separator on the export side);
    - the 'eolien' field (éCO2mix) is typed as text by the API although it is numeric
      (best-effort cast; on failure the column is left as is and logged).
    """
    drop = [
        name
        for name in table.column_names
        if name.startswith("column_") and table.column(name).null_count == table.num_rows
    ]
    if drop:
        table = table.drop(drop)
    if "eolien" in table.column_names and pa.types.is_string(table.schema.field("eolien").type):
        try:
            table = table.set_column(
                table.column_names.index("eolien"),
                "eolien",
                pc.cast(table.column("eolien"), pa.int64(), safe=False),
            )
        except (pa.ArrowInvalid, pa.ArrowNotImplementedError) as exc:
            print(f"    ! cast 'eolien' -> int64 failed ({exc}), column left as text", file=sys.stderr)
    return table


def run(start_year: int, end_year: int, dataset_ids: list[str], out_dir: Path, skip_raw_csv: bool) -> int:
    session = _session()
    results: list[YearResult] = []
    t0 = time.monotonic()

    for dataset_id in dataset_ids:
        cfg = DATASETS[dataset_id]
        date_field = cfg["date_field"]
        print(f"\n=== {dataset_id} ({cfg['title']}) ===")
        for year in range(start_year, end_year + 1):
            print(f"  {year} ... ", end="", flush=True)
            t1 = time.monotonic()
            raw = fetch_year_parquet(session, dataset_id, date_field, year)
            table = clean_table(pq.read_table(io.BytesIO(raw)))

            part_dir = out_dir / dataset_id / f"year={year}"
            part_dir.mkdir(parents=True, exist_ok=True)
            out_path = part_dir / "data.parquet"
            pq.write_table(table, out_path, compression="zstd")

            size = out_path.stat().st_size
            expected = expected_row_count(session, dataset_id, date_field, year)
            results.append(YearResult(dataset_id, year, table.num_rows, size, expected))
            flag = "OK" if expected == table.num_rows else f"EXPECTED {expected}"
            print(f"{table.num_rows:>7} rows, {size / 1024:>8.1f} KiB [{flag}] ({time.monotonic() - t1:.1f}s)")

    if not skip_raw_csv:
        raw_dataset = "eco2mix-regional-cons-def"
        if raw_dataset in dataset_ids and start_year <= RAW_CSV_YEAR <= end_year:
            print(f"\n=== raw CSV (ingestion demo): {raw_dataset} {RAW_CSV_YEAR} ===")
            cfg = DATASETS[raw_dataset]
            csv_bytes = fetch_year_csv(session, raw_dataset, cfg["date_field"], RAW_CSV_YEAR)
            raw_dir = out_dir / raw_dataset / "raw"
            raw_dir.mkdir(parents=True, exist_ok=True)
            raw_path = raw_dir / f"{raw_dataset}-{RAW_CSV_YEAR}.csv"
            raw_path.write_bytes(csv_bytes)
            rows = csv_bytes.count(b"\n") - 1
            print(f"  {raw_path.relative_to(out_dir.parent.parent)} : {rows} rows, {len(csv_bytes) / 1024:.1f} KiB")

    elapsed = time.monotonic() - t0
    print(f"\n=== Summary ({elapsed:.1f}s) ===")
    print(f"{'dataset':40s} {'year':>6s} {'rows':>10s} {'expected':>10s} {'size (KiB)':>12s}")
    total_rows = 0
    total_bytes = 0
    mismatches = 0
    for r in results:
        match = "" if r.expected_rows == r.rows else "  <-- MISMATCH"
        print(f"{r.dataset:40s} {r.year:>6d} {r.rows:>10d} {r.expected_rows or 0:>10d} {r.bytes_ / 1024:>12.1f}{match}")
        total_rows += r.rows
        total_bytes += r.bytes_
        if r.expected_rows != r.rows:
            mismatches += 1
    print(f"{'TOTAL':40s} {'':>6s} {total_rows:>10d} {'':>10s} {total_bytes / 1024:>12.1f}")
    if mismatches:
        print(f"\n{mismatches} year(s) with a row count different from /records — check before the demo.", file=sys.stderr)
        return 1
    print(f"\nOK — output in {out_dir}")
    return 0


def parse_year_range(value: str) -> int:
    return int(value)


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--start-year", type=parse_year_range, default=2019)
    p.add_argument("--end-year", type=parse_year_range, default=2025)
    p.add_argument(
        "--datasets",
        nargs="+",
        choices=list(DATASETS),
        default=list(DATASETS),
        help="Subset of datasets to download (default: all).",
    )
    p.add_argument("--out-dir", type=Path, default=OUT_DIR, help=f"Default: {OUT_DIR}")
    p.add_argument("--skip-raw-csv", action="store_true", help="Do not download the raw CSV year.")
    args = p.parse_args()

    return run(args.start_year, args.end_year, args.datasets, args.out_dir, args.skip_raw_csv)


if __name__ == "__main__":
    raise SystemExit(main())
