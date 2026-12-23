# dev/demo-data/sas-nhanes — a real SAS program, without a SAS license

The **official CDC program** for the 2000 growth charts (`cdc-source-code.sas`, 2022 revision), as
is, called by `%INCLUDE` on the children aged 2 to 19 of the **NHANES 2017-2018** survey (SAS transport
`.xpt` files published by the CDC). It runs in graal as a `sas` job (graal-sas, [ADR 0052](../../../docs/adr/0052-sas-programs-without-a-license.md)),
in the `previsions` project of the demo tenant, and writes its results into the tenant's Iceberg catalog,
queryable in SQL.

Scripts tracked by git; downloaded files go into `dev/data/sas-nhanes/` (gitignored).

## Sources (retrieved on 2026-10-19)

| File | Publisher | URL | sha256 |
|---|---|---|---|
| `cdc-source-code.sas` | CDC, SAS program of the 2000 growth charts | https://www.cdc.gov/growth-chart-training/media/files/cdc-source-code.sas (page: https://www.cdc.gov/growth-chart-training/hcp/computer-programs/sas.html) | `e0d313c4…a14d` |
| `CDCref_d.csv` | CDC, LMS reference data of the same program | https://www.cdc.gov/growth-chart-training/media/files/CDCref_d.csv | `b174439c…9b71` |
| `DEMO_J.xpt` | CDC/NCHS, NHANES 2017-2018, demographics | https://wwwn.cdc.gov/Nchs/Data/Nhanes/Public/2017/DataFiles/DEMO_J.xpt | `c0b46e03…73ec` |
| `BMX_J.xpt` | CDC/NCHS, NHANES 2017-2018, body measures | https://wwwn.cdc.gov/Nchs/Data/Nhanes/Public/2017/DataFiles/BMX_J.xpt | `8d675e42…838a` |

Full fingerprints are in `fetch.sh`, which stops if a file has changed at the source.

**License**: works of the United States federal government, public domain (17 U.S.C. § 105). Customary
attribution: "Source: CDC/NCHS, National Health and Nutrition Examination Survey 2017-2018; CDC SAS
program for the growth charts." SAS is a trademark of SAS Institute Inc.; no part of SAS is used.

## What `croissance.sas` does

1. `LIBNAME nhanes '.'` reads the two `.xpt` files (job files, uploaded into the run's working directory);
   `PROC IMPORT` loads the CSV reference, `LIBNAME refdir (work)` presents it to the CDC program under the name it
   expects;
2. `MERGE` of demographics and measures, age in months, 2-19 years filter;
3. `%INCLUDE 'cdc-source-code.sas'` — **unchanged**: macros, implicit arrays and `DO OVER`, LMS
   interpolation, `UPDATE`;
4. weight status classes (CDC percentiles, severe obesity ≥ 120% of the 95th), `PROC FREQ`, `PROC MEANS`,
   `PROC SQL`;
5. writes `nhanes_corpulence` (2,822 rows) and `nhanes_synthese` (6 rows) into `LIBNAME sortie iceberg`
   (job parameter `local`: a directory, for trying outside graal).

**Unweighted** figures (without the NHANES survey weights, `PROC SURVEY*` is off the list): they illustrate the
computation, they are not a prevalence estimate.

## Verifying without graal

```bash
dev/demo-data/sas-nhanes/fetch.sh
# graal-sas from the runtime-images/sas image, files mounted read-only, "local" parameter
docker build -t graal-sas-local runtime-images/sas
docker run --rm --user 10001 -e GRAAL_SAS_SYSPARM=local -v "$PWD/dev/data/sas-nhanes:/w:ro" \
  -v "$PWD/dev/demo-data/sas-nhanes/croissance.sas:/p/croissance.sas:ro" -v /tmp/nhanes-out:/out -w /w \
  graal-sas-local graal-sas run /p/croissance.sas --out /out
# independent check: LMS recomputed in Python from the published method, expected difference 0
docker run --rm -v "$PWD/dev:/d:ro" -v /tmp/nhanes-out:/o:ro graal-sas-local \
  python3 -I /d/demo-data/sas-nhanes/check_lms.py /d/data/sas-nhanes/CDCref_d.csv /o/output/nhanes_corpulence.parquet
```

Measured on 2026-10-19: 0 ERROR, 0 WARNING, 36 steps in ≈ 1.5 s; **11,288 values** (`bmiz`, `bmipct`, `haz`,
`waz` of 2,822 children) equal to the independent computation, difference 0.

## Playing the demo on dev

```bash
dev/demo-data/sas-nhanes/fetch.sh
uv run dev/demo-data/sas-nhanes/demo.py                 # the real project: run complete, summary in SQL
uv run dev/demo-data/sas-nhanes/demo.py --case error    # missing table: failed, code 2, no retry
uv run dev/demo-data/sas-nhanes/demo.py --case off-list  # PROC GLM: failed, code 3, named
```

Prerequisites: the `graal-runtime/sas` image published by the CI and set in `deploy/graal/values*.yaml`;
`GRAAL_DEMO_PASSWORD` (claire). In the console, the same journey: **Libraries** → upload the four
files; **Jobs** → New → **SAS** → paste `croissance.sas`; **Advanced** → identity `previsions-runner`,
libraries = the four files; **Run**; the SAS listing is in the run log, the tables in
the **Catalog** and the **SQL** editor (`SELECT * FROM nhanes_synthese`).
