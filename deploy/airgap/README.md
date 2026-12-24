# `deploy/airgap/` — installing graal with no outbound access (register F9.4, 2026-10-10)

Two scripts, two workstations:

| Step | Where | Command | What it produces |
|---|---|---|---|
| 1. Bundle | a workstation that reaches the source registry (the vendor's Harbor) **or** that has the images in its docker daemon | `deploy/airgap/bundle.sh --output <dir> --values-graal <f>… --values-keycloak <f>… [--set-graal k=v]… [--image <ref>]… [--from-docker <table>]` | `charts/` (the three charts, `helm package`), `images/` (one OCI layout per pulled image — **digest preserved** — or a `docker save` archive), `manifest.tsv`, `SHA256SUMS`, `values/`, `render.yaml` |
| 2a. Push | a workstation of the site that reaches YOUR registry | `deploy/airgap/install.sh --bundle <dir> --step push --registry <prefix as seen by the nodes> [--push-registry <address as seen by the workstation>] [--insecure]` | `SHA256SUMS` verified; images pushed (`crane push`); `generated/graal-airgap.yaml` and `generated/keycloak-airgap.yaml` |
| 2b. Install | a workstation that reaches the Kubernetes API | `deploy/airgap/install.sh --bundle <dir> --step helm -n graal --values-graal <f>… --values-keycloak <f>…` | `graal-keycloak` then `graal`, from `charts/`, your values then the generated overlays |

`--step all` chains 2a and 2b when a single workstation reaches both. Tools: `helm` ≥ 3.14 and `crane`
(go-containerregistry, Apache-2.0), plus `docker` for `--from-docker`. No chart repository: the
keycloakx subchart is vendored.

## What the bundle contains, and why it is the right list

Images are not listed by hand: `bundle.sh` **renders** the charts with YOUR values and reads
every `image:` of the containers and init containers, then every `GRAAL_RUNTIME_IMAGE_*` of the graal-api
ConfigMap — the images that graal-api will pass to users' jobs. A runtime image absent
from the bundle would give a job in `ImagePullBackOff` on the site; an empty value (`api.runtimeImages.<type>:
""`) turns the type off (501) instead of letting it fail. `--runtime python,toolbox` restricts the list,
`--without-runtime` removes it, `--image` adds what the chart does not render (your PostgreSQL, the system
images of your Kubernetes distribution).

`manifest.tsv`: one line per image — the target reference (without digest), the file, the type
(`oci` / `docker`), the expected digest (the one in the values, if there is one), the bundle's digest, and the
job types it serves.

## The registry: `global.imageRegistry`

`global.imageRegistry` is MANDATORY (DP-1, 2026-11-12): the chart's references are
RELATIVE to it (`graal/graal-api`, `graal-runtime/python`…), and `graal.registry` (`_helpers.tpl`) prefixes
them with it — rendered images **and** runtime images. At bundle time, set the SOURCE registry (the one the
vendor gives you): `--set-graal global.imageRegistry=<source registry>` and, on the keycloak side, the full
`keycloakx.image.repository`. `install.sh --step push` then writes
`global.imageRegistry: <prefix>` (YOUR registry); the path stays the same. It also writes, per component, the tag and the **digest read back from your
registry** (`crane digest`): a Harbor digest is worth nothing once the image has been repackaged
(`docker save` recomposes the manifest), and the chart pulls by digest (ADR 0030). With an OCI layout
(`crane pull --format=oci`), the digest is preserved — but only for the pulled platform
(linux/amd64): a multi-platform INDEX digest cannot be recovered, hence the systematic
read-back. The Keycloak image (subchart) is set with `keycloakx.image.repository`, which the
keycloak overlay sets.

## Proven

`dev/airgap/proof.sh` (under `dev/lock.sh stack-a 60m`) plays it on a k3s node whose ONLY docker
network is `--internal` (no egress), local registry on that network, `--system-default-registry`
so that even pause and CoreDNS come from the registry. Result and limits:
`dev/k3d/platform/README.md`, "Air-gapped installation".

## What is not covered

| # | Point | Why |
|---|---|---|
| 1 | cosign signature of the images on the site | `crane push` copies the layers, not the signatures (`sha256-….sig` artifacts): copy them again with `cosign copy` if signature verification is required where you are |
| 2 | System images of YOUR distribution | the proof embeds those of k3s (pause, CoreDNS) through `--image`; another distribution has its own |
| 3 | `deploy/postgres` (Zalando) | packaged, but its operator and the Spilo image are outside the bundle: the vanilla profile takes a supplied database |
| 4 | Registry with authentication | `crane auth login` on the pushing workstation, and an `imagePullSecrets` in your values (`kubectl create secret docker-registry`) |
