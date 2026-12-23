# dev/demo-data — demo data (ODRÉ)

Scripts in this folder (tracked by git). Downloaded data goes into
`dev/data/` (gitignored, never committed — see `.gitignore:45`).

## Sources

| Dataset | Id | Publisher | Record URL | Export API |
|---|---|---|---|---|
| Données éCO2mix régionales consolidées et définitives | `eco2mix-regional-cons-def` | RTE | https://odre.opendatasoft.com/explore/dataset/eco2mix-regional-cons-def/ | https://odre.opendatasoft.com/api/v2/catalog/datasets/eco2mix-regional-cons-def/exports/parquet |
| Température quotidienne régionale (since January 2016) | `temperature-quotidienne-regionale` | Weathernews France | https://odre.opendatasoft.com/explore/dataset/temperature-quotidienne-regionale/ | https://odre.opendatasoft.com/api/v2/catalog/datasets/temperature-quotidienne-regionale/exports/parquet |

Both ids were verified directly through the Opendatasoft catalog API
(`GET /api/v2/catalog/datasets/<id>`) on 2026-09-24, not merely assumed.

## License and attribution

**Licence Ouverte v2.0 (Etalab)** for both datasets —
https://www.etalab.gouv.fr/wp-content/uploads/2017/04/ETALAB-Licence-Ouverte-v2.0.pdf

Attribution text to reuse in the demo / on the site (fr):

> Données : « Données éCO2mix régionales consolidées et définitives », RTE, et
> « Température quotidienne régionale », Weathernews France — made available
> par Open Data Réseaux Énergies (ODRÉ, odre.opendatasoft.com) sous
> Licence Ouverte v2.0 (Etalab).

éCO2mix specifies a quota of 50,000 API calls/month/user (anti-abuse). A full run
of `fetch.py` (2019-2025, 2 datasets, + 1 year of raw CSV) = 29 HTTP requests —
well under the quota.

## Fields kept

All fields returned by the Opendatasoft export are kept, with 2 touch-ups
made by `fetch.py` (`clean_table()`):
- the `column_30` column (éCO2mix) is an entirely empty export artifact
  (orphan trailing separator on the Opendatasoft side) → removed;
- the `eolien` field (éCO2mix) is typed as text on the API side although it is numeric →
  recast to `int64` on a best-effort basis (if the cast fails for a given year, the
  column is left as text and a warning is logged).

**Regional éCO2mix** (30 min step, ~12 metropolitan regions — Corsica is not
managed by RTE): `code_insee_region`, `libelle_region`, `nature`, `date`, `heure`,
`date_heure`, `consommation`, `thermique`, `nucleaire`, `eolien`, `solaire`,
`hydraulique`, `pompage`, `bioenergies`, `ech_physiques`, `stockage_batterie`,
`destockage_batterie`, `eolien_terrestre`, `eolien_offshore`, and the
`tco_*`/`tch_*` rates per generation type (coverage / load, in %).

**Daily regional temperature** (13 regions, Corsica included): `id`, `date`,
`code_insee_region`, `region`, `tmin`, `tmax`, `tmoy` (°C).

## How to run

```bash
uv run dev/demo-data/fetch.py                                   # 2019-2025, both datasets, + 1 year of raw CSV
uv run dev/demo-data/fetch.py --start-year 2022 --end-year 2025 # sub-period
uv run dev/demo-data/fetch.py --datasets eco2mix-regional-cons-def
uv run dev/demo-data/fetch.py --skip-raw-csv
```

Script = `uv run` with inline dependency metadata (PEP 723, `requests` +
`pyarrow`) — no prior installation required beyond `uv`.

Output: `dev/data/<dataset_id>/year=<YYYY>/data.parquet` (Hive partitioned,
zstd compression), plus `dev/data/eco2mix-regional-cons-def/raw/
eco2mix-regional-cons-def-2025.csv` (one raw year, not converted, kept for
the ingestion step of the demo — 2025 is the last year that is fully
"definitive" as of 2026-09-24, cf. the publication lag described on the ODRÉ
record). Choice: a single raw year, on éCO2mix (the dataset used in the demo
pipeline "editor → PySpark/Pandas export"); the temperature data needs no
raw version (it is ~50x smaller and is only used, already as Parquet, in
the consumption~temperature regression).

Each year is checked after download against `GET .../records?limit=1`
(`total_count`) — the script exits with an error (code 1) if a count does not match.

## Result of the 2026-09-24 run (reference, actual values)

| Dataset | Years | Rows | Parquet size |
|---|---|---|---|
| eco2mix-regional-cons-def | 2019-2025 | 1,472,832 | 41.9 MiB (7 files, 2.6-6.8 MiB/year) |
| temperature-quotidienne-regionale | 2019-2025 | 32,851 | 0.4 MiB (7 files, ~58 KiB/year) |
| **Total Parquet** | | **1,505,683** | **42.4 MiB** |
| + raw eco2mix 2025 CSV | 2025 | 210,240 | 38.4 MiB |

Total duration of the initial run (first workstation, 2026-09-24): 215 s, 0 discrepancies. Total size
of `dev/data/`: 80 MiB.

**Re-verified on 2026-09-24 on a second workstation**: `uv run dev/demo-data/fetch.py`
rerun in full, **same rows, same sizes to the byte** as above
(1,505,683 Parquet rows, 42.4 MiB; raw 2025 CSV: 210,240 rows, 39,339.2 KiB ≈
38.4 MiB) — the data is stable and reproducible. Two differences from the
initial run:
1. **Duration: 599 s (~10 min)**, versus 215 s on the first workstation — much slower
   outbound network on this workstation towards `odre.opendatasoft.com` (also observed towards
   `dl-cdn.alpinelinux.org` and `pypi.org` during image builds: a few
   tens to ~150 KiB/s at peak, no drops, just slow). To be anticipated for
   any future re-run on this workstation.
2. **False positive of the verification on eco2mix 2019**: the script printed
   `MISMATCH` (210,240 rows downloaded vs 202,720 expected `total_count`) and
   exited with code 1 — **⚠ but the full command was
   `uv run dev/demo-data/fetch.py 2>&1 | tail -100`, and the exit code of the pipe
   is that of `tail` (0), not that of `fetch.py`: a scripted run that only
   looked at `$?` would see a success although the script reports a discrepancy.**
   Checked: the 210,240 rows are **correct**, not a download bug —
   confirmed by a `group_by=libelle_region` aggregation query over the same
   period (12 regions × 17,520 rows = 210,240, a single value of `nature`
   = "Données définitives"), which matches the downloaded Parquet exactly. So the
   `total_count` returned by `/records?limit=1` is itself an Opendatasoft
   estimate (approximate Elasticsearch aggregation), not an absolute truth —
   it was right in 13 cases out of 14 that day, wrong on the 14th. **Recommendation
   for a future run**: do not treat the non-zero exit of `fetch.py` as a
   blocking automatic alert without rechecking by aggregation (`group_by`) as
   done here; and never pipe `fetch.py` into `tail`/`head` without checking
   `${PIPESTATUS[0]}` (zsh: `$pipestatus[1]`), or you lose the real exit
   code.

Note: year 2019 weighs ~2.7 MiB versus 6-7 MiB for 2020-2025 — not an anomaly,
several columns (`stockage_batterie`, `eolien_terrestre`/`eolien_offshore`) are
mostly empty/constant in 2019 (introduced later) and compress
much better with zstd.
