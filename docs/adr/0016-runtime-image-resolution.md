# ADR 0016 — Runtime image resolution

**Date**: 2026-09-25 · **Status**: accepted · **Scope**: `backend/system/extensions/kubernetes-scheduler`,
`backend/app/src/main/resources/application.yml`, `deploy/graal` (`api.runtimeImages` keys), `dev/k3d/platform`

## Context

The job images were **hardcoded** in the scheduler and its templates, all on Docker
Hub, all bound to disappear (`docs/relaunch-plan.md`: "the `docker.io/graalsystems` images
are bound for deletion") and none admissible on the paved road (Kyverno `only-harbor-images`):

| Where | Image | Role |
|---|---|---|
| `KubernetesJobSchedulerAdapter#preLowCode` | `graalsystems/spark:python-3.3.1-release-2`, `graalsystems/python:3.9-release-2`, `graalsystems/flink:…`, `graalsystems/ray:…`, `graalsystems/dask:…` | main container of a low-code job |
| `#preDatabaseMigration` | `docker.io/graalsystems/liquibase:1.0.0-release-2` | database migration |
| `#getInitContainers` | `amazon/aws-cli:2.7.32` | library download |
| `pull-secrets-and-files.yaml.ftl` | `dwdraju/alpine-curl-jq:latest` | files and secrets of the run |
| `kubeconfig.ftl`, `reaper.yaml.ftl` | `bitnami/kubectl:1.24.3-debian-11-r9` | removed (they assumed an API token that the platform no longer gives) |
| `job.yaml.ftl` | `${job.options.dockerImage}` | the main container: what the client sends, or nothing |

For a `python` or `bash` job created by the API, **nothing** provided an image if the client sent
none: the Job was rendered with an empty `image:`. A real run had never run, nobody had
seen it (workstream 12, `docs/handoff/J3-12.md` §1).

On the other side, `runtime-images/` builds five non-root images, pinned by digest, with explicit
tags (`python:3.11`, `spark-py:3.5.9`, `toolbox:3.21`, `jupyter:2026-09-21`,
`code-server:4.138.0`), meant for the **public** Harbor project `graal-runtime` — public because
`graal-run` has no Secret, hence no pull secret (`deploy/CLAUDE.md`, convention 4).

## Decision

1. **A single door**: `RuntimeImageResolver`. No image enters a template anymore other
   than through it (`${image}`, `${toolboxImage}`, `${lowcodeImage}`).
2. **A configurable table** `graal.runtime.images.<name>`, one key per logical name, read from
   `GRAAL_RUNTIME_IMAGE_<NAME>`:

   | Name | Variable | Default |
   |---|---|---|
   | `python` | `GRAAL_RUNTIME_IMAGE_PYTHON` | `registry.example.com/graal-runtime/python:3.11` |
   | `spark` | `GRAAL_RUNTIME_IMAGE_SPARK` | `registry.example.com/graal-runtime/spark-py:3.5.9` |
   | `bash` | `GRAAL_RUNTIME_IMAGE_BASH` | `registry.example.com/graal-runtime/toolbox:3.21` |
   | `toolbox` (init containers) | `GRAAL_RUNTIME_IMAGE_TOOLBOX` | `registry.example.com/graal-runtime/toolbox:3.21` |
   | `lowcode` (init container of the exported code) | `GRAAL_RUNTIME_IMAGE_LOWCODE` | *(empty)* |
   | `flink`, `ray`, `dask`, `liquibase`, `docker`, others | `GRAAL_RUNTIME_IMAGE_<NAME>` | *(empty)* |

   The defaults are those of `runtime-images/README.md`. The chart emits them (`api.runtimeImages`,
   `deploy/graal/values.yaml` → `api-configmap.yaml`), and `deploy/check-env-contract.py` guarantees
   that every emitted key has a reader.
3. **An explicit `docker_image` in the job wins.** It is a field of the REST contract
   (`Options.docker_image`); cluster admission (Harbor only, PSA restricted) remains the judge
   of what it designates. The legacy `-gpu` suffix is applied by the resolver.
4. **A type with no configured image answers 501 `feature_disabled`** (`runtime-image/<name>`), rule 2
   of `CLAUDE.md`. Never a Docker Hub pull by default: the types outside the v1 scope
   (`tensorflow`, `pytorch`, `sas`, `knime`, `airflow`, `flink`, `ray`, `dask`, `liquibase`)
   go through the resolver and turn off cleanly as long as nobody gives them an image.
5. **On k3d, the same Harbor names are imported** into containerd (`dev/k3d/platform/up.sh`,
   `k3d image import registry.example.com/graal-runtime/python:3.11 …`, `IfNotPresent`):
   no local override, the k3d rendering targets exactly the `dev` images. This lifts
   defect 14 of `dev/k3d/platform/README.md` on the workstation side; on the platform side, the Harbor project still has
   to be created and filled (Vincent's action, `dev/push-images.sh --runtime`).

## Consequences

- `KubernetesJobSchedulerAdapter` no longer contains any `graalsystems/`, `amazon/`,
  `dwdraju/` or `bitnami/` string on a job's path (`job.yaml.ftl`, `pull-secrets-and-files.yaml.ftl`,
  `low-code.yaml.ftl`). The templates outside the scope (`workflow.yaml.ftl`, `workspace.deployment.yaml.ftl`,
  `*.tfjob`, `*.pytorchjob`…) keep their images: they cannot be reached without a type image,
  and are listed in `docs/handoff/J3-12.md` for S7/S8.
- The resolver is injected **by field** into the adapter (`@Autowired @Setter`, Harbor default):
  the module's tests build the adapter with its 15 positional arguments, and a 16th would
  make them all fail to compile. In the application, it is the Spring bean — hence the chart —
  that is authoritative.
- Changing an image = changing a chart value, reread when the pod restarts. Changing registry
  = changing the five values, without touching the code.
- `GRAAL_RUNTIME_IMAGE_LOWCODE` is read and not emitted (empty default): this is the expected output of
  `check-env-contract.py` as long as the low-code image of `runtime-images/` does not exist.

## What this decision does not settle

- The **provenance** of the images on the platform (Harbor `graal-runtime`, infra PR #704);
- the images of **workspaces** (`jupyter`, `code-server`) and of Argo **workflows**:
  same principles, to be wired when their adapters are taken up again (S7/S8);
- checking that an image exists before the run (`ImageCheckingRunEnricher` only looks at
  `DockerOptions`): on k3d, an absent image shows as `ErrImagePull` on the pod, not at the API.

## Update of 2026-09-28 — GPU variants

Point 3 ("the legacy `-gpu` suffix is applied by the resolver") no longer holds. There is
no `python-ml-gpu` image: GPU TensorFlow and torch do not coexist in the same process
(loading triton, which `torch._dynamo` pulls, after TensorFlow causes a segmentation fault, measured on
the image). The GPU variants are two separate images, `pytorch-gpu` (types `pytorch`, `xgboost`) and
`tensorflow-gpu` (type `tensorflow`) (`runtime-images/README.md`). The resolver must therefore read a key
`graal.runtime.images.<name>-gpu` (`GRAAL_RUNTIME_IMAGE_<NAME>_GPU`) instead of suffixing a reference,
and answer 501 `feature_disabled` (`runtime-image/<name>-gpu`) when it is empty. Code change to be
made in `RuntimeImageResolver` (outside this update, C8 merge in progress); the two images are
not published as long as NVIDIA redistribution is not validated.

## Update of 2026-10-02 — dbt, dask, ray (D1, v1.1 wave)

Three more keys have a default, and the three types run in local mode (one pod):
`graal.runtime.images.dbt` / `.dask` / `.ray` (`GRAAL_RUNTIME_IMAGE_DBT` / `_DASK` / `_RAY`) =
`registry.example.com/graal-runtime/<name>:9ff29ca0b892a1f0330944ea21222d04a1743661`, the SHA published
by the CI (content of `runtime-images/<name>/` unchanged since). `RuntimeImageResolver.typeOf` now names
`DbtOptions` (`dbt`) instead of deducing it from the class name. The chart emits them
(`api.runtimeImages`). Without a key, the type stays at 501 `runtime-image/<name>`.

## Update of 2026-10-24 — `pytorch-gpu` and `tensorflow-gpu` published (private)

The reservation of 2026-09-28 ("not published as long as NVIDIA redistribution is not validated") is lifted
for internal use: Vincent accepted the NVIDIA license on 2026-10-23. The two images are built by
the CI (#261) and published in the **private** Harbor project `graal-runtime-gpu`, never in the
public project `graal-runtime`; no public redistribution. Keys of the image table:

| Key | Variable | Value (dev, #264/#265) | Types served |
|---|---|---|---|
| `graal.runtime.images.pytorch-gpu` | `GRAAL_RUNTIME_IMAGE_PYTORCH_GPU` | `graal-runtime-gpu/pytorch-gpu:93e69f4b…@sha256:5080bcf9…` | `pytorch` (`gpu: true`) |
| `graal.runtime.images.tensorflow-gpu` | `GRAAL_RUNTIME_IMAGE_TENSORFLOW_GPU` | `graal-runtime-gpu/tensorflow-gpu:93e69f4b…@sha256:2b0d74aa…` | `tensorflow` (`gpu: true`) |
| `graal.runtime.images.xgboost-gpu` | `GRAAL_RUNTIME_IMAGE_XGBOOST_GPU` | **empty on dev**: a GPU `xgboost` job answers 501 `runtime-image/xgboost-gpu` there (the resolver does not fall back; the `pytorch-gpu` image can serve XGBoost, `device=cuda` — set the same reference there the day that is wanted) | `xgboost` (`gpu: true`) |

Empty by default (`application.yml`), hence 501 `runtime-image/<type>-gpu` on an installation that does not set
them; prod does not set them. The launch refusal comes BEFORE image resolution: on a target without
`metadata.gpu`, a GPU job returns 400 `GPU_UNAVAILABLE` without Job or pod (measured on dev on 2026-10-24, no pull).
**Remaining**: `graal-run` has no permanent pull secret for a private project (SECURITY.md §7.5); a real
GPU run will require either a per-run credential (mechanism of lot L1 of ADR 0083), or a decision from Vincent.

