# runtime-images/ — user workload images

The images pulled by the `graal-run` pods: jobs, init containers of the run graph,
workspaces, serving, streams and the `guard` sidecar. Target catalog:
`docs/design/run-orchestrator.md` §3.27.

## Conventions (all images)

| Rule | How it is upheld |
|---|---|
| Non-root by default | **numeric** `USER 10001:10001` (the kubelet checks `runAsNonRoot` without reading `/etc/passwd`). Only exception: `jupyter` (10001:100, `users` group of docker-stacks, see its section) |
| Pinned `FROM` | `tag@sha256:…` — readable tag AND digest. The 25 `tag@digest` references (24 distinct digests) were re-resolved by `crane digest` on 2026-09-28, twice (the second around 04:40, after the fixes): all identical |
| PID 1 | `tini` at `/usr/bin/tini` (§6.4), in the `ENTRYPOINT` of each of the 33 images (written, never merely inherited): SIGTERM relayed to the group (`-g`), zombie reaping, child's exit code |
| `curl` present | init `unseal`, `s3-credentials` script (§6.3). Installed at an exact version (`apk`/`apt`), or **inherited from the base and verified at build**: exact version read from the dpkg database (`dpkg-query`) or apk (`/lib/apk/db/installed`), then `curl --version` executed — jupyter, spark-py, code-server (dpkg), metabase, grafana (apk). Two images inherit curl without this check, because their smoke already proves it and passed on the current Dockerfile, before the outage then after the return to service: `flink` (its build runs curl for its five jars; smoke `curl --version` under `set -euo pipefail`) and `pulsar` (smoke: `curl` launched INSIDE the container against the administration API). The smokes check curl with `set -e`: a form `sh -c 'curl --version \| head -1; …'` without `set -e` passed silently without curl (replayed: rc=0), fixed in those of superset, metabase, grafana and code-server |
| Pinned packages | `apk`/`apt` at the exact version (or, for a package already in the base, frozen by its digest and verified at build: curl above, tini of jupyter and spark-py); pip: **all** images that install Python packages do it through a complete hashed lock, `--no-deps --require-hashes --only-binary=:all:` then `pip check` (Python and Beam families, python, spark-py, mlserver, torchserve, jupyter) |
| No unverified download | every binary, archive or jar fetched at build is checked by `sha256sum -c` (sha512 published by Apache for Zeppelin); Maven jars against an exact list (`lib.sha256`, `repo.sha256`); **no Maven code executed before verification**: the plugins of `liquibase` and `beam-java` (`plugins.sha256`) and the whole repository of `jvm-builder` (`repo.sha256`) are fetched by `curl` and verified before the first `mvn` |
| No secret, no `latest` | verified; `gitleaks` at commit |
| Nothing that requires root at run time | upstream entrypoints that do `su-exec`/`gosu`/`chown` at startup are replaced (envoy, flink, metabase, rstudio, tfserving, jvm…) |
| `readOnlyRootFilesystem` | writes to `HOME`, `/tmp` and `/workspace` only; the smokes run with `--read-only` with tmpfs on these three paths. Exceptions: `pulsar` (data under `/pulsar/data`, the StatefulSet volume) and the bare `pip3 install` of `python` (writable rootfs, legacy contract) |
| No eMudhra root in a Java store | every JRE/JDK of an image (archive, package or upstream): removal by pattern then a guard that fails the build (CVE-2026-114820, section "eMudhra roots removed from Java stores"); a new JVM image reuses the same `RUN`. trivy does not see these JREs |
| Executable `/tmp` | Iceberg, Parquet (zstd-jni), Netty extract `.so` files there: an `emptyDir` is fine, a `noexec` tmpfs makes the write fail ("failed to map segment from shared object") |

Each image has its `runtime-images/<name>/smoke.sh [image]`: `docker run --rm
--cap-drop=ALL --security-opt=no-new-privileges` **without `--user`** (we prove
the DEFAULT identity: `id -u` = 10001), PID 1 = tini, `curl`, then a command
representative of the runtime — a real computation, or the server started and an HTTP response.
It ends with "SMOKE OK" (or "SMOKE <name> OK"), and fails otherwise.

```
docker build -t graal-rt-test/<name>:<tag> runtime-images/<name>/
runtime-images/<name>/smoke.sh graal-rt-test/<name>:<tag>
```

**Publication**: one Tekton Trigger per folder; `pytorch-gpu` and `tensorflow-gpu` go into the **PRIVATE** Harbor project `graal-runtime-gpu` (NVIDIA licenses, see "Licenses to know about"), all others into the public project `graal-runtime`,
on push of `main` touching `runtime-images/<name>/`, to
`registry.example.com/graal-runtime/<name>:<SHA du commit>`. **SHA tags
only**: the readable tags of the table (`toolbox:3.21`, `flink:1.20.5`…) are those
of local trials (`graal-rt-test/…`) and those the chart targets. Only the backup bridge
`dev/push-images.sh --runtime` pushes readable tags, and only for the five
historical images (python, spark-py, toolbox, jupyter, code-server). The Harbor project is
**public**: pushing is redistributing — see "Licenses to know about".

## Arbitrary UID (OpenShift)

Convention of 2026-10-10 (registry F9.5). Under OpenShift, the `restricted-v2` SCC imposes a uid
drawn from the namespace range (e.g. 1000680000), absent from `/etc/passwd`, with **primary gid 0**
(plus an `fsGroup`): only the GROUP's permissions apply. So, on the only paths that
the image writes (HOME, `/workspace`, `/models`, `/opt/flink/{conf,log,usrlib}`, `/opt/spark/{work-dir,conf}`,
`/var/lib/kafka`, `/pulsar/{data,conf,download,packages-storage}`, site-packages and `/usr/local/bin`
of `python`, `/home/jovyan` and `/opt/conda` of `jupyter`): files as **10001:0**, then
`chmod -R g=u`, in the SAME `RUN` as the `chown` (no duplicated layer; short options, which
BusyBox accepts). Numeric `USER` unchanged (`10001:10001`, `10001:100` for jupyter): on a
standard Kubernetes the chart keeps `runAsUser`/`runAsGroup` 10001 and the owner 10001 keeps its
permissions. `ENV HOME=…` remains mandatory: a uid without a passwd entry has no HOME. `trino`
(1000:1000) is not touched: everything it writes is mounted (`/data/trino` and `/tmp` as emptyDir,
`/etc/trino` as ConfigMap). Proof: `dev/k3d/platform/checks/openshift-arbitrary-uid.sh`.

## State as of 2026-09-28

Four families (base, JVM, Python, services) built and tested their images in
parallel on this workstation. **Docker Desktop crashed around 01:20** (Windows disk `C:` full,
Docker data disk in `emergency_ro`); the second and third passes
(04:45, 05:00) fixed the review and proved outside Docker what could be.

**Return to service (10:15–11:10)**: Docker 29.8.0, `C:` at 30%, 396 GB free in the VM.
The 33 images of the time built and run through their `smoke.sh`: 31 OK, 2 failed (knime,
python-ml-gpu). **Fourth pass (11:15–12:10, then 19:33–19:55 after a session
cut)**, by Vincent's decision ("everything must work"):
- knime downgraded to **5.8.4** (last series with batch execution);
- python-ml-gpu **split** into `pytorch-gpu` and `tensorflow-gpu` (one deep framework per
  image: TensorFlow then triton in the same process = segmentation fault);
- zeppelin: no more socket outside the loopback (inside the image, without NetworkPolicy);
- `--flink_submit_uber_jar` carried over to record §3.22.

Then the **34** folders rebuilt and **all** their smokes replayed on 2026-09-28 between
19:33 and 19:55 (cache included; nothing pushed, no `docker builder prune`).

| State | Images | Count |
|---|---|---|
| **done** — built and SMOKE OK on 2026-09-28 (19:33–19:55) | python, spark-py, toolbox, lowcode, unit-guard, jupyter, code-server, jvm, flink, flink-beam, hadoop, liquibase, beam-java, beam-python, jvm-builder, knime, dask, ray, python-ml, pytorch-gpu, tensorflow-gpu, mxnet, dbt, airflow, kafka, pulsar, mlserver, tfserving, torchserve, rstudio, superset, metabase, grafana, zeppelin | 34 |

Real GPU pass (`SMOKE_GPU=device=1`, second RTX 5060 Ti of the workstation, driver 595.79):
**tensorflow-gpu OK** (training and convolution on GPU, xgboost `device=cuda`);
**pytorch-gpu OK (torch on sm_120, cuDNN convolution, `torch.compile` through triton, xgboost `device=cuda`)**. It found two defects that the smoke without GPU could not
see (cuSOLVER not found by TensorFlow, C compiler missing for `torch.compile`),
fixed.

Defects found by these builds, fixed (details in the per-image notes):
- in the smokes: rstudio (browser agent, false failure under `pipefail`), hadoop,
  liquibase and knime (output or error swallowed), flink-beam (`--flink_submit_uber_jar`);
- in the images: liquibase (`LiquibaseLauncher`), superset (`/login/` did not read
  REMOTE_USER), jvm-builder (repository unreadable by 10001), beam-java and jvm-builder (locale-dependent
  sorting), flink-beam (current directory read-only for `boot`),
  hadoop and zeppelin (archive.apache.org at ~100 KB/s), knime 5.8.4 (Chromium when loading
  a workflow, OSGi area in a noexec HOME, fonts), zeppelin (RPC ports),
  tensorflow-gpu (cuSOLVER), pytorch-gpu (C compiler).

No smoke expectation was relaxed. Several were added or made
blocking:
- rstudio: `client_init` = 200;
- liquibase, hadoop: the step fails naming the cause;
- knime: without a workflow, code 2 and explicit refusal;
- zeppelin: all sockets on the loopback;
- GPU variants: the absent framework must be ABSENT.

Lot L12 (2026-10-10/11): `sas` is done (graal-sas engine, [ADR 0052](../docs/adr/0052-sas-programs-without-a-license.md)) and
`yarn-bridge` is added (YARN bridge, [ADR 0054](../docs/adr/0054-yarn-bridge-one-application-one-run.md)); `sas-spark`
and `code-server-sas` (§3.27, `sas-port.md`) are not done: PROC SQL goes through DuckDB in the same pod,
without Spark, and the SAS editor of the workspace has not been requested.

## Back to green on 2026-10-15

The Tekton builds of `main` (8e9a0703) failed massively. Three causes, measured on the CI
PipelineRuns; each affected image was rebuilt (`docker build`), run through
its `smoke.sh` and scanned (Trivy 0.69.1, `--severity CRITICAL`, `.trivyignore.yaml` applied):
**0 CRITICAL remaining** on all of them.

| Cause | Images | Fix |
|---|---|---|
| Vanished apt pinning (Debian 13 / Ubuntu security update) | airflow, dask, dbt, mlflow, mlserver, python-ml, unit-guard, ray, torchserve (`curl` `+deb13u5` → `+deb13u7`); knime, rstudio, jvm-builder, beam-java, jvm, liquibase, hadoop, yarn-bridge, llm-cpu (`curl` `ubuntu10.15` → `ubuntu10.16`); knime also `libx11-6`, `libfreetype6`; tfserving (`curl` `ubuntu1.29` → `ubuntu1.30`) | re-pinned to the exact current version (`apt-cache policy` at the FROM digest) |
| CRITICAL CVE, blocking scan | flink, flink-beam | Iceberg 1.11.0 → **1.12.0** (`iceberg-aws-bundle` shades netty 4.2.18) |
| | hadoop, yarn-bridge | AWS SDK `bundle` 2.35.4 → 2.55.10; netty 4.1.127 → 4.1.139 and bouncycastle 1.82 → 1.86 jars replaced identically (`replacements.sha256`), then kafka-clients 3.9.0 → 4.2.2 (2026-12-27); "catalog" webapp and timeline v2 (YARN servers) removed |
| | beam-java | `netty-bom` 4.1.132 → 4.1.139 (`lib.sha256` updated) |
| | pulsar | base 4.0.13 → **4.0.14** (netty, async-http-client, bcprov fixed upstream) |
| | code-server | base 4.138.0 → **4.141.0** (proxy-addr); `fixuid` removed (Go 1.20); `shell-quote` 1.11.0 placed in VS Code (sha256); openssh-client: dated exception |
| | superset | PyJWT 2.14.0 in the venv (hashed wheel, `pip check`); `linux-libc-dev` purged (headers) |
| | mxnet | `libgnutls30`, `libssl3`, `openssl` upgraded to the current Debian 12 version (frozen python:3.8 base) |
| | beam-python, knime, jvm-builder | **dated exceptions** (30 days, restricted by path): no fixed version installable — "fat" Beam job server (2.77.0 still on netty 4.1.133), KNIME 5.8.4 frozen, build repository imposed by the lowcode pom |
| Tekton OOM | jupyter (`sbom`, syft) | limit of the `sbom` step of `graal-supply-chain` 4Gi → 8Gi (LimitRange ceiling) |
| | jvm-builder (`build-and-push`, Kaniko already at 8Gi) | the bootstrap RUN split in two (download, then compilation): OOM reproduced outside the cluster with Kaniko v1.23.2 under 8 GB, gone after the split |

Deliberately not touched: `pytorch-gpu` and `tensorflow-gpu` (stale curl too).

## Off Debian 12 (2026-12-31)

Debian 12 has no fix for `libsqlite3-0` (CVE-2025-7458, CRITICAL) nor for `zlib1g` (CVE-2023-45853,
CRITICAL for scanners; Debian does not build the affected part). Their dated exceptions ran out on
2026-12-31: instead of renewing them, every image that runs on Debian 12 moves to Debian 13.

| Image | Change |
|---|---|
| python, sas, polars-duckdb, beam-python, flink-beam | `python:3.11-slim-trixie`, same digest for the five; same Python |
| edge-agent (`devices/agent`) | `python:3.12-slim-trixie` |
| superset | every tag of 6.1.0 is on Debian 12: `/app` of the official image is laid on `python:3.10-slim-trixie` |
| mxnet | Python 3.8 has no image on Debian 13: `/usr/local` of the last official one is laid on the base of `python` |

The same scan now flags the brotli decoder inside `pyarrow` (CVE-2026-111497, CRITICAL): python, sas, beam-python and
flink-beam move to 26.0.1, the only fixed version. The two Beam images go past the bound of apache-beam 2.76.0
(`pyarrow<26`), like pillow before; Beam 2.79.0 accepts it, and `beam-python/smoke.sh` writes and reads Parquet.

`superset` keeps `pyarrow` 16.1.0 under a dated exception (2027-03-31): Superset 6.1.0 requires `<19`, and 26.0.1
has no wheel for Python 3.10. `yarn-bridge` still takes its Python 3.11 from the Debian 12 image: it copies the interpreter alone onto
Ubuntu 24.04, no Debian package, and an interpreter built for an older glibc runs there.

**`pyarrow` in the other images (2026-12-31)**: dask, ray, python-ml, mlserver, mlflow and jupyter move to 26.0.1 as
well; every package that bounds it accepts it. In jupyter the wheel replaces the conda package of the base. mlserver
also goes back to `orjson` 3.10.5 (CVE-2026-120506, like corpus). `spark-py` keeps 25.0.1: its Python is 3.10, for
which 26.0.1 has no wheel; it has a dated exception (2027-03-31).

**Eight more images whose next build would have been refused (2026-12-31)**:

| Image | Fix |
|---|---|
| dlt | `orjson` 3.13.0 → 3.10.5 (CVE-2026-120506; 3.10.6 to 3.13.0 are affected, no fixed version) |
| airflow, dbt | `orjson` left out, as in jupyter: trino refuses what is older than 3.11.0 and falls back to `json`; `pip check` expects that one line |
| trino, polaris, polaris-admin-tool | `brotli4j` 1.23.0 → 1.24.0, its native libraries with it (GHSA-x524-jrqf-vwq6), SHA-256 checked |
| grafana | 13.2.2 → 13.2.9 (grpc-gateway, CVE-2026-37236) |
| code-server | 4.141.0 → 4.151.0 (cross-spawn, CVE-2026-137199); `shell-quote` is no longer replaced, the base ships a fixed one |

**Follow-up the same day (branch `fix/exceptions-expirantes`)** — each image: `docker build`,
`smoke.sh` and Trivy 0 CRITICAL; Kaniko v1.23.2 replayed outside the cluster for the last two rows:

| Image | Fix |
|---|---|
| zeppelin | curl re-pinned; mina-core 2.0.7 → 2.0.31, bouncycastle 1.80 → 1.86, jersey 3.1.9 → 3.1.10 replaced in `lib/` (`replacements.sha256`); dated exceptions for jackson-mapper-asl 1.9.13 (no fix; jar removed from the image on 2026-11-11, exception lifted) and jinjava 2.4.0 merged into the sh interpreter |
| jvm-builder | the lowcode Flink template no longer pulls `hadoop-client`, `hadoop-aws` or `flink-test-utils` (generated code: Table API only): `repo.sha256` regenerated, 2468 → 2057 files, image 1.67 → 0.83 GB; netty 4.1.127, AWS SDK, bcprov, ZooKeeper exceptions removed. A Flink S3 job GENERATED by lowcode compiles offline in the image (`--network none`, RO root, uid 10001) |
| hadoop | Kaniko OOM (PipelineRun runtime-hadoop-fhkpl, after #109): a single step, the slimmed and fixed archive in one layer, the AWS SDK (720 MB) alone in its own. Before: OOMKilled under 8 GB; after: OK under 6 GB |
| yarn-bridge | same remedy (Hadoop RUNs identical to hadoop); the compilation step extracts only the jars from the archive |

## eMudhra roots removed from Java stores (CVE-2026-114820, 2026-11-11)

CVE-2026-114820 (CVSS 9.1, OpenJDK advisory of 2026-10-24, JDK-8395690): the keys of eight eMudhra
intermediates are compromised; any JVM that trusts the emSign roots accepts a forged certificate.
Affected versions: ≤ 27.0.1.0.2, 25.0.5.0.2, 21.0.13.0.2, 17.0.21.0.2, 11.0.32.1, 8u504 — hence ALL
the JREs of this folder. **trivy does not see a JRE installed from an archive** (Temurin, Zulu, Corretto, JRE
shipped by KNIME): no report flagged it. Action from https://openjdk.org/emudhra, same recipe
as `backend/Dockerfile` (#801), in each affected Dockerfile: removal **by pattern** (alias OR
subject `emudhra|emsign|AAA Certificate Services` — aliases differ from one JRE to another:
`cn_emsign_root_ca__g1,…[jdk]` in Temurin 17+, `cn=emsign_root_ca_-_g1,…` in Temurin 11,
`emsignrootcag1 [jdk]` in Corretto, `_,cin,…cnemsign_root_ca__g1 [jdk]` in the JRE of KNIME),
then a **guard**: the build fails if the store is unreadable or if an entry remains in it. Root for the
duration of the `RUN`, the original `USER` afterwards. To be removed image by image when its JRE carries JDK-8395690.

Inventory measured in the images **pinned** by `deploy/graal/values*.yaml` (Harbor
`graal-runtime`, pulled on 2026-11-11; "store" = the `cacerts` actually opened by the JVM,
link resolved; no `-Djavax.net.ssl.trustStore` set by an image or by the chart). The recipe was
first replayed INSIDE each of the 22 pinned images (`docker run --user 0`, guard OK, counts
below), then each modified Dockerfile built (Docker 29.8.2, local cache: the upstream layers
and their apt/apk pins were NOT removed) and run through its `smoke.sh`:

| Image | JRE (pinned) | Store(s) | Entries before → after | Local proof (2026-11-11) |
|---|---|---|---|---|
| `jvm` | Temurin 21.0.12.1+1 | `/opt/java/openjdk/lib/security/cacerts` | 118 (4 emSign) → 114 | `docker build` (guard passed) → 114, 0 eMudhra; `smoke.sh` OK |
| `liquibase` | Temurin 21.0.12.1+1 | same | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK |
| `beam-java` | Temurin 17.0.20.1+1 | same | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK |
| `beam-python` (two pins) | Temurin 17.0.20.1+1 (copied from `eclipse-temurin`, removal in the `jre` stage) | same | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK |
| `flink` | Temurin 17.0.20.1+1 (`flink` base) | same | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK |
| `flink-beam` | Temurin 17.0.20.1+1 (`jre` stage; the JRE of the flink base is not copied) | same | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK (with the rebuilt flink and beam-python) |
| `kafka` | Temurin 21.0.11+10 (`apache/kafka` base, Alpine) | same | 144 (4) → 140 | `docker build` → 140, 0; `smoke.sh` OK |
| `spark-py` | Temurin 17.0.19+10 (`apache/spark` base) | same | 144 (4) → 140 | `docker build` → 140, 0; `smoke.sh` OK |
| `hadoop` | Temurin 11.0.32.1+1 | same | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK |
| `yarn-bridge` (two pins) | Temurin 11.0.32.1+1 | same | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK |
| `zeppelin` | Temurin 11.0.32.1+1 | same | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK |
| `metabase` | Temurin 25.0.4+7 (base, Alpine) | JRE **and** `/etc/ssl/certs/java/cacerts` (Alpine) | 118 (4) → 114; 123 (4) → 119 | `docker build` → 114 and 119, 0; `smoke.sh` OK |
| `pulsar` | Amazon Corretto 21.0.12.12.1 (`/opt/jvm`) | `/opt/jvm/lib/security/cacerts` | 160 (7 emSign + AAA) → 152 | `docker build` → 152, 0; `smoke.sh` OK |
| `knime` (two pins) | Temurin 17.0.5+8 shipped by KNIME (`org.knime.binary.jre…17.0.5.20221116/jre`, removal in the `fetch` stage) | its `lib/security/cacerts` | 144 (4 emSign + AAA) → 139 | full `docker build` **failed, unrelated**: `ca-certificates=20260816ubuntu0.24.04.1` no longer exists (Ubuntu publishes `…24.04.2`, system store, dealt with separately). Minimal proof: pinned knime image + the exact `RUN` of the Dockerfile → 139, 0; `smoke.sh` OK |
| `trino` (platform) | Temurin 25.0.3+9 from upstream (`/usr/lib/jvm/jdk-25.0.3+9`) | JDK **and** `/etc/pki/ca-trust/extracted/java/cacerts` (UBI) | 144 (4) → 140; 146 (4) → 142 | `docker build` (`BASE=trinodb/trino@sha256:db58cc93…`) → 140 and 142, 0; `smoke.sh` OK |
| `jvm-builder` (never published) | Temurin 17.0.20.1+1 (`maven:3.9.16-eclipse-temurin-17-noble` base) | `/opt/java/openjdk/lib/security/cacerts` | 118 (4) → 114 | `docker build` → 114, 0; `smoke.sh` OK |
| `torchserve` | pinned: `openjdk-21-jre-headless` Debian 21.0.13+9 (`/etc/ssl/certs/java/cacerts`, 150 including 4 emSign + AAA); current Dockerfile (#799): Zulu 21.0.13.0.3 | Zulu archive: 106 entries, **0** eMudhra, 0 AAA (read in the verified archive) | — (Dockerfile not modified) | the pin of `deploy/graal` still points to the image from BEFORE #799 |

Without a JVM (nothing to do): airflow, code-server, dask, dbt, dlt, edge-registry, grafana, hadoop-assess,
image-builder, jupyter, kdc, llm-cpu, lowcode, mlflow, mlserver, mxnet, polars-duckdb, python,
python-ml, ray, sas, superset, tfserving, toolbox, unit-guard (and the two GPU images, private, not
pulled: no JRE in their Dockerfile). `rstudio` carries an `/etc/ssl/certs/java/cacerts` (121
entries including 4 emSign) **without any JVM**: orphan store, left as is.

Outside this action: the SYSTEM store (`/usr/share/ca-certificates`, `/etc/ssl/certs`,
CVE-2026-114406) is dealt with separately. Consequence for `kafka`: its entrypoint keeps
Temurin's `/__cacert_entrypoint.sh`, which, IF `USE_SYSTEM_CA_CERTS` is set, copies the system
store into the JVM's (not set by the chart).

⚠️ "AAA Certificate Services" (Comodo, ancestor of USERTrust) is removed along with the emSign roots,
as in graal-api: present in pulsar (Corretto) and knime, absent from recent Temurin. The self-signed
USERTrust roots remain in these stores; a chain that had ONLY AAA as anchor would now
fail (effect on a real Sectigo server NOT measured).

## `graal` Iceberg catalog by name (lot 0, 2026-10-19)

All engines read and write the tables of the tenant's `graal` Iceberg catalog **by their
name**, without an S3 path or key. The configuration does not come from the images but from the **run**: the init container
`pull-secrets-and-files` writes the single source `/workspace/secrets/iceberg.json` (address of graal-api's
REST facade + token OF THE RUN, ADR 0029; `properties` = Iceberg REST catalog properties) and its
translations, generated by `jq` (`catalog/spark.conf`, `catalog/.pyiceberg.yaml`, `catalog/flink.sql`).
Details, proofs and limits: `docs/handoff/catalogue-moteurs.md`.

| Engine (image) | What the run sets | Usage |
|---|---|---|
| Local and distributed Spark (`spark-py`), hive, sqoop | `--conf spark.sql.catalog.graal.*`, `spark.sql.defaultCatalog=graal`, Iceberg extensions, `default-namespace` = tenant schema (driver AND executors) | `spark.table("ventes")`, `df.writeTo("ventes").append()`, `spark.sql("SELECT … FROM ventes")` |
| Python, notebook (`python`, `jupyter`), dask, ray, dbt | `PYICEBERG_HOME` (`.pyiceberg.yaml`, `default-catalog: graal`; the token stays in a 0600 file), `graal` module on `PYTHONPATH` | `graal.read_table("ventes")`, `graal.write_table(df, "ventes")`, `graal.read_table_dask("ventes")`, `pyiceberg.catalog.load_catalog()` |
| Flink (`flink`) | `GRAAL_FLINK_CATALOG_SQL` (`CREATE CATALOG graal WITH (…)`) | `tEnv.executeSql(Files.readString(Path.of(System.getenv("GRAAL_FLINK_CATALOG_SQL"))))` then `tEnv.useCatalog("graal")` |

Images that ship pyiceberg **0.12.0** and its remote signing fix
(`patch_pyiceberg_signer.py`, proven at build by `test_signer_race.py`, identical copies): `python`,
`spark-py`, `sas`, **`dask`, `ray`, `jupyter`** (these three since 2026-10-19). Flink
and Spark: Iceberg **1.12.0** since 2026-12-27 (1.11.0, the version of Trino 483, shades httpclient5 5.6.1:
CVE-2026-71290, CRITICAL). Without pyiceberg:
`python-ml` (tensorflow, pytorch, xgboost: the `graal` module is written there but `catalog()` raises
`ImportError`), `mxnet`, `rstudio`, `code-server`.

## Image table

License: only what is **not** Apache/MIT/BSD (details in "Licenses to know
about"). "—" = nothing to report beyond the OS packages.

| Image (folder:tag) | Logical name (§3.27) | Pinned base | uid:gid | Size | Smoke | License to report | Status |
|---|---|---|---|---|---|---|---|
| `toolbox:3.21` | `toolbox`, `bash` | `alpine:3.21` (3.21.8) | 10001:10001 | 193 MB | OK, 23/23 (re-tested): jq, frozen rootfs, runtime `bash` §3.2, init `unseal` §6.4 against a fake graal-api, `tini-static` and `busybox.static` launched in a foreign image (SIGTERM → 143) | bash GPL-3.0; **busybox-static GPL-2.0-only, copied into the pods**; ca-certificates MPL-2.0 | done |
| `kdc:1.21.3` | a tenant's managed KDC (ADR 0114 revised) | `alpine:3.21` (3.21.8) | 10001:10001 | 20 MB | OK (2026-11-08, `runtime-images/kdc/smoke.sh`, 8/8): `--read-only`, `--cap-drop=ALL`, kinit with derived password, service ticket with kvno, derived keytab accepted, identical database after restart, two isolated realms, reserved principal refused; **PKINIT (KG2a, 2026-11-08, 16/16)**: `krb5-pkinit=1.21.3-r0`, `GRAAL_KDC_PKINIT=1`, authority derived in the pod, `sso` principal without key, `kinit -X` proven by `KdcPkinitTest` | MIT krb5; bash GPL-3.0; openssl Apache-2.0 | done (local) — not published |
| `python:3.11` | `python` | `python:3.11-slim-trixie` | 10001:10001 | 688 MB | OK, 16/16 (hashed pip lock): pyiceberg writes then re-reads a v2 table, MLflow (metric, reloaded pyfunc model), wheel installed offline with `pip3 install --user` on a frozen rootfs, bare `pip3 install` on a writable rootfs | Python PSF-2.0; certifi MPL-2.0 | done |
| `spark-py:3.5.9` | `spark` | `apache/spark:3.5.9-java17-python3` | 10001:10001 | 1.77 GB | OK, 20/20 (pip lock, tini and curl verified at build): `spark-submit --master local[2]`, Iceberg 1.11.0 table written and re-read, `S3AFileSystem` loaded, `toPandas()` | OpenJDK GPL-2.0-CE; jars of the Spark distribution (EPL, CDDL) not re-audited | done |
| `lowcode:3.21` | `lowcode` | `alpine:3.21` (3.21.8) | 10001:10001 | 16.7 MB | OK, 16/16 (re-tested): init §3.4 against a fake graal-api (`GET runs/self/code`, unzip, bad token → 22, booby-trapped archive confined to `/workspace`) | bash GPL-3.0; busybox GPL-2.0-only | done |
| `unit-guard:1.39.1` | `unit-guard` | `debian:trixie-slim` + binary from `envoyproxy/envoy:v1.39.1` | 10001:10001 | 201 MB | OK, 22/22 (re-tested): without JWT 401, valid JWT 200 (identity = `sub`), forged header overwritten, wrong audience 403, expired or other key 401, admin unreachable | ca-certificates MPL-2.0 | done |
| `jupyter:2026-09-21` | `jupyter` | `quay.io/jupyter/scipy-notebook:2026-09-21` | 10001:100 | 5.86 GB | OK, 4/4 steps: uid 10001 gid 100, tini PID 1, RO root, kernel (2x+1 = 21, duckdb, MLflow), server §4.2 on 127.0.0.1:8888, HTTP 200 | — | done |
| `code-server:4.151.0` | `code-server` | `codercom/code-server:4.151.0` (Debian 13) | 10001:10001 | 1.08 GB | OK, 3/3 steps: uid 10001:10001, tini PID 1, without sudo or setuid `fixuid`, RO root, 127.0.0.1:8080, `/healthz` and editor HTTP 200 (command §4.2 and legacy args) | — | done |
| `jvm:21` | `jvm` | `eclipse-temurin:21.0.12.1_1-jre-noble` | 10001:10001 | 290 MB | OK, 9/9 steps (re-tested): parallel computation, heap at 70% under `--memory=512m`, Apache Pekko ActorSystem 1.7.0, SIGTERM → shutdown hook and 143 | OpenJDK GPL-2.0-CE | done |
| `flink:1.20.5` | `flink` | `flink:1.20.5-scala_2.12-java17` | 10001:10001 (installation owned by 9999, read-only) | 996 MB | OK, 6/6 steps (re-tested): WordCount `-t local` on a frozen rootfs; jobmanager + taskmanager, Iceberg table written and re-read in SQL; S3 plugin loaded | OpenJDK GPL-2.0-CE | done |
| `flink-beam:1.20.5-beam2.76.0` | `flink-beam` | `python:3.11-slim-trixie` + `/opt/flink`, JRE 17, `boot` from `apache/beam_python3.11_sdk:2.76.0` | 10001:10001 | 1.5 GB | OK, 4/4 steps: DirectRunner in the image; `flink` jobmanager + `flink-beam` taskmanager + `beam-python` driver, PROCESS harness through `boot` under 10001, wordcount (be 3, to 3), job FINISHED | certifi MPL-2.0; OpenJDK GPL-2.0-CE | done |
| `hadoop:3.4.3` | `hadoop` | `eclipse-temurin:11.0.32.1_1-jre-noble` | 10001:10001 | 1.52 GB | OK, 5/5 steps: `hadoop version`, sqoop absent, `hadoop fs` on a frozen rootfs, local MapReduce wordcount, S3A loaded (expected failure in the AWS SDK v2, network cut) | jersey CDDL/GPL-2.0-CPE, jetty EPL (shipped by Hadoop); OpenJDK | done |
| `sas:1.0.0` | `sas` | `python:3.11-slim-trixie` (pinned digest) | 10001:10001 | 685 MB | OK (`smoke.sh`, 10 checks including codes 2 and 3); corpus of 115 programs with expected outputs replayed AT BUILD (a divergence fails the build) | pandas, DuckDB, sqlglot, pyarrow: BSD/MIT/Apache; psycopg2 LGPL (dynamically linked) | done (L12, 2026-10-10) |
| `yarn-bridge:1.0.0` | `yarn-bridge` | `eclipse-temurin:11` JRE (Hadoop fetch stage copied from `hadoop/`) | 10001:10001 | 1.52 GB | OK (`smoke.sh`): uid, tini, Hadoop 3.4.3, key too short → code 2, listening on 8032/10020 on a frozen rootfs, stock client without token refused, without key every call refused | those of `hadoop:3.4.3` | done (L12, 2026-10-11) |
| `liquibase:4.33.0` | `liquibase` | `eclipse-temurin:21.0.12.1_1-jre-noble` | 10001:10001 | 299 MB | OK, 5/5 steps (+ `git` and `jq` since 2026-10-06: the `database-migration.run.sh` script clones the repository and reads the token; the image published at SHA 9ff29ca0 does not have them): `--version` with network cut, `update` on in-memory H2 (Run: 2) through `--defaults-file` and an H2 driver outside the image, H2 file + `history`, PostgreSQL and MariaDB drivers loaded | **mariadb-java-client LGPL-2.1**; jaxb-api CDDL-1.1/GPL-2.0-CPE | done |
| `beam-java:2.76.0` | `beam-java` | `eclipse-temurin:17.0.20.1_1-jre-noble` | 10001:10001 | 467 MB | OK, 5/5 steps: identity, tini, curl, JRE 17; pipeline compiled outside the image then DirectRunner, and FlinkRunner on a local Flink 1.20 mini-cluster; `lib.sha256` (247 jars) exact at build | junit 4.13.2 EPL-1.0; javax.annotation-api CDDL-1.1/GPL-2.0-CPE | done |
| `beam-python:2.76.0` | `beam-python` | `python:3.11-slim-trixie` + JRE 17 | 10001:10001 | 1.2 GB | OK, 4/4 steps: identity, tini, curl, versions; DirectRunner multi_processing; FlinkRunner with the preloaded job server, embedded Flink, network cut | certifi MPL-2.0; OpenJDK GPL-2.0-CE | done |
| `polars-duckdb:1.0.0` | `polars-duckdb` (low-code `polars` and `duckdb`) | `python:3.11-slim-trixie` (digest of `python`) | 10001:10001 | 428 MB (package layer: 293 MB) | OK, 12/12 (2026-10-27): identity, tini PID 1 and code relayed, curl, polars 1.44.2 + duckdb 1.5.6 + httpfs LOADED off network; a DAG exported by the engine (CSV → filter → aggregation → CSV and Parquet) launched like a run (`pip3 install --no-index`, `python3 src/code.py`) in Polars AND in DuckDB, on local CSV (`--network none`) then on MinIO (read, CSV write and Parquet re-read), no key in the archive | — | done (local); CI publication to do |
| `jvm-builder:17` | `jvm-builder` | `maven:3.9.16-eclipse-temurin-17-noble` | 10001:10001 | 1.67 GB | OK, 5/5 steps: compiles `lowcode-flink` and the Beam pipeline OFFLINE on a frozen rootfs, DirectRunner, then the lowcode jar runs on `flink:1.20.5` (be 2, to 2) | mixed offline repository (EPL, CDDL, LGPL), used only for the build | done |
| `knime:5.8.4` | `knime` | `ubuntu:24.04` | 10001:10001 | 1.4 GB | OK, 4/4 steps: identity, tini, curl, `knime.ini`; without a workflow: code 2 "No workflow file or directory given"; example workflow "CountIf and SumIf" executed in batch, code 0, RO root, network cut | **GPLv3 (+ § 7 permissions) and EPL**; **FROZEN** version (5.8, last with batch) | done |
| `dask:2026.8.0` | `dask` | `python:3.12-slim-trixie` | 10001:10001 | 572 MB | OK, 7/7 (re-tested): 2-process LocalCluster, scheduler + 2 workers, `Client()` reads `DASK_SCHEDULER_ADDRESS`, dashboard 200 | — | done |
| `ray:2.58.0` | `ray` | `python:3.12-slim-trixie` | 10001:10001 | 475 MB | OK, 7/7 (re-tested): 100 tasks and one actor; `ray start --head`, `/api/version` 200, `ray job submit` | certifi MPL-2.0 | done |
| `python-ml:2026-09-28` | `python-ml` (`tensorflow`, `pytorch`, `xgboost`) | `python:3.12-slim-trixie` | 10001:10001 | 3.24 GB | OK, 7/7 (re-tested): one training per framework (TF 2.21, torch 2.13 cpu, xgboost 3.3, LightGBM, sklearn), MLflow; `torchrun` gloo with 2 nodes, Rabit tracker with 2 workers, frozen rootfs | certifi MPL-2.0 | done |
| `pytorch-gpu:2026-09-28` | GPU variant of `pytorch`, `xgboost` | `nvidia/cuda:12.9.1-base-ubuntu24.04` | 10001:10001 | 8.97 GB | OK, 7/7 without GPU: torch 2.13.0+cu129 (sm_75…sm_120), triton 3.7.1 loaded, xgboost CUDA, torchrun gloo 2 nodes, Rabit tracker, frozen rootfs; TensorFlow ABSENT (verified). Real GPU pass OK: sm_120, regression and cuDNN convolution, `torch.compile` (triton), xgboost `device=cuda` | **proprietary NVIDIA** (CUDA EULA, cuDNN SLA, Deep Learning Container License); license accepted by Vincent on 2026-10-23, published in the PRIVATE Harbor project `graal-runtime-gpu` only (no public redistribution) | done |
| `tensorflow-gpu:2026-09-28` | GPU variant of `tensorflow` | `nvidia/cuda:12.9.1-base-ubuntu24.04` | 10001:10001 | 7.67 GB | OK, 7/7 without GPU: TensorFlow 2.21.0 CUDA 12.5.1 / cuDNN 9, xgboost CUDA, Rabit tracker, frozen rootfs; torch and triton ABSENT (verified). Real GPU pass OK: 2 GPUs seen, regression and Conv2D on GPU (sm_120 through JIT of the PTX, 16.6 s), xgboost `device=cuda` | **proprietary NVIDIA** (same); PRIVATE project `graal-runtime-gpu` (same) | done |
| `mxnet:1.9.1` | `mxnet` | Python 3.8 of `python:3.8-slim-bookworm` on `python:3.11-slim-trixie` | 10001:10001 | 409 MB | OK, 7/7 (re-tested): gluon training; ps-lite `dist_sync` scheduler + server + worker | libgfortran, libgomp, libquadmath GPL-3 + GCC RLE; certifi MPL-2.0 | done, **FROZEN** |
| `dbt:1.11.15` | `dbt` | `python:3.12-slim-trixie` | 10001:10001 | 280 MB | OK, 7/7 (re-tested) with `--network none`: `dbt parse`/`ls` on trino (jwt) and postgres targets | **psycopg2-binary LGPL-3.0**; text-unidecode Artistic/GPL-2+; MPL-2.0 (certifi, pathspec, orjson) | done |
| `airflow:3.3.2` | `airflow` | `python:3.12-slim-trixie` | 10001:10001 | 610 MB | OK, 7/7 (re-tested): `airflow db migrate` (SQLite in `/tmp`) then `airflow dags test` of an example DAG | text-unidecode Artistic/GPL-2+; MPL-2.0 | done |
| `hadoop-assess:0.1.0` | `hadoop-assess` (ADR 0105, lot H6) | `python:3.12-slim-trixie` | 10001:10001 | 199 MB | OK, 4/4 on 2026-10-29: identity, tini, curl 8.14.1 with SPNEGO, complete assessment of a fake cluster (RM, JobHistory, Oozie, WebHDFS, Ranger) INSIDE the container with `--read-only`, missing configuration → code 2; pytest 17/0 outside the image | no pip dependency (standard library); curl MIT | done (built locally; publication by CI at merge) |
| `dlt:1.29.1` | `dlt` (ADR 0110) | `python:3.12-slim-trixie` | 10001:10001 | 623 MB | OK, 7/7 on 2026-11-05: identity, tini, curl and git, code relayed, `git clone` with `--read-only`, real dlt pipeline to DuckDB (100 rows, trace read) without network, imports psycopg/httpx/cryptography/openpyxl, SIGTERM |
| `corpus:1.0.0` | `dlt` (pipeline `pipelines/corpus`, large document corpus) | `python:3.12-slim-trixie` | 10001:10001 | 871 MB | OK, 7/7 steps (2026-12-13, without network, all capabilities dropped): identity, tini PID 1, curl and git; imports; HTML and docx converted on a frozen rootfs; tesseract 5.5.5 with `fra` and `eng`; real OCR of a page written to PNG and TIFF, read back identically (text without accents: Pillow's embedded font does not draw them); 50-row dlt pipeline to Parquet. Trivy 0.75.0 scan: CRITICAL 0. **tesseract is compiled** (`tesseract` stage of the Dockerfile, source pinned by sha256) without libarchive or libcurl: the Debian package pulled libxml2 2.9.14 (CVE-2026-6653, CRITICAL, without a Debian fix). `requirements.lock` (81 packages): `pip check` at build; `pipelines/corpus` suite on these versions, outside the image, on 2026-12-12: 194 passed, 1 skipped (`test_live`, without a real service) | MarkItDown 0.1.10 (MIT); tesseract 5.5.5 and its fra, eng and osd data (Apache-2.0); leptonica (BSD-2); pypdfium2 (Apache-2.0/BSD-3); licenses of the 81 packages of the lock: inventory of 2026-12-12 ("Licenses to know about") | done (local and CI, 2026-12-13) |
| `kafka:4.3.2` | `kafka` | `apache/kafka:4.3.2` (Alpine 3.23, JRE 21) | 10001:10001 | 443 MB | OK, 3/3 steps (re-tested): combined KRaft node, topic created, message produced and consumed, frozen rootfs | OpenJDK GPL-2.0-CE | done |
| `pulsar:4.0.14` | `pulsar` | `apachepulsar/pulsar:4.0.14` (LTS 4.0, since 2026-10-15) | 10001:10001 | 465 MB | OK, 4/4 steps (re-tested): standalone, round-trip message; `functions localrun` in a 2nd container (`msg` → `msg!`) | OpenJDK GPL-2.0-CE | done |
| `mlserver:1.7.1` | `mlserver` | `python:3.12-slim-trixie` | 10001:10001 | 1.48 GB | OK, 5/5 steps (uvloop 0.21.0, hashed lock): RO root, listening on 127.0.0.1 only (8080, 8081, 8082), V2 inference x=10 → 21.0 | — (`mlserver-alibi-*` runtimes under BSL excluded; `nvidia-nccl-cu13`: BSD-3, verified) | done |
| `tfserving:2.20.0` | `tfserving` | `tensorflow/serving:2.20.0` (Ubuntu 22.04) | 10001:10001 | 821 MB | OK, 5/5 steps: RO root, REST prediction [2.5, 3.0, 4.5]; REST on 0.0.0.0:8080 (no address option), gRPC on a UNIX socket, `--port=0` accepted | — | done |
| `torchserve:0.12.0` | `torchserve` | `python:3.12-slim-trixie` + Temurin JRE 21 (archive pinned by sha256, `/opt/java/zulu21`) | 10001:10001 | 1.25 GB | OK, 5/5 steps (replayed on 2026-11-11, Zulu JRE 21.0.13.0.3): `/ping` Healthy, x=10 → 21.0, the five ports on 127.0.0.1 | OpenJDK GPL-2.0-CE (Zulu CA); project **archived** | done |
| `rstudio:4.6.1` | `rstudio` | `rocker/rstudio:4.6.1` (Ubuntu 24.04) | 10001:10001 | 3.37 GB | OK: Rscript 42, `rserver` NON-ROOT on 127.0.0.1:8787 by default, **never without authentication** (2026-10-02, ADR 0028: startup refused without `GRAAL_TOOL_CREDENTIAL`, sign-in required, wrong password refused, `graal-auth-helper`), real `client_init`, rsession under uid 10001 — non-root **proven** | **AGPL-3.0** (RStudio Server); R GPL-2\|3; pandoc GPL-2 | done |
| `superset:6.1.0` | `superset` | `/app` of `apache/superset:6.1.0` on `python:3.10-slim-trixie` | 10001:10001 | 870 MB | OK, 4/4 steps: gunicorn on 127.0.0.1:8088, `/health` 200, 401 without header, `X-Graal-User: alice` → alice session (AUTH_REMOTE_USER) | — | done |
| `metabase:0.63.18.2` | `metabase` | `metabase/metabase:v0.63.18.2` (Alpine 3.24, JRE 25) | 10001:10001 | 1.03 GB | OK, 4/4 steps: 127.0.0.1:3000, `/api/health` ok, local account bootstrapped by `/api/setup` | **AGPL-3.0** | done |
| `grafana:13.2.9` | `grafana` | `grafana/grafana:13.2.9` (Alpine 3.24) | 10001:10001 | 1.4 GB | OK, 4/4 steps: 127.0.0.1:3000, `/api/health` 200, native JWT (1 accepted; without token, other audience, expired: 401) | **AGPL-3.0** | done |
| `zeppelin:0.12.1` | `zeppelin` | `eclipse-temurin:11-jre-noble` + netinst archive (sha512) | 10001:10001 | 542 MB | OK, 4/4 steps: 127.0.0.1:8080, `%sh` and `%python` = 42 locally; interpreters alive, 5 listening sockets, ALL on the loopback (before the fix: 3 on `[::]`, 1 on the container's IP) | — | done |
| `mlflow:3.16.1` | — (**platform service**, not a `graal-run` workload: `mlflow` component of `deploy/graal`, reached by graal-api only) | `python:3.12-slim-trixie` | 10001:10001 | 948 MB | OK on 2026-09-30: uid 10001, tini PID 1, RO root; real PostgreSQL 16 store through `PGPASSWORD` (absent from the 15 command lines), empty database initialized, experiment + run + parameter + metric + served artifact (`mlflow-artifacts:/`) read back; restart: `mlflow db upgrade` run, experiment read back | **psycopg / psycopg-binary LGPL-3.0** (embedded libpq) | done |

### `FROM` digests (read on 2026-09-28)

| Digest | Tag | Used by |
|---|---|---|
| `alpine@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507` | `3.21` | toolbox, lowcode, kdc |
| `python@sha256:460ebf263e489b10d56154d7e3f4380623a3dbbb28c1c71d49a0a9766864801d` | `3.11-slim-trixie` (2026-12-31) | python, sas, polars-duckdb, beam-python, flink-beam, mxnet |
| `python@sha256:6ff506466f8b1e981719b468cc0023b8ef000b983cdec0eafe119d01f379e31d` | `3.10-slim-trixie` (2026-12-31) | superset |
| `python@sha256:a36c24f9cbdf4fd0f52d67f0823eeac19c2028c637cecc392d97f980d4fec56b` | `3.11-slim-bookworm` | yarn-bridge (interpreter only) |
| `python@sha256:f77ac9e44ae96ef2c90b8053ea08c31f8be030f824196b0ae4db6d462c84e51f` | `3.12-slim-trixie` | dask, ray, python-ml, dbt, airflow, mlserver, torchserve, mlflow, hadoop-assess, dlt, corpus |
| `python@sha256:1d52838af602b4b5a831beb13a0e4d073280665ea7be7f69ce2382f29c5a613f` | `3.8-slim-bookworm` | mxnet (`/usr/local` only) |
| `apache/spark@sha256:f3d6eaa8bab8ec2e38f3c3918a5b2f8b253c95bcb19f9e87ad0e0cdacf9df2d5` | `3.5.9-java17-python3` | spark-py (replaces `3.5.9-python3@sha256:af02a459…`, Java 11) |
| `debian@sha256:a99cfc517144bc59b1978475ec53b46ecabec7e43635402ee5b77cc54cd1b20a` | `trixie-slim` | unit-guard |
| `envoyproxy/envoy@sha256:57e14a549d7bd43c8d3f6d03e8cfa653e037d4b38e133acd9b54f38c524401b4` | `v1.39.1` | unit-guard (`envoy` binary only) |
| `eclipse-temurin@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443` | `21.0.13.1_2-jre-noble` | jvm, liquibase |
| `eclipse-temurin@sha256:115348f555cbf3025f5e4815e942538d642038a74976b6236cd6130f3b039004` | `17.0.21.1_2-jre-noble` | beam-java, beam-python (JRE), flink-beam (JRE) |
| `eclipse-temurin@sha256:da2beedfcb6fddc2bddb6b34acdcda398ecd462171a7129e39dd6377a6668c61` | `11.0.33.1_1-jre-noble` | hadoop, yarn-bridge, zeppelin |
| `maven@sha256:f1ab639371711ac150c8e344bff7d39d8161c17a531b5dd653d3fa03af554807` | `3.9.16-eclipse-temurin-17-noble` | jvm-builder; resolution stage of liquibase and beam-java |
| `flink@sha256:b5f45470f4fb459b074e9da0ffe6ccf1f6b653d99b315a7b74563ceb5c2df2b8` | `1.20.5-scala_2.12-java17` | flink, flink-beam (`/opt/flink`) |
| `apache/beam_python3.11_sdk@sha256:e1964c6453c6412ee6228272fc09414a9d782fb8ccb7c475db06239f40e667e0` | `2.76.0` | flink-beam (`boot` binary only) |
| `ubuntu@sha256:008173c23f95b170204355c12626cb5a965d779a7e1283b09e9cffbb1bf33ca3` | `24.04` | knime |
| `nvidia/cuda@sha256:29e5e3425e2e0f5a4e97c9fb4695ba4887cd78210a43cf94c3bcafc6ab01c5e6` | `12.9.1-base-ubuntu24.04` | pytorch-gpu, tensorflow-gpu |
| `apache/kafka@sha256:852a0d49fc4e656b022e7f23785411802c9a088c78a7c5e39f33969de9c227a7` | `4.3.2` | kafka |
| `eclipse-temurin` (copied JDK/JRE, CVE-2026-114938, 2026-12-06) | `21.0.13.1_2-jre-alpine`, `21.0.13.1_2-jdk-alpine`, `21.0.13.1_2-jre`, `17.0.21.1_2-jdk`, `17.0.21.1_2-jre-noble`, `25.0.5.1_2-jre-alpine`, `25.0.5.1_2-jdk` | kafka, pulsar (`/opt/jvm`), torchserve, spark-py, knime (plugins' JRE), metabase, trino: upstream JDK replaced, version guard at build |
| `apachepulsar/pulsar@sha256:d404b4db9b809cd4e8b65fc2120a97dbc024c222fc2d53041d900c7d5a5f1f2d` | `4.0.14` (2026-10-15) | pulsar |
| `tensorflow/serving@sha256:8a208c2322975a1bf04d9c70f2138ef38517bca966d4bd7816ded34e0a9bb257` | `2.20.0` | tfserving |
| `rocker/rstudio@sha256:32446ec3971379748b66639b96e72caed30901f1ebd50b9a38e5ca30d930f6eb` | `4.6.1` | rstudio |
| `apache/superset@sha256:16b50bbef6648912a79e3293d418fefa743ce555d36c5af6b85d859119ed7f88` | `6.1.0` | superset (`/app` only) |
| `metabase/metabase@sha256:ca6d63cbedfd0a66a3c0239ac79a9df5f7ef3f2455027ab97e3bb26cbf281999` | `v0.63.18.2` | metabase |
| `grafana/grafana@sha256:94711c873c74528fde082ed745937deb3fbea9f281d4b5793368b259cd7c0e18` | `13.2.9` | grafana |
| `quay.io/jupyter/scipy-notebook@sha256:a8dd44932e91a6fa942c1b9976d0322302bfaf1d8c2f41b0bacc5f775cc94ce6` | `2026-11-02` (Ubuntu 26.04, since 2026-11-07) | jupyter |
| `codercom/code-server@sha256:b38b1610d4571f3d63ef45ee6382ec5737fc333224f3e2e5a10e53bcead028ea` | `4.151.0` (2026-12-31) | code-server |
| `nginxinc/nginx-unprivileged@sha256:0c79d56aee561a1d81c63f00eee5fb5fe29279560cdc55e91425133104c7fbe6` | `1.29.8-alpine` (since 2026-11-08; brotli-libs upgraded to 1.2.1-r0) | edge-registry (edge image relay, ADR 0099; replaces the byte-for-byte copy of upstream) |

All on Docker Hub except jupyter (quay.io): in CI, Kaniko pulls them through the Harbor
proxies (`--registry-map`, `kaniko-build` task of the catalog).

## Licenses to know about

Nothing under **BSL** or **FSL** in this folder; everything that would have brought them has been
ruled out (table "Ruled out because of their license"). The Harbor project `graal-runtime`
is **public**: pushing to it is distributing. Delivering graal on a customer's cluster
is too.

**AGPL-3.0 — images distributed separately, software NOT modified (non-blocking)**

| Image | Component | What was changed | Obligation |
|---|---|---|---|
| `grafana` | Grafana OSS 13.2.9 | uid, tini, data paths, telemetry off (variables) | provide the corresponding source: the upstream tag `v13.2.9` is enough, nothing is modified |
| `metabase` | Metabase OSS 0.63.18.2 | uid, tini, direct `java -jar` command, variables | same, tag `v0.63.18.2` |
| `rstudio` | RStudio Server (open source edition) 2026.09.0+174 | uid, tini, non-root startup (`rserver` options), two configuration files | same; R (GPL-2\|3) and pandoc (GPL-2) are also in the base |

The AGPL "contaminates" neither graal nor users' code: these are separate
programs, reached over HTTP. It would apply fully the day their code is MODIFIED
(a plugin compiled into it, a fix): these modifications would then have to be published
to the users of the workspace.

**GPL and strong copyleft**

| Image | Component | License | Remark |
|---|---|---|---|
| `knime` | KNIME Analytics Platform 5.8.4 (and its embedded JRE 17.0.5) | GPLv3 + additional permissions (§ 7), Eclipse platform under EPL | redistributed unmodified; only `knime.ini` is adjusted (five lines) |
| `toolbox` | `busybox-static` 1.37.0-r14 | **GPL-2.0-only** | the `graal-tools` init COPIES it into the pods of third-party images (§3.5): on a customer cluster, this is a distribution, with a source offer (Alpine aports, package `busybox` 1.37.0-r14) |
| `toolbox`, `lowcode` | bash | GPL-3.0 | OS package |
| `mxnet` | `libgfortran.so.3` (in the wheel), libgomp, libquadmath | GPL-3 + GCC Runtime Library Exception | exception: no obligation on linked code |
| all JVM images | OpenJDK (Temurin, Debian, Azul Zulu for torchserve) | GPL-2.0 + Classpath Exception | usual |
| all | Debian, Ubuntu, Alpine packages | OS licenses | usual |

**Weak copyleft, dual licenses**

- LGPL: `mariadb-java-client` 3.5.10 (LGPL-2.1, liquibase); `psycopg2-binary` 2.9.13
  (LGPL-3.0 with exceptions, dbt; the wheel embeds libpq and OpenSSL). Libraries
  used as is, replaceable: non-blocking.
- MPL-2.0 (per file): `certifi`, `ca-certificates`, `pathspec`, `orjson` (in part).
- CDDL / EPL: `jaxb-api` (liquibase), `javax.annotation-api` and `junit` 4.13.2
  (beam-java), jersey and jetty (hadoop), jars of the Spark distribution (spark-py, not
  re-audited).
- **`corpus`** (inventory of 2026-12-12 of the declared metadata of the 81 packages of `requirements.lock`, installed
  outside the image in a disposable venv; replayable with
  `<venv>/bin/python -I runtime-images/corpus/licenses.py` (the venv of `smoke-local.sh`); these are declarations, not a
  legal opinion): **79 permissive** (MIT, BSD, Apache-2.0, PSF, MIT-CMU, Zlib, 0BSD, CC0), **1 weak copyleft**,
  **1 ambiguous declaration**, **no declared strong copyleft**.
  - `certifi` 2026.11.20: MPL-2.0 (the `LICENSE` file carries the MPL 2.0 notice of the certificate bundle derived from Mozilla, without the full text).
  - `orjson` 3.10.5 (2026-12-27, instead of 3.13.0, CVE-2026-120506): `Apache-2.0 OR MIT`.
  - `python-dateutil` 2.9.0.post0: metadata "Dual License"; BSD and Apache classifiers; the `LICENSE` file
    is the Apache-2.0 text (the BSD notice appears there too). Permissive family in practice, not classified by the tool.
  - Embedded license texts that cite GPL/LGPL without the package's declared license being so: `numpy`
    (`libgfortran` of `libscipy_openblas`, GPL-3.0-or-later with GCC Runtime Library Exception), `lxml`
    (iconv LGPL-2.1, cited among the linked libraries), `pillow` (xz/liblzma: GPL/LGPL excerpts of the build,
    "none of these files end up in the binaries"), `gitdb` (`git` test data, GPL, not used),
    `pypdfium2` (PDFium dependencies listed in `BUILD_LICENSES`). Same situation as `mxnet` above:
    runtime exception or test files.
  - Neither the Debian packages (including the `tesseract-ocr-*` models, Apache-2.0), nor tesseract, compiled from its source
    (Apache-2.0) and linked to leptonica (BSD-2), are in this inventory.
- `text-unidecode` 1.3 (dbt, airflow): Artistic License **or** GPL-2+, at one's choice.
- PSF-2.0 (permissive): Python, `typing_extensions`, `aiohappyeyeballs`.
- The "BSL-1.0" seen in torch is the **Boost** Software License (permissive), not
  the Business Source License.

**Proprietary — accepted on 2026-10-23, published in PRIVATE only**

> 2026-11-15: Vincent's decision, these two recipes leave the PUBLIC tree (excluded by `dev/publication/publication.toml`) and will go into the future private repository `graalsystems/graal-distribution`, after license review: `reports/nvidia-licenses.md`. Remaining in the public one: `mlserver` (full `xgboost` wheel, see below).

`pytorch-gpu` and `tensorflow-gpu` (which have replaced `python-ml-gpu` since 2026-09-28):
`nvidia/cuda` base (NVIDIA Deep Learning Container License) and `nvidia-*-cu12` wheels
(cuBLAS, cuDNN, cuFFT, cuSOLVER, cuSPARSE, NCCL, nvJitLink, nvcc/ptxas for tensorflow-gpu,
nvshmem and cuSPARSELt for pytorch-gpu… under CUDA EULA and cuDNN SLA).
**Vincent accepted these licenses on 2026-10-23** (CUDA EULA, cuDNN SLA, NVIDIA Deep Learning
Container License). This acceptance covers USE; it is **not** an approval of public
REDISTRIBUTION (in particular of nvcc/ptxas and nvshmem), and that is the distinct subject
F12.1 of the registry of gaps (open source publication of the repository). Both images therefore have their
Trigger but are published in the **PRIVATE** Harbor project
`graal-runtime-gpu` (`registry.example.com/graal-runtime-gpu/<image>:<sha>`),
**never** in the public project `graal-runtime` (private project, 60 GiB quota, retention of
the last 3 pushes per repository). Consequence: `graal-run` has no pull secret, so a GPU pod does not
pull these images anonymously; the credential must be supplied per run by graal-api (secret
`<key>-pull`, ADR 0083). `python-ml`
uses `xgboost-cpu` precisely because the `xgboost` wheel pulls `nvidia-nccl`.

**To be re-read (the only NVIDIA component still in the PUBLIC project, see `reports/nvidia-licenses.md`): `mlserver` keeps the FULL `xgboost` wheel**, required by
`mlserver-xgboost` (`xgboost[scikit-learn]`; `xgboost-cpu` would not satisfy `pip check`).
Its `libxgboost.so` (86 MB, against ~5 MB for the CPU variant) embeds compiled CUDA
code, and the wheel only ships XGBoost's Apache-2.0 license: the NVIDIA conditions
for redistributing this code (statically linked CUDA runtime, presumably "redistributable"
under the CUDA EULA) have not been re-read. `nvidia-nccl-cu13`, pulled with it, is BSD-3.

**Ruled out because of their license**

| Ruled out | License | Replaced by |
|---|---|---|
| Akka | BSL | Apache Pekko (Apache-2.0), in the user's jar; the `jvm` image ships nothing |
| Liquibase ≥ 5.0 | FSL-1.1-ALv2 — while the Maven POM of `liquibase-core` 5.x still shows "Apache 2.0" (wrong: `LICENSE.txt` of tags v5.0.0 and v5.0.4 checked) | Liquibase 4.33.0, last 4.x, Apache-2.0 |
| Official Liquibase archive | contains `liquibase-commercial` (proprietary) and non-free drivers | jars resolved from Maven Central, exact list `lib.sha256` |
| `mlserver-alibi-*` | BSL 1.1 | not installed |
| `xgboost` wheel (python-ml) | pulls `nvidia-nccl` (NVIDIA) — re-read on 2026-09-28: the `nvidia-nccl-cu13` wheel is under **BSD-3** (NVTX: Apache-2.0); what remains is the size (5 MB against 86 MB of `libxgboost.so` + 305 MB of NCCL) and the CUDA code compiled into the full wheel | `xgboost-cpu`, same module |

**Frozen versions, discontinued projects**

- ⚠ **`mxnet:1.9.1` is a FROZEN image of a retired project**: Apache MXNet has been in
  the Apache Attic since 2023 (1.9.1 is the last version) and runs on Python 3.8,
  end of life since October 2024. No more fixes, including security ones.
  Reserved for legacy mxnet jobs; no new job must target it (D-O5).
- ⚠ **`torchserve:0.12.0`**: `pytorch/serve` repository ARCHIVED since August 2025; 0.12.0
  (September 2024) is the last version, no more fixes. Image rebuilt on
  Debian 13 and torch 2.14 (the official one: Ubuntu 20.04, Python 3.9, torch < 2.6 exposed to
  CVE-2025-32434). For a durable base for PyTorch serving: MLServer custom runtime
  (Apache-2.0) or NVIDIA Triton (BSD-3).
- **Sqoop 1.4.7 removed** (Attic since 2021, incompatible with Hadoop 3.4: see `hadoop`).
- **MLServer 1.7.1**: last version published in June 2025.
- **dbt-core 1.11.15** and not 1.12: since 1.12, an sdist whose build backend
  downloads a 174 MB Rust binary during `pip install`, incompatible with
  `--only-binary` and without verification of its build dependencies. Moving to 1.12 is a
  decision.
- **torch 2.13.0 / xgboost 3.3.0** (and not 2.14.0 / 3.4.1) in python-ml, pytorch-gpu and
  tensorflow-gpu: a single CUDA 12.9 stack, imposed by TensorFlow 2.21 (CUDA 12) and the
  Blackwell sm_120 target (CUDA ≥ 12.8); kept after the split so that CPU and GPU
  run the same versions.
- ⚠ **`knime:5.8.4` is FROZEN**: from 5.9, KNIME no longer distributes batch
  execution (see the knime note). The 5.8 series will receive no more fixes, and its embedded
  JRE is a 17.0.5 from 2022, which the image has not replaced.
- Java 11 for `hadoop` (Hadoop 3.4 only supports 8 and 11) and `zeppelin` (0.12
  targets Java 11).

## Per-image notes

### toolbox

Image of the run graph's init containers (`unseal`, `fetch`, `graal-tools`) and
runtime of the `bash` type (§3.2). Replaces `dwdraju/alpine-curl-jq:latest` and
`amazon/aws-cli`. Native alpine packages, no binary downloaded by hand:
`bash=5.2.37-r0`, `curl=8.14.1-r3`, `jq=1.7.1-r0`, `unzip=6.0-r15`,
`ca-certificates=20261020-r0`, `aws-cli=2.22.10-r0`, `tini-static=0.19.0-r3`
(`/sbin/tini-static`, link `/usr/bin/tini`), `busybox-static=1.37.0-r14`
(`/bin/busybox.static`). These two STATIC binaries are the ones `graal-tools`
copies into pods whose image is not a graal-runtime image (§3.5): verified
in `debian:trixie-slim`, without musl.

**`kubectl` is removed** (§3.2, §3.27; 252 → 193 MB): no run container talks to the
Kubernetes API any more, and no current template runs `kubectl` from the toolbox
(the remaining uses, reaper and kubeconfig, are on `bitnami/kubectl`).
`/workspace` is created as 10001. Smoke: `runtime-images/toolbox/smoke.sh`.

### image-builder

The tool for BUILDING a runtime image by the tenant ([ADR 0097](../docs/adr/0097-rootless-runtime-image-builds-by-the-tenant.md),
2026-10-27): the push container of the `runtime-build.yaml.ftl` Job. = the published toolbox (SHA 8e9a0703, by
digest) + the static `crane` 0.22.1 binary, COPIED from its official image pinned by digest
(`gcr.io/go-containerregistry/crane`, through the Harbor proxy `gcr-proxy`): no download by hand, no
networked `RUN`, the image builds offline. No daemon, no root: `crane append` adds ONE layer to a base and
pushes, over HTTP. Key: `graal.runtime.images.image-builder` (`GRAAL_RUNTIME_IMAGE_IMAGE_BUILDER`, empty = 501).
Smoke: `runtime-images/image-builder/smoke.sh` — uid 10001, tini as PID 1, read-only rootfs, `--network
none`, then the whole action against a disposable registry (`crane registry serve`): base built, user site
layer added, labels, digest re-read, 2 layers. License: crane Apache-2.0.

### python

Replaces `graalsystems/python:3.9-release-2`. `pandas==3.0.6`, `pyarrow==26.0.1`,
`s3fs==2026.9.0`, `boto3==1.43.75` — **not the very latest boto3**: `s3fs` embeds
`aiobotocore`, which caps `botocore<1.43.76` (see `python/requirements.in`). Additions of
2026-09-28 (§3.1, ADR 0020): `pyiceberg[pyarrow,s3fs,sql-sqlite]==0.12.0`,
`sqlalchemy==2.1.1`, `mlflow-skinny==3.16.1` (3.18.0 since 2026-11-07, CVE-2026-116692; the client alone, same version as jupyter's
mlflow), `pip==26.2.1` (it was not pinned), tini and curl as pinned apt packages.
498 → 688 MB, mostly the dependencies of mlflow-skinny. **Hashed lock since
2026-09-28 (second pass)**: `requirements.in` → `requirements.lock` (76 packages, pip
included), installed with `--no-deps --require-hashes --only-binary=:all:` then `pip check`,
like the Python family. Proven outside Docker: the 76 cp311 manylinux ≤ 2.36 wheels
downloaded with these options (hashes verified, no sdist), installed offline
in a Python 3.11 venv, `pip check` clean, Iceberg table written and re-read and the smoke's MLflow run
replayed. Rebuilt after Docker's return to service (2026-09-28): SMOKE OK 16/16.

Additions of 2026-10-28 (use case "on-demand retail extraction", repository
`graalsystems/example-retail-extraction`): `duckdb==1.5.6` (same version as
`polars-duckdb`), `xlsxwriter==3.3.0` (streaming xlsx, ZIP64), `pyiceberg-core==0.10.1` (without it,
pyiceberg refuses to write a table partitioned by month). Lock regenerated without any other version
upgrade (three packages added). Block added to the smoke: month-partitioned table written then
re-read, exact `decimal(38,10)` sum in DuckDB, streaming xlsx. **Proven outside Docker only**
(Python block replayed in a venv at the same versions, 2026-10-28); build and `smoke.sh` of the image
to be done by CI.

pip at run time, without root, in both pod modes:
- writable rootfs (legacy run.sh): `site-packages` and `/usr/local/bin` belong
  to 10001, a bare `pip3 install` works;
- `readOnlyRootFilesystem`: the orchestrator's run.sh must call
  `pip3 install --user --no-index --find-links /workspace/files …` (installs into
  `$HOME/.local`, already on `sys.path` and on `PATH`). Tested.

`PIP_USER=1` is deliberately NOT set: it would break every `pip install` in a venv.
MLflow 3.16 refuses the local file store without `MLFLOW_ALLOW_FILE_STORE=true` (the smoke
sets it for itself; in production the client talks to graal-api's MLflow facade).

### spark-py

Replaces `graalsystems/spark:python-3.3.1-release-2`. **Base changed**:
`apache/spark:3.5.9-java17-python3` (Java 17, Ubuntu 22.04, Python 3.10) instead of the
Java 11 variant, because `iceberg-spark-runtime-3.5_2.12:1.11.0` — the Iceberg version of
Trino 483 (`dep.iceberg.version` of `trino-root-483`), 1.12.0 since 2026-12-27 — is compiled for
Java 17 (classes version 61). Fallback if Java 17 is refused: Iceberg 1.10.2, which runs
on Java 11, at the price of a minor version gap with Trino.

Jars added, **sha256 verified at build** (the old Dockerfile downloaded
`hadoop-aws` and the AWS SDK without any verification): `hadoop-aws-3.3.4` +
`aws-java-sdk-bundle-1.12.262` (matched to the base's Hadoop version, property
`aws-java-sdk.version` of the `hadoop-project-3.3.4` POM), and Iceberg 1.11.0. At the time of reading, Maven Central sha1
and PGP signature checked for all three. `pandas==2.3.3` and
`pyarrow==25.0.1` for `toPandas()` and pandas UDFs (pandas 3 requires a more recent Python
than the base's 3.10), **through a hashed lock** since the second pass of
2026-09-28: `requirements.in` → `requirements.lock` (7 packages: numpy 2.2.6, dateutil,
pytz, six, tzdata), `--no-deps --require-hashes --only-binary=:all:` then `pip check`, without
`--root-user-action` (the base's pip is Ubuntu's 22.0.2). Proven outside Docker with this
same pip 22.0.2 on Python 3.10: 7 manylinux ≤ 2.35 wheels, strict offline installation,
`pip check` clean, pandas ↔ Arrow round trip. Rebuilt after the return to service: SMOKE OK 20/20.
Third pass (same day): the build also verifies `tini` 0.19.0-1 and `curl`
7.81.0-1ubuntu1.25 inherited from the base (`dpkg-query`, then `curl --version`) — checks replayed
outside Docker against `/var/lib/dpkg/status` of the base at the FROM digest, a falsified version refused.

`ENTRYPOINT = tini -g -- /opt/entrypoint.sh`: the upstream entrypoint is KEPT, because the
legacy scheduler still submits in `k8s://` with this image and its executors depend
on it; in normal mode it does `exec "$@"` (the command remains the direct child of
tini, verified). `iceberg-aws-bundle` (AWS SDK v2) is NOT embedded: with HadoopFileIO
and S3A the image is enough; if the Iceberg REST facade (L-I1) requires `S3FileIO`, it will have to
be added. Renumbered from 185 to 10001 (`/opt/spark/work-dir` and `/opt/spark/conf` to
10001). Smoke: `runtime-images/spark-py/smoke.sh`.

**Update of 2026-11-01** (re-read from the current Dockerfile): the paragraph "Jars added" above describes the
first pass. The Dockerfile today installs Hadoop 3.4.2 (`hadoop-client-api`, `hadoop-client-runtime`,
`hadoop-aws`, `hadoop-yarn-server-web-proxy`) with the AWS SDK v2 `bundle-2.55.10`, Iceberg 1.12.0, the JDBC drivers
(postgresql, mariadb, mssql, ojdbc11), netty 4.1.137 and ZooKeeper 3.9.6 — each with a frozen sha256. **ADR 0105, lot H9**:
`openlineage-spark_2.12-1.54.0` (Apache-2.0, published on 2026-10-12, sha1 identical to Maven Central's `.sha1`,
frozen sha256), the listener set by the `lineage.spark.sh.ftl` template with `file` transport (never through
`spark-defaults.conf`, which `--properties-file` renders inoperative). Smoke §3: a `spark-submit` with the listener writes at
least one `COMPLETE` event carrying outputs. **Rebuilt locally on 2026-11-04**: Maven Central returned
429 to the build's `curl` from this workstation, so the 31 jars were pulled by Maven then copied in place of the `curl` calls, the
Dockerfile's `sha256sum -c` unchanged (identical artifacts); pip through the workstation's proxy (`--require-hashes`
unchanged). `smoke.sh`: **all PASS**, including "OpenLineage: 9 COMPLETE event(s) written" and "5 COMPLETE with
outputs (Iceberg write)". CI rebuilds it at merge, with its real `curl` calls (blocking Trivy CRITICAL: the jar
embeds shaded dependencies).

### jupyter

Replaces `docker.io/graalsystems/jupyter`. The scheduler overrides neither `command`
nor `args` for this workspace type (`workspace.deployment.yaml.ftl`) — it relies
on the standard `docker-stacks` entrypoint (`start-notebook.py`). **uid:gid = 10001:100**
(not 10001:10001 like the others): `jovyan` belongs to the shared group
`users` (gid 100, setgid bit on `$HOME` and `$CONDA_DIR`), which is the native
`docker-stacks` mechanism so that created files remain accessible — we kept
this group and only renumbered the uid (`usermod -u 10001 jovyan` +
`chown -R 10001:100 /home/jovyan /opt/conda`), rather than breaking it. It is the **only
gid exception** of the folder, now written `USER 10001:100` (the earlier `USER 10001`
ended up on the same gid through `/etc/passwd`, without saying so).
Added: `mlflow==3.16.1` (3.18.0 since 2026-11-07), `trino==0.340.0` (official Trino client), `boto3==1.43.101`,
`duckdb==1.5.5`.

**Brought up to the conventions (second pass of 2026-09-28).**
- PID 1: the docker-stacks base ALREADY launched `tini -g -- start.sh`, but through an
  inherited ENTRYPOINT, invisible when reading the Dockerfile (hence "no tini" at the audit).
  It is now written: `ENTRYPOINT ["/usr/bin/tini", "-g", "--", "start.sh"]`,
  `CMD ["start-notebook.py"]` (redeclared: setting ENTRYPOINT erases the inherited CMD).
- tini `0.19.0-1` and curl `8.5.0-2ubuntu10.13` are Ubuntu 24.04 packages of the base,
  frozen by its digest; the build **verifies** these two versions (`dpkg-query`) and fails
  if the base changes — read without Docker in the image's `/var/lib/dpkg/status`.
- pip: the old `pip install` of the four additions had no hash. From now on
  `requirements.lock`: the **40** packages absent from the base, with hashes,
  `--no-deps --require-hashes --only-binary=:all:` then `pip check`. The resolution is
  constrained by `base-installed.txt` (the 231 conda distributions of the base, read by
  `crane export` at the FROM digest, egg-info included): no package of the base is
  replaced; the 59 dependencies it already provides are excluded from the lock. Regeneration
  procedure in `requirements.in`, replayed: identical lock.
- Proven outside Docker: the 40 cp313 manylinux ≤ 2.39 wheels downloaded with the Dockerfile's
  options (hashes verified); `pip check` on the REAL metadata of the base
  (231 dist/egg-info extracted) alone then with the 40 additions: clean both times; in
  a 3.13 venv at the base versions + lock: notebook executed by nbconvert (x=10 → 21.0,
  duckdb, MLflow), `jupyter lab` server with the image's `/etc/jupyter` configuration and
  the args of §4.2: `/w/smoke/api` 200, kernel POST refused without XSRF (403) then accepted
  with the `_xsrf` cookie of `/lab`, deletion 204, listening on 127.0.0.1 only.
  Two smoke defects found this way and fixed before any build.
- Smoke: `runtime-images/jupyter/smoke.sh` (without `--user`, read-only root with
  tmpfs on `/tmp`, `/workspace` and `/home/jovyan`). Run on the image rebuilt after
  the return to service: SMOKE OK (4/4 steps).

⚠ Spotted during the scheduler research (not fixed here, outside the image scope):
the workspace `Deployment` declares `containerPort: 8080` for all types whereas
the `oauth2-proxy` sidecar routes to `127.0.0.1:8888` (Jupyter's default port)
for the `jupyter` type — `8080` seems copy-pasted from vscode and probably
dead/wrong. To be reported to the backend agent before plugging `oauth2-proxy` into it.

### code-server

Replaces `docker.io/graalsystems/code-server`. The scheduler runs
`args: ["/home/coder/projects/", "--auth", "none"]` on the standard entrypoint,
`PORT=8080`, and mounts a volume on `/home/coder/projects/`. uid:gid 10001:10001
(explicitly declared in the Dockerfile — `usermod` alone only changes the uid, not
the gid; a first version of the image had inconsistent uid/gid (10001:1000),
fixed before the final smoke).

⚠ The legacy does `sudo chown -R coder:coder /home/coder/` in an initContainer at
startup — **incompatible with PSA restricted** (no sudo/escalation at
run time). Here `/home/coder` and `/home/coder/projects` are already 10001:10001
at build, so no more chown-at-start is needed for this particular directory. A
gap remains on the scheduler side, not on the image side: the `workspace-volume` (emptyDir) volume mounted
over `/home/coder/projects/` at run time will have Kubernetes' default
ownership (root, unless `fsGroup` is set on the pod side) — to be fixed in the
Deployment's securityContext, not here (see "Gaps found").

**Brought up to the conventions (second pass of 2026-09-28).** The upstream entrypoint
(`/usr/bin/entrypoint.sh`: setuid root `fixuid`, `sudo` for `DOCKER_USER`, `dumb-init`) is
no longer used: `ENTRYPOINT ["/usr/bin/tini", "-g", "--", "/usr/bin/code-server"]`, tini as a
pinned Debian 13 package (`0.19.0-3+b8`), curl from the base (frozen by the digest). `CMD` = the
command of §4.2 (`--auth none --bind-addr 127.0.0.1:8080 /home/coder/projects`) — curl
`8.14.1-2+deb13u5` of the base verified at build (`dpkg-query`, third pass): only
`guard` reaches the server. The legacy args (`/home/coder/projects/ --auth none`)
replace the CMD; code-server then listens on its default address, `127.0.0.1:8080`,
exactly where the legacy oauth2-proxy relays (`--upstream=http://127.0.0.1:8080`,
`workspace.deployment.yaml.ftl:225-228`) — the old image listened on `0.0.0.0`.
Hardening: the rule `coder ALL=(ALL) NOPASSWD:ALL` is removed, `fixuid` loses its setuid
bit, the `coder` group moves to gid 10001. Lost: the `ENTRYPOINTD` scripts
(`/entrypoint.d`), unused. Smoke: `runtime-images/code-server/smoke.sh` (without
`--user`, read-only root, tmpfs on `/tmp`, `/workspace`, `/home/coder` and
`/home/coder/projects`). Run on the image rebuilt after the return to service:
SMOKE OK (3/3 steps). Its expectations had first been replayed on the official 4.138.0 binary (sha256 of the GitHub release verified):
`/healthz` → 200, `/` → 302 then 200, legacy args → listening on `127.0.0.1:8080`.

Real smoke (replayed on 2026-09-24 on a development workstation, image 1.07 GB): container started
with exactly the scheduler's args
(`/home/coder/projects/ --auth none --bind-addr 0.0.0.0:8080`), **without** explicit `--user`
(so on the image's default identity, confirmed `uid=10001(coder)
gid=10001`) and under `--cap-drop=ALL --security-opt=no-new-privileges` → `curl`
answers HTTP 302, the code-server server starts normally. A line `fixuid: fixuid
is not running as root` appears in the logs — **benign**: `fixuid` (codercom's upstream
setuid mechanism to fix ownership at startup) cannot
run under `no-new-privileges` (that is the purpose of this flag), but our image does not
need it since `/home/coder` already has the right ownership at build — no
permission error in the logs, the server answers correctly.

### lowcode

Image of the `lowcode` init (§3.4): `GET $GRAAL_API/api/v1/runs/self/code` with the run
token, then decompression into `/workspace`; the run continues with the image of the translated
mode (python, spark…). bash, curl, jq, unzip, ca-certificates and tini-static, at the
SAME versions and on the SAME digest as the toolbox. Two accepted differences from "toolbox +
unzip" (§3.27): no `FROM toolbox` (it is in no registry, hence without a digest
to pin); neither aws-cli nor busybox-static (the init only talks to graal-api) — 17 MB
against 193. The `chmod --recursive` that BusyBox refused (failure of the legacy init) is
no longer necessary.

### unit-guard

`guard` sidecar of every exposed unit (§4.1). Envoy's official image starts as
root and drops to uid 101 through `su-exec`, forbidden under PSA restricted: the
`envoy` binary is therefore copied from the pinned official image onto a Debian 13 slim
(tini, curl, ca-certificates pinned), `USER 10001`. **No configuration in
the image**: graal-api renders it in the unit's ConfigMap, mounted at
`/etc/envoy/envoy.yaml`. Reference template exercised by the smoke:
[`unit-guard/envoy.example.yaml`](unit-guard/envoy.example.yaml) — `header_mutation` →
`jwt_authn` (`X-Graal-Assertion` header only, `iss`, `aud`, mandatory `exp`,
`forward: false`, `claim_to_headers` of `sub`, `remote_jwks` on `graal-api:8080`, 300 s
cache) → router to `127.0.0.1:<port>`, WebSocket included, without administration
interface. `--concurrency 2`: without it, Envoy launches one worker per core of
the HOST. Negative control done: without `header_mutation`, `jwt_authn` 1.39 already removes the
forged headers — the mutation is a second barrier, kept.

### jvm

Generic JRE 21: `spring-batch`, `spring-cloud-data-flow` (tasks and streams without an
SCDF server, D-O6), `akka-data-pipeline` via **Apache Pekko** (§3.23 to §3.25). No
application library: Spring and Pekko come in the user's "fat" jar.
The base's `/__cacert_entrypoint.sh` requires root: replaced by tini.

### flink

Flink 1.20.5 (LTS) from the official image, without its entrypoint (which rewrites
`conf/config.yaml` at each startup and drops to `flink` through `gosu`). Plugin
`flink-s3-fs-hadoop` enabled AT BUILD; `iceberg-flink-runtime-1.20` and `iceberg-aws-bundle` **1.12.0**, the same
jars as flink-beam (the AWS client is checked by the probe `smoke/S3FileIOProbe.java`), shaded Hadoop
client 3.4.3 and commons-logging (Flink's Iceberg catalog requires
`org.apache.hadoop.conf.Configuration`): frozen sha256. The smoke compiles `smoke/GraalCatalog.java`
(pinned JDK 17, outside the image) and launches it twice on a `GRAAL_FLINK_CATALOG_SQL` of the shape the
run receives (local hadoop catalog): 2 rows written, counted by name. A *catalog store* passed
with `-D` to `flink run` is NOT read by a jar's `TableEnvironment` (measured on 1.20.5).
`FLINK_LOG_DIR=/tmp/flink-log`. Documented difference: `/opt/flink` stays with the upstream uid 9999,
read-only for 10001 (a global `chown -R` doubled the image, 1.53 → 0.996 GB).
jemalloc is no longer enabled by default (the upstream entrypoint did it): `LD_PRELOAD` to
be set by run.sh if wanted. curl comes from the base (7.81.0-1ubuntu1.29, read by
`crane export` at the FROM digest); no version check added at build, so as not to
invalidate the smoke passed on this Dockerfile: the build already runs curl (the five jars) and the
smoke runs `curl --version` under `set -euo pipefail`.

### flink-beam

Taskmanagers of **Python** Beam pipelines on Flink (§3.22): `python:3.11-slim-trixie`
(Python does not exist as stable 3.11 in the Ubuntu 22.04 of the flink image) + `/opt/flink`
copied from the official image at the same digest as `flink` + JRE 17 + `boot` binary of
`apache/beam_python3.11_sdk:2.76.0`. Same additions as `flink` (keep both lists
identical). `RUN_PYTHON_SDK_IN_DEFAULT_ENVIRONMENT=1` (otherwise `boot` creates a venv in
`/opt/apache/beam-venv`, not writable); `PIP_USER=1` (the staged dependencies
install into HOME). **Coupling to preserve**: `beam-python` (driver) and `flink-beam`
(taskmanagers) must keep the same Python 3.11 at the same digest and the same
`requirements.lock` (identical apart from the header, verified) — the pipeline is serialized on one
side and read back on the other. The build pulls `apache/beam_python3.11_sdk` (771 MB
compressed) for the `boot` binary alone.

First build (2026-09-28, after the return to service): two defects, fixed. (1) `boot`
inherits the taskmanager's current directory and writes `pipeline_options.json` there: under
`WORKDIR /opt/flink` (read-only root), the harness died ("read-only file
system"); `WORKDIR /tmp`. (2) On the smoke side, and **to be carried over into record §3.22**: without
`--flink_submit_uber_jar`, the driver's job server stores the pipeline artifacts in
ITS `/tmp`, which the taskmanager (another pod) does not see (FileNotFoundException
`…pickled_main_session`); with it, they go in the jar submitted to the jobmanager's REST API.
Then: SMOKE OK (4/4 steps).

### hadoop

Types `hadoop` (command) and `mapreduce` in LOCAL mode (§3.18, §3.19). JRE 11, Hadoop
3.4.3 (archive verified by Apache sha512 and GPG, then frozen sha256), S3A: `hadoop-aws`
3.4.3 + AWS SDK v2 `bundle` 2.55.10 (2.35.4 until 2026-10-15) + `analyticsaccelerator-s3` 1.3.1, versions read
in the `hadoop-project-3.4.3` POM (the archive has shipped neither hadoop-aws nor the SDK
since 3.4.2). Build in ONE step since 2026-10-15 (Kaniko OOM, see "Back to green"), docs and static libraries removed. The archive
(515 MB) comes from `dlcdn.apache.org`, with `archive.apache.org` as fallback: the latter capped
at ~100 KB/s on 2026-09-28 (over an hour); same treatment for zeppelin. The frozen
sha256 judges the archive whatever its source.

**Sqoop 1.4.7 is NOT in the image** — incompatible with Hadoop 3.4, measured (JDK 11,
local H2 import): Sqoop parses its options by reflection on commons-cli 1.2
(`Option.addValueForProcessing`, absent from the 1.9 shipped by Hadoop: "Missing argument for
option: driver"); putting commons-cli 1.2 back first breaks Hadoop's
`GenericOptionsParser`. Recommendation applied (`yarn-bridge.md` §6, Q8): `sqoop` = Spark JDBC facade
on the `spark` image. **To be decided**: record §3.20 still keeps both options.

### liquibase

Type `database-migration` (§3.15): JRE 21, Liquibase 4.33.0, PostgreSQL and
MariaDB drivers. Jars resolved from Maven Central, verified against the exact list
`lib.sha256` (12 jars); `liquibase-core` equal to the checksum published on the GitHub release.
**Nothing is executed before verification** (second pass of 2026-09-28): the plugin that
resolves these jars (`maven-dependency-plugin` 3.8.1, pinned in `pom.xml`) and its whole
closure — 219 `.jar`/`.pom`, exact list `plugins.sha256` — are placed in the local
repository by `curl` and checked by `sha256sum -c` BEFORE the first `mvn`; the plugin is
called by its full coordinates and the `pom.xml` plugin repository is unreachable,
so that a plugin file missing from the list fails the build instead of being
downloaded (same setup in `beam-java`, same `plugins.sha256`). Replayed outside Docker
(extraction of the `RUN` as written, JDK 17, Maven 3.9.16): 12 jars = `lib.sha256`;
falsified plugin digest → stop before Maven; `plexus-archiver` removed from the list →
"Could not find artifact … in central (file:///nonexistent/…)". Plugin jar: sha1
equal to Central's, valid PGP signature (key from Apache Maven's `KEYS`).
Launcher `/usr/local/bin/liquibase`: it calls `LiquibaseLauncher`, like the official
script, and not `LiquibaseCommandLine` — the latter ignores `--classpath` and the
`classpath:` key of `--defaults-file` ("Cannot find database driver: org.h2.Driver", measured at the
first build of 2026-09-28): no driver outside the image could have been loaded.
`LIQUIBASE_ANALYTICS_ENABLED=false`. Password through
`LIQUIBASE_COMMAND_PASSWORD` (unseal), never in the ConfigMap. Proprietary drivers
(Oracle, SQL Server, DB2) not included.

**MySQL goes through MariaDB Connector/J** (2026-11-12, `fix/liquibase-pilote-mysql`). Until then
the backend rendered `com.mysql.jdbc.Driver` + `jdbc:mysql://` for MySQL, absent from the image
("Cannot find database driver", measured); it now renders `org.mariadb.jdbc.Driver` +
`jdbc:mariadb://` (`JdbcUtils`, like graal-api since ADR 0070) — the MariaDB driver
only accepts `jdbc:mysql:` with `permitMysqlScheme` (`Configuration.acceptsUrl`, 3.5.10
sources). **No jar added**: `lib.sha256` is unchanged. Licenses, re-read on 2026-11-12:
- MariaDB Connector/J 3.5.10: `LGPL-2.1-or-later` (Maven Central pom); unmodified jar,
  loaded as is, public source — redistributable in a public image.
- MySQL Connector/J (`com.mysql:mysql-connector-j`, Maven Central pom 9.5.0): "GNU General
  Public License, v2 with Universal FOSS Exception, v1.0". The exception
  (<https://oss.oracle.com/licenses/universal-foss-exception/>) only exempts FREE software
  that uses it from moving to the GPL; the jar itself remains GPLv2: redistributing it in
  `graal-runtime` (public Harbor project) would impose the GPLv2 obligations on each pull
  (source or written offer). No technical gain in return: ruled out, as for graal-api.

Proven locally on 2026-11-12 (image of this folder, non-root container `--cap-drop=ALL
--read-only`): public changelog `graalsystems/examples` `database_migration_example`
(commit `a1e66f95`) against `mysql:8.4` (8.4.13) and `mariadb:11.4` (11.4.13) served over TLS
like a managed database, account `graal_migrate` with the permissions of the `accounts` container, URL
`sslMode=verify-full&serverSslCert=<PEM>` (certificate pinned INLINE); `status`, `update`
(2 changesets), `execute-sql` of `DATABASECHANGELOG`, read back by the superuser; second
`update`: 0; a foreign certificate is refused ("unable to find valid certification
path"). PostgreSQL 17 as control: unchanged. Two defects found and fixed in the
`run.sh` template: the read-back `FROM databasechangelog` (lowercase) failed on MySQL and MariaDB
("Table … doesn't exist"); and the MariaDB driver puts `password=<value>` back into
`DatabaseMetaData.getURL()` as soon as the URL carries a parameter, which `liquibase status` prints:
all Liquibase output goes through a filter that masks the literal value.

### beam-java

Beam Java driver (§3.22): JRE 17, Beam 2.76.0 (SDK, DirectRunner, FlinkRunner 1.20, S3
I/O through the AWS SDK v2) in `/opt/beam/lib` (247 jars, exact list `lib.sha256`). A "fat"
jar only needs the JRE; a thin jar: `-cp "/workspace/files/<jar>:$BEAM_CLASSPATH"`.
Netty aligned to 4.1.139 (4.1.132 until 2026-10-15) by `netty-bom` (otherwise `netty-handler` 4.1.108). Maven plugin
verified BEFORE execution, like `liquibase` (same `plugins.sha256`); `deps` step replayed
outside Docker: 247 jars = `lib.sha256`, missing plugin file → failure. Beam's Flink runner
pulls the Flink client 1.20.3 (cluster on 1.20.5, same minor); AWS SDK v2
2.20.162, old, imposed by Beam. The comparison with `lib.sha256` sorts with `LC_ALL=C`:
the maven image sets `LC_ALL=en_US.UTF-8`, whose collation put `protobuf-java` before
`proto-google-*` and made the first build fail on a list that was nevertheless identical
(same fix in liquibase and jvm-builder).

### beam-python

Beam Python driver (§3.22): Python 3.11 + `apache-beam[aws]` 2.76.0 (36 packages, hashed
lock) + JRE 17 + **preloaded Flink job server**
(`BEAM_FLINK_JOB_SERVER_JAR`): without `--flink_job_server_jar`, the SDK downloads it at
startup, which the closed egress of `graal-run` forbids.

### polars-duckdb

Runtime of low-code jobs exported as **Polars** and **DuckDB SQL** (2026-10-27,
`lowcode/README.md`, "Polars and DuckDB exports"). graal-api launches `src/code.py` there on the path
of python jobs (`python.run.sh`), the code arriving through the low-code init container; key
`graal.runtime.images.polars-duckdb` (`GRAAL_RUNTIME_IMAGE_POLARS_DUCKDB`, chart
`api.runtimeImages.polars-duckdb`), empty = 501 `runtime-image/polars-duckdb`.

**A dedicated image rather than an addition to `python`** (measured on 2026-10-27):
- *size*: polars, duckdb and httpfs weigh 293 MB; `python` (688 MB) would go to ~980 MB for
  ALL Python jobs, notebooks included, which do not need them. The dedicated image is 428 MB;
- *CVE*: two self-contained wheels (Rust, C++: no system library), plus the httpfs extension;
  local Trivy 0.75.0 scan (offline database): 0 CRITICAL on the Python side; its base is that of `python`, same digest;
- *signature, lifecycle*: built, scanned and signed on its own (Trigger
  `graal-runtime-polars-duckdb-trigger`), without republishing `python`, which all jobs pull.

**httpfs preinstalled**: `graal-run` has no network egress. The file published by DuckDB for
`v1.5.6/linux_amd64` is downloaded at build, verified by a **frozen sha256** then by **DuckDB's
signature** at `LOAD` (build check, `allow_unsigned_extensions` stays false), and placed under
`/opt/duckdb/extensions` (`GRAAL_DUCKDB_EXTENSION_DIRECTORY`). The generated launcher reads this variable and
switches off autoinstall: no download during a run. Upgrading duckdb =
change `DUCKDB_VERSION` AND `HTTPFS_SHA256` (read the sha256 of the `.gz`).

**Dependencies through the platform cache**: `ARG PIP_INDEX_URL` (Artifact Keeper on build,
passed by `kaniko-build`), hashed lock `--no-deps --require-hashes --only-binary=:all:`;
the httpfs extension, however, comes from `extensions.duckdb.org` (no generic repository in the cache),
checked by its sha256.

**Polars and S3**: the generated code reads through `scan_csv` / `scan_parquet` (native object_store client);
`read_csv` required fsspec for `storage_options` (observed by this smoke on MinIO, fixed in the
engine the same day).

### jvm-builder

The `compile` init of lowcode in flink mode (§3.4): JDK 17 + Maven 3.9.16 + **offline
repository** (`/opt/graal/maven-repo`, 2057 `.jar`/`.pom` files frozen in `repo.sha256` — 2468 before 2026-10-15), bootstrapped at
build time by the two projects in `seed/` (the lowcode generator's pom, versions replaced
by the "graal" profile of `settings.xml` — 1.17.0 → Flink 1.20.5, JDBC
3.4.0-1.20, PostgreSQL 42.7.13 —, and a standalone Beam 2.76.0 pipeline). At run time,
Maven reads this repository read-only through `maven.repo.local.tail` (the
`aether.chainedLocalRepository.paths` property is ignored by Maven 3.9, verified) and only writes
to `~/.m2` and `/workspace`. To add a dependency: add it to a project in
`seed/`, rebuild, regenerate `repo.sha256` — ONLINE resolution of the two projects in
`seed/` in the Dockerfile's maven image (settings.xml without `maven.repo.local.tail`,
`offline=false`), then `find . -type f \( -name '*.jar' -o -name '*.pom' \) -print0 | LC_ALL=C sort -z | xargs -0 sha256sum`
(no `maven-metadata*.xml` must appear). Done on 2026-10-15: the lowcode template no longer
pulls hadoop-client, hadoop-aws (AWS SDK, ~690 MB) or flink-test-utils, useless to the generated
Flink code (Table API only); image 1.67 → 0.83 GB.

**2026-11-11: maven-shade-plugin 3.1.1 → 3.6.2** in the pom of the lowcode Flink generator (and
`seed/lowcode-flink`): 3.1.1 pulled `maven-core` 3.0 (CVE-2021-26291) and
`maven-shared-utils` 3.1.0 (CVE-2022-29599), along with the whole Maven 3.0 core. 3.6.2 was
already in the repository (Beam project): `repo.sha256` regenerated as above, **2057 → 1941
files, nothing added** (116 removed). Both exceptions are lifted. What remains is
`netty-handler` 4.1.108 (CVE-2026-75595), pulled into the Beam project by
`software.amazon.kinesis:amazon-kinesis-client` 3.0.1, a dependency of
`beam-sdks-java-io-amazon-web-services2` 2.76.0 (`mvn dependency:tree`, 2026-11-11).

**Nothing is executed before verification** (second pass of 2026-09-28): the `seed` stage
downloaded and EXECUTED the plugins (compiler, shade, surefire…) before comparing the
repository to `repo.sha256`. Now the 2468 files of `repo.sha256` are fetched with `curl`
from Maven Central and checked with `sha256sum -c` BEFORE the first `mvn`, then the two
projects in `seed/` are built **offline** (`-o`): a file missing from the list makes the
build fail instead of being downloaded; the final repository is compared to the list again.
Replayed outside Docker (`RUN` extracted as is, JDK 17, Maven 3.9.16): 2468 files fetched and
verified, two jars produced offline, final repository = `repo.sha256`, no other file;
with `maven-compiler-plugin` removed → "Cannot access central … in offline mode". Run-time
usage replayed too (repository as tail and read-only, the image's `settings.xml`,
empty `~/.m2`): both projects build, nothing is written to `~/.m2`, repository
intact. The repository files no longer carry `_remote.repositories`: Maven treats them
as locally installed, which changes nothing for offline reads (verified).
First build (2026-09-28): `curl --create-dirs` creates its directories as 0750 (root), so
that 10001 could not read the repository and `mvn`, offline, asked the network for
`maven-clean-plugin`; `chmod -R a+rX,go-w` after the final verification. Also:
`--retry 5 --retry-all-errors` ("curl: (18) Transferred a partial file" on 16 parallel
transfers) and sorting with `LC_ALL=C`.

### knime

`knime` type (§3.14): **KNIME AP 5.8.4** (official Linux archive, sha256 published by
KNIME verified — `2930501a…4244c` —, embedded JRE 17.0.5), in batch mode with no UI. Extensions:
only those of the base archive (adding some requires the p2 director against the KNIME
site, with no stable checksum). `libx11-6`: the native launcher is linked against it, even with
`-nosplash`.

Why 5.8.4 and not 5.12.0: 5.12.0 exited with 5, "KNIME Batch Executor is not
installed". Since 5.9, batch is a separate extension, and KNIME announced the end of
batch execution on April 13, 2026: "for all versions >= 5.9 there won't be any option to
download and install the Batch functionality any longer". Source: KNIME forum, "Batch
execution no longer supported", https://forum.knime.com/t/batch-execution-no-longer-supported/91773,
read on 2026-09-28. The extension is not in the 5.12 update site either
(p2 content re-read). **5.8.4 is the latest published 5.8.x** (5.8.5 absent from
download.knime.org, recorded on 2026-09-28); Vincent's decision: keep the type by
downgrading. Do not upgrade to 5.9+ without replacing batch.

Five additions to `knime.ini`, all required by a measured failure:
- `--launcher.appendVmargs`: without it, a `-vmargs -Xmx…` on the command line (record
  §3.14, `knime.run.sh.ftl:27`) REPLACES the `--add-opens` that KNIME needs;
- `-Djava.awt.headless=true`;
- `-Dorg.knime.js.cef.skip_windowless_chromium_initialization=true`: otherwise KNIME 5.8 starts
  a Chromium when loading the first workflow, and the batch dies with `UnsatisfiedLinkError`
  (libwayland-client, nss, gtk…);
- `-Dosgi.configuration.area=/tmp/knime-configuration`: OSGi extracts there, then loads,
  `libsnappyjava.so`; in `~/.eclipse` on a noexec HOME: "failed to map segment";
- and, on the package side, `libfreetype6`, fontconfig and `fonts-dejavu-core`, which the JRE requires as soon as
  a node measures text (Excel writing).

Smoke: with no option at all, the 5.8 BatchExecutor prints the usage and exits with **0**; the smoke
therefore passes the record's options without `-workflowFile` and requires code 2. Then a real
workflow from the archive runs in batch (code 0).

### dask, ray

One image for the three roles (local, scheduler/head, workers; §3.7, §3.8), on the
`python:3.12-slim-trixie` base shared by the Python family, complete lock with digests.
dask: `bokeh` serves the scheduler dashboard (8787); the local script must be a
file or a module (a `__main__` read from stdin makes the "spawn" workers fail; the
real run writes its launcher to `/tmp/graal_dask_run.py`, compliant; local mode delivered on 2026-10-02, D1 v1.1). ray: official
`ray[default]` wheel (dashboard and jobs API on 8265), not the `rayproject/ray` image
(Ubuntu + conda, uid 1000); `RAY_USAGE_STATS_ENABLED=0`; the smoke uses
`--shm-size=512m`, the role of the shm volume of §2.6. Since 2026-10-19 (catalog lot 0), both
embed `pyiceberg[pyarrow,s3fs,sql-sqlite]==0.12.0` (ray: `+pandas`) and the remote signing
fix; the locks are completed with `--exclude-newer 2026-10-05` (already locked versions
kept). The smokes mount the repository's `graal` module (`backend/…/templates/graal_catalog.py`):
dask, `read_table_dask` on 3 files = 3 partitions read by 2 workers; ray, table read back by a
Ray task.

### python-ml, pytorch-gpu, tensorflow-gpu

`tensorflow`, `pytorch`, `xgboost` (§3.10, §3.11, §3.13): TensorFlow 2.21.0 / Keras
3.15, torch 2.13.0, xgboost 3.3.0, scikit-learn 1.9.1, LightGBM 4.7.0, MLflow 3.18.0 (since 2026-11-07), same
versions everywhere.

**CPU, `python-ml`**: both frameworks together. `tensorflow-cpu`, torch from PyTorch's
CPU index, `xgboost-cpu`; no triton, hence no conflict.

**GPU, one image per deep framework** (2026-09-28): the former `python-ml-gpu`, which put them
together, died with a segmentation fault as soon as torch training started:
- `torch.optim.SGD` imports `torch._dynamo`, which imports `triton`;
- loading triton's C extension AFTER TensorFlow, in the same process, crashes:
  `import tensorflow; import triton` is enough;
- with triton imported first, everything passes: this was only a diagnostic. Imposing an import
  order on user code is not a fix.

The two images:

| Image | Types | Own contents | Measured settings |
|---|---|---|---|
| `pytorch-gpu` | `pytorch`, `xgboost` | torch `+cu129`, triton, xgboost CUDA | gcc, libc6-dev and python3.12-dev pinned: `torch.compile` has triton compile a C module ("Failed to find C compiler" without them); `TRITON_CACHE_DIR=/tmp/triton-cache` (the compiled `.so` files are loaded there, /tmp is the only path guaranteed executable) |
| `tensorflow-gpu` | `tensorflow` | `tensorflow[and-cuda]`, xgboost CUDA, PyPI only | `LD_LIBRARY_PATH` to `nvidia/cusolver/lib`: without it, "Could not load dynamic library 'libcusolver.so.11'" and NO GPU registered |

The two have in common:
- sklearn, LightGBM and MLflow;
- the `nvidia/cuda:12.9.1-base` base (not `-cudnn-runtime`, ~3 GB of duplicates);
- the CUDA libraries as `nvidia-*-cu12` wheels;
- Ubuntu's Python 3.12 in a venv (`/opt/venv`, PEP 668), host driver ≥ 575.

The locks were regenerated under the constraint of the former common lock: no version
changes.

Smoke: `python-ml/smoke.sh` takes `ML_FRAMEWORKS`. Each GPU variant calls it with its
framework; the missing one must be ABSENT from the image (and triton present only with
torch GPU). Without a GPU, `torch.cuda.is_available() == False` is accepted;
`SMOKE_GPU=device=1` adds the real pass:
- pytorch-gpu: torch with cuDNN convolution, `torch.compile`, xgboost `device=cuda`;
- tensorflow-gpu: Keras and Conv2D on GPU, xgboost `device=cuda`.

The TensorFlow wheel is built for CUDA 12.5.1, capabilities up to `compute_90`: on
sm_120 (Blackwell), the kernels are compiled on the fly from PTX (warning "could
take 30 minutes", measured at 16.6 s for the smoke). `MPLCONFIGDIR=/tmp/matplotlib` and
`GIT_PYTHON_REFRESH=quiet` avoid warnings on a frozen rootfs without git.
`graal_xgboost_tracker` and `graal.xgboost_args()` (§3.13) are not in the images.

### mxnet

See the "Frozen versions" warning. numpy pinned to 1.23.5 (mxnet 1.9.1 uses
aliases removed in 1.24); `libquadmath0` added after a first failure found by
`ldd`. ps-lite roles through `DMLC_ROLE`, set by the run's entrypoint.

### dbt

dbt-core 1.11.15 + `dbt-trino` 1.10.5 (`method: jwt`, token through
`env_var('GRAAL_TRINO_TOKEN')`) + `dbt-postgres` 1.11.0. `profiles.yml` comes from the
run's ConfigMap (`--profiles-dir /opt/graal/run`, read-only), never from the image.
`DBT_SEND_ANONYMOUS_USAGE_STATS=False` (otherwise dbt writes `.user.yml` into the
`--profiles-dir`) and `DBT_VERSION_CHECK=False`. `dbt --version` still queries
PyPI ("Could not determine latest version"); the run's commands do not.

### airflow

Executes a DAG INSIDE the process (§3.16): Airflow 3.3.2 + common-sql,
trino and amazon providers, 163 packages resolved under `constraints-3.3.2/constraints-3.12.txt`. Not
the `apache/airflow` image (uid 50000/gid 0, dumb-init, server tooling).
`AIRFLOW_HOME=/tmp/airflow`, `AIRFLOW__CORE__DAGS_FOLDER=/workspace/files/dags`,
`AIRFLOW__CORE__LOAD_EXAMPLES=False`; connections through the unseal (`AIRFLOW_CONN_<ID>`).

### kafka, pulsar

Streams (§4.4) and `pulsar` function (§3.26), rebuilt from the official images.
kafka: `/opt/kafka/config` points to `/tmp/kafka/config` (the upstream scripts write
the final configuration there; originals in `/opt/kafka/config.dist`, copied back by
`graal-kafka-start`); `LOG_DIR` in `/tmp`, otherwise the GC log brings the JVM down;
`KAFKA_NODE_ID` = pod ordinal if absent and `POD_NAME` is set. pulsar: renumbered from
10000:0 to 10001:10001; `/pulsar/logs` points to `/tmp/pulsar/logs` because
`bin/function-localrunner` ignores `PULSAR_LOG_DIR`; data under `/pulsar/data` (the
StatefulSet's volume). curl comes from pulsar's base (8.21.0-r0, recorded by `crane export`
at the FROM digest; no version check at build time, so as
not to invalidate the passed smoke): the smoke's readiness loop only succeeds if a
`curl` started IN the container answers. kafka installs its own (`curl=8.23.0-r0` since 2026-11-05: Alpine 3.23 no longer publishes 8.22.0-r0).

### mlserver, tfserving, torchserve

Serving (§4.3), the server only listens on 127.0.0.1 behind `guard`, except TF Serving.
- mlserver: MLServer 1.7.1 and the sklearn, xgboost, lightgbm, mlflow runtimes; HTTP V2 on
  8080, gRPC on 8081. `uvloop==0.21.0` (version of the upstream `poetry.lock`): 0.22 makes
  the inference workers die ("There is no current event loop"). `pandas<3` out of
  caution. Local tag rebuilt on 2026-09-28 after being put back into service (uvloop 0.21.0,
  lock with digests): SMOKE OK. Lock: `requirements.lock`, the SAME 129 versions
  as before, now with digests (`--no-deps --require-hashes --only-binary=:all:`, then
  `pip check`). Replayed outside Docker on 2026-09-28 (daemon unavailable): 129 cp312
  manylinux ≤ 2.40 wheels verified, strict offline install in a 3.12 venv, clean `pip
  check`, `mlserver start` on the smoke's model → "Loaded model 'lin'
  successfully", `/v2/models/lin/infer` x=10 → 21.0 (x=3 → 7.0), listening on 127.0.0.1
  only; same venv with uvloop 0.22.1 → "There is no current event loop", no
  model loaded. `xgboost` 3.4.1 pulls `nvidia-nccl-cu13` 2.32.3 (305 MB, useless on CPU):
  its license is **BSD-3-Clause** (and Apache-2.0 for NVTX), read in the wheel's
  `License.txt` — nothing proprietary, contrary to what the `python-ml` note
  suggested.
- tfserving: TF Serving 2.20.0 has **no** listen address option
  (`--help`: only `--port`, `--rest_api_port`, `--grpc_socket_path`) — REST
  stays on `0.0.0.0:8080`, protected by the network only; TCP gRPC is turned off
  (`--port=0`) and served on a UNIX socket in `/tmp`. Verified in the smoke: REST starts
  with `--port=0` and answers.
- torchserve: see "Frozen versions". TorchServe token turned off (authentication is
  `guard`'s), `--ncs`, logs and metrics in `/tmp`. Two locks with
  digests, **one index each**: `torch.lock` (torch 2.14.0+cpu, PyTorch CPU index
  only, `--no-deps`) and `requirements.lock` (17 packages, PyPI only, torch dependencies
  included) — no more `--extra-index-url` or `unsafe-best-match`. Smoke replayed OUTSIDE
  Docker on 2026-09-28 (Python 3.12 venv, the host's Java 25 instead of the image's 21): it
  found **two defects**, fixed: (1) the worker imports `yaml` (`ts/utils/util.py`),
  which the torchserve wheel does not declare → every worker died, no model loaded:
  `pyyaml` added; (2) on a host with visible GPUs, the system metrics collector
  imports `nvgpu` and logs a traceback every minute: `number_of_gpu=0` in
  `config.properties`. After that: READY, `/ping` Healthy, x=10 → 21.0, CPU metrics
  collected, no error; the five ports (HTTP 8080-8082, gRPC through
  `grpc_*_address`) on 127.0.0.1 only — `grpc_*_address` keys confirmed. Confirmed
  in the rebuilt image: OpenJDK 21.0.12.1, same results (SMOKE OK). Since
  2026-11-11, the JRE is **Azul Zulu 21.0.13.0.3** (cdn.azul.com archive, sha256 pinned) and
  no longer Debian's `openjdk-21-jre-headless`: CVE-2026-114820 (JSSE, CRITICAL) was
  fixed neither in trixie-security nor in Temurin GA. Go back to the Debian package when
  trixie-security publishes 21.0.13.0.3 or later. SMOKE OK, trivy 0 raw CRITICAL.

### rstudio, superset, metabase, grafana, zeppelin

Workspaces (§4.2), all on `127.0.0.1:<port>` behind `guard`, ephemeral
metadata in `/tmp`. curl: rstudio, zeppelin and superset install it at an exact version;
metabase and grafana (`8.22.0-r0`, apk) get it from their base
and the build **checks** this version then runs `curl --version` (third pass;
checks replayed outside Docker against the dpkg and apk databases of the bases, the `sh` and
BusyBox `awk` of the Alpine base included, a falsified version refused).
- rstudio: no s6, no PAM, no root — `rserver` under 10001 with
  `--server-user=$(id -un)` and `--auth-none=1`, SQLite database, cookie key and PID in
  `/tmp/rstudio-server`, logs on stderr (the setup documented by rocker for
  Singularity and HPC). **Non-root proven** at the first build (2026-09-28): `rserver` and the
  rsession run under 10001, read-only root, `client_init` 200 — the fallback (R
  in `jupyter` or code-server) is no longer needed. The smoke presents a browser
  user agent: `rserver` redirects other clients to `/unsupported_browser.htm` without a
  cookie.
- superset: gunicorn (the upstream `run-server.sh`) and not `superset run`, which is the
  Flask DEVELOPMENT server mentioned in §4.2. `superset_config.py`: SQLite in
  `/tmp/superset`, and a WSGI middleware that trusts the identity header
  (`X-Graal-User` by default, `GRAAL_USER_HEADER`) only from 127.0.0.1. No
  `SECRET_KEY` in the image: without `SUPERSET_SECRET_KEY`, a key is generated per pod.
  Superset 6.1 mounts ITS login view (SPA form) whatever `AUTH_TYPE` is: at the
  first build, `/login/` returned 500 and REMOTE_USER was never read.
  `GraalSecurityManager` (`register_superset_auth_view = False`, a hook provided by
  Superset) hands control back to Flask-AppBuilder's REMOTE_USER view; `RECAPTCHA_PUBLIC_KEY`
  set empty (read by every SPA page when registration is active).
- metabase: direct `java -jar` under 10001, H2 and plugins in `/tmp/metabase`,
  telemetry turned off. Latest stable (0.64 in beta).
- grafana: renumbered from 472:0 to 10001:10001; data and logs in
  `/tmp/grafana`. Native JWT authentication (§4.2: `GF_AUTH_JWT_*`, header
  `X-Graal-Assertion`, expected `iss` and `aud`) is set at deployment, not in the image.
- zeppelin: not the official image (Ubuntu 20.04, conda Python 3.9 and R, 707 MB);
  netinst 0.12.1 archive (sha512 verified) on Temurin 11. Interpreters kept: md, sh,
  python, angular; K8s, Yarn, Docker and Cluster launchers removed,
  `ZEPPELIN_RUN_MODE=local`: **no pod can be created**. Notes in
  `/workspace/notebook`. **Listening**: Zeppelin 0.12.1 opens its Thrift servers with
  `new TServerSocket(port)`, without an address, on all interfaces: the server's event
  server (RemoteInterpreterEventServer) and one server per interpreter
  process (RemoteInterpreterServer). No option changes this address (bytecode
  re-read; `ZEPPELIN_LOCAL_IP` only sets the ADVERTISED address). The python py4j
  gateway, for its part, listens on the container IP. Closed IN THE IMAGE (2026-09-28), without
  a NetworkPolicy:
  - `ZEPPELIN_LOCAL_IP=127.0.0.1`;
  - `zeppelin.python.gatewayserver_address=127.0.0.1` in python's
    `interpreter-setting.json`;
  - `bind-loopback.so` in `LD_PRELOAD` (source `zeppelin/bind-loopback.c`, compiled in
    a build stage): a TCP `bind()` on the wildcard address becomes 127.0.0.1, the
    rest passes through as is.

  The smoke requires, with interpreters alive, that all listening sockets be on the
  loopback. It records 5; the previous image does not pass this check.

  **Jackson 1 removed from `lib/` (2026-11-11)**: `jackson-mapper-asl` and `jackson-core-asl` 1.9.13
  (CVE-2019-10202, CRITICAL, no fixed version). Among the 244 jars of `lib/` and those of the
  interpreters kept, only `frontend-plugin-core-1.6` references `org/codehaus/jackson`, in
  the single class `NPMInstaller`: installing node/npm from the Internet to build a
  Helium package, impossible without egress. The build fails if another jar depends on it. Proven:
  `smoke.sh` OK (`%sh` and `%python` = 42, 5 sockets on the loopback), `GET
  /api/helium/package` 200, no `NoClassDefFoundError` or `ERROR` in the log, Trivy 0.76.1
  without exceptions: only jinjava remains (CVE-2026-25526).

### mlflow

The platform's **MLflow OSS 3.16.1** tracking server (3.18.0 since 2026-11-07: CVE-2026-116692, five database migrations played at startup) (decision D3, review of
2026-09-28 R2.7): it is not a user workload image, but it follows the
folder's conventions (non-root, tini, lock with digests, frozen rootfs) and its publication
cycle (Trigger, SHA tags only). Nothing confidential inside: the public project
`graal-runtime` is suitable.

- **Never exposed**: the chart only creates a `ClusterIP` Service; the `mlflow` client targets
  graal-api (`MLFLOW_TRACKING_URI=https://app.<domain>/mlflow/<tenant>/<project>`,
  `MLFLOW_TRACKING_TOKEN=<token graal>`), which authenticates, enforces the project and relays.
- `graal-mlflow.sh`: `MLFLOW_BACKEND_STORE_URI` (**without** password — libpq reads
  `PGPASSWORD`) and `MLFLOW_ARTIFACTS_DESTINATION` (`s3://<bucket>/…`, artifacts served by
  the server: the client never has an S3 key). Empty database: the server initializes it; existing
  database: `mlflow db upgrade` before startup (the server otherwise refuses an outdated
  schema). `MLFLOW_DB_UPGRADE=false` turns the migration off.
- `MLFLOW_SERVER_ALLOWED_HOSTS`: MLflow 3's security middleware refuses an unknown `Host`
  header; the chart puts the internal Service name there.
- **psycopg 3, not psycopg2**: since SQLAlchemy 2.1, `postgresql://` loads `psycopg`;
  with `psycopg2-binary` alone, the server crashed at startup (`No module named
  'psycopg'`, measured on 2026-09-30).
- Not verified by the smoke: the S3 path (proven by the end-to-end proof, behind
  graal-api, against SeaweedFS); the `--workers` rendering under the container's CPU limit.

### trino

**Not a workload image**: the PLATFORM's Trino (ADR 0020, `deploy/graal`
`trino.image`), placed here because this is the pipeline that rebuilds, scans, signs and publishes
(`graal-runtime/trino:<SHA>`). Derived from the byte-for-byte copy `graal/trino:483`
(the CI mirror check refuses an out-of-sync `FROM`). A single difference from upstream: the **418 netty 4.2.16.Final jars** of the
15 plugins (46 artifacts, native classifiers included) become **4.2.18.Final**, downloaded from
Maven Central and verified against `netty.sha256` (sha256; published sha1 checked when recorded). Reason:
CVE-2026-75595 (netty-handler, fixed in 4.2.17), whose exception in `.trivyignore.yaml` expired on
2026-10-17 without a published Trino 484 (Docker Hub re-read on 2026-10-05: 483 is the latest).

Since 2026-12-27, `jars.sha256` replaces two more libraries the same way: httpclient5 5.6.2 → **5.6.4**
(CVE-2026-71290) and kafka-clients 4.3.1 → **4.3.2** (CVE-2026-111108, CVE-2026-111115). The `clickhouse` plugin is
removed: its driver melts a vulnerable httpclient5 into its own jar, and the platform only configures the
`iceberg`, `hive` and `tpch` connectors.

DELIBERATE departures from the conventions above: identity `1000:1000` (that of upstream and of the chart's
`trino.runAsUser`, not 10001), upstream `run-trino` entrypoint (no tini: Trino is a
long-running server, a single Java process), no `/workspace`. ⚠️ Upstream TRUNCATES long
names (`i...y_netty-transport-native-epoll-…-linux-x86_64.jar`): the replacement keeps the prefix
as is; a search limited to `io.netty_*` misses precisely the x86_64 epoll of our nodes.

Measured on 2026-10-05 (base `trinodb/trino@sha256:db58cc93…`, same amd64 manifest): build green,
`smoke.sh` green (0 netty 4.2.16, 418 at 4.2.18, uid 1000, Iceberg table written and read back,
`sum = 3`), Trivy 0 CRITICAL. Upgrading Trino: change `trino.env` (SOURCE, TARGET, TARGET_DIGEST),
the `FROM` here, and redo `netty.sha256` if upstream no longer ships 4.2.16 — or delete this
folder if upstream is fixed, and go back to the direct copy.

### polaris

**Not a workload image**: the PLATFORM's Iceberg REST catalog (ADR 0087, `deploy/graal`
`polaris.image`), placed here for the same reason as `trino`: this is the pipeline that rebuilds, scans,
signs and publishes (`graal-runtime/polaris:<SHA>`). Derived from the byte-for-byte copy
`graal/polaris:1.8.0` (since 2026-11-11; the CI mirror check refuses an out-of-sync `FROM`). Departure from ADR 0087 §1 decided by
Vincent on 2026-11-11 ("Clarification of 2026-11-11" in the ADR). Two differences from upstream, TLS trust and
(since 2026-12-24) two libraries:

| What | Upstream 1.8.0 | Derived image |
|---|---|---|
| `ca-certificates` (UBI 9, `ubi-9-baseos-rpms`) | 2025.2.80_v9.0.305-91.el9 — CVE-2026-114406, CRITICAL | **2026.2.92_v9.0.319-90.3.el9_8**, exact version, checked at build time |
| eMudhra / emSign anchors of the system store (`trust list --filter=ca-anchors`) | 6 | **0** (5 on the blocklist `/etc/pki/ca-trust/source/blocklist/`) |
| eMudhra roots in the JRE cacerts (link to `/etc/pki/ca-trust/extracted/java/cacerts`, produced by `update-ca-trust`) | 4 out of 146 entries | **0** out of 117 |
| `httpclient5` | 5.6.3 — CVE-2026-71290, CRITICAL | **5.6.4** |
| `kafka-clients` | 4.2.1 — CVE-2026-110985, CVE-2026-111108, CVE-2026-111115, CRITICAL | **4.2.2** |

The two jars are replaced IN PLACE, under upstream's file name: Quarkus loads the jars listed in its build-time
index. Content checked by SHA-256 at build time and by `smoke.sh`. Why not Polaris 1.9.1: it still ships
`kafka-clients` 4.2.1 (Trivy, 2026-12-24) and requires a migration of the database schema.

The fixed package alone is not enough: it keeps five emSign anchors, including "emSign Root CA - G1"
in `tls-ca-bundle.pem` and in the Java cacerts (measured on 2026-11-11). Same move as
`backend/Dockerfile` (openjdk.org/emudhra), the Red Hat way: each anchor whose label
matches the pattern `emsign|emudhra|aaa certificate services` is extracted to the blocklist, then
`update-ca-trust extract` rewrites all the derived stores. Build guard: package version, system
anchors, `tls`/`email`/`objsign` PEM bundles, JRE cacerts, cacerts link — a single deviation and the
build fails (negative control replayed: without the blocklist, "eMudhra anchor left in the
system store", code 1).

DELIBERATE departures from the conventions above: identity `10000:10001` (that of upstream, `polaris`, and of
the chart's `polaris.runAsUser`/`runAsGroup`; written numerically), upstream command
`/opt/jboss/container/java/run/run-java.sh` (no tini: a single long-running Java process), no
`/workspace`. The administration tool (`polaris-admin-tool`, bootstrap initContainer) has had its own derived
image since 2026-11-12 (next section).

Measured on 2026-11-11 (base `apache/polaris@sha256:347615e7…`, same amd64 manifest as the copy):
`docker build` green and Kaniko v1.23.2 green (outside the cluster); `smoke.sh` green — uid 10000:10001,
package, 0 eMudhra everywhere, PostgreSQL 17 + realm bootstrap twice ("Bootstrap completed
successfully", then "1 realm(s) already bootstrapped"), server with external authentication,
`--read-only --cap-drop=ALL`, `/q/health/{started,ready,live}` 200 on 8182, 404 on 8181,
`/api/catalog/v1/config` without a token 401; Trivy 0.75.0 **without exceptions**: 0 CRITICAL (82 HIGH, like
upstream: nothing else changes). The smoke on the upstream image fails, as expected, on the package
version. To go back to the direct copy: delete this folder and its Trigger, and put back
`VALUES=deploy/graal/values.yaml:polaris.image` in `polaris.env`, when an upstream version > 1.8.0
carries a fixed `ca-certificates`, no eMudhra anchor, and the two fixed libraries.

### polaris-admin-tool

**Not a workload image**: Polaris's `bootstrap` initContainer (`deploy/graal`
`polaris.adminToolImage`), which creates the schema and the realm's `root` principal. [ADR 0116](../docs/adr/0116-derived-images-for-tls-trust.md)
(Vincent's decision of 2026-11-12). The `polaris` Dockerfile, except for the base: the copy
`graal/polaris-admin-tool:1.8.0` at the same digest (since 2026-11-12). Same table as `polaris`: `ca-certificates` 2025.2.80 →
**2026.2.92**, eMudhra anchors of the system store → **0** (5 on the blocklist), JRE cacerts **0** out of 117,
and `httpclient5` 5.6.3 → **5.6.4** (since 2026-12-24; the tool ships no `kafka-clients`).

Measured on 2026-11-12 (base `apache/polaris-admin-tool@sha256:34dde19b…`, same amd64 manifest as the copy):
`docker build` green (guard passed); `smoke.sh` green — uid 10000:10001 by default, package, 0 eMudhra everywhere,
PostgreSQL 17, the chart's initContainer script (root secret in a discarded file, `-f`) with
`--read-only --tmpfs /tmp --cap-drop=ALL` without `--user`: "Bootstrap completed successfully", then "1 realm(s)
already bootstrapped", 8 tables; Trivy 0.75.0 **without exceptions**: 0 CRITICAL (68 HIGH). The smoke on upstream
fails on the package version. Kaniko not replayed for this folder (same Dockerfile as `polaris`, green under
Kaniko v1.23.2 on 2026-11-11).

### keycloak

**Not a workload image**: the platform's identity server (`deploy/keycloak`,
`keycloakx.image`, two replicas in dev and prod). [ADR 0116](../docs/adr/0116-derived-images-for-tls-trust.md).
Derived from `quay.io/keycloak/keycloak:26.7.4` as the chart pulls it (Harbor proxy `quay-proxy`, amd64
manifest `sha256:3d911baa…`, index `sha256:82a77884…`). Keycloak is Apache-2.0: publishing it in the public project
raises no licensing question. A single difference from upstream, TLS trust:

| What | Upstream 26.7.4 | Derived image |
|---|---|---|
| `ca-certificates` (the image's rpm database, the one trivy reads) | 2025.2.80_v9.0.305-91.el9 — CVE-2026-114406, CRITICAL | **2026.2.92_v9.0.319-90.3.el9_8** |
| eMudhra / emSign roots in the JVM cacerts (`/etc/pki/ca-trust/extracted/java/cacerts`) | 4 out of 146 entries | **0** out of 117 |
| `tls`/`email`/`objsign` PEM bundles, OpenSSL hashed directory | emSign present | **0** (5 anchors on the blocklist) |

**Why two stages.** Upstream is a ubi9-micro: no microdnf, no rpm, and its `trust` does not start
(`libp11-kit.so.0` missing, measured) — `update-ca-trust` regenerates nothing there. The `ca` stage starts from a UBI 9.8 already
in Harbor and already pulled by CI (the copy `graal/polaris:1.8.0`), puts its own `ca-certificates` at the
exact version into it, downloads the package, verifies its Red Hat signature (`rpm -K`) and installs it with `rpm --root -U
--noscripts` into a copy of only Keycloak's trust files and rpm database. It checks by
digests that its trust sources are identical to those of the copy, applies the blocklist,
extracts, checks that the resulting store is identical, then runs the guards (bundles, hashed directory, cacerts).
The final stage EMPTIES `/etc/pki/ca-trust`, `/usr/share/pki` and `/var/lib/rpm` before copying the result there
(otherwise a hashed directory entry removed by the extraction would survive), and redoes the guard with ITS JVM
(`keytool -cacerts`, cacerts link). Only `openssl/ca-bundle.trust.crt` still names the emSign anchors, as an
explicit-rejection "TRUSTED CERTIFICATE": this is the form update-ca-trust gives to a blocklist.

**What does not change**: `/opt/keycloak` (no `kc.sh build` added; the chart runs `kc.sh start` without
`--optimized`, which builds at startup as with upstream — "Server configuration updated and persisted"
in the smoke log, identical), the ENTRYPOINT `/opt/keycloak/bin/kc.sh`, the ENVs, `USER 1000` (uid 1000,
primary gid 0, that of upstream and of the chart's `podSecurityContext.runAsUser`). The chart does not set
`readOnlyRootFilesystem` (and `kc.sh start` writes under `/opt/keycloak`): the smoke does not set it either.

Measured on 2026-11-12 (Docker 29.8.2; `ca` stage on `apache/polaris@sha256:347615e7…`, same amd64 manifest
as the copy): `docker build` green, Kaniko v1.23.2 green outside the cluster with the CI's `--registry-map` (the
first attempt, `COPY --from=upstream / …`, failed under Kaniko — "read /proc/1/attr/apparmor/current" — hence the
copy of only the useful files; the image produced by Kaniko was not started); `smoke.sh` green — uid 1000:0
by default, package (rpm database read by the tool), 0 eMudhra (cacerts, PEM, hashed directory), `admin` realm rendered
by `helm template` and imported, `graal` theme mounted, PostgreSQL 17, the StatefulSet's variables and arguments
(`jdbc-ping`, health, metrics), `--cap-drop=ALL` without `--user`: `:9000/health{,/started,/ready,/live}` 200,
OIDC discovery 200 and `graal-ui` (PKCE) login page 200 with `graal.css`, behind ingress
headers (`X-Forwarded-Proto: https`: the realm is in `sslRequired: all`). The smoke on upstream fails on the
package version; the final guard replayed in upstream fails (code 1).

⚠️ **Trivy 0.75.0 without exceptions: the image derived from 26.7.4 still has 4 CRITICAL**, all in Keycloak
jars and unrelated to eMudhra: netty-handler 4.1.136 (CVE-2026-75595), bcprov 1.84 ×2 (CVE-2026-8763),
freemarker 2.3.32 (CVE-2026-84939) — upstream has 5 (those + CVE-2026-114406). The blocking CI scan
will turn red. **Keycloak 26.7.5** fixes them: the same derived image with
`BASE=registry.example.com/quay-proxy/keycloak/keycloak:26.7.5@sha256:6529db34610ce6328824218dce3bbe55c4ba4757bc5c8a09b5a4c746e28b6e9d`
is at **0 CRITICAL** (14 HIGH), `smoke.sh` green (same list). 26.7.5 keeps 2025.2.80 and its 4 emSign: the
derivation remains necessary. 26.8.2 (0 CRITICAL, `ca-certificates` already fixed) keeps 1 emSign anchor in its
cacerts. Upgrading is Vincent's decision (dev then prod, and `dev/compose.yaml`).

**2026-12-31: Keycloak 26.8.4** (CVE-2026-127227, CRITICAL, fixed in 26.8.3): an account signed in through an identity provider could
take the place of any other user of the realm, administrators included. Every installation that declares an identity provider must
upgrade. The base now ships the fixed JDK and `ca-certificates`, so only the eMudhra removal is left. The upgrade migrates the
database: take a backup first, and expect no way back to 26.7 without restoring it.

Return to upstream: a Keycloak whose store no longer carries any eMudhra anchor — delete this folder and its
Trigger, point `keycloakx.image` back to `quay-proxy`. Changing the Polaris version requires carrying the digest
over to `BUILDER` (no check reminds you).

### starburst

**Not a workload image, and NO TRIGGER**:
Starburst Enterprise 482-e.6, a tenant's dedicated SQL engine (ADR 0100), armed in dev only
(`deploy/graal/values-dev.yaml`, `api.starburst.image`). SEP is proprietary: the derived image pipeline
publishes to `graal-runtime`, a PUBLIC project, and pushing there would redistribute SEP. And graal-api only creates a pull
Secret for an image under `starburst-proxy/`, with the sole `graal-starburst-puller` robot: a derived
image in a private project could not be pulled in the customer's namespace without changing graal-api
(`STARBURST_PRIVATE_PREFIX`, `graal.datawarehouse.starburst.pull.allowed-usernames`).

The move, that of `backend/Dockerfile`: the JRE is a Temurin 25.0.4.1 under `/usr/lib/starburst/jvm` (trivy
does not see it); its cacerts loses its 4 emSign entries by pattern (118 → **114**), owner and permissions
restored (`starburst:root 644`), build guard. The image has no grep, awk or sed (Hummingbird OS): filter
in bash. No rpm, no `trust`: the system store cannot be regenerated, and nothing in the image reads it.
`USER 1000:0` (upstream writes `starburst:root`, by name).

Measured on 2026-11-12 (base `starburstdata/starburst-enterprise@sha256:45658652…`, amd64 manifest of the docker.io index
`sha256:60546a09…` — the `starburst-proxy` proxy was not read, the robot not being on this workstation):
`docker build` green; `smoke.sh` green — uid 1000:0, 114 entries and 0 eMudhra, read-only rootfs, `/tmp`
and `/data/starburst` in memory, no capability, WITHOUT a license: `/v1/info` `starting:false`, and
`SELECT count(*) FROM tpch.tiny.nation` = 25. Kaniko and trivy not replayed (nothing is published).

## What the trials taught, to carry over into the design

Measured on these images on 2026-09-28; none of this is carried over yet into
`run-orchestrator.md`.

| § | Finding | Consequence |
|---|---|---|
| §4.1 | Envoy answers **403**, not 401, when only the audience differs | adjust the doc ("without a valid token: 401") or the backend tests |
| §4.1 | no unauthenticated route in `guard` | `tcpSocket` readiness probe on 8443 |
| §3.22 | `jobmanager.sh start-foreground -Djobmanager.memory.process.size=…` **does not start**: a glued `-D…` in 2nd position is read as the host name | write `-D jobmanager.memory.process.size=${GRAAL_MEMORY_MB}m` (separated); `taskmanager.sh` and `standalone-job.sh` accept the glued form |
| §3.9 | the `-D` passed to `flink run -t local` do NOT configure the filesystems (with `-Ds3.endpoint`, the request went to real AWS) | `s3.endpoint` and path-style in the `config.yaml` of `FLINK_CONF_DIR` (ConfigMap), ALSO in single mode |
| §2.6 | `/tmp` must be executable | `emptyDir`, never a `noexec` tmpfs |
| §3.4 (lowcode flink) | all dependencies of the generated pom are `provided`, yet `flink-parquet`, `flink-connector-jdbc` and the PostgreSQL driver are NOT in `/opt/flink/lib` | a lowcode parquet or JDBC job will fail with `ClassNotFound`: move these dependencies to `compile` (the jvm-builder repository has them) or add them to the flink image |
| §3.20 | Sqoop 1.4.7 incompatible with Hadoop 3.4 | settle Q8: Spark JDBC facade (to be written on the spark-py and backend side) |
| §3.8 | `ray job submit` exits with **1** when the job fails (`sys.exit(3)` → 1), 0 if it succeeds | the job's code is not relayed |
| §3.12 | ps-lite does a ZMQ bind on `DMLC_PS_ROOT_URI`: a host name on the scheduler side → "bind failed" | `DMLC_PS_ROOT_URI=$POD_IP` for the scheduler; server and worker can target `scheduler.r-<key>…`; scheduler and server exit on their own with 0 after the worker |
| §3.13 | xgboost 3.3.0 API verified with 2 workers | `RabitTracker(n_workers, host_ip, port=0)` → `.start()` → `.worker_args()` → `collective.CommunicatorContext(**args)` |
| §3.11 | `torchrun --nnodes --node-rank --master-addr --master-port=29500 -m module` verified in gloo with 2 nodes | compliant |
| §3.7 | `Client()` without an argument reads `DASK_SCHEDULER_ADDRESS` | compliant |
| §3.16 | Airflow 3.3.2: `DagBag` lives in `airflow.dag_processing.dagbag` (`airflow.models.dagbag` only has `DBDagBag` now), without `include_examples`; without a prior `airflow db migrate`: "no such table: dag" | fix the record's script; task logs go to the console (point of §12 lifted) |
| §4.2 | Superset: `superset run` is the development server | gunicorn; `guard` must set the identity header and strip the client's |
| §4.2 | Metabase OSS has no header authentication, and JWT SSO is paid | the "local account created at bootstrap" requires handing a password to the user, against "no secret in graal-run": **design decision** |
| §4.3 | TF Serving has no listen address option (confirmed) | REST on `0.0.0.0:8080`, protected by the network only (PR 3 and 5) |
| §2.6, resolver | `RuntimeImageResolver.resolve` appends `-gpu` to the full REFERENCE (`…/python-ml:<tag>-gpu`), whereas CI publishes distinct repositories `graal-runtime-gpu/pytorch-gpu:<sha>` and `graal-runtime-gpu/tensorflow-gpu:<sha>`. **Fixed**: the resolver reads the `pytorch-gpu` / `tensorflow-gpu` / `xgboost-gpu` keys (F4.3, lot L05); they still have to be filled in (2026-10-23, dev). And the suffix applies to EVERY type (`resolve` serves the main container of each job): `JobManager` and `KubernetesJobSchedulerAdapter` already refuse `gpu` for python, flink, knime, mxnet, xgboost, dbt, ray, airflow, hadoop and docker, but not for spark, dask, tensorflow, pytorch, lowcode or database-migration — a spark `gpu` job already pulls `spark-py:3.5.9-gpu` today, which nothing publishes (ImagePullBackOff) | backend: refuse `gpu` (501 `feature_disabled`) for every type without a published `-gpu` image; then, if NVIDIA redistribution is approved, keys `pytorch-gpu` (types `pytorch`, `xgboost`) and `tensorflow-gpu` (type `tensorflow`) in the table, read instead of the suffix (ADR 0016, update of 2026-09-28) |
| §3.10, 3.11, 3.13 | in the Python family images, `site-packages` belongs to root (unlike `python`) | a `pip install` at run time must go through `--target /workspace/lib` + `PYTHONPATH`, or a `PYTHONUSERBASE` under `/workspace` |
| §4.3 | MLflow logs `torch==2.13.0` without the `+cpu` suffix | a served torch model would reinstall the CUDA wheel: pass `pip_requirements` explicitly |
| §3.1 | under `readOnlyRootFilesystem`, a bare `pip3 install` fails in `python` | run.sh must use `pip3 install --user --no-index --find-links /workspace/files` |
| §3.22 | Python FlinkRunner with PROCESS harness: without shared storage, the taskmanager does not find the artifacts stored by the driver's job server in ITS `/tmp` | the driver must pass `--flink_submit_uber_jar` (or a shared `--artifacts_dir`); the taskmanager must have a writable current directory (image: `WORKDIR /tmp`) |
| §3.14 | KNIME ≥ 5.9 no longer has batch execution ("KNIME Batch Executor is not installed", code 5) | image at 5.8.4, frozen (Vincent's decision); the type will no longer be able to follow KNIME versions |
| §3.15 | the Liquibase CLI called by `LiquibaseCommandLine` ignores `--classpath` | launch through `LiquibaseLauncher` (done in the image); the record can keep `classpath:` in the `--defaults-file` |
| §4.2 | Superset 6.1 ignores `AUTH_REMOTE_USER` as long as its SPA login view is mounted | `CUSTOM_SECURITY_MANAGER` (done in the image); `guard` must set `X-Graal-User` on `/login/` at first access |
| §4.2 | Zeppelin: Thrift servers and py4j gateway off the loopback, with no option to prevent it | fixed in the image (`LD_PRELOAD` bind-loopback + two settings); nothing to do in `deploy/` |
| §3.10, 3.11, 3.13 (GPU) | TensorFlow then triton in one process: SIGSEGV | two images, `pytorch-gpu` and `tensorflow-gpu`; a GPU job can no longer mix TF and torch; resolver: `<name>-gpu` key per type (ADR 0016, update) |

## Rebuilding and testing

Replayed in full on 2026-09-28, twice (10:15–11:10 then 19:33–19:55, the 34 folders;
order below not followed, up to five builds in parallel; local `rt.sh`, same loop). Two logging traps: a smoke that does `tee /dev/stderr` (flink-beam)
TRUNCATES the file if stderr is redirected to it directly — go through `2>&1 | cat > journal`;
and the Apache archives come from `dlcdn.apache.org` (hadoop, zeppelin).

From the repository root, once Docker Desktop is back (`docker info --format
'{{.ServerVersion}}'` prints a version). If a build fails with "error getting
credentials" (`desktop.exe` credential helper under WSL):
`export DOCKER_CONFIG=$(mktemp -d) && echo '{}' > $DOCKER_CONFIG/config.json && ln -s ~/.docker/cli-plugins $DOCKER_CONFIG/cli-plugins`
(anonymous pulls, the user's configuration is not touched).

ORDER matters: the `flink-beam` smoke uses the `flink` and `beam-python` images,
that of `jvm-builder` uses `flink`, those of `toolbox` and `lowcode` start
`python:3.11-slim-bookworm` as a fake graal-api, that of `unit-guard` requires `openssl`
and `python3` on the host. The loop starts with the eight images that the review requires
first (spark-py, unit-guard, kafka, rstudio, flink, airflow, python-ml, mlserver), then
those modified since the outage (python, jupyter, code-server), then the rest; each
build and each smoke leave their log in `/tmp/graal-rt-<name>.log`.

```
for x in spark-py:3.5.9 unit-guard:1.39.1 kafka:4.3.2 rstudio:4.6.1 flink:1.20.5 \
         airflow:3.3.2 python-ml:2026-09-28 mlserver:1.7.1 \
         python:3.11 jupyter:2026-09-21 code-server:4.151.0 \
         toolbox:3.21 lowcode:3.21 jvm:21 hadoop:3.4.3 liquibase:4.33.0 beam-java:2.76.0 \
         beam-python:2.76.0 flink-beam:1.20.5-beam2.76.0 jvm-builder:17 knime:5.8.4 \
         dask:2026.8.0 ray:2.58.0 pytorch-gpu:2026-09-28 tensorflow-gpu:2026-09-28 mxnet:1.9.1 dbt:1.11.15 \
         pulsar:4.0.14 tfserving:2.20.0 torchserve:0.12.0 superset:6.1.0 \
         metabase:0.63.18.2 grafana:13.2.9 zeppelin:0.12.1; do
  n=${x%%:*}
  { docker build -t graal-rt-test/$x runtime-images/$n/ \
      && runtime-images/$n/smoke.sh graal-rt-test/$x; } >/tmp/graal-rt-$n.log 2>&1 \
    && echo "SMOKE OK $n" || echo "FAILED $n (log: /tmp/graal-rt-$n.log)"
done
docker images 'graal-rt-test/*' --format '{{.Repository}}:{{.Tag}} {{.Size}}'
```

`pytorch-gpu` and `tensorflow-gpu` are built and tested locally; CI publishes them
to the private project `graal-runtime-gpu` (2026-10-23).

Real GPU pass (second card; under WSL, both GPUs stay visible):
`SMOKE_GPU=device=1 runtime-images/pytorch-gpu/smoke.sh graal-rt-test/pytorch-gpu:2026-09-28` and
`SMOKE_GPU=device=1 runtime-images/tensorflow-gpu/smoke.sh graal-rt-test/tensorflow-gpu:2026-09-28`.
If a `diff` appears on `lib.sha256` or `repo.sha256`, or if `sha256sum -c` fails on
`plugins.sha256` at build time, a Maven Central file has changed: report it, do not
regenerate the lock blindly.

Regenerating `plugins.sha256` (only if the `maven-dependency-plugin` version changes,
in BOTH `pom.xml`): in an empty folder, a `pom.xml` without dependencies that declares
only this plugin, then, under JDK 17 and Maven 3.9.16,
`mvn -B -q --strict-checksums -Dmaven.repo.local=$PWD/r org.apache.maven.plugins:maven-dependency-plugin:<v>:copy-dependencies`
and `cd r && find . -type f \( -name '*.jar' -o -name '*.pom' \) -print0 | sort -z | xargs -0 sha256sum | sed 's#  \./#  #'`
(no `maven-metadata*.xml` must appear: it would betray a version range).
Verify the plugin jar (sha1 from Central, PGP signature against
`https://downloads.apache.org/maven/KEYS`) and copy the list into `liquibase/` AND
`beam-java/`.

## Publication by CI

One Trigger per published folder, all on the same model,
same TriggerTemplate and same Pipeline for the 32: they differ only by
`CONTEXT_BUILD`, `IMAGE`, `PIPELINE_NAME` (= folder = Harbor repository, re-read by the Trivy
report) and `CACHE_REPO`. Sparse clone of the single folder: each `COPY` must stay within
the image folder (verified for the 34 folders). **36 folders, 36 Triggers**:
`pytorch-gpu` and `tensorflow-gpu` have theirs, to the PRIVATE project `graal-runtime-gpu` (NVIDIA licenses, see "Licenses to know"). Kaniko v1.23.2, `--registry-map` to the
Harbor proxies; the seven `COPY --chmod=0755` target scripts already executable in
the repository (mode 755 preserved by a plain `COPY`): nothing depends on Kaniko's support
for the flag, not tested here.

To know before the first push of `main` that touches this folder:
- **32 Triggers fire together** when this branch is merged — all of them: the 27 added
  folders that have one, plus python, spark-py, toolbox, jupyter and code-server, modified, while the quota of the
  CI namespace (`requests.memory: 16Gi`, 4 Gi per Kaniko) only lets about
  **four at a time** through. The others wait (`ExceededResourceQuota`), but
  the PipelineRun's 2 h timeout runs during the wait: the last ones will fail on
  timeout and will have to be rerun;
- the heaviest (`jvm-builder`, `flink-beam`, `knime`) come close to the Kaniko step's 8 Gi
  memory limit and the node's ephemeral storage: not tested;
- `pytorch-gpu` and `tensorflow-gpu` (≈ 8 GB each) go to the PRIVATE project
  `graal-runtime-gpu`, never to the public project.

## Contract imposed by the scheduler (reading the legacy FreeMarker templates)

Source: the former monorepo, `platform/application/api/system/extensions/
kubernetes-scheduler/src/main/{resources/templates,java}` (path fixed on
2026-09-24: the legacy code is mounted on this workstation at the former monorepo, not
`/home/devil/git/team` — READ-ONLY, no change inside)
(`KubernetesJobSchedulerAdapter.java`, `KubernetesWorkspaceSchedulerAdapter.java`,
both present and verified), read-only. Summary for the backend agent who will
rewrite these templates:

**Python job** — `batch/v1 Job` pod, `${key}-driver` container, args
`["/bin/run.sh"]` (run.sh is mounted through a configMap, as 0755, on `/bin/run.sh`).
run.sh does `pip3 install /workspace/*.whl|*.tar.gz` or
`pip3 install -r /workspace/requirements.txt` then
`python3 -m ${module}` / `python3 /workspace/${file}`. Key mounts:
`workspace-volume` (emptyDir) → `/workspace` (code + libs, filled by a
`prepare-s3` init-container that runs `aws s3 cp` with **tenant** credentials,
no call to graal-api); `tmp-volume` (emptyDir) → `/tmp`;
`kubeconfig-volume` → `/custom/kube`. Env (checked line by line in `job.yaml.ftl`
l.541-585): `GRAAL_TENANT`, `GRAAL_BRIDGE`, `GRAAL_PROJECT`, `GRAAL_JOB`,
`GRAAL_RUN`, `SERVICE_ACCOUNT_NAME=${job.id}-sa`, `HADOOP_CONF_DIR=/etc/hadoop/conf`,
`HADOOP_TOKEN_FILE_LOCATION=/hadoop/tokens-file`,
`KUBECONFIG=/custom/kube/config`, + user `job.options.env`. Additional mount
not listed previously: `run-command-volume` → `/bin/run.sh`
(readOnly, 0755) and `tokens-hive-volume` → `/hadoop/tokens-file` (readOnly).

**Spark job** — same contract as Python, + `SPARK_HOME=/opt/spark`,
`run.sh` calls `/opt/spark/bin/spark-submit`. **Contradiction with plan P3**:
the legacy code submits with `--master k8s://...` (cluster mode, the driver creates the
executors); the plan wants LOCAL mode in a single pod → the generated `run.sh`/submit command
must change on the backend side (`--master local[*]`, removal of
`spark.kubernetes.*`, no more need for `${job.id}-sa` + the `edit` RoleBinding to
create executor pods). Nothing to do here on the image side, everything is flagged to the backend
agent.

**Low-code** — **no dedicated runtime**: an init-container
(`graalsystems/lowcode:1.0.0-release-6`, to be removed) that calls
`POST {api-endpoint}/api/v1/code?download&source=etl&destination=${mode}`
(`mode` ∈ pyspark/pandas/flink/ray/apache_beam/dask), unzips into `/workspace`,
then the job continues with the normal runtime image (python/spark/...) according to `mode`.
Mechanism checked at the source (`KubernetesJobSchedulerAdapter.java`, method
`preLowCode` l.1703-1820, called l.1301): a job of type `LowCodeOptions` is
turned into a job of the target type (`SparkOptions` for pyspark/apache_beam,
`PythonOptions` for pandas, `FlinkOptions`, `RayOptions`, `DaskOptions`) with a
`VirtualLibrary` named `src/code.py` (or `target/flink.jar`/`beam.jar`) and a
metadata `lowcode=true` + `definition` (the serialized JSON DAG) + `mode` set on this
new job. It is this `lowcode` metadata that triggers the conditional inclusion of
`low-code.yaml.ftl` in `initContainers` (`job.yaml.ftl` l.413 and l.579, two
rendering points — driver + pod-level template probably, to be confirmed on the backend
side). The legacy docker images hard-coded in `preLowCode`
(`graalsystems/spark:python-3.3.1-release-2`, `graalsystems/python:3.9-release-2`,
both marked `// TODO` in the source code) are those that
`runtime-images/python` and `runtime-images/spark-py` replace. See
[`lowcode/IMPORT.md`](../lowcode/IMPORT.md) (low-code engine, repository root) for what follows (3 different calling conventions found
for "how graal calls lowcode", to be checked before the J2 proxy).

**Jupyter workspace** — `apps/v1 Deployment`, no command/args (image only),
mount `workspace-conf` → `/home/jovyan/.jupyter/jupyter_notebook_config.py`
(empty password/token — access goes through the `oauth2-proxy` sidecar in front).

**VS Code workspace** — `Deployment`, args
`["/home/coder/projects/", "--auth", "none"]`, `PORT=8080`, mount
`workspace-volume` (emptyDir) → `/home/coder/projects/`.

**All current images are on `docker.io/graalsystems/*` or
`docker.io/graalsystems`-adjacent** (destined for deletion, cf.
`docs/relaunch-plan.md`) — replaced here by
`registry.example.com/graal-runtime/<name>:<tag>`.

## Gaps found (for the backend / scheduler agent, nothing fixed here)

1. **No `securityContext` on job pods** (no `runAsNonRoot`, no dropped
   capabilities, no `readOnlyRootFilesystem`). Only the *legacy* spark driver/executor
   pod (cluster mode, to be removed with P3) has `fsGroup: 2000`. The images in this
   folder run non-root by default *on their own*, but without `fsGroup` on the pod side,
   the mounted `emptyDir` (`/workspace`, `/home/coder/projects/`, etc.) will be created
   with Kubernetes' default ownership (often root) — to be fixed in the
   new templates (securityContext macro mentioned in plan §5).
2. **`ServiceAccount` + `RoleBinding→ClusterRole edit` created per job/workspace** —
   anti-pattern already identified in the plan (P3/S6), confirmed by reading the code: to be
   replaced by the single platform SA `graal-runner`.
3. **`sudo chown -R coder:coder /home/coder/` in the legacy vscode initContainer** —
   incompatible with PSA restricted. Settled on the image side here (correct ownership at build time),
   but the initContainer itself must disappear from the new templates.
4. **`jupyter` port probably wrong** in the workspace Deployment (`8080`
   declared vs `oauth2-proxy` routing to `8888`) — see the jupyter section
   above.
5. **3 different conventions found for the graal → lowcode call**
   (`/code?verify&...` on the `RemoteCodeVerifierAdapterImpl.java` side,
   `/api/v1/code?download&...` on the scheduler side, `/tasks/actions` on the real FastAPI
   router side) — full detail in [`lowcode/IMPORT.md`](../lowcode/IMPORT.md) (low-code engine, repository root).

## Not verified / known limits

- **The 34 images rebuilt and SMOKE OK on 2026-09-28 (19:33–19:55)**. Real GPU
  pass: tensorflow-gpu OK, pytorch-gpu OK (torch on sm_120, cuDNN convolution, `torch.compile` through triton, xgboost `device=cuda`). It only ran on an RTX 5060 Ti
  (sm_120) under WSL; not on the target's RTX PRO 2000, nor in multi-GPU, nor under a cluster's
  GPU Operator.
- **apt/apk pinning**: the Alpine, Debian and Ubuntu repositories only keep the latest
  revision of a package. Each build will break, outright, at the next OS security
  update (for example `curl=8.5.0-2ubuntu10.15`, pinned by nine images on
  Ubuntu 24.04), until we re-pin. This is intended (outright failure rather than drift),
  but it affects the 30 images that pin an OS package.
  It happened on 2026-10-15 (Debian 13 `+deb13u7`, Ubuntu `ubuntu10.16`): see "Back to green on
  2026-10-15".
- **pip**: `python`, `spark-py`, `mlserver` and `torchserve` now install from a
  lock with digests like the Python and Beam families (second pass of 2026-09-28);
  images rebuilt and smokes passed on 2026-09-28. `python-ml` still resolves
  on two indexes with `unsafe-best-match`: no risk at build time (`--require-hashes`
  refuses any unknown file, whatever the index), but version selection, when
  regenerating the lock, can take a package from either index.
- No round trip to a real S3 or to the Iceberg REST facade (L-I1), no
  Trino read of a table written by these images, no real graal-api JWKS
  for `guard` (nor its WebSocket relay), no real MLflow facade (L-I2).
- No image has been admitted by a **real** PSA restricted controller (Kyverno, k3d):
  only simulated (`--cap-drop=ALL --security-opt=no-new-privileges`, Docker's default
  seccomp).
- Nothing is pushed to `registry.example.com`: the `graal-runtime` project does not exist
  yet (move D4); local digests only.
- TensorFlow 2.21 on sm_120: works through JIT compilation of the PTX (the wheel stops at `compute_90`); performance not measured. The JRE 17.0.5 embedded by KNIME 5.8.4 has not been audited (CVE).
- `guard`'s JWKS is read over plain HTTP on `graal-api:8080`, as the design
  provides: its trust rests on the cluster's internal network (NetworkPolicy).
