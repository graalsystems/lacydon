#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# deploy/check-charts.sh — the authoritative check on graal's charts.
#
# Seven layers, and each catches what the others do not see:
#   1. `helm lint`        — is the chart a chart;
#   2. `kubeconform -strict` WITH THE CRD SCHEMA CATALOG (deploy/schemas/)
#      — are the objects well-formed, CRDs INCLUDED;
#   3. `deploy/check-rendered.py` — are the objects ADMISSIBLE: no forbidden
#      type, Harbor images only, PSA restricted, LimitRange caps.
#   4. `deploy/check-env-contract.py` — do the emitted variables carry the
#      names that the APPLICATION resolves? The first three layers were
#      green while 18 of the 22 ConfigMap keys were read by
#      nobody: an object can be well-formed, admissible, and configure
#      nothing at all.
#   5. `web/tools/keycloak-theme/sync-to-chart.sh --check` (keycloak only)
#      — is the login theme shipped as a ConfigMap the faithful copy of
#      `web/tools/keycloak-theme`;
#   6. `deploy/check-vault-keys.py` — does the `preflight-secrets` guard cover
#      ALL the mandatory Infisical keys, including those consumed by
#      `deploy/keycloak`? The list is in one chart, the consumers are
#      in three: two keys were missing, and Keycloak imported the realm with
#      the string "<no value>" as a secret, green pod.
#   7. `deploy/check-quota.py` — does the SUM of the limits fit in the
#      namespace's ResourceQuota (8 CPU / 16Gi by default)? Layer 3 bounds
#      each container; none bounded the total. Measured: prod requested
#      9.40 CPU for a cap of 8 — the last pod would have been refused at
#      admission, the Application staying `Synced`.
#   8. `deploy/install/` — the ADMINISTRATOR manifests (outside the chart): well
#      formed, and the `graal-run` Role identical to the rendering of the generic chart
#      `deploy/graal-runtime` (which a host platform may vendor).
#  10. `deploy/check-rules.py` — do the alerts (deploy/graal/observability/rules.yaml) and the
#      dashboards (deploy/graal/dashboards/*.json) only cite KNOWN series?
#      An `expr` on a misnamed series is well-formed, admissible, and dead:
#      it evaluates to empty and never fires. Plus: labels and runbook of each rule,
#      `vmalert -dryRun` if the image is on the workstation, and — warning — the copy of the
#      `graal-*` groups in the platform (GRAAL_RULES_COPY_DIR). And the operator's dev and
#      prod renderings (what ArgoCD syncs) carry NO VMRule: vmalert would take them all (`selectAllByDefault`).
#   9. `dev/k3d/platform/checks/secrets-k3d.py` — do the Secrets (names AND keys) that
#      the charts RENDERED FOR k3d cite (values-dev + values/<chart>-local.yaml)
#      exist on k3d? A values-dev key naming a platform Secret
#      passed the eight layers and left the k3d pod in
#      CreateContainerConfigError: `graal-postgres-cluster-walg-dev` (37c9f60e),
#      seen only at the next `up.sh` (2026-10-03).
#  11. the `trino.catalog.type: rest` mode (ADR 0084, Polaris: ADR 0087): rendering, kubeconform,
#      admission, dictionary, vault (`--trino-rest`), no more S3 key in Trino, file
#      access control, and Polaris's management port neither published nor open to runs.
#  12. the YARN bridge exposed by TransportServer (ADR 0105, H11): rendering, kubeconform with the
#      TransportServer schema, admission, RM 8032 and history 10020 only.
#  13. the Kerberos setting of deploy/keycloak (`global.graal.kerberos`, lot K7, ADR 0114): vanilla +
#      values-kerberos.example.yaml, krb5.conf rendered then provided; keytab and krb5.conf mounted IN ADDITION to the
#      realm and the theme, no Secret rendered, guards refusing an incomplete setting.
#  14. the additional certificate authorities of deploy/keycloak (`global.graal.truststore`, ADR 0114, clarification
#      of 2026-11-27: the LDAPS authority of an AD): certificates rendered as a ConfigMap, or the operator's ConfigMap
#      or Secret; read-only mount IN ADDITION to the realm, theme and Kerberos, exact KC_TRUSTSTORE_PATHS, no Secret
#      rendered, thirteen explicit refusals (two sources, invalid name, private key…).
#  16. `api.runEgressCidrs` reaches graal-api with and without the low-code engine.
#  19. the paths beside the console on Traefik (`ingress.exactPathAnnotations`): /push and /mqtt reach their server, and
#      no prefix takes the pages of an organization whose name begins like it.
#  20. the `preflight-secrets` guards, run as they are rendered: each receives the keys it checks and no other, names
#      the missing one, prints no value. And the Secret INSTALL.md has you create passes the one of graal-api, without a
#      key that no pod reads.
#
# TWO PROFILES, each rendered and checked (audit 2026-09-28 §1.13, R3.3):
#   - operator: `values-dev.yaml`, `values-prod.yaml` (VirtualServer,
#     cert-manager, Infisical, Zalando) — in the operator's deployment
#     repository; ABSENT, their layers are skipped and the check says so;
#   - vanilla : `values-vanilla.example.yaml` (standard Ingress, TLS Secret and
#     application Secret provided, external PostgreSQL) — INSTALL.md.
#   The vanilla profile goes through the SAME layers 1 to 7: a customer does not
#   necessarily have Kyverno to refuse a root pod, so it is this check
#   that guards PSA `restricted`, the caps and the dictionary.
#
# ⚠️ THE TRAP THIS SCRIPT AVOIDS. Without `-schema-location`, kubeconform does not
# know VirtualServer, InfisicalSecret or postgresql. Depending on the options,
# it counts them in "Errors" or — with `-ignore-missing-schemas` — SKIPS them while
# displaying "Invalid: 0". In both cases it has checked nothing: measured on
# 2026-09-24, a VirtualServer carrying `hosttypo:` instead of `host:` passed.
# With the catalog, the same rendering is refused. The catalog is regenerated by
# `deploy/gen-crd-schemas.py --context dev` (read-only on the cluster).
#
#   deploy/check-charts.sh              # everything
#   deploy/check-charts.sh graal        # a single chart
set -uo pipefail

cd "$(dirname "$0")/.." || exit 1

K8S_VERSION="${K8S_VERSION:-1.31.1}"   # SERVER version of the dev cluster (k3s)
SCHEMAS='deploy/schemas/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json'

# The images are not built yet (the tenant's CI is not
# enabled) and the tags are `required` on purpose — an empty tag must make the
# RENDERING fail rather than produce `image: repo:`. So we set a FAKE one, visibly
# so, for the duration of the check. The day values-dev.yaml carries real
# SHAs, these `--set` become useless and can go.
FAKE_TAG="0000000000000000000000000000000000000000"
FAKE_DIGEST="sha256:0000000000000000000000000000000000000000000000000000000000000000"

# The fake tag is set ONLY for the components whose overlay does not yet carry a real SHA.
# An unconditional `--set` would OVERWRITE the committed tag: the check would then validate a value
# it has just invented, and a typo in values-dev.yaml would pass green until
# the apply. Since 2026-09-27, `values-dev.yaml` carries the four real tags; `values-prod.yaml`
# carries none. So both behaviors are needed in the same execution.
graal_sets_for() { # <values file>
  local vals="$1" comp
  local -a out=()
  for comp in api lowcode console site mcp mlflow llm; do
    if ! grep -qE "^${comp}:" "${vals}" || ! awk "/^${comp}:/{f=1;next} /^[a-z]/{f=0} f && /tag: \"[0-9a-f]+\"/{found=1} END{exit !found}" "${vals}"; then
      out+=(--set-string "${comp}.image.tag=${FAKE_TAG}")
    fi
    # Same rule for the DIGEST (mandatory since 2026-10-02, it is what gets pulled):
    # the fake one is only set if the overlay does not carry a real one, so that a malformed committed
    # digest makes the rendering fail instead of being overwritten.
    if ! grep -qE "^${comp}:" "${vals}" || ! awk "/^${comp}:/{f=1;next} /^[a-z]/{f=0} f && /digest: \"sha256:[0-9a-f]+\"/{found=1} END{exit !found}" "${vals}"; then
      out+=(--set-string "${comp}.image.digest=${FAKE_DIGEST}")
    fi
  done
  # The site is `enabled: false` by default (values.yaml says why: without an image in Harbor, an
  # empty tag would bring down the whole umbrella). But a check that does not render the site's objects
  # does not check them, and the quota it announces would be that of a namespace where the site does not
  # exist, hence false the day it is enabled. We FORCE it here, and only here.
  out+=(--set "site.enabled=true")
  # Same reason for the MCP server (`mcp.enabled: false` as long as graal/graal-mcp has no
  # image): its three objects and its 200 m of CPU must be checked BEFORE it is enabled.
  out+=(--set "mcp.enabled=true")
  # Same reason for the SQL endpoint for BI tools (ADR 0139, off by default): its host and its two paths. Its passwords
  # are the personal tokens (ADR 0138): one without the other is refused, see the 18th layer.
  out+=(--set "sqlEndpoint.enabled=true" --set "api.personalTokens.enabled=true")
  # Same reason for the platform's Trino: its 1 CPU of limits is counted everywhere, prod
  # included since 2026-10-05 (the operator's quota exemption; the quota check
  # below copies it).
  out+=(--set "trino.enabled=true")
  # The LLM gateway's model server (ADR 0080) is NOT forced: enabled by default in
  # values.yaml (its objects are therefore rendered and checked by the vanilla profile), it is disabled in
  # the dev and prod overlays, whose quota (8 CPU in dev, 7.8 already counted) does not carry its 2 CPU:
  # enabling it there requires a quota exemption from the platform.
  # Vanilla profile: a forced Trino requires the S3 of ITS tables, which the example does not name (the
  # component is off there). Dummy address, visibly so.
  if [[ "${vals}" == *values-vanilla.example.yaml ]] && ! grep -qE '^\s+s3Endpoint: "?http' "${vals}"; then
    out+=(--set-string "trino.catalog.s3Endpoint=https://s3.example.invalid")
  fi
  # The edge broker (ADR 0085): ENABLED by values-dev.yaml, DISABLED by values-prod.yaml and
  # values.yaml — the operator's two renderings already cover `true` and `false`. The vanilla profile
  # forces it: it is the only rendering of its `/mqtt` route as a standard Ingress. Not in prod: its 0.5 CPU
  # would be counted there without running, and the announced quota would be false.
  if [[ "${vals}" == *values-vanilla.example.yaml ]]; then
    out+=(--set "edge.enabled=true")
  fi
  # And for MLflow (`mlflow.enabled: false` as long as the image, database and bucket are not
  # ready): Deployment, Service and 300 m of CPU checked before it is enabled. The bucket is only
  # set if the overlay does not carry one (same logic as the fake tag).
  out+=(--set "mlflow.enabled=true")
  # Optional observability (monitoring.*, dashboards): off by default, its objects would be
  # checked by nobody. We FORCE it here, in the flavor of each profile: VMRule
  # (VictoriaMetrics operator) for the operator, PrometheusRule + PodMonitor for vanilla.
  # ⚠️ These lines start with `--set monitoring.` / `--set dashboards.`: layer 10
  # REMOVES them to check the real rendering of dev and prod (no VMRule).
  out+=(--set "monitoring.rules.enabled=true")
  out+=(--set "dashboards.enabled=true")
  if [[ "${vals}" == *values-vanilla.example.yaml ]]; then
    out+=(--set "monitoring.rules.kind=PrometheusRule")
    out+=(--set "monitoring.podMonitor.enabled=true")
  fi
  # Same reason for the Iceberg REST catalog (ADR 0084; Polaris, ADR 0087 — `polaris.enabled: false`
  # everywhere as long as the switchover is not done): Polaris, its bootstrap, its guard and its 1 CPU are
  # checked BEFORE it is enabled. The `trino.catalog.type: rest` mode has its own layer (11e).
  # Except for the quota layer of the vanilla/openshift profiles (`WITHOUT_REST_CATALOG=1`): their default
  # cap (8 CPU, that of the host platform) carries 7.80 CPU without it — the installer who enables it
  # raises their quota, as for the model server (see layer 7).
  [[ "${WITHOUT_REST_CATALOG:-0}" == "1" ]] || out+=(--set "polaris.enabled=true")
  if grep -qE '^\s+provider: external' "${vals}"; then
    # Dummy object name (not a secret); prefix in a variable so as not to widen the gitleaks exception.
    local fake="graal-db-"
    grep -qE '^\s+existing[S]ecret: .*polaris' "${vals}" || out+=(--set-string "polaris.database.existingSecret=${fake}polaris-check")
  fi
  if ! grep -qE '^\s+bucket: "[a-z0-9.-]+"' "${vals}"; then
    out+=(--set-string "mlflow.artifacts.bucket=graal-mlflow-check")
  fi
  # Profile with an EXTERNAL database (vanilla): a forced MLflow requires the Secret of ITS role, which
  # the example does not name (the component is off there). Dummy name, visibly so.
  if grep -qE '^\s+provider: external' "${vals}" && ! grep -qE '^\s+existing[S]ecret: .*mlflow' "${vals}"; then
    out+=(--set-string "mlflow.database.existingSecret=graal-db-mlflow-check")
  fi
  printf '%s\n' "${out[@]}"
}

