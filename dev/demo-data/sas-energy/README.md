# dev/demo-data/sas-energy — a complete SAS project, run by graal without a SAS license

A SAS project as a team maintains it: several programs, autocall macros, business
reference data (Excel workbook, CSV parameter table), parameters passed through environment
variables, quality checks, an HTML report and Excel workbooks, tables written to the lake.
It computes the **regional electricity balance** of a year from ODRÉ public data.

The engine is graal-sas ([ADR 0052](../../../docs/adr/0052-sas-programs-without-a-license.md), published list:
[`runtime-images/sas/COVERAGE.md`](../../../runtime-images/sas/COVERAGE.md)). SAS is a trademark of SAS
Institute Inc.; no part of SAS is used.

## The project (`project/`)

| File | Role | Constructs |
|---|---|---|
| `main.sas` | main program: chains the five programs | `%INCLUDE` relative to the project root |
| `autoexec.sas` | parameters `YEAR`, `DATADIR`, `REGION_FOCUS`, `OUTPUT`, `QUALITY_THRESHOLD` (job environment variables, default values) | `ENVLEN`, `SYSGET`, `OPTIONS SASAUTOS=`, `%GLOBAL` |
| `macros/log_step.sas`, `macros/quality_check.sas` | autocall macros (loaded on first call) | `%DO %WHILE`, `%SCAN`, `%SYSEVALF`, `%ABORT`, `PROC SQL INTO :`, `INSERT … SET` |
| `reference/regions.xlsx` | region reference data (INSEE code, name, capital, analysis zone) | `PROC IMPORT DBMS=XLSX SHEET=` |
| `reference/temperature_classes.csv` | parameter table of the temperature classes | `PROC IMPORT DBMS=CSV`, `PROC FORMAT CNTLIN=` (HLO, SEXCL/EEXCL) |
| `formats/formats.sas` | project formats | `CNTLIN=` from the Excel reference data, `VALUE` |
| `programs/01_import.sas` | import of the ODRÉ extracts, quality checks | `PROC IMPORT DBMS=DLM`, `INFILE … DSD DLM= ENCODING=`, `INPUT :yymmdd10.` |
| `programs/02_preparation.sas` | daily balance (half-hourly power × 0.5 h), temperature join, season, class | `SET … BY`, `FIRST./LAST.`, arrays, `RETAIN`, `MERGE … END=`, `SELECT`, `CALL SYMPUTX`, open-code `%IF` |
| `programs/03_indicators.sas` | annual summary, monthly, national mix, thermosensitivity (least squares in SQL) | `PROC SUMMARY/MEANS OUTPUT`, `PROC SQL` (joins, `CALCULATED`, subquery), `PROC TRANSPOSE` |
| `programs/04_report.sas` | HTML report and Excel workbook (one sheet per procedure) | `ODS HTML`, `ODS EXCEL OPTIONS(SHEET_NAME= SHEET_INTERVAL=)`, `ODS TEXT`, `PROC REPORT` (breaks), `PROC TABULATE`, `PROC SGPLOT` (VBAR, VLINE, SCATTER), `PROC FREQ`, `PROC PRINT` |
| `programs/05_export.sas` | indicators to a workbook, tables to the lake | `PROC EXPORT DBMS=XLSX SHEET=`, `LIBNAME ICEBERG` (or a directory outside graal) |

## Data (retrieved on 2026-10-19)

| File | Source | License |
|---|---|---|
| `data/eco2mix_<YEAR>.csv` | RTE, "Données éCO2mix régionales consolidées et définitives", https://odre.opendatasoft.com/explore/dataset/eco2mix-regional-cons-def/ | Licence Ouverte v2.0 (Etalab) |
| `data/temperatures_<YEAR>.csv` | Weathernews France, "Température quotidienne régionale", https://odre.opendatasoft.com/explore/dataset/temperature-quotidienne-regionale/ | Licence Ouverte v2.0 (Etalab) |

Attribution: "Data: RTE (éCO2mix) and Weathernews France, made available by ODRÉ
(odre.opendatasoft.com) under Licence Ouverte v2.0." `prepare.sh` downloads them (gitignored) and zips the
project with them. In 2024, the source does not publish temperatures for some month ends (355 days out of
366 for Île-de-France, checked against the API on 2026-10-19): the project reports it once (132 region-days)
and excludes them from the thermosensitivity.

## Measured outside graal (2026-10-19)

Archive extracted by graal-sas as in a run (read-only rootfs, uid 10001, 1 vCPU, 2 GiB):
210,816 half-hours and 4,615 region-days read, **62 steps, 0 ERROR, 20.5 s**; outputs:
`rapport_bilan_2024.html` (summary with breaks, zone × season table, 3 charts, quality checks),
`bilan_2024.xlsx` (one sheet per procedure), `indicateurs_2024.xlsx`, `listing.txt`, `lac/*.parquet` tables.

## Playing the demo

```bash
dev/demo-data/sas-energy/prepare.sh 2024                 # ODRÉ data + dev/data/sas-energy/energy-project.zip
uv run dev/demo-data/sas-energy/demo.py                  # dev (claire, previsions project)
uv run dev/demo-data/sas-energy/demo.py --region 84      # another focus: a job variable, not the code
```

In the console: **Libraries** → upload `energy-project.zip`; **Jobs** → New → **SAS**:
project archive = `energy-project.zip`, main program = `main.sas`, publication =
`s3://<project bucket>/sas-reports`, **Environment**: `YEAR=2024`, `REGION_FOCUS=44`,
`OUTPUT=iceberg`; **Run**. The log shows the timestamped steps of the project; the run record lists the
files produced (HTML report, workbooks); the **Catalog** and the **SQL** editor show
`bilan_synthese_2024`, `bilan_mensuel_2024`, `bilan_thermo_2024`, `bilan_jour_region_2024`.

Outside graal:

```bash
cd project && mkdir -p data && cp ../../../data/sas-energy/*.csv data/
graal-sas run main.sas --out /tmp/out          # image runtime-images/sas
```
