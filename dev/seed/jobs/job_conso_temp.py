#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""job_conso_temp — the demo pipeline, executable OUTSIDE graal (proof no. 1 of positioning §5.2).

Reads `raw/eco2mix/` and `raw/temperature/` (Parquet, daily averages per region, uploaded by dev/seed),
joins on (code_insee_region, date), keeps the complete days, aggregates by month and by region, and writes
`curated/conso_temperature/year=YYYY/data.parquet`.

No graal dependency: pyarrow only (S3 read/write through pyarrow.fs). The non-secret parameters
come from the environment, as in a pod:

  GRAAL_BUCKET            bucket (default: energie-demo)
  GRAAL_S3_ENDPOINT       e.g. http://localhost:8333 (SeaweedFS of dev/compose.yaml)

The S3 credentials (`AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY`) come from the platform VAULT
(debt 28, backend/CLAUDE.md), never from the pod environment: the
`pull-secrets-and-files` init container calls the API back with the job's IDENTITY and drops a `.properties` file
(one `NAME=value` line per secret declared on `job.secrets`) at
`/workspace/secrets/unseal.properties`, mounted on the same volume as this script. That file
is read first; the environment remains a FALLBACK to run this script by hand, outside a pod:

  AWS_ACCESS_KEY_ID=… AWS_SECRET_ACCESS_KEY=… GRAAL_S3_ENDPOINT=http://localhost:8333 python3 job_conso_temp.py
"""

from __future__ import annotations

import os
import sys
import time

import pyarrow as pa
import pyarrow.compute as pc
import pyarrow.dataset as ds
import pyarrow.parquet as pq
from pyarrow import fs

BUCKET = os.environ.get("GRAAL_BUCKET", "energie-demo")
ENDPOINT = os.environ.get("GRAAL_S3_ENDPOINT", "http://localhost:8333")
OUTPUT = "curated/conso_temperature"

# Dropped by the `pull-secrets-and-files` init container (never by this script): see the docstring.
SECRETS_FILE = os.environ.get("GRAAL_SECRETS_FILE", "/workspace/secrets/unseal.properties")


def _vault_secrets(file_or_url_path: str) -> dict[str, str]:
    """Reads a `NAME=value` `.properties` file (one line per secret). Absent (script run outside a pod, or
    job without a declared secret): empty dict — it is not an error, only a fallback that fails
    further on if the environment does not fill in."""
    values: dict[str, str] = {}
    try:
        with open(file_or_url_path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key_name, _, value = line.partition("=")
                values[key_name.strip()] = value.strip()
    except FileNotFoundError:
        pass
    return values


VAULT_SECRETS = _vault_secrets(SECRETS_FILE)


def _identifier(key_name: str) -> str | None:
    """The platform vault first (debt 28 closed), the environment as a fallback (script
    run by hand, outside a pod — see the module docstring)."""
    return VAULT_SECRETS.get(key_name) or os.environ.get(key_name)


def file_system() -> fs.S3FileSystem:
    scheme, _, host_name = ENDPOINT.partition("://")
    return fs.S3FileSystem(
        access_key=_identifier("AWS_ACCESS_KEY_ID"),
        secret_key=_identifier("AWS_SECRET_ACCESS_KEY"),
        endpoint_override=host_name,
        scheme=scheme or "http",
        region="us-east-1",
        allow_bucket_creation=False,
    )


def read_data(s3: fs.S3FileSystem, prefix_value: str) -> pa.Table:
    # Hive partition `year=YYYY`: the `year` column is added by the dataset, we do not keep it.
    table = ds.dataset(
        f"{BUCKET}/{prefix_value}", filesystem=s3, format="parquet", partitioning="hive"
    ).to_table()
    return table.drop_columns([c for c in ("year",) if c in table.column_names])


def main() -> int:
    t0 = time.monotonic()
    s3 = file_system()
    eco2mix = read_data(s3, "raw/eco2mix")
    temperature = read_data(s3, "raw/temperature")
    print(
        f"read: eco2mix {eco2mix.num_rows} rows, temperature {temperature.num_rows} rows",
        flush=True,
    )

    # Join on the key (region, day) — `date` is the LOCAL day, not derived from date_heure UTC.
    joined = eco2mix.join(
        temperature.select(["code_insee_region", "date", "tmin", "tmax", "tmoy"]),
        keys=["code_insee_region", "date"],
        join_type="inner",
    )
    # Complete days only (48 steps of 30 min; 46 on the day of the switch to summer time) and known temperature.
    complete = joined.filter(
        pc.and_(pc.greater_equal(joined["nb_mesures"], 46), pc.is_valid(joined["tmoy"]))
    )
    print(f"join: {joined.num_rows} rows, full days: {complete.num_rows}", flush=True)

    year_value = pc.year(complete["date"])
    month_value = pc.month(complete["date"])
    complete = complete.append_column("annee", year_value).append_column("mois", month_value)
    monthly = complete.group_by(["code_insee_region", "libelle_region", "annee", "mois"]).aggregate(
        [
            ("consommation", "mean"),
            ("tmoy", "mean"),
            ("tmin", "min"),
            ("tmax", "max"),
            ("date", "count"),
        ]
    )
    monthly = monthly.rename_columns(
        {
            "consommation_mean": "consommation_moyenne_mw",
            "tmoy_mean": "temperature_moyenne_c",
            "tmin_min": "temperature_min_c",
            "tmax_max": "temperature_max_c",
            "date_count": "nb_jours",
        }
    ).sort_by([("code_insee_region", "ascending"), ("annee", "ascending"), ("mois", "ascending")])

    written = 0
    for an in sorted(set(monthly["annee"].to_pylist())):
        part = monthly.filter(pc.equal(monthly["annee"], an))
        file_or_url_path = f"{BUCKET}/{OUTPUT}/year={an}/data.parquet"
        with s3.open_output_stream(file_or_url_path) as flux:
            pq.write_table(part, flux, compression="zstd")
        written += part.num_rows
    print(
        f"written: {written} rows (region × month) under s3://{BUCKET}/{OUTPUT}/ in {time.monotonic() - t0:.1f}s"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