# Profile → values file. `vanilla` is the EXAMPLE shipped to installers.
# `openshift` (registry F9.5, 2026-10-10) is an OVERLAY stacked on `vanilla` (`base_for`):
# runAsUser / runAsGroup / fsGroup omitted (SCC `restricted-v2`), checked by
# `check-rendered.py --without-identities`.
# The OPERATOR's profile (values-dev.yaml, values-prod.yaml) lives in ITS deployment repository,
# not in this one (2026-12-06): `GRAAL_OPERATOR_DIR`, by default `../lacydon-deploy` next to the
# clone, with the same tree `deploy/<chart>/values-<env>.yaml`. Absent, its renderings are skipped
# and only vanilla and openshift are checked.
OPERATOR_DIR="${GRAAL_OPERATOR_DIR:-../lacydon-deploy}"
OPERATOR_DIR="$(cd "${OPERATOR_DIR}" 2>/dev/null && pwd || echo "${OPERATOR_DIR}")"
if [[ -f "${OPERATOR_DIR}/deploy/graal/values-dev.yaml" && -f "${OPERATOR_DIR}/deploy/graal/values-prod.yaml" ]]; then
  OPERATOR_ENVS=(dev prod)
  echo "ℹ operator profile: ${OPERATOR_DIR}"
else
  OPERATOR_ENVS=()
  echo "ℹ operator profile missing (${OPERATOR_DIR}/deploy/*/values-{dev,prod}.yaml; GRAAL_OPERATOR_DIR): its renderings and layers are skipped"
fi
export GRAAL_OPERATOR_DIR="${OPERATOR_DIR}"
ENVS=(${OPERATOR_ENVS[@]+"${OPERATOR_ENVS[@]}"} vanilla openshift)
values_for() { # <chart> <env>
  case "$2" in
    vanilla)   echo "deploy/$1/values-vanilla.example.yaml" ;;
    openshift) echo "deploy/$1/values-openshift.example.yaml" ;;
    *)         echo "${OPERATOR_DIR}/deploy/$1/values-$2.yaml" ;;
  esac
}
# The file UNDER the overlay (empty outside openshift), and the one graal's `--set` read.
base_for() { # <chart> <env>
  [[ "$2" == "openshift" ]] && printf '%s\n' -f "deploy/$1/values-vanilla.example.yaml"
  return 0
}
sets_source_for() { # <chart> <env>
  if [[ "$2" == "openshift" ]]; then echo "deploy/$1/values-vanilla.example.yaml"; else values_for "$1" "$2"; fi
}
# The registry that a profile's admission requires (DP-1, 2026-11-12): the `global.imageRegistry` of the
# profile's deploy/graal values — for dev and prod that of the operator's platform
# (admission rule), for vanilla/openshift that of the example. Applies to all three charts.
registry_for() { # <env>
  python3 -c 'import sys,yaml; print((((yaml.safe_load(open(sys.argv[1])) or {}).get("global") or {}).get("imageRegistry") or "").rstrip("/"))' \
    "$(sets_source_for graal "$1")"
}
# `helm lint` reads values.yaml ALONE, which carries NO registry or Keycloak repository (DP-1): we set
# one, visibly dummy, for the duration of the lint.
LINT_REGISTRY="registry.example.invalid"
# The application Secret targeted by each profile (layer 6).
secret_for() { # <env>
  if [[ "$1" == "vanilla" ]]; then
    python3 -c 'import sys,yaml; print((yaml.safe_load(open(sys.argv[1])) or {}).get("existingSecret") or "graal-app-secrets")' deploy/graal/values-vanilla.example.yaml
  else echo graal-app-secrets; fi
}

CHARTS=("${@:-graal keycloak postgres}")
read -r -a CHARTS <<< "${CHARTS[*]}"

rc=0
fail() { echo "  ✗ $*" >&2; rc=1; }

for chart in "${CHARTS[@]}"; do
  echo "══ deploy/${chart}"
  sets=()
  # 5th layer, keycloak only: the login theme shipped as a ConfigMap is a COPY of
  # web/tools/keycloak-theme (Helm does not read outside the chart). A copy that diverges, or a theme
  # file absent from `items[].path`, makes neither lint nor kubeconform fail: the login page
  # just loses its branding, silently. Hence this check.
  if [[ "${chart}" == "keycloak" ]]; then
    web/tools/keycloak-theme/sync-to-chart.sh --check 2>&1 | sed 's/^/  /' \
      || fail "keycloak: login theme (web/tools/keycloak-theme/sync-to-chart.sh --check)"
  fi
  # The fake tag `--set` also apply to lint: without them, the `required`
  # of `graal.image` cuts the rendering in the middle and lint reports a YAML
  # syntax error that does not exist. It is the intended behavior of `required`
  # (ADR 0004), not a defect of the chart.
  [[ "${chart}" == "graal" ]] && mapfile -t sets < <(graal_sets_for "deploy/${chart}/values.yaml") \
    && sets+=(--set-string "global.imageRegistry=${LINT_REGISTRY}")
  [[ "${chart}" == "keycloak" ]] && sets=(--set-string "keycloakx.image.repository=${LINT_REGISTRY}/graal-runtime/keycloak")
  helm lint "deploy/${chart}" "${sets[@]+"${sets[@]}"}" >/tmp/graal-lint.$$ 2>&1 \
    || { cat /tmp/graal-lint.$$ >&2; fail "${chart} : helm lint"; }
  grep -E '^\[(ERROR|WARNING)\]' /tmp/graal-lint.$$ && fail "${chart}: helm lint has remarks"
  rm -f /tmp/graal-lint.$$

  for env in "${ENVS[@]}"; do
    values="$(values_for "${chart}" "${env}")"
    [[ -f "${values}" ]] || { echo "  — no ${values}, ignored"; continue; }
    sets=()
    [[ "${chart}" == "graal" ]] && mapfile -t sets < <(graal_sets_for "$(sets_source_for "${chart}" "${env}")")
    mapfile -t base < <(base_for "${chart}" "${env}")
    # Same logic as `site.enabled` / `mcp.enabled` for graal: the restore
    # CLONE is read by no Application, hence never rendered by a
    # check that does not force it — and it is on the day of the incident that one
    # would discover it does not render. `values-restore.yaml` carries the clone;
    # its `timestamp` is empty on purpose (filled in that day), we set one.
    # The live CR loses nothing: the clone only adds `spec.clone` and `CLONE_*`.
    [[ "${chart}" == "postgres" ]] && sets=(-f deploy/postgres/values-restore.yaml
      --set-string clone.timestamp=2026-10-02T09:00:00+00:00 --set catalogueRest.enabled=true)

    # `--namespace graal` REPRODUCES ArgoCD: the objects of a subchart (here
    # keycloakx) take `.Release.Namespace`. Without this flag they come out in
    # `default`, and the namespace check cries about a false problem while
    # letting the real one through.
    rendered="$(helm template "graal-${chart}" "deploy/${chart}" \
                  --namespace graal \
                  "${base[@]+"${base[@]}"}" -f "${values}" "${sets[@]+"${sets[@]}"}" 2>&1)"
    if [[ $? -ne 0 ]]; then
      echo "${rendered}" >&2; fail "${chart}/${env} : helm template"; continue
    fi

    out="$(printf '%s\n' "${rendered}" | kubeconform \
            -strict -summary -verbose \
            -kubernetes-version "${K8S_VERSION}" \
            -schema-location default \
            -schema-location "${SCHEMAS}" 2>&1)"
    kc=$?
    summary="$(printf '%s\n' "${out}" | tail -n 1)"
    printf '  %-14s %s\n' "${env}" "${summary}"
    [[ ${kc} -ne 0 ]] && { printf '%s\n' "${out}" | grep -v '^stdin - .* is valid' >&2; fail "${chart}/${env} : kubeconform"; }
    # A non-zero "Skipped" means a type was NOT checked: that is
    # precisely the blind spot we refuse.
    [[ "${summary}" =~ Skipped:\ ([1-9][0-9]*) ]] && fail "${chart}/${env}: ${BASH_REMATCH[1]} object(s) SKIPPED by kubeconform — CRD schema missing in deploy/schemas/"

    ident=()
    [[ "${env}" == "openshift" ]] && ident=(--without-identities)
    printf '%s\n' "${rendered}" | python3 deploy/check-rendered.py --name "  ${chart}/${env}" --registry "$(registry_for "${env}")" "${ident[@]+"${ident[@]}"}" \
      || fail "${chart}/${env}: admission rules"

    # 4th layer, and the only one that looks OUTSIDE deploy/: do the emitted variables
    # carry the names the application actually resolves? Neither helm lint, nor
    # kubeconform, nor check-rendered.py can see it — a ConfigMap of which
    # no key is read is perfectly well-formed and perfectly
    # admissible. Yet that is the state the platform started in:
    # 4 keys read out of 22.
    # The `graal` chart only: it is the one that carries graal-api.
    if [[ "${chart}" == "graal" ]]; then
      printf '%s\n' "${rendered}" | python3 deploy/check-env-contract.py --name "  ${chart}/${env}" \
        || fail "${chart}/${env} : dictionary chart ↔ application"
    fi
  done
done

# ── 6th layer: does the secret guard cover all THREE charts? ──────────────────
# `api.requiredSecretKeys` is a list WRITTEN BY HAND in
# deploy/graal/values.yaml, whereas the `graal-app-secrets` Secret is also consumed
# by deploy/keycloak. A key added over there appears nowhere here, and
# the Infisical operator does not flinch: it materializes "<no value>".
# Recorded on 2026-09-26: GRAAL_SEED_CLIENT_SECRET and PLATFORM_ADMIN_PASSWORD
# were in that case — realm imported with a literally false secret, green pod.
# This layer runs ONCE, on the concatenated rendering of the three charts: it is the
# only way to see a list that lives in one chart and consumers that
# live in the others.
if [[ ${#CHARTS[@]} -ge 3 ]]; then
  # One pass PER PROFILE: the two profiles do not target the same Secret
  # (Infisical's `graal-app-secrets`, or the installer's `existingSecret`).
  for profile in operator vanilla; do
    if [[ "${profile}" == "operator" ]]; then
      [[ ${#OPERATOR_ENVS[@]} -gt 0 ]] || { echo "══ vault keys (operator profile): skipped, profile missing"; continue; }
      envs=("${OPERATOR_ENVS[@]}")
    else
      envs=(vanilla)
    fi
    echo "══ vault keys (the 3 charts, profile ${profile})"
    all_names=""
    for chart in graal keycloak postgres; do
      for env in "${envs[@]}"; do
        values="$(values_for "${chart}" "${env}")"
        [[ -f "${values}" ]] || continue
        sets=()
        [[ "${chart}" == "graal" ]] && mapfile -t sets < <(graal_sets_for "${values}")
        all_names+="$(helm template x "deploy/${chart}" --namespace graal \
                   -f "${values}" "${sets[@]+"${sets[@]}"}" 2>/dev/null)"$'\n---\n'
      done
    done
    printf '%s\n' "${all_names}" | python3 deploy/check-vault-keys.py --name "  vault/${profile}" \
        --secret "$(secret_for "${envs[0]}")" \
      || fail "vault keys not guarded by the preflight, profile ${profile} (deploy/check-vault-keys.py)"
  done
else
  echo "══ vault keys: skipped (single chart check; it needs all three)"
fi

# ── 7th layer: does the SUM of the limits fit in the ResourceQuota? ───────────
# `check-rendered.py` bounds each CONTAINER (LimitRange: 2 CPU, 4Gi). The
# namespace's ResourceQuota bounds the SUM (host platform defaults: 8 CPU,
# 16Gi of limits). Exceeding it breaks neither rendering nor sync: the LAST pod
# requested is refused at admission, the Application stays `Synced`, and the pod
# never appears. Measured on 2026-09-26: prod requested 9.40 CPU for 8.
# Like the 6th, this layer needs all three charts at once — a single chart says
# nothing about a sum. And it needs each ENVIRONMENT separately: a
# namespace hosts only one environment.
if [[ ${#CHARTS[@]} -ge 3 ]]; then
  echo "══ namespace quota (the 3 charts, per environment)"
  # `vanilla` too: a customer cluster does not necessarily have a ResourceQuota, but
  # whoever sets one at 8 CPU / 16 Gi will know that graal fits in it.
  for env in "${ENVS[@]}"; do
    rendered_env=""
    for chart in graal keycloak postgres; do
      values="$(values_for "${chart}" "${env}")"
      [[ -f "${values}" ]] || continue
      sets=()
      if [[ "${chart}" == "graal" ]]; then
        if [[ "${env}" == "vanilla" || "${env}" == "openshift" ]]; then
          mapfile -t sets < <(WITHOUT_REST_CATALOG=1 graal_sets_for "$(sets_source_for "${chart}" "${env}")")
        else
          mapfile -t sets < <(graal_sets_for "$(sets_source_for "${chart}" "${env}")")
        fi
      fi
      mapfile -t base < <(base_for "${chart}" "${env}")
      rendered_env+="$(helm template x "deploy/${chart}" --namespace graal \
                      "${base[@]+"${base[@]}"}" -f "${values}" "${sets[@]+"${sets[@]}"}" 2>/dev/null)"$'\n---\n'
    done
    quota=()
    # The DEV and PROD caps are the operator's quota exemption (2026-10-19: limits
    # 24 CPU / 48 Gi, requests half of that). vanilla and openshift keep the common defaults
    # (8 / 16 Gi): a customer installing graal elsewhere does not have the exemption.
    [[ "${env}" == "prod" || "${env}" == "dev" ]] && quota=(--quota-cpu 24 --quota-memory 48)
    printf '%s\n' "${rendered_env}" | python3 deploy/check-quota.py --name "  graal/${env}" "${quota[@]+"${quota[@]}"}" \
      || fail "namespace quota exceeded on ${env} (deploy/check-quota.py)"
  done
else
  echo "══ namespace quota: skipped (single chart check; it needs all three)"
fi

# ── 8th layer: the administrator manifests, outside the chart ─────────────────
# `deploy/install/graal-run-rbac.yaml` carries a Role and a RoleBinding: it is
# in NO chart (rule 4), no ArgoCD Application targets it, and it has
# therefore no place in the loop above. But it is a COPY of the chart
# chart `deploy/graal-runtime`: a copy that is not compared
# drifts, and the customer would receive verbs the chart no longer grants.
echo "══ deploy/install (manifests d'administrateur)"
for f in deploy/install/*.yaml; do
  out="$(kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" "${f}" 2>&1)" \
    || { echo "${out}" >&2; fail "${f} : kubeconform"; continue; }
  printf '  %-34s %s\n' "${f#deploy/install/}" "$(tail -n 1 <<<"${out}")"
done
# The Role is rendered by the GENERIC chart `deploy/graal-runtime` (single source, c1737): the
# administrator manifest is its rendered copy, and the chart must itself pass lint.
CHART_RUNTIME="deploy/graal-runtime"
helm lint "${CHART_RUNTIME}" >/dev/null || fail "${CHART_RUNTIME} : helm lint"
without_comments() { sed -e '/^[[:space:]]*#/d' -e '/^[[:space:]]*$/d'; }
if diff <(without_comments < deploy/install/graal-run-rbac.yaml) \
        <(helm template graal-runtime "${CHART_RUNTIME}" | sed 's/managed-by: Helm/managed-by: graal-install/' | without_comments) >/dev/null; then
  echo "  graal-run-rbac.yaml identical to the rendering of ${CHART_RUNTIME}"
else
  fail "deploy/install/graal-run-rbac.yaml has DRIFTED from ${CHART_RUNTIME} — regenerate it (INSTALL.md §3)"
fi
# The three options (kubeconfig, managed warehouses, SQL engines, Zalando clusters) render and are well-formed.
for opt in kubeconfigAccount.enabled=true managedDatabases=true managedSqlEngines=true managedZalandoClusters=true; do
  [[ "${opt}" == kubeconfigAccount.enabled=true ]] && extra=(--set platformNamespace=graal-run) || extra=()
  out="$(helm template graal-runtime "${CHART_RUNTIME}" --set "${opt}" "${extra[@]}" 2>&1 | kubeconform -strict -summary -ignore-missing-schemas -kubernetes-version "${K8S_VERSION}" 2>&1)" \
    || { echo "${out}" >&2; fail "${CHART_RUNTIME} --set ${opt}: render or kubeconform"; continue; }
  printf '  %-34s %s\n' "--set ${opt}" "$(tail -n 1 <<<"${out}")"
done

# ── 10th layer: alerts and dashboards ─────────────────────────────────────────
echo "══ alerts and dashboards (deploy/check-rules.py)"
python3 deploy/check-rules.py --autotest >/dev/null \
  || fail "check-rules.py: its self-test fails (the check no longer sees an unknown series)"
python3 deploy/check-rules.py || fail "rules or dashboards: unknown series, missing label or runbook"
# The operator's REAL dev and prod render (without the observability `--set` flags forced above):
# no VMRule. The operator's vmalert selects every VMRule, and two VMRules in the same scope make the
# VictoriaMetrics operator loop — the rules live in the platform's monitoring.
for env in "${OPERATOR_ENVS[@]+"${OPERATOR_ENVS[@]}"}"; do
  mapfile -t sets < <(graal_sets_for "$(values_for graal "${env}")")
  # graal_sets_for emits PAIRS (`--set`, `key=value`): we remove the whole pair.
  clean=(); for ((i=0; i<${#sets[@]}; i++)); do
    if [[ "${sets[i]}" == --set* && ( "${sets[i+1]:-}" == monitoring.* || "${sets[i+1]:-}" == dashboards.* ) ]]; then ((i++)); continue; fi
    clean+=("${sets[i]}")
  done
  # A render that FAILS would count zero rules and pass: we require it to succeed.
  if ! rendered_output="$(helm template graal deploy/graal --namespace graal -f "$(values_for graal "${env}")" "${clean[@]}" 2>&1)"; then
    echo "${rendered_output}" >&2; fail "${env} : synchronized render impossible"; continue
  fi
  n="$(grep -cE '^kind: (VMRule|PrometheusRule)$' <<<"${rendered_output}")"
  if [[ "${n}" == "0" ]]; then
    echo "  ${env}: no VMRule or PrometheusRule in the synchronized render (rules live in the platform)"
  else
    fail "${env}: ${n} rule object(s) in the synchronized render — monitoring.rules.enabled must stay false in the operator profile"
  fi
done

# ── 11th layer: the `trino.catalog.type: rest` mode (ADR 0084; Polaris, ADR 0087) ──
# The profiles above render the LIVE state (JDBC catalog), Polaris armed but Trino and the runs
# still on `jdbc`. The REST mode — Trino on Polaris, OAuth2, no more S3 key at all, file-based access
# control — is rendered by no overlay until the switchover is done: without this layer, we would
# find out on the day that it does not render. Same checks (kubeconform, admission, dictionary,
# vault), plus what a run can reach of Polaris.
if [[ " ${CHARTS[*]} " == *" graal "* && ${#OPERATOR_ENVS[@]} -eq 0 ]]; then
  echo "══ REST catalog (ADR 0084, Polaris): skipped, operator dev profile absent"
elif [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ catalogue REST (ADR 0084, Polaris) : trino.catalog.type=rest, profile dev"
  mapfile -t sets < <(graal_sets_for "$(values_for graal dev)")
  rest_sets=("${sets[@]}" --set-string trino.catalog.type=rest)
  rendered_rest="$(helm template graal deploy/graal --namespace graal -f "$(values_for graal dev)" "${rest_sets[@]}" 2>&1)"
  if [[ $? -ne 0 ]]; then
    echo "${rendered_rest}" >&2; fail "graal/rest : helm template"
  else
    out="$(printf '%s\n' "${rendered_rest}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "graal/rest : kubeconform"; }
    printf '  %-14s %s\n' "rest" "$(tail -n 1 <<<"${out}")"
    printf '%s\n' "${rendered_rest}" | python3 deploy/check-rendered.py --name "  graal/rest" --registry "$(registry_for dev)" || fail "graal/rest: admission rules"
    printf '%s\n' "${rendered_rest}" | python3 deploy/check-env-contract.py --name "  graal/rest" || fail "graal/rest : dictionary chart ↔ application"
    # NO static S3 key left in Trino (ADR 0084 §4.5): that is the very point of the switchover. And
    # access control stays file-based (ADR 0087 §5: Polaris has no OPA bridge).
    if printf '%s\n' "${rendered_rest}" | python3 -c '
import sys, yaml
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
err = []
for d in docs:
    if d.get("kind") == "Deployment" and d["metadata"]["name"].startswith("graal-trino"):
        for c in d["spec"]["template"]["spec"]["containers"]:
            for e in c.get("env") or []:
                k = ((e.get("valueFrom") or {}).get("secretKeyRef") or {}).get("key", "")
                if k.startswith("TRINO_S3_"):
                    err.append(f"Trino still consumes {k}")
    if d.get("kind") == "ConfigMap" and "access-control.properties" in (d.get("data") or {}):
        ac = d["data"]["access-control.properties"]
        if "access-control.name=file" not in ac:
            err.append("Trino in rest mode without access-control.name=file")
        cat = d["data"].get("catalog.properties") or ""
        if "polaris" not in cat:
            err.append("Trino catalog.properties does not target Polaris")
        # Security review of the Polaris lot, point 1: as long as SQL isolation is the EXPLAIN check, a view
        # redefined between the EXPLAIN and the execution would let another tenant be read — Trino does not read REST
        # views.
        if "iceberg.rest-catalog.view-endpoints-enabled=false" not in cat:
            err.append("Trino in rest mode reads REST views (iceberg.rest-catalog.view-endpoints-enabled=false expected)")
print("\n".join(err)); sys.exit(1 if err else 0)
'; then echo "  Trino in rest mode: no TRINO_S3_* key, catalog on Polaris without REST views, file-based rules"; else fail "graal/rest: Trino (static S3 key, access control or catalog)"; fi
    # What a run reaches in `graal` (filtering by PORT, GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS): the Polaris
    # `http` port, NEVER its management port (health, metrics), which the Service does not publish either.
    # Two renders: with the graal-api relay (default: Polaris CLOSED to runs) and with direct access
    # (`polaris.runRelay=false`: its http port, and only that one, open to runs) — relay review, point 8.
    rendered_direct="$(helm template graal deploy/graal --namespace graal -f "$(values_for graal dev)" "${rest_sets[@]}" --set polaris.runRelay=false 2>&1)"
    for variant in relay direct; do
    if [[ ${variant} == relay ]]; then rendered_output="${rendered_rest}"; else rendered_output="${rendered_direct}"; fi
    if printf '%s\n' "${rendered_output}" | python3 -c '
import sys, yaml
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
ports = set()
for d in docs:
    if d.get("kind") == "ConfigMap" and "GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS" in (d.get("data") or {}):
        ports = set(d["data"]["GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS"].split(","))
err = []
http = mgmt = None
for d in docs:
    if d.get("kind") == "Deployment" and d["metadata"]["name"].endswith("-polaris"):
        for c in d["spec"]["template"]["spec"]["containers"]:
            for p in c.get("ports") or []:
                if p["name"] == "http": http = str(p["containerPort"])
                if p["name"] == "management": mgmt = str(p["containerPort"])
if not http or not mgmt: err.append("Polaris Deployment without http and management ports")
for d in docs:
    if d.get("kind") == "Service" and d["metadata"]["name"].endswith("-polaris"):
        sp = [(str(p.get("port")), str(p.get("targetPort"))) for p in d["spec"]["ports"]]
        if sp != [(http, "http")]: err.append(f"Polaris Service: ports {sp}, expected only {http} → http")
relay = any(d.get("kind") == "ConfigMap" and (d.get("data") or {}).get("GRAAL_ICEBERG_POLARIS_RUN_RELAY") == "true" for d in docs)
if relay:
    # Through the graal-api relay: Polaris stays CLOSED to runs.
    if http and http in ports: err.append(f"Polaris port {http} is open to runs although the relay is active")
else:
    if not ports: err.append("GRAAL_RUN_NETWORK_POLICY_PLATFORM_PORTS missing from the render")
    if http and http not in ports: err.append(f"Polaris port {http} is not open to runs in rest mode")
if mgmt and mgmt in ports: err.append(f"Polaris management port {mgmt} is open to runs")
print("\n".join(err)); sys.exit(1 if err else 0)
'; then echo "  runs → graal (${variant}): Polaris closed to runs (relay) or on its http port only (direct); management port neither published nor open"; else fail "graal/rest (${variant}): Polaris ports (Service, runs)"; fi
    done
    if [[ ${#CHARTS[@]} -ge 3 ]]; then
      all_names="${rendered_rest}"$'\n---\n'
      for chart in keycloak postgres; do
        all_names+="$(helm template x "deploy/${chart}" --namespace graal -f "$(values_for "${chart}" dev)" 2>/dev/null)"$'\n---\n'
      done
      printf '%s\n' "${all_names}" | python3 deploy/check-vault-keys.py --name "  vault/rest" --trino-rest \
        || fail "vault keys not guarded by the preflight, rest mode (deploy/check-vault-keys.py --trino-rest)"
    fi
  fi
fi

# ── claude.ai connector of the MCP server (mcp.oauth) ──────────────────────────
# Dev and prod arm it (public origin + claude.ai callbacks on the realms' `graal-ui`; prod armed
# on 2026-10-28 on Vincent's go-ahead after their validation on dev). The agent token (`/mcp`, REQUIRE_BEARER)
# stays frozen everywhere, and prod's `directAccessGrantsEnabled` stays at "false".
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal : connector claude.ai (mcp.oauth)"
  [[ ${#OPERATOR_ENVS[@]} -gt 0 ]] || echo "  skipped: operator profile absent"
  for env in "${OPERATOR_ENVS[@]+"${OPERATOR_ENVS[@]}"}"; do
    mapfile -t sets < <(graal_sets_for "$(sets_source_for graal "${env}")")
    mapfile -t base < <(base_for graal "${env}")
    rendered_output="$(helm template x deploy/graal --namespace graal "${base[@]+"${base[@]}"}" \
               -f "$(values_for graal "${env}")" "${sets[@]+"${sets[@]}"}" 2>/dev/null)"
    grep -q 'GRAAL_MCP_REQUIRE_BEARER: "1"' <<<"${rendered_output}" || fail "mcp/${env}: GRAAL_MCP_REQUIRE_BEARER is no longer frozen at \"1\""
    if [[ "${env}" == "dev" ]]; then
      grep -q '^  GRAAL_MCP_PUBLIC_URL: "https://mcp\.dev\.graal\.systems"$' <<<"${rendered_output}" \
        || fail "mcp/dev: GRAAL_MCP_PUBLIC_URL missing or different from the mcp.dev host"
      grep -q '^  GRAAL_KEYCLOAK_UI_EXTRA_REDIRECT_URIS: ".*https://claude\.ai/api/mcp/auth_callback' <<<"${rendered_output}" \
        || fail "mcp/dev: the claude.ai callback is not set on graal-ui"
      grep -q '^  GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS: "true"$' <<<"${rendered_output}" \
        || fail "dev: uiDirectAccessGrants is no longer \"true\" (demo scripts and smoke)"
    else
      grep -q '^  GRAAL_MCP_PUBLIC_URL: "https://mcp\.graal\.systems"$' <<<"${rendered_output}" \
        || fail "mcp/prod: GRAAL_MCP_PUBLIC_URL missing or different from the mcp.graal.systems host"
      grep -q '^  GRAAL_KEYCLOAK_UI_EXTRA_REDIRECT_URIS: ".*https://claude\.ai/api/mcp/auth_callback' <<<"${rendered_output}" \
        || fail "mcp/prod: the claude.ai callback is not set on graal-ui"
      grep -q '^  GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS: "false"$' <<<"${rendered_output}" \
        || fail "prod: uiDirectAccessGrants is no longer \"false\""
    fi
    # The advertised AS is Keycloak with its real issuer: the MCP reads its metadata internally and the
    # identity VirtualServer hands it this ONE path (otherwise claude.ai refuses: issuer != iss).
    grep -q '^  GRAAL_KEYCLOAK_INTERNAL_URL: "http://graal-keycloak-http"$' <<<"${rendered_output}" \
      || fail "mcp/${env}: GRAAL_KEYCLOAK_INTERNAL_URL missing or different from the Keycloak internal Service"
  done
  for env in "${OPERATOR_ENVS[@]+"${OPERATOR_ENVS[@]}"}"; do
    host_name="mcp.graal.systems"; [[ "${env}" == "dev" ]] && host_name="mcp.dev.graal.systems"
    kc="$(helm template x deploy/keycloak --namespace graal -f "$(values_for keycloak "${env}")" 2>/dev/null)"
    grep -q "^    - path: '~ \^/\\\.well-known/oauth-authorization-server/realms/\[\^/\]+\$'$" <<<"${kc}" \
      || fail "keycloak/${env}: the RFC 8414 metadata route to the MCP is missing or widened"
    grep -q "value: \"${host_name}\"" <<<"${kc}" \
      || fail "keycloak/${env}: the Host header of the MCP route is not ${host_name}"
    [[ "$(grep -c 'upstream: mcp$' <<<"${kc}")" == "1" ]] \
      || fail "keycloak/${env}: the MCP must have ONE single route on the identity host"
  done
  echo "  mcp.oauth: dev and prod armed, agent token frozen, AS = Keycloak"
fi

# ── 12th layer: the YARN bridge exposed through TransportServer (ADR 0105, lot H11) ──────────────
# No overlay enables it (the GlobalConfiguration and its listeners belong to the infra): without this layer, the
# first real render would be on switchover day. kubeconform WITH the TransportServer schema, admission, and
# two invariants: RM and history only (never 8030/8031), to the INTERNAL Service of the bridge.
if [[ " ${CHARTS[*]} " == *" graal "* && ${#OPERATOR_ENVS[@]} -eq 0 ]]; then
  echo "══ reachable YARN bridge (ADR 0105, H11): skipped, operator dev profile absent"
elif [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ YARN bridge reachable (ADR 0105, H11): yarnBridge.exposure.type=TransportServer, dev profile"
  mapfile -t sets < <(graal_sets_for "$(values_for graal dev)")
  ts_sets=("${sets[@]}" --set yarnBridge.enabled=true --set yarnBridge.exposure.type=TransportServer
           --set yarnBridge.exposure.transportServer.rmListener=yarn-rm
           --set yarnBridge.exposure.transportServer.historyListener=yarn-history)
  rendered_ts="$(helm template graal deploy/graal --namespace graal -f "$(values_for graal dev)" "${ts_sets[@]}" 2>&1)"
  if [[ $? -ne 0 ]]; then
    echo "${rendered_ts}" >&2; fail "graal/yarn-transportserver : helm template"
  else
    out="$(printf '%s\n' "${rendered_ts}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "graal/yarn-transportserver : kubeconform"; }
    printf '  %-14s %s\n' "transport" "$(tail -n 1 <<<"${out}")"
    printf '%s\n' "${rendered_ts}" | python3 deploy/check-rendered.py --name "  graal/yarn-transportserver" --registry "$(registry_for dev)" \
      || fail "graal/yarn-transportserver: admission rules"
    printf '%s\n' "${rendered_ts}" | python3 -c '
import sys, yaml
ts = [d for d in yaml.safe_load_all(sys.stdin) if d and d.get("kind") == "TransportServer"]
ports = sorted(u["port"] for d in ts for u in d["spec"]["upstreams"])
services = {u["service"] for d in ts for u in d["spec"]["upstreams"]}
if ports != [8032, 10020] or services != {"graal-yarn-bridge"}:
    sys.exit(f"TransportServer: ports {ports}, services {sorted(services)} — expected RM 8032 and history 10020 to graal-yarn-bridge")
' || fail "graal/yarn-transportserver: RM and history only, to the internal Service"
  fi
fi
# ── 13th layer: the Kerberos setting of deploy/keycloak (lot K7, ADR 0114 decision 7) ─────────────
# No dev or prod overlay enables it (single-tenant only): without this layer, the first render with it
# on would be at a customer's. Vanilla profile + values-kerberos.example.yaml, then the "provided
# ConfigMap" variant: kubeconform, admission, and the invariants — the keytab and krb5.conf mounted IN ADDITION
# to the realm and theme (never in their place), no Secret rendered, the ConfigMap rendered only for
# `krb5Conf`. Then the guards: without a Secret, without krb5.conf, or with both sources, the render fails.
if [[ " ${CHARTS[*]} " == *" keycloak "* ]]; then
  echo "══ keycloak : SSO SPNEGO (global.graal.kerberos), profile vanilla + values-kerberos.example.yaml"
  krb_base=(--namespace graal -f deploy/keycloak/values-vanilla.example.yaml -f deploy/keycloak/values-kerberos.example.yaml)
  for variant in rendered provided; do
    krb_sets=()
    [[ "${variant}" == "provided" ]] && krb_sets=(--set global.graal.kerberos.krb5Conf=
      --set-string global.graal.kerberos.krb5ConfigMapName=customer-krb5 --set-string global.graal.kerberos.krb5ConfigMapKey=krb5.ini)
    rendered_krb="$(helm template graal-keycloak deploy/keycloak "${krb_base[@]}" "${krb_sets[@]+"${krb_sets[@]}"}" 2>&1)"
    if [[ $? -ne 0 ]]; then
      echo "${rendered_krb}" >&2; fail "keycloak/kerberos-${variant} : helm template"; continue
    fi
    out="$(printf '%s\n' "${rendered_krb}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "keycloak/kerberos-${variant} : kubeconform"; }
    printf '  %-14s %s\n' "krb-${variant}" "$(tail -n 1 <<<"${out}")"
    printf '%s\n' "${rendered_krb}" | python3 deploy/check-rendered.py --name "  keycloak/kerberos-${variant}" --registry "$(registry_for vanilla)" \
      || fail "keycloak/kerberos-${variant}: admission rules"
    printf '%s\n' "${rendered_krb}" | python3 -c '
import sys, yaml
variant = sys.argv[1]
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
if any(d["kind"] == "Secret" for d in docs):
    sys.exit("a Secret is rendered: the keytab is the operator Secret, never the chart one")
sts = [d for d in docs if d["kind"] == "StatefulSet"]
spec = sts[0]["spec"]["template"]["spec"]
vols = {v["name"]: v for v in spec["volumes"]}
mounts = {m["name"]: m for c in spec["containers"] for m in c.get("volumeMounts", [])}
for item_name in ("realm-import", "graal-theme", "graal-kerberos-keytab", "graal-kerberos-krb5"):
    if item_name not in vols or item_name not in mounts:
        sys.exit(f"volume or mount {item_name} missing: the Kerberos overlay must be ADDED to the realm and theme")
kt = vols["graal-kerberos-keytab"]["secret"]
if kt["secretName"] != "graal-keycloak-kerberos" or kt["defaultMode"] != 0o440 or kt["items"] != [{"key": "http.keytab", "path": "http.keytab"}]:
    sys.exit(f"unexpected keytab volume: {kt}")
mkt, mkc = mounts["graal-kerberos-keytab"], mounts["graal-kerberos-krb5"]
if mkt != {"name": "graal-kerberos-keytab", "mountPath": "/opt/keycloak/kerberos", "readOnly": True}:
    sys.exit(f"unexpected keytab mount: {mkt}")
if mkc != {"name": "graal-kerberos-krb5", "mountPath": "/etc/krb5.conf", "subPath": "krb5.conf", "readOnly": True}:
    sys.exit(f"unexpected krb5.conf mount: {mkc}")
cm = vols["graal-kerberos-krb5"]["configMap"]
rendered_maps = [d for d in docs if d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-keycloak-krb5"]
if variant == "rendered":
    if cm != {"name": "graal-keycloak-krb5", "items": [{"key": "krb5.conf", "path": "krb5.conf"}]} or len(rendered_maps) != 1 \
            or "default_realm = CORP.EXAMPLE.COM" not in rendered_maps[0]["data"]["krb5.conf"]:
        sys.exit(f"krb5.conf rendered: volume {cm}, {len(rendered_maps)} ConfigMap graal-keycloak-krb5")
else:
    if cm != {"name": "customer-krb5", "items": [{"key": "krb5.ini", "path": "krb5.conf"}]} or rendered_maps:
        sys.exit(f"krb5.conf provided: volume {cm}, {len(rendered_maps)} ConfigMap rendered (expected_value 0)")
' "${variant}" || fail "keycloak/kerberos-${variant} : montages Kerberos"
  done
  for guard in "global.graal.kerberos.keytabSecretName=" "global.graal.kerberos.krb5Conf=" \
               "global.graal.kerberos.krb5ConfigMapName=both" "global.graal.kerberos.keytabSecretName=Bad_Nom"; do
    if helm template graal-keycloak deploy/keycloak "${krb_base[@]}" --set-string "${guard}" >/dev/null 2>&1; then
      fail "keycloak/kerberos: the guard lets --set-string ${guard} through"
    fi
  done
  echo "  guards: Secret absent, krb5.conf absent, two sources, invalid name → render refused"
fi

# ── 14th layer: the additional certificate authorities of deploy/keycloak (2026-11-28) ─────────────────
# `global.graal.truststore` (ADR 0114, clarification of 2026-11-27: the LDAPS authority of an AD). No dev or
# prod overlay enables it. Three variants, one per source: `rendered` (vanilla + Kerberos +
# values-truststore.example.yaml:
# both settings together), `configmap` (vanilla, operator ConfigMap with two keys) and `secret` (OpenShift,
# operator Secret, one extra path). kubeconform, admission, then the invariants: read-only mount
# IN ADDITION to the realm, theme (and Kerberos), only the listed keys projected, ONE KC_TRUSTSTORE_PATHS
# variable
# that lists exactly those files, no Secret rendered, the ConfigMap rendered only for `certificates`. Then the
# guards, each one recognized by its message.
if [[ " ${CHARTS[*]} " == *" keycloak "* ]]; then
  echo "══ keycloak: additional authorities (global.graal.truststore), three sources"
  K=deploy/keycloak
  for variant in rendered configmap secret; do
    case "${variant}" in
      rendered) ts_args=(-f "${K}/values-vanilla.example.yaml" -f "${K}/values-kerberos.example.yaml" -f "${K}/values-truststore.example.yaml") ;;
      configmap) ts_args=(-f "${K}/values-vanilla.example.yaml" --set global.graal.truststore.enabled=true
                          --set-string global.graal.truststore.configMapName=bundle-company
                          --set 'global.graal.truststore.keys={ca-bundle.pem,root.crt}') ;;
      secret)    ts_args=(-f "${K}/values-vanilla.example.yaml" -f "${K}/values-openshift.example.yaml"
                          --set global.graal.truststore.enabled=true --set-string global.graal.truststore.secretName=autorite-ad
                          --set 'global.graal.truststore.keys={ca.crt}'
                          --set 'global.graal.truststore.additionalPaths={/opt/keycloak/conf/company.p12}') ;;
    esac
    rendered_ts="$(helm template graal-keycloak "${K}" --namespace graal "${ts_args[@]}" 2>&1)"
    if [[ $? -ne 0 ]]; then
      echo "${rendered_ts}" >&2; fail "keycloak/truststore-${variant} : helm template"; continue
    fi
    out="$(printf '%s\n' "${rendered_ts}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "keycloak/truststore-${variant} : kubeconform"; }
    printf '  %-14s %s\n' "ts-${variant}" "$(tail -n 1 <<<"${out}")"
    profile=vanilla; [[ "${variant}" == "secret" ]] && profile=openshift
    check_ids=(); [[ "${profile}" == "openshift" ]] && check_ids=(--without-identities)
    printf '%s\n' "${rendered_ts}" | python3 deploy/check-rendered.py --name "  keycloak/truststore-${variant}" --registry "$(registry_for "${profile}")" \
        "${check_ids[@]+"${check_ids[@]}"}" \
      || fail "keycloak/truststore-${variant}: admission rules"
    printf '%s\n' "${rendered_ts}" | python3 -c '
import sys, yaml
variant = sys.argv[1]
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
if any(d["kind"] == "Secret" for d in docs):
    sys.exit("a Secret is rendered: an authority comes from certificates (ConfigMap) or from the operator Secret, never from a chart Secret")
spec = [d for d in docs if d["kind"] == "StatefulSet"][0]["spec"]["template"]["spec"]
vols = {v["name"]: v for v in spec["volumes"]}
c = spec["containers"][0]
mounts = {m["name"]: m for m in c.get("volumeMounts", [])}
expected_items = ["realm-import", "graal-theme", "graal-truststore"] + (["graal-kerberos-keytab", "graal-kerberos-krb5"] if variant == "rendered" else [])
for item_name in expected_items:
    if item_name not in vols or item_name not in mounts:
        sys.exit(f"volume or mount {item_name} missing: the authorities must be ADDED to the realm, the theme and Kerberos")
if mounts["graal-truststore"] != {"name": "graal-truststore", "mountPath": "/opt/keycloak/truststores", "readOnly": True}:
    sys.exit("unexpected authorities mount: " + str(mounts["graal-truststore"]))
src = {k: v for k, v in vols["graal-truststore"].items() if k != "name"}
file_list = {"rendered": ["ad-ca.pem"], "configmap": ["ca-bundle.pem", "root.crt"], "secret": ["ca.crt"]}[variant]
items = [{"key": f, "path": f} for f in file_list]
expected_value = {"rendered": {"configMap": {"name": "graal-keycloak-truststore", "defaultMode": 0o444, "items": items}},
           "configmap": {"configMap": {"name": "bundle-company", "defaultMode": 0o444, "items": items}},
           "secret": {"secret": {"secretName": "autorite-ad", "defaultMode": 0o444, "items": items}}}[variant]
if src != expected_value:
    sys.exit(f"unexpected authorities volume: {src}, expected {expected_value}")
env = [e for e in c.get("env", []) if e["name"] == "KC_TRUSTSTORE_PATHS"]
paths = ",".join([f"/opt/keycloak/truststores/{f}" for f in file_list] + (["/opt/keycloak/conf/company.p12"] if variant == "secret" else []))
if env != [{"name": "KC_TRUSTSTORE_PATHS", "value": paths}]:
    sys.exit(f"KC_TRUSTSTORE_PATHS: {env}, expected_value ONE variable equal to {paths}")
rendered_maps = [d for d in docs if d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-keycloak-truststore"]
if variant == "rendered":
    if len(rendered_maps) != 1 or sorted(rendered_maps[0]["data"]) != ["ad-ca.pem"] or "-----BEGIN CERTIFICATE-----" not in rendered_maps[0]["data"]["ad-ca.pem"]:
        sys.exit(f"ConfigMap graal-keycloak-truststore : {rendered_maps}")
elif rendered_maps:
    sys.exit("ConfigMap graal-keycloak-truststore rendered although the source is the operator one")
' "${variant}" || fail "keycloak/truststore-${variant}: mount and KC_TRUSTSTORE_PATHS"
  done
  # Each guard: the render must FAIL, and say so (the pattern is a piece of the templates/truststore.yaml message).
  # The two faulty PEMs go through --set-file: a temporary file, deleted right after.
  ts_tmp="$(mktemp -d)"
  printf -- '-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n-----BEGIN PRIVATE KEY-----\nMIIE\n-----END PRIVATE KEY-----\n' > "${ts_tmp}/with-key.pem"
  printf 'not a certificate\n' > "${ts_tmp}/not-pem.pem"
  ts_on=(--namespace graal -f "${K}/values-vanilla.example.yaml" --set global.graal.truststore.enabled=true)
  ts_ex=(-f "${K}/values-truststore.example.yaml")
  ts_guards=(
    "a single source|${ts_ex[*]} --set-string global.graal.truststore.configMapName=bundle --set global.graal.truststore.keys={ca.crt}"
    "a single source|--set-string global.graal.truststore.configMapName=bundle --set-string global.graal.truststore.secretName=autorite --set global.graal.truststore.keys={ca.crt}"
    "is required when truststore.enabled|"
    "RFC 1123|--set-string global.graal.truststore.configMapName=Bad_Nom --set global.graal.truststore.keys={ca.crt}"
    "RFC 1123|--set-string global.graal.truststore.secretName=Bad_Nom --set global.graal.truststore.keys={ca.crt}"
    "keys is required|--set-string global.graal.truststore.secretName=autorite"
    "looks like a private key|--set-string global.graal.truststore.secretName=autorite --set global.graal.truststore.keys={ca.crt,tls.key}"
    "listed twice|--set-string global.graal.truststore.configMapName=bundle --set global.graal.truststore.keys={ca.crt,ca.crt}"
    "is not a valid key|--set-string global.graal.truststore.configMapName=bundle --set global.graal.truststore.keys={../ca.crt}"
    "is only used with|${ts_ex[*]} --set global.graal.truststore.keys={ca.crt}"
    "PRIVATE KEY|--set-file global.graal.truststore.certificates.ad-ca\\.pem=${ts_tmp}/with-key.pem"
    "is not a PEM certificate|--set-file global.graal.truststore.certificates.ad-ca\\.pem=${ts_tmp}/not-pem.pem"
    "ABSOLUTE path|${ts_ex[*]} --set global.graal.truststore.additionalPaths={relative.p12}"
  )
  for g in "${ts_guards[@]}"; do
    reason="${g%%|*}"; read -r -a extra <<<"${g#*|}"
    output="$(helm template graal-keycloak "${K}" "${ts_on[@]}" "${extra[@]+"${extra[@]}"}" 2>&1)" \
      && { fail "keycloak/truststore: the guard '${reason}' lets ${g#*|} through"; continue; }
    grep -qF -- "${reason}" <<<"${output}" \
      || { printf '%s\n' "${output}" | tail -n 2 >&2; fail "keycloak/truststore: refusal without the pattern '${reason}' (${g#*|})"; }
  done
  rm -rf "${ts_tmp}"
  echo "  guards: two sources (×2), no source, invalid name (ConfigMap, Secret), keys absent, .key key, duplicate key, invalid key, keys with certificates, private key in PEM, invalid PEM, relative path → ${#ts_guards[@]} explicit refusals"
fi

# ── 15th layer: application host change, canonical host and ALIASES (ADR 0128, 2026-12-17) ──────────────
# `api.ingress.tls.secretName` (PROVIDED certificate of the canonical host, without cert-manager) and
# `api.ingress.aliases`
# (the old host serves the machine paths and redirects a browser with a 301). No overlay sets them before the
# switchover: without this layer, their first render would be the production one. Vanilla profile switched to
# VirtualServer, cert-manager armed, edge and image relay armed (routes `=/mqtt` and `/v2/`). Invariants: the
# canonical
# host without a cert-manager block; the alias with cert-manager and the old host Secret (no reissue);
# the SAME routes as the canonical host except `/`, which redirects with a 301 to the canonical host with
# `${request_uri}`;
# the console URLs accepted by the realms = canonical then alias; the relay token service follows the host.
# Then without the settings: no alias, cert-manager as before. Then the guards. And the admin realm of
# deploy/keycloak with `urls.consoleAliases`.
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal: canonical host with a provided certificate, and aliases (api.ingress.tls.secretName, api.ingress.aliases)"
  mapfile -t sets < <(graal_sets_for deploy/graal/values-vanilla.example.yaml)
  alias_base=(--namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" --set ingress.kind=virtualserver
              --set-string ingress.tls.secretName= --set ingress.tls.certManager.enabled=true
              --set edge.enabled=true --set edge.registry.enabled=true --set-string edge.registry.upstream=harbor.example.invalid)
  alias_on=(--set-string api.ingress.host=data.client.example --set-string api.ingress.tls.secretName=graal-data-public-tls
            --set 'api.ingress.aliases={app.graal.example.com,old.graal.example.com}')
  for variant in alias defaut; do
    extra=(); [[ "${variant}" == "alias" ]] && extra=("${alias_on[@]}")
    rendered_alias="$(helm template graal deploy/graal "${alias_base[@]}" "${extra[@]+"${extra[@]}"}" 2>&1)"
    if [[ $? -ne 0 ]]; then
      echo "${rendered_alias}" >&2; fail "graal/${variant} : helm template"; continue
    fi
    out="$(printf '%s\n' "${rendered_alias}" | kubeconform -strict -summary -kubernetes-version "${K8S_VERSION}" \
            -schema-location default -schema-location "${SCHEMAS}" 2>&1)" \
      || { printf '%s\n' "${out}" >&2; fail "graal/${variant} : kubeconform"; }
    printf '  %-14s %s\n' "host-${variant}" "$(tail -n 1 <<<"${out}")"
    printf '%s\n' "${rendered_alias}" | python3 deploy/check-rendered.py --name "  graal/host-${variant}" --registry "$(registry_for vanilla)" \
      || fail "graal/host-${variant}: admission rules"
    printf '%s\n' "${rendered_alias}" | python3 -c '
import sys, yaml
variant = sys.argv[1]
docs = [d for d in yaml.safe_load_all(sys.stdin) if d]
vs = {d["spec"]["host"]: d for d in docs if d["kind"] == "VirtualServer" and d["metadata"]["labels"]["app"] == "graal-app"}
cm = [d["data"] for d in docs if d["kind"] == "ConfigMap" and "GRAAL_KEYCLOAK_UI_REDIRECT_URIS" in (d.get("data") or {})][0]
nginx = [d["data"]["nginx.conf"] for d in docs if d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-edge-registry-config"][0]
def routes(d):
    return {r["path"]: r["action"] for r in d["spec"]["routes"]}
if variant == "defaut":
    if sorted(vs) != ["app.graal.example.com"]:
        sys.exit(f"without alias: application VirtualServers {sorted(vs)}, expected only app.graal.example.com")
    tls = vs["app.graal.example.com"]["spec"]["tls"]
    if tls != {"secret": "graal-app-certificate-secret", "redirect": {"enable": True, "code": 301}, "cert-manager": {"issuer": "graal-issuer"}}:
        sys.exit(f"without setting: the TLS of the application host changed: {tls}")
    if cm["GRAAL_KEYCLOAK_UI_REDIRECT_URIS"] != "https://app.graal.example.com" or "graal_registry_host" in nginx:
        sys.exit("without alias: console URLs or relay challenge changed")
    sys.exit(0)
if sorted(vs) != ["app.graal.example.com", "data.client.example", "old.graal.example.com"]:
    sys.exit(f"application VirtualServers {sorted(vs)}")
canon, alias, second = vs["data.client.example"]["spec"], vs["app.graal.example.com"]["spec"], vs["old.graal.example.com"]["spec"]
tc, ta, t2 = canon["tls"], alias["tls"], second["tls"]
if tc != {"secret": "graal-data-public-tls", "redirect": {"enable": True, "code": 301}}:
    sys.exit(f"canonical host: {tc} — expected the provided Secret, WITHOUT cert-manager")
if ta != {"secret": "graal-app-certificate-secret", "redirect": {"enable": True, "code": 301}, "cert-manager": {"issuer": "graal-issuer"}}:
    sys.exit(f"first alias: {ta} — expected the old host Secret, through cert-manager")
if t2.get("secret") != "graal-app-alias-old-graal-example-com-certificate-secret" or "cert-manager" not in t2:
    sys.exit(f"second alias : {t2}")
rc, ra = routes(vs["data.client.example"]), routes(vs["app.graal.example.com"])
if list(rc) != list(ra):
    sys.exit(f"alias routes {list(ra)} ≠ canonical host routes {list(rc)}")
for path in rc:
    if path != "/" and rc[path] != ra[path]:
        sys.exit(f"route {path} : alias {ra[path]} ≠ canonical {rc[path]}")
for path in ("/api/", "/mlflow/", "=/push", "=/mqtt", "/v2/", "/iceberg", "/internal", "/api/v1/lake-decisions"):
    if path not in ra:
        sys.exit(f"the alias does not serve {path}")
for path in ("/iceberg", "/internal", "/api/v1/lake-decisions"):
    if rc[path].get("return", {}).get("code") != 404:
        sys.exit(f"{path} is served by a public host: {rc[path]}")
root_c, root_a = rc["/"], ra["/"]
if root_c != {"pass": "console"} or root_a != {"redirect": {"url": "https://data.client.example${request_uri}", "code": 301}}:
    sys.exit(f"route / : canonique {root_c}, alias {root_a}")
if any(u["name"] == "console" for u in alias["upstreams"]):
    sys.exit("the alias still declares the console upstream")
if cm["GRAAL_KEYCLOAK_UI_REDIRECT_URIS"] != "https://data.client.example,https://app.graal.example.com,https://old.graal.example.com":
    sys.exit("GRAAL_KEYCLOAK_UI_REDIRECT_URIS : " + cm["GRAAL_KEYCLOAK_UI_REDIRECT_URIS"])
if cm["GRAAL_CONSOLE_URL"] != "https://data.client.example":
    sys.exit("GRAAL_CONSOLE_URL : " + cm["GRAAL_CONSOLE_URL"])
for line in ("default data.client.example;", "app.graal.example.com app.graal.example.com;", "realm=\"https://${graal_registry_host}/v2/_token\""):
    if line not in nginx:
        sys.exit("image relay: missing " + line)
' "${variant}" || fail "graal/host-${variant}: canonical host, alias, routes or console URLs"
  done
  # Each guard: the render must FAIL, and say so.
  guard_aliases=(
    "is already served|--set-string api.ingress.host=data.client.example --set api.ingress.aliases={data.client.example}"
    "is already served|--set api.ingress.aliases={app.graal.example.com}"
    "is already served|--set api.ingress.aliases={old.example.com,old.example.com}"
    "is not a host name|--set api.ingress.aliases={https://old.example.com}"
    "are only rendered as a VirtualServer|--set ingress.kind=ingress --set api.ingress.aliases={old.example.com}"
    "are only rendered as a VirtualServer|--set ingress.kind=ingress --set-string api.ingress.tls.secretName=fourni"
  )
  for g in "${guard_aliases[@]}"; do
    reason="${g%%|*}"; read -r -a extra <<<"${g#*|}"
    output="$(helm template graal deploy/graal "${alias_base[@]}" "${extra[@]}" 2>&1)" \
      && { fail "graal/host: the guard '${reason}' lets ${g#*|} through"; continue; }
    grep -qF -- "${reason}" <<<"${output}" \
      || { printf '%s\n' "${output}" | tail -n 2 >&2; fail "graal/host: refusal without the pattern '${reason}' (${g#*|})"; }
  done
  echo "  guards: alias = canonical host, alias = default host, duplicate alias, URL instead of a host, Ingress profile (×2) → ${#guard_aliases[@]} explicit refusals"
fi
# ── 16th layer: `api.runEgressCidrs` reaches graal-api whatever components are on (2026-12-25) ──────────────
# The variable sat inside the low-code block: without that engine, the setting was ignored and no execution reached
# the object storage, with nothing to say so.
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal: the addresses an execution may reach (api.runEgressCidrs)"
  mapfile -t sets < <(graal_sets_for deploy/graal/values-vanilla.example.yaml)
  egress_of() { # <helm options…>: the value graal-api receives, "absent" without the variable
    helm template graal deploy/graal --namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" "$@" | python3 -c '
import sys, yaml
data = [d.get("data") or {} for d in yaml.safe_load_all(sys.stdin) if d and d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-api-config"]
print(data[0].get("GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS", "absent") if data else "no graal-api-config")'
  }
  egress_cidr=10.0.40.0/24:443+9000
  for lowcode in true false; do
    seen="$(egress_of --set "lowcode.enabled=${lowcode}" --set-string "api.runEgressCidrs=${egress_cidr}")"
    [[ "${seen}" == "${egress_cidr}" ]] || fail "graal: with lowcode.enabled=${lowcode}, graal-api receives '${seen}' for api.runEgressCidrs, expected ${egress_cidr}"
  done
  seen="$(egress_of)"; [[ "${seen}" == absent ]] || fail "graal: without api.runEgressCidrs, graal-api receives '${seen}'"
  echo "  rendered with and without the low-code engine; absent when empty"

  # A setting the chart has no value for reaches the container; a secret does not go through a values file.
  echo "══ graal: settings the chart has no value for (api.extraEnv)"
  extra_env() { helm template graal deploy/graal --namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" "$@"; }
  seen="$(extra_env --set-string "api.extraEnv.GRAAL_CONNECTIONS_ALLOWED_CIDRS=10.20.0.0/16\\,192.168.10.0/24" | python3 -c '
import sys, yaml
api = [d for d in yaml.safe_load_all(sys.stdin) if d and d["kind"] == "Deployment" and d["metadata"]["name"] == "graal-api"][0]
print(*(e["value"] for c in api["spec"]["template"]["spec"]["containers"] for e in c["env"] if e["name"] == "GRAAL_CONNECTIONS_ALLOWED_CIDRS"))')"
  [[ "${seen}" == "10.20.0.0/16,192.168.10.0/24" ]] || fail "graal: api.extraEnv reaches graal-api as '${seen}'"
  seen="$(extra_env --set-string api.extraEnv.GRAAL_X_PASSWORD=xxxxxxxx 2>&1 >/dev/null)" && fail "graal: api.extraEnv accepts a password"
  [[ "${seen}" == *"looks like a secret"* ]] || fail "graal: api.extraEnv, a password: ${seen}"
  seen="$(extra_env --set api.extraEnv.GRAAL_X_LIMIT=1000000 2>&1 >/dev/null)" && fail "graal: api.extraEnv accepts a number"
  [[ "${seen}" == *"must be a string"* ]] || fail "graal: api.extraEnv, a number: ${seen}"
  echo "  reaches the container; a number and a name that looks like a secret are refused"
fi
# ── 17th layer: the root of the vault may come from elsewhere than the Secret (ADR 0142) ─────────────────────
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal: where the root of the vault comes from (api.saltKeyFrom, api.extraVolumes)"
  mapfile -t sets < <(graal_sets_for deploy/graal/values-vanilla.example.yaml)
  root_render() { helm template graal deploy/graal --namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" "$@"; }
  # The notes, as one JSON string. `helm template` leaves them out and `helm install --dry-run` asks a cluster: a copy of
  # the chart renders them as one more template.
  chart_notes() {
    local copy status; copy="$(mktemp -d)"; cp -R deploy/graal "${copy}/graal"
    { printf '{{- define "check.notes" }}'; cat deploy/graal/templates/NOTES.txt; printf '{{- end }}\nnotes: {{ include "check.notes" . | toJson }}\n'; } > "${copy}/graal/templates/check-notes.yaml"
    helm template graal "${copy}/graal" --show-only templates/check-notes.yaml --namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" "$@" | sed -n '/^notes: /p'
    status="${PIPESTATUS[0]}"; rm -rf "${copy}"; return "${status}"
  }
  # What the pod of graal-api is given: root variables of the container, root keys the guard requires, added volumes.
  root_of() {
    root_render "$@" | python3 -c '
import re, sys, yaml
spec = [d for d in yaml.safe_load_all(sys.stdin) if d and d["kind"] == "Deployment" and d["metadata"]["name"] == "graal-api"][0]["spec"]["template"]["spec"]
api = [c for c in spec["containers"] if c["name"] == "api"][0]
roots = ("GRAAL_SECRETS_SALT_KEY", "GRAAL_SECRETS_PREVIOUS_SALT_KEYS")
env = [e["name"] for e in api["env"] if e["name"] in roots]
guard = next(c for c in spec["initContainers"] if c["name"] == "preflight-secrets")["command"][-1]
required = [k for k in roots if k in re.search(r"for k in (.*); do", guard).group(1).split()]
added = [v["name"] for v in spec["volumes"] if v["name"] == "root-access"] + [m["mountPath"] for m in api["volumeMounts"] if m["name"] == "root-access"]
others = sum(e["name"] == "GRAAL_INTERNAL_CLIENT_SECRET" for e in api["env"])
print("env=" + ",".join(env), "required=" + ",".join(required), "added=" + ",".join(added), "others=%d" % others)'
  }
  seen="$(root_of)"
  [[ "${seen}" == "env=GRAAL_SECRETS_SALT_KEY,GRAAL_SECRETS_PREVIOUS_SALT_KEYS required=GRAAL_SECRETS_SALT_KEY added= others=1" ]] \
    || fail "graal: by default the root of the vault comes from the Secret, seen '${seen}'"
  seen="$(root_of --set api.saltKeyFrom=external)"
  [[ "${seen}" == "env= required= added= others=1" ]] || fail "graal: api.saltKeyFrom=external, seen '${seen}'"
  for wrong in externl ""; do
    seen="$(root_render --set-string "api.saltKeyFrom=${wrong}" 2>&1 >/dev/null)" && fail "graal: api.saltKeyFrom accepts '${wrong}'"
    [[ "${seen}" == *"it must be secret or external"* ]] || fail "graal: api.saltKeyFrom='${wrong}': ${seen}"
  done
  seen="$(root_of --set-json 'api.extraVolumes=[{"name":"root-access","emptyDir":{}}]' \
    --set-json 'api.extraVolumeMounts=[{"name":"root-access","mountPath":"/etc/graal/root-access","readOnly":true}]')"
  [[ "${seen}" == *"added=root-access,/etc/graal/root-access others=1" ]] || fail "graal: api.extraVolumes and extraVolumeMounts, seen '${seen}'"
  [[ "$(chart_notes --set api.saltKeyFrom=external)" == *"Something else must give graal-api"* ]] || fail "graal: with an external root, the notes do not say who provides it"
  [[ "$(chart_notes)" == 'notes: ""' ]] || fail "graal: the notes of an ordinary installation are not empty: $(chart_notes)"
  echo "  Secret by default; external: neither mounted nor required; anything else refused; volumes added; notes"
fi
# ── 18th layer: what the SQL endpoint for BI tools cannot do without (ADR 0139) ──────────────────────────────
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal: the SQL endpoint without what it needs"
  mapfile -t sets < <(graal_sets_for deploy/graal/values-vanilla.example.yaml)
  for needed in ingress.tls.enabled api.personalTokens.enabled; do
    seen="$(helm template graal deploy/graal --namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" --set "${needed}=false" 2>&1 >/dev/null)" \
      && fail "graal: sqlEndpoint.enabled is rendered with ${needed}=false"
    [[ "${seen}" == *"sqlEndpoint.enabled needs ${needed}"* ]] || fail "graal: the SQL endpoint with ${needed}=false: ${seen}"
  done
  echo "  refused in clear, and without the personal tokens that are its passwords"
fi
# ── 19th layer: the console and the other paths of its host, on a controller that compares strings ──────────
# Traefik tries its routes from the longest rule to the shortest (or by the priority of the annotation) and its PathPrefix
# compares strings. Every page of the console begins with the name of an organization.
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal: the paths beside the console (ingress.exactPathAnnotations)"
  mapfile -t sets < <(graal_sets_for deploy/graal/values-vanilla.example.yaml)
  priority=(--set-string "ingress.className=traefik" --set-string "ingress.exactPathAnnotations.traefik\\.ingress\\.kubernetes\\.io/router\\.priority=1000")
  beside_console() { # <helm options…>: "<path> <who answers it on Traefik>" of the application host, and the objects that carry it
    helm template graal deploy/graal --namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" "$@" | python3 -c '
import sys, yaml
rules, objects = [], []
for d in yaml.safe_load_all(sys.stdin):
    if not d or d["kind"] != "Ingress":
        continue
    for rule in d["spec"]["rules"]:
        if not rule["host"].startswith("app."):
            continue
        objects.append(d["metadata"]["name"])
        for p in rule["http"]["paths"]:
            matcher, path = "Path" if p["pathType"] == "Exact" else "PathPrefix", p["path"]
            weight = int((d["metadata"].get("annotations") or {}).get("traefik.ingress.kubernetes.io/router.priority", len(f"{matcher}(`{path}`)")))
            rules.append((weight, matcher, path, p["backend"]["service"]["name"]))
if len({r[1:3] for r in rules}) != len(rules):
    sys.exit(f"a path rendered twice, which ingress-nginx refuses: {rules}")
def answers(url):
    return max(r for r in rules if (url == r[2] if r[1] == "Path" else url.startswith(r[2])))[3]
print(*sorted(objects), "|", *(url + "=" + answers(url) for url in ("/push", "/mqtt", "/api/v1/me", "/mlflow/t/p", "/apiary/jobs", "/mlflowers/jobs", "/pushkin/jobs")))'
  }
  pages="/apiary/jobs=graal-console-svc /mlflowers/jobs=graal-console-svc /pushkin/jobs=graal-console-svc"
  seen="$(beside_console "${priority[@]}")"
  [[ "${seen}" == "graal-app-exact-ingress graal-app-ingress | /push=graal-api-svc /mqtt=graal-edge-svc /api/v1/me=graal-api-svc /mlflow/t/p=graal-api-svc ${pages}" ]] \
    || fail "graal: with ingress.exactPathAnnotations, Traefik would answer: ${seen}"
  seen="$(beside_console)"
  [[ "${seen}" == "graal-app-ingress | "*" /api/v1/me=graal-api-svc /mlflow/t/p=graal-api-svc ${pages}" ]] \
    || fail "graal: without ingress.exactPathAnnotations, one Ingress for the application host; seen: ${seen}"
  [[ "$(chart_notes --set-string ingress.className=traefik)" == *"Traefik gives /push"* ]] || fail "graal: on Traefik without a priority, the notes say nothing"
  [[ "$(chart_notes "${priority[@]}")" == 'notes: ""' ]] || fail "graal: on Traefik with a priority, the notes still warn"
  echo "  /push and /mqtt before the console when they carry a priority; no page of an organization taken by a prefix; notes"
fi
# ── 20th layer: the startup guard of each pod, run as it is rendered (ADR 0005) ──────────────────────────────
if [[ " ${CHARTS[*]} " == *" graal "* ]]; then
  echo "══ graal: the preflight-secrets guards, run as they are rendered"
  mapfile -t sets < <(graal_sets_for deploy/graal/values-vanilla.example.yaml)
  helm template graal deploy/graal --namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" | python3 -c '
import re, subprocess, sys, yaml
seen = []
for d in yaml.safe_load_all(sys.stdin):
    if not d or d["kind"] not in ("Deployment", "StatefulSet"):
        continue
    for c in d["spec"]["template"]["spec"].get("initContainers") or []:
        if c["name"] != "preflight-secrets":
            continue
        pod, script = d["metadata"]["name"], c["command"][-1]
        keys = re.search(r"for k in (.*); do", script).group(1).split()
        given = [e["name"] for e in c.get("env") or []]
        if sorted(given) != sorted(keys):
            sys.exit(f"{pod}: the guard checks {sorted(keys)} and receives {sorted(given)}")
        held = [e["name"] for e in c["env"] if not e["valueFrom"]["secretKeyRef"].get("optional")]
        if held:
            sys.exit(f"{pod}: a Secret without {held} keeps the guard from running, and nothing names them")
        def run(env):
            r = subprocess.run(["/bin/sh", "-c", script], env={"PATH": "/usr/bin:/bin", **env}, capture_output=True, text=True)
            if "value-of-" in r.stdout + r.stderr:
                sys.exit(f"{pod}: the guard prints a value")
            return r.returncode, sorted(r.stderr.split("\n")[0].rpartition(":")[2].split())
        full = {k: "value-of-" + k for k in keys}
        if run(full) != (0, []):
            sys.exit(f"{pod}: the guard refuses a complete Secret")
        for k in keys:
            for env in ({**full, k: "<no" + " value>"}, {n: v for n, v in full.items() if n != k}):
                if run(env) != (1, [k]):
                    sys.exit(f"{pod}: without {k}, the guard answers {run(env)}")
        if run({}) != (1, sorted(keys)):
            sys.exit(f"{pod}: without any key, the guard answers {run({})}")
        if pod == "graal-api":
            guide = open("INSTALL.md").read()
            command = guide.split("create secret generic graal-secrets", 1)[1].split("```", 1)[0]
            forgotten = [k for k in keys if f"--from-literal={k}=" not in command or f"`{k}`" not in guide]
            if forgotten:
                sys.exit(f"INSTALL.md: a Secret made as the guide says stops graal-api, without {forgotten}")
            if f"the {len(keys)} required keys are present" not in guide:
                sys.exit(f"INSTALL.md: the guide does not announce {len(keys)} keys")
        seen.append(f"{pod} ({len(keys)})")
names = " ".join(seen)
if not all(p in names for p in ("graal-api", "trino", "polaris", "mlflow")):
    sys.exit(f"guards found: {names}")
print("  each one receives the keys it checks, names the missing one and prints no value: " + ", ".join(seen))
print("  the Secret INSTALL.md has you create holds all those of graal-api")' \
    || fail "graal: a preflight-secrets guard (see above)"
  # The other way round: a key the guide names and no pod reads is one its reader sets for nothing.
  if [[ " ${CHARTS[*]} " == *" keycloak "* ]]; then
    { helm template graal deploy/graal --namespace graal -f deploy/graal/values-vanilla.example.yaml "${sets[@]}" --set-string api.smtp.auth=true
      echo "---"
      helm template keycloak deploy/keycloak --namespace graal -f deploy/keycloak/values-vanilla.example.yaml; } | python3 -c '
import re, sys, yaml
read, checked = set(), set()
def walk(o):
    if isinstance(o, dict):
        ref = o.get("secretKeyRef")
        if isinstance(ref, dict) and ref.get("name") == "graal-secrets":
            read.add(ref["key"])
        if o.get("name") == "preflight-secrets":
            checked.update(re.search(r"for k in (.*); do", o["command"][-1]).group(1).split())
        o = list(o.values())
    for v in o if isinstance(o, list) else []:
        walk(v)
for d in yaml.safe_load_all(sys.stdin):
    walk(d)
guide = open("INSTALL.md").read().split("### 4.2 ", 1)[1].split("### 4.3 ", 1)[0]
rows = [line.split("|")[1] for line in guide.splitlines() if line.startswith("| `")]
named = {k for row in rows for k in re.findall("`([A-Z0-9_]+)`", row)} | set(re.findall("--from-literal=([A-Z0-9_]+)=", guide))
if len(named) < 12 or not named <= read:
    sys.exit(f"INSTALL.md: no pod reads {sorted(named - read)} ({len(named)} keys named)")
if not {"SMTP_USERNAME", "SMTP_PASSWORD"} <= checked:
    sys.exit("graal-api: with api.smtp.auth, the guard does not ask for the account of the relay")
print(f"  and the {len(named)} keys it names are read by a pod")' \
      || fail "INSTALL.md: a key of the application Secret (see above)"
  fi
fi
if [[ " ${CHARTS[*]} " == *" keycloak "* ]]; then
  echo "══ keycloak: additional console URLs of the admin realm (urls.consoleAliases)"
  for variant in alias defaut; do
    extra=(--set-string urls.console=https://data.client.example)
    [[ "${variant}" == "alias" ]] && extra+=(--set 'urls.consoleAliases={https://app.graal.example.com}')
    rendered_kc="$(helm template x deploy/keycloak --namespace graal -f deploy/keycloak/values-vanilla.example.yaml "${extra[@]}" 2>&1)" \
      || { echo "${rendered_kc}" >&2; fail "keycloak/console-${variant} : helm template"; continue; }
    printf '%s\n' "${rendered_kc}" | python3 deploy/check-realm-export.py "keycloak/console-${variant}" \
      || fail "keycloak/console-${variant}: the rendered admin realm breaks a Keycloak rule"
    printf '%s\n' "${rendered_kc}" | python3 -c '
import json, sys, yaml
variant = sys.argv[1]
realm = [json.loads(v) for d in yaml.safe_load_all(sys.stdin) if d and d.get("kind") == "ConfigMap"
         for k, v in (d.get("data") or {}).items() if k.startswith("realm-export")][0]
ui = [c for c in realm["clients"] if c["clientId"] == "graal-ui"][0]
urls = ["https://data.client.example"] + (["https://app.graal.example.com"] if variant == "alias" else [])
expected_value = ([u + "/*" for u in urls], urls, "##".join(u + "/*" for u in urls), "https://data.client.example", "https://data.client.example/")
vu = (ui["redirectUris"], ui["webOrigins"], ui["attributes"]["post.logout.redirect.uris"], ui["rootUrl"], ui["baseUrl"])
if vu != expected_value:
    sys.exit(f"graal-ui : {vu}, expected {expected_value}")
' "${variant}" && echo "  console-${variant}: graal-ui accepts $([[ ${variant} == alias ]] && echo 'the canonical host and the alias' || echo 'the canonical host only')" \
      || fail "keycloak/console-${variant}: graal-ui redirects, origins or logout"
  done
fi

echo "══ keycloak: rendered admin realm, Keycloak rules (deploy/check-realm-export.py)"
python3 deploy/check-realm-export.py --autotest \
  || fail "check-realm-export.py: its negative control fails (the checker no longer sees the defects)"
for env in "${OPERATOR_ENVS[@]+"${OPERATOR_ENVS[@]}"}"; do
  helm template x deploy/keycloak --namespace graal -f "$(values_for keycloak "${env}")" 2>/dev/null \
    | python3 deploy/check-realm-export.py "keycloak/${env}" \
    || fail "keycloak/${env}: the rendered admin realm breaks a Keycloak rule (see above)"
done

echo "══ k3d: Secrets referenced by the renders (dev/k3d/platform/checks/secrets-k3d.py)"
python3 dev/k3d/platform/checks/secrets-k3d.py --autotest >/dev/null \
  || fail "secrets-k3d.py: its negative control fails (the checker no longer sees a missing Secret)"
# The k3d renders stack the operator's values-dev.yaml: without it, there is nothing to render.
if [[ ${#OPERATOR_ENVS[@]} -gt 0 ]]; then
  python3 dev/k3d/platform/checks/secrets-k3d.py \
    || fail "a chart rendered for k3d references a Secret (or a key) that k3d does not provide"
else
  echo "  skipped: operator profile absent (the k3d renders start from values-dev.yaml)"
fi

echo
if [[ ${rc} -eq 0 ]]; then
  echo "✅ charts passing (k8s ${K8S_VERSION}, catalogue CRD deploy/schemas/)."
else
  echo "❌ at least one check failed." >&2
fi
exit ${rc}
