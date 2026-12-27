{{/* vim: set filetype=mustache: */}}

{{- define "graal.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "graal.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "graal.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{/*
Label block of a component.
  labels:
    {{- include "graal.labels" (dict "ctx" . "component" "api") | nindent 4 }}
*/}}
{{- define "graal.labels" -}}
app: {{ include "graal.name" .ctx }}-{{ .component }}
chart: {{ include "graal.chart" .ctx }}
release: {{ .ctx.Release.Name }}
heritage: {{ .ctx.Release.Service }}
env: {{ .ctx.Values.environment }}
{{- end -}}

{{/*
SELECTION labels — a stable subset. Never add a mutable label there
(`chart`, `env`): a Deployment selector is immutable, and the day the
chart version changes, the sync fails on "field is immutable".
*/}}
{{- define "graal.selectorLabels" -}}
app: {{ include "graal.name" .ctx }}-{{ .component }}
release: {{ .ctx.Release.Name }}
{{- end -}}

{{/*
Public host of a service: the explicit override wins, otherwise
<prefix>.<hostPrefix><domain>.
  {{ include "graal.host" (dict "ctx" . "prefix" "app" "override" .Values.api.ingress.host) }}
*/}}
{{- define "graal.host" -}}
{{- if .override -}}
{{- .override -}}
{{- else -}}
{{- printf "%s.%s%s" .prefix .ctx.Values.hostPrefix .ctx.Values.domain -}}
{{- end -}}
{{- end -}}

{{/*
Host of the SQL endpoint for BI tools (ADR 0139): `sql.<hostPrefix><domain>` unless overridden.
*/}}
{{- define "graal.sqlEndpointHost" -}}
{{- include "graal.host" (dict "ctx" . "prefix" .Values.sqlEndpoint.prefix "override" .Values.sqlEndpoint.host) -}}
{{- end -}}

{{/*
Domain of the workspaces (ADR 0028): `ws.<hostPrefix><domain>` unless overridden. Each workspace
is served on `<id>.<ce domain>`.
*/}}
{{- define "graal.workspacesDomain" -}}
{{- include "graal.host" (dict "ctx" . "prefix" .Values.workspaces.prefix "override" .Values.workspaces.domain) -}}
{{- end -}}

{{/*
POD securityContext for PodSecurity `restricted`. The uid varies by image:
10001 for the API (eclipse-temurin, `USER 10001` in the Dockerfile) and for the
low-code, 101 for nginx-unprivileged.
  securityContext:
    {{- include "graal.podSecurityContext" (dict "ctx" . "uid" 10001) | nindent 8 }}

`podSecurity.assignIds: false` (OpenShift, record F9.5, 2026-10-10) OMITS
runAsUser / runAsGroup / fsGroup: the `restricted-v2` SCC itself assigns a
UID (and the fsGroup) taken from the namespace range, and REFUSES a pod that
asks for one outside the range — 10001 always is. The process then runs under an
arbitrary UID and GID 0: the images are made for it (files in 10001:0,
writable paths `chmod g=u`, see runtime-images/README.md). Remain in
all cases: runAsNonRoot, seccomp RuntimeDefault (and, per container, drop
ALL + no escalation).

`gid` (optional): the image group when it differs from the UID — Polaris runs as
10000:10001 (measured in both upstream images, ADR 0087). Absent: the group equals the UID.
*/}}
{{- define "graal.podSecurityContext" -}}
runAsNonRoot: true
{{- if .ctx.Values.podSecurity.assignIds }}
runAsUser: {{ .uid }}
runAsGroup: {{ .gid | default .uid }}
fsGroup: {{ .gid | default .uid }}
{{- end }}
seccompProfile:
  type: RuntimeDefault
{{- end -}}

{{/*
CONTAINER securityContext for PodSecurity `restricted`.

┌─ `readOnlyRootFilesystem`, AND WHY IT WAS SWITCHED TO `true` ────────────────┐
│ PSA `restricted` does not require it; so it had stayed at `false`, which made │
│ inert everything the three images do to manage without it. The Dockerfile of │
│ `graal-api` even stated "the chart mounts an emptyDir on /tmp                │
│ (readOnlyRootFilesystem: true)": that was FALSE on both sides — neither one  │
│ nor the other was done.                                                      │
│                                                                              │
│ The three images were started with `docker run --read-only --tmpfs /tmp`     │
│ on 2026-09-25, with the environment RENDERED BY THIS CHART:                  │
│   graal-api      starts, /actuator/health 200, r2dbc UP, Liquibase applied   │
│   graal-lowcode  healthy, /health/readiness 200                              │
│   graal-console  200, and its entrypoint computes `worker_processes 1` from  │
│                  the cgroup CPU quota (tried at `--cpus 0.2`)                │
│                                                                              │
│ The corollary is mandatory: a container with a frozen rootfs needs a         │
│ writable /tmp. All three mount one (emptyDir), and this emptyDir is NOT      │
│ `noexec` — also measured: Netty extracts `libnetty_transport_native_epoll`   │
│ into /tmp and runs it; under `noexec` it falls back to NIO without a word.   │
└──────────────────────────────────────────────────────────────────────────────┘
*/}}
{{- define "graal.containerSecurityContext" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop: ["ALL"]
{{- end -}}

{{/*
Image of a component. An EMPTY tag makes the render fail, on purpose (ADR 0004):
an `image: repo:` would be refused at apply, and a fallback to `latest` would make
what is running impossible to determine.
  image: {{ include "graal.image" (dict "ctx" . "img" .Values.api.image "name" "api") }}
*/}}
{{- define "graal.image" -}}
{{- $tag := required (printf "graal: %s.image.tag is required — it is the SHA of the commit built by CI. Paste it into values-<env>.yaml." .name) .img.tag -}}
{{- /*
THE DIGEST IS MANDATORY, AND IT IS WHAT IS PULLED (review 2026-09-28 §2.4.3).
`repo:tag@digest`: the runtime ignores the tag as soon as a digest is present; the
tag only remains for the human reader. A Harbor tag gets REWRITTEN — measured on
2026-10-02: `graal-console:eadd7aeb` and `graal-site:eadd7aeb` no longer pointed
to the digests recorded in values-dev.yaml on the day of pinning. The
digest is the `IMAGE_DIGEST` result of the PipelineRun (task push-registry), or
`crane digest <repo>:<tag>`; the image must have passed the supply-chain task of the
same run (blocking scan, signature).
*/ -}}
{{- /*
Exception: a LOCAL image (repository without a registry, e.g. `graal-api` from dev/api-image.sh,
loaded into docker or k3d) has no registry digest. It is rendered as `repo:tag`.
Every image from a registry (path with a `/`, hence Harbor) remains subject to the digest;
check-rendered.py also refuses any `graal/` or `graal-runtime/` image without a digest.
*/ -}}
{{- $repo := include "graal.registry" (dict "ctx" .ctx "ref" .img.repository) -}}
{{- if and (not .img.digest) (not (contains "/" .img.repository)) -}}
{{- printf "%s:%s" $repo $tag -}}
{{- else -}}
{{- $digest := required (printf "graal: %s.image.digest is required — the sha256 digest pushed by Tekton (IMAGE_DIGEST result of the run, or `crane digest %s:%s`). A tag gets rewritten, a digest does not." .name .img.repository $tag) .img.digest -}}
{{- if not (regexMatch "^sha256:[0-9a-f]{64}$" $digest) -}}
{{- fail (printf "graal: %s.image.digest is %q — expected sha256:<64 hexadecimal characters>." .name $digest) -}}
{{- end -}}
{{- printf "%s:%s@%s" $repo $tag $digest -}}
{{- end -}}
{{- end -}}

{{/*
Image registry (DP-1, 2026-11-12; before: offline installation F9.4).
The references in values.yaml are RELATIVE to the registry (`graal/graal-api`,
`graal-runtime/python:…`): this helper prefixes them with `global.imageRegistry`,
MANDATORY — no default, because a default would be one operator's registry
and graal has no public registry yet. Empty: the render fails, naming
the reference. Are left AS THEY ARE: an already complete reference (first
segment with `.` or `:`, or `localhost` — the Docker rule) and a LOCAL image
without `/` (e.g. `graal-api` from dev/api-image.sh, loaded into docker or k3d).
Applies to the component images (`graal.image`) AND to the runtime images that
graal-api passes to the jobs (`api.runtimeImages`, GRAAL_RUNTIME_IMAGE_*), to the KDC and
to the private prefix. The offline bundle and its installation: deploy/airgap/README.md.
  {{ include "graal.registry" (dict "ctx" . "ref" "graal/graal-api") }}
*/}}
{{- define "graal.registry" -}}
{{- $ref := .ref -}}
{{- $first := first (splitList "/" $ref) -}}
{{- if or (not (contains "/" $ref)) (contains "." $first) (contains ":" $first) (eq $first "localhost") -}}
{{- $ref -}}
{{- else -}}
{{- $reg := trimSuffix "/" ((.ctx.Values.global | default dict).imageRegistry | default "") -}}
{{- if not $reg -}}
{{- fail (printf "graal: global.imageRegistry is required — the registry graal's images are pulled from (host[:port][/path], e.g. registry.example.com); the reference %q is relative to it. No default: see values.yaml." $ref) -}}
{{- end -}}
{{- printf "%s/%s" $reg $ref -}}
{{- end -}}
{{- end -}}

{{- /*
The platform registry, without a trailing `/`, or nothing. For the graal-api settings
derived from it (api-configmap.yaml): admitted registries of a
`docker_image`, public project of the runtimes.
*/ -}}
{{- define "graal.imageRegistry" -}}
{{- trimSuffix "/" ((.Values.global | default dict).imageRegistry | default "") -}}
{{- end -}}

{{/*
Infisical auto-reload marker, on the WORKLOAD metadata (never on the pod
template: the operator only writes its version markers there).
*/}}
{{- define "graal.secretAutoReload" -}}
secrets.infisical.com/auto-reload: {{ .Values.secretAutoReload | default true | quote }}
{{- end -}}

{{/*
COMPLETE r2dbc URL of the application database.

The application reads `spring.r2dbc.url` as ONE SINGLE piece: it assembles neither
host, port nor database. A ConfigMap that sets POSTGRES_HOST / POSTGRES_PORT /
POSTGRES_DATABASE therefore configures nothing at all, and the code default
(`r2dbc:postgresql://localhost:5432/graal`) applies silently.

`sslMode` is MANDATORY and is `require`: Spilo writes
`hostnossl all all all reject` in pg_hba.conf on every Zalando cluster — so
dev and prod too. `api.r2dbcUrl` allows bypassing everything (external database),
and it is then up to the author of the value to carry the sslMode.

NO credentials in this URL: user and password are two separate
properties, set as `env:` from the operator's Secret (ADR 0003).
*/}}
{{- define "graal.r2dbcUrl" -}}
{{- if .Values.api.r2dbcUrl -}}
{{- .Values.api.r2dbcUrl -}}
{{- else -}}
{{- printf "r2dbc:postgresql://%s:%v/%s?sslMode=%s" (include "graal.dbHost" .) (include "graal.dbPort" .) (include "graal.dbName" .) (include "graal.dbSslMode" .) -}}
{{- end -}}
{{- end -}}

{{/*
Application PostgreSQL credentials, from the secret GENERATED by the Zalando
operator — never from Infisical, never from git (ADR 0003).

The secret name is imposed by the operator:
  <user>.<cluster>.credentials.postgresql.acid.zalan.do

⚠️ THE VARIABLE NAMES HAVE CHANGED, NOT THE SOURCE. The application reads
`spring.r2dbc.username` = ${GRAAL_DB_USERNAME:graal} and `spring.r2dbc.password`
= ${GRAAL_DB_PASSWORD:}. The old POSTGRES_USERNAME / POSTGRES_PASSWORD
had no reader: the pod was therefore connecting as `graal` with an EMPTY
password. ADR 0003 is not affected — the source remains the operator's Secret
and `env:` still takes precedence over `envFrom:`.

⚠️ ORDER MATTERS: a variable interpolated as `$(GRAAL_DB_PASSWORD)` would have to
be declared AFTER this one — Kubernetes only expands variables ALREADY defined
higher up in the same list.
*/}}
{{- define "graal.postgresEnv" -}}
{{- $secret := include "graal.dbSecretName" (dict "ctx" . "user" .Values.wiring.postgresUser "secret" .Values.database.external.existingSecret "what" "database.external.existingSecret") -}}
- name: GRAAL_DB_PASSWORD
  valueFrom:
    secretKeyRef:
      name: {{ $secret }}
      key: {{ include "graal.dbPasswordKey" . }}
- name: GRAAL_DB_USERNAME
  valueFrom:
    secretKeyRef:
      name: {{ $secret }}
      key: {{ include "graal.dbUsernameKey" . }}
{{- end -}}

{{/*
Application secrets: from the INFISICAL name to the name the application READS.

┌─ WHY NOT `envFrom: secretRef` ─────────────────────────────────────────────┐
│ `envFrom` injects the keys UNDER THE NAME THE SECRET CARRIES. It cannot    │
│ rename. Yet the vault follows `backend/ENV.md` (KEYCLOAK_ADMIN_USERNAME,   │
│ S3_ADMIN_ACCESS_KEY_ID, …) and the application reads names prefixed with   │
│ `GRAAL_` (GRAAL_KEYCLOAK_ADMIN_USERNAME, GRAAL_S3_ADMIN_ACCESS_ID, …).    │
│ Of the 7 keys the preflight guard was watching, ONLY one was read.         │
│                                                                             │
│ Two ways out: rename ~31 keys in Infisical — a manual action by Vincent,   │
│ and `ENV.md` becomes wrong; or map here, explicitly. The second one was    │
│ chosen: it is local, reviewable, and it removes along the way the bulk     │
│ injection of ~31 secrets into a process that reads eleven of them.         │
│                                                                             │
│ Accepted trade-off: adding a secret takes one line in                      │
│ `api.secretEnv`. That is the point — the contract becomes VISIBLE.         │
└─────────────────────────────────────────────────────────────────────────────┘

`optional: true` marks what must DEGRADE when absent (feature not
configured) rather than block the pod in `CreateContainerConfigError`. The keys
without which nothing works are non-optional AND in
`api.requiredSecretKeys`, where the preflight guard names them when it stops.
*/}}
{{- define "graal.appSecretEnv" -}}
{{- $external := eq (include "graal.saltKeyFrom" .) "external" }}
{{- $rootKeys := include "graal.rootKeyNames" . | fromJsonArray }}
{{- range .Values.api.secretEnv }}
{{- if not (and $external (has .name $rootKeys)) }}
- name: {{ .name }}
  valueFrom:
    secretKeyRef:
      name: {{ include "graal.appSecretsName" $ }}
      key: {{ .key }}
      {{- if .optional }}
      optional: true
      {{- end }}
{{- end }}
{{- end }}
{{- end -}}

{{/* `api.saltKeyFrom` (ADR 0142): a typo must not read as "secret" nor as "external". */}}
{{- define "graal.saltKeyFrom" -}}
{{- $from := toString .Values.api.saltKeyFrom }}
{{- if not (has $from (list "secret" "external")) }}
{{- fail (printf "graal: api.saltKeyFrom is %q: it must be secret or external" $from) }}
{{- end }}
{{- $from }}
{{- end -}}

{{/* The root of the vault and its previous values, by the names the application reads. */}}
{{- define "graal.rootKeyNames" -}}
["GRAAL_SECRETS_SALT_KEY","GRAAL_SECRETS_PREVIOUS_SALT_KEYS"]
{{- end -}}

{{/*
"<no value>" guard (ADR 0005).

The Infisical operator DOES NOT FAIL on a key missing from the vault: it materializes
the literal string "<no value>" and declares itself `Ready`. A password that is
literally wrong, a 401 with no visible cause, and a green InfisicalSecret.

This init container refuses to let the pod start in that state. It
reuses the API IMAGE: no extra pull, no extra Harbor project,
and `eclipse-temurin:25-jre` has a /bin/sh (Java 25 LTS base, D5).

It NEVER logs the value — only the name of the faulty key.

⚠️ THAT GUARD READS THE VAULT NAMES, NOT THE APPLICATION ONES: each key it checks
reaches it under the name Infisical gives it (`backend/ENV.md`).
`api.requiredSecretKeys` therefore holds INFISICAL
names — it is the only place in the chart where that is the case, and it is intended: the
guard checks the VAULT, not what the application does with it. The `api` container,
for its part, receives these same values renamed by `graal.appSecretEnv`.

It receives THE KEYS IT CHECKS AND NO OTHER: the same guard runs in the pods of Trino and
Polaris, which have no use for the root of the vault or the administration accounts.
*/}}
{{- define "graal.secretPreflight" -}}
{{- /*
  The SMTP keys are required ONLY if the relay is configured, and the
  criterion is `api.smtp.auth`: an authenticated relay without credentials does not
  start in error — it fails on SEND, later, in the log
  of another pod. Hard-coding them in `requiredSecretKeys` would break the
  local loop and every deployment without mail; leaving them out
  lets the failure through. The condition states exactly the rule.
*/ -}}
{{- $required := .Values.api.requiredSecretKeys }}
{{- if eq (include "graal.saltKeyFrom" .) "external" }}
{{- /* The vault may still hold the value: it is no longer the pod's to require, nor to receive. */}}
{{- $required = without $required "GRAAL_SECRETS_SALT_KEY" "GRAAL_SECRETS_PREVIOUS_SALT_KEYS" }}
{{- end }}
{{- if eq (toString .Values.api.smtp.auth) "true" }}
{{- $required = concat $required (list "SMTP_USERNAME" "SMTP_PASSWORD") }}
{{- end }}
{{- include "graal.secretPreflightFor" (dict "ctx" . "keys" $required "resources" .Values.api.preflight.resources) }}
{{- end -}}

{{/*
The same guard, for another list of keys (Trino: `trino.requiredSecretKeys`).

`img` / `imgName` (optional): the guard image. By default the API one. A pod that is
NOT graal-api passes its own: otherwise each new graal-api image changes its template and
RESTARTS it. Measured on dev on 2026-10-16: each graal-api deployment restarted Trino,
and the first SQL query that followed took 20 s (cold Trino: 12.8 s including 9.2 s of waiting),
against 3 s warm — act 5 of the demo came out red.
*/}}
{{- define "graal.secretPreflightFor" -}}
{{- $ctx := .ctx -}}
{{- $img := .img | default $ctx.Values.api.image -}}
{{- $keys := .keys | default list | uniq -}}
- name: preflight-secrets
  image: {{ include "graal.image" (dict "ctx" $ctx "img" $img "name" (.imgName | default "api")) }}
  imagePullPolicy: {{ $img.pullPolicy | default "IfNotPresent" }}
  securityContext:
    {{- include "graal.containerSecurityContext" $ctx | nindent 4 }}
  command:
    - /bin/sh
    - -c
    - |
      set -u
      # ┌─ WHY THE SENTINEL IS BUILT AND NOT WRITTEN ───────────────────────────┐
      # │ Helm REPLACES with the empty string every literal occurrence of the   │
      # │ string "<no value>" in the rendered YAML (engine.go). Written in      │
      # │ plain text here, the comparison therefore reached the pod as          │
      # │ `[ "$v" = "" ]` — a duplicate of `[ -z "$v" ]`, and the case this     │
      # │ guard exists precisely to catch went straight through.                │
      # │                                                                       │
      # │ Measured on k3d on 2026-09-25: GRAAL_SECRETS_SALT_KEY set to the      │
      # │ literal value "<no value>", pod started, guard SILENT.                │
      # │ A guard that guards nothing is worse than no guard: it reassures.     │
      # │                                                                       │
      # │ `printf` composes the ten characters at RUNTIME; the rendered YAML    │
      # │ never carries them contiguously, so Helm has nothing to replace.      │
      # └───────────────────────────────────────────────────────────────────────┘
      sentinel="$(printf '<no%svalue>' ' ')"
      missing=""
      for k in {{ $keys | join " " }}; do
        v=$(printenv "$k" || true)
        if [ -z "$v" ] || [ "$v" = "$sentinel" ]; then
          missing="$missing $k"
        fi
      done
      if [ -n "$missing" ]; then
        echo "preflight: keys absent or equal to the Infisical sentinel in {{ include "graal.appSecretsName" $ctx }}:$missing" >&2
        if [ "$missing" = " {{ $keys | join " " }}" ]; then
          echo "preflight: not one of them was found: does this Secret exist in the namespace?" >&2
        fi
        {{- if $ctx.Values.existingSecret }}
        echo "preflight: add them to the provided Secret {{ $ctx.Values.existingSecret }} (list and meaning of each key: INSTALL.md, backend/ENV.md)." >&2
        {{- else }}
        echo "preflight: set them in Infisical, project graal, env {{ $ctx.Values.environment }}, folder /app (backend/ENV.md)." >&2
        {{- end }}
        exit 1
      fi
      echo "preflight: the {{ len $keys }} required keys are present."
  env:
    {{- /* `optional`: without it the kubelet holds the pod on the first missing key; the guard names them all. */}}
    {{- range $keys }}
    - name: {{ . }}
      valueFrom:
        secretKeyRef: { name: {{ include "graal.appSecretsName" $ctx }}, key: {{ . }}, optional: true }
    {{- end }}
  resources:
    {{- toYaml .resources | nindent 4 }}
{{- end -}}

{{/*
S3 credentials of the MLflow server: an account DEDICATED to the artifacts bucket, read from the
vault (Infisical /app) under the names of `mlflow.artifacts.accessKeyKey` / `secretKeyKey`,
and set under the names boto3 reads. Required by the server: without them, not a single artifact
gets written. `optional` for the `preflight-secrets` guard of its pod: otherwise the kubelet holds
the pod before the guard runs, and nothing names the missing key.

  {{ include "graal.mlflowS3Env" (dict "ctx" . "optional" true) }}
*/}}
{{- define "graal.mlflowS3Env" -}}
{{- $names := dict "AWS_ACCESS_KEY_ID" .ctx.Values.mlflow.artifacts.accessKeyKey "AWS_SECRET_ACCESS_KEY" .ctx.Values.mlflow.artifacts.secretKeyKey -}}
{{- range $name, $key := $names }}
- name: {{ $name }}
  valueFrom:
    secretKeyRef:
      name: {{ include "graal.appSecretsName" $.ctx }}
      key: {{ $key }}
      {{- if $.optional }}
      optional: true
      {{- end }}
{{- end }}
{{- end -}}

{{/*
Keycloak as seen from inside the cluster, QUALIFIED by the namespace: the `graal-run` pods
(init container `pull-secrets-and-files`) call it too, and a short name does not resolve there.
*/}}
{{- define "graal.keycloakInternalUrl" -}}
{{- .Values.wiring.keycloakInternalUrl | default (printf "http://graal-keycloak-http.%s.svc:80" .Release.Namespace) -}}
{{- end -}}


{{/*
══════════════════════════════════════════════════════════════════════════════
PORTABILITY (audit 2026-09-28 §1.13, R3.3) — install graal on any Kubernetes.

Each helper below yields the PLATFORM value by default, and the installer's
value when one is provided. The render of values-dev.yaml and
values-prod.yaml is not changed by it: `deploy/check-charts.sh` renders both
profiles (the operator one and vanilla) and checks each.
══════════════════════════════════════════════════════════════════════════════
*/}}

{{/*
Name of the application Secret. `existingSecret` = a Secret the installer creates
themselves (kubectl, sealed-secrets, external-secrets, Vault…); empty = the one
the host platform materializes from Infisical (`appSecretsName`). This chart CREATES
that Secret in neither case (rule 4).
*/}}
{{- define "graal.appSecretsName" -}}
{{- if and .Values.existingSecret .Values.infisical.manageAppSecret -}}
{{- fail "graal: existingSecret and infisical.manageAppSecret are mutually exclusive — a provided Secret AND an InfisicalSecret that rewrites it means two owners for one object." -}}
{{- end -}}
{{- .Values.existingSecret | default .Values.appSecretsName -}}
{{- end -}}

{{/*
Database provider: `zalando` (the CR of deploy/postgres, default) or
`external` (a PostgreSQL database provided by the installer: managed, a
StatefulSet of their own, CloudNativePG…). Any other value makes the render fail.
*/}}
{{- define "graal.dbProvider" -}}
{{- $p := .Values.database.provider | default "zalando" -}}
{{- if not (has $p (list "zalando" "external")) -}}
{{- fail (printf "graal: database.provider is %q — expected `zalando` or `external`." $p) -}}
{{- end -}}
{{- $p -}}
{{- end -}}

{{- define "graal.dbHost" -}}
{{- if eq (include "graal.dbProvider" .) "external" -}}
{{- required "graal: database.external.host is required when database.provider is `external` (DNS name or IP of the PostgreSQL server)." .Values.database.external.host -}}
{{- else -}}
{{- .Values.wiring.postgresCluster -}}
{{- end -}}
{{- end -}}

{{- define "graal.dbPort" -}}
{{- if eq (include "graal.dbProvider" .) "external" -}}
{{- .Values.database.external.port | default 5432 -}}
{{- else -}}
{{- .Values.wiring.postgresPort -}}
{{- end -}}
{{- end -}}

{{- define "graal.dbName" -}}
{{- if eq (include "graal.dbProvider" .) "external" -}}
{{- .Values.database.external.database | default .Values.wiring.postgresDatabase -}}
{{- else -}}
{{- .Values.wiring.postgresDatabase -}}
{{- end -}}
{{- end -}}

{{/*
sslMode: `require` is imposed on Zalando (Spilo rejects every `hostnossl`). On
an external database, the installer chooses: `disable` for a PostgreSQL without TLS
in the cluster, `require` / `verify-full` for a managed database.
*/}}
{{- define "graal.dbSslMode" -}}
{{- if eq (include "graal.dbProvider" .) "external" -}}
{{- required "graal: database.external.sslMode cannot be empty (disable, require, verify-full…) — empty, the driver would take a default that nobody chose." .Values.database.external.sslMode -}}
{{- else -}}
{{- required "graal: wiring.postgresSslMode cannot be empty — Spilo writes `hostnossl all all all reject` and would refuse every connection." .Values.wiring.postgresSslMode -}}
{{- end -}}
{{- end -}}

{{/*
Credentials Secret of a PostgreSQL role. Zalando: the one generated by the
operator (ADR 0003, imposed name). External: the one provided by the installer.
  {{ include "graal.dbSecretName" (dict "ctx" . "user" "graal" "secret" "<value>" "what" "<values key>") }}
*/}}
{{- define "graal.dbSecretName" -}}
{{- if eq (include "graal.dbProvider" .ctx) "external" -}}
{{- required (printf "graal: %s is required when database.provider is `external` — the Secret (created by you) that carries the PostgreSQL user and password." .what) .secret -}}
{{- else -}}
{{- printf "%s.%s.credentials.postgresql.acid.zalan.do" .user .ctx.Values.wiring.postgresCluster -}}
{{- end -}}
{{- end -}}

{{- define "graal.dbUsernameKey" -}}
{{- if eq (include "graal.dbProvider" .) "external" -}}{{ .Values.database.external.usernameKey | default "username" }}{{- else -}}username{{- end -}}
{{- end -}}

{{- define "graal.dbPasswordKey" -}}
{{- if eq (include "graal.dbProvider" .) "external" -}}{{ .Values.database.external.passwordKey | default "password" }}{{- else -}}password{{- end -}}
{{- end -}}

{{/*
Exposure type: `virtualserver` (NGINX Inc. CRD, default) or `ingress`
(networking.k8s.io/v1, any controller). Any other value makes the render fail.
*/}}
{{- define "graal.ingressKind" -}}
{{- $k := .Values.ingress.kind | default "virtualserver" -}}
{{- if not (has $k (list "virtualserver" "ingress")) -}}
{{- fail (printf "graal: ingress.kind is %q — expected `virtualserver` or `ingress`." $k) -}}
{{- end -}}
{{- $k -}}
{{- end -}}

{{/*
TLS Secret of a host. `ingress.tls.secretName` = ONE `kubernetes.io/tls` Secret
provided for all hosts (wildcard or multi-SAN certificate); empty = one Secret per
host, `<fullname>-<component>-certificate-secret`, written by cert-manager — or
created under that name by the installer.
  {{ include "graal.tlsSecret" (dict "ctx" . "component" "app") }}
*/}}
{{- define "graal.tlsSecret" -}}
{{- .ctx.Values.ingress.tls.secretName | default (printf "%s-%s-certificate-secret" (include "graal.fullname" .ctx) .component) -}}
{{- end -}}

{{/*
Annotations of a standard Ingress: cert-manager (if requested), the component's
ingress-nginx settings, then the installer's ones (which win). The
`nginx.ingress.kubernetes.io/*` keys are IGNORED by the other controllers:
they break nothing there, but they set nothing either (INSTALL.md says
which ones to reproduce).
  {{ include "graal.ingressAnnotations" (dict "ctx" . "nginx" (dict "proxy-body-size" "0")) }}
`own` (optional): annotations of this object alone, which win over all the others.
`withoutTls` (optional): the object has no `tls` block, hence nothing for cert-manager.
*/}}
{{- define "graal.ingressAnnotations" -}}
{{- $a := dict -}}
{{- if and .ctx.Values.ingress.tls.enabled .ctx.Values.ingress.tls.certManager.enabled (not .withoutTls) -}}
{{- if eq (.ctx.Values.ingress.tls.certManager.issuerKind | default "Issuer") "ClusterIssuer" -}}
{{- $_ := set $a "cert-manager.io/cluster-issuer" .ctx.Values.tlsIssuer -}}
{{- else -}}
{{- $_ := set $a "cert-manager.io/issuer" .ctx.Values.tlsIssuer -}}
{{- end -}}
{{- end -}}
{{- range $k, $v := .nginx -}}
{{- $_ := set $a (printf "nginx.ingress.kubernetes.io/%s" $k) (toString $v) -}}
{{- end -}}
{{- range $k, $v := .ctx.Values.ingress.annotations -}}
{{- $_ := set $a $k (toString $v) -}}
{{- end -}}
{{- range $k, $v := .own -}}
{{- $_ := set $a $k (toString $v) -}}
{{- end -}}
{{- if $a }}
annotations:
  {{- range $k, $v := $a }}
  {{ $k }}: {{ $v | quote }}
  {{- end }}
{{- end -}}
{{- end -}}

{{/*
The EXACT paths of the application host, for the Ingress profile: in the Ingress of the host, or in one of their own
(`ingress.exactPathAnnotations`).
*/}}
{{- define "graal.exactPaths" -}}
# Notification websocket (debt 16), same rule as the VirtualServer.
- path: "/push"
  pathType: Exact
  backend:
    service: { name: {{ include "graal.fullname" . }}-api-svc, port: { number: 80 } }
{{- if .Values.edge.enabled }}
# Edge broker (ADR 0085): MQTT over WebSocket, exact path. The silence timeout is
# that of this Ingress (`api.ingress.longPollTimeout`, ≥ 3600 s expected: MQTT
# keep-alive 60 s), buffering turned off by the same annotations.
# ⚠️ `/internal` (broker hook) has NO refusal here: a standard Ingress cannot
# return a 404 without a backend. It falls on `/`; with the console off, it is graal-api that
# refuses it (404 as soon as a relay header X-Real-IP / X-Forwarded-For is present).
- path: "/mqtt"
  pathType: Exact
  backend:
    service: { name: {{ include "graal.fullname" . }}-edge-svc, port: { number: {{ .Values.edge.webMqttPort }} } }
{{- end }}
{{- end -}}

{{/*
`tls` block of a VirtualServer. Without TLS: no block (HTTP only). Without
cert-manager: the Secret must exist (provided), the controller reads it as is.
`secret` (optional): a Secret PROVIDED for this host alone (`api.ingress.tls.secretName`) — never a
cert-manager block then, whatever `ingress.tls.certManager.enabled` says.
  {{- include "graal.vsTls" (dict "ctx" . "component" "app") | nindent 2 }}
*/}}
{{- define "graal.vsTls" -}}
{{- if .ctx.Values.ingress.tls.enabled }}
tls:
  secret: {{ .secret | default (include "graal.tlsSecret" (dict "ctx" .ctx "component" .component)) }}
  redirect:
    enable: true
    code: 301
  {{- if and .ctx.Values.ingress.tls.certManager.enabled (not .secret) }}
  cert-manager:
    issuer: {{ .ctx.Values.tlsIssuer }}
  {{- end }}
{{- end }}
{{- end -}}

{{/*
Scheme of the public URLs: `https` as soon as TLS is served, `http` otherwise. Keycloak
freezes the scheme of `KC_HOSTNAME` into the `iss` of the tokens: graal-api, the console
and Keycloak must therefore all derive it from HERE, never write it each on their own.
*/}}
{{- define "graal.scheme" -}}
{{- if .Values.ingress.tls.enabled -}}https{{- else -}}http{{- end -}}
{{- end -}}


{{/*
Public host of the site (the APEX `hostPrefix` + `domain`, unless overridden), with the guard
that refuses the bare PRODUCTION apex outside prod. Shared by the VirtualServer and
the Ingress of the site: a guard living in only one of them would be skipped along with the other.
*/}}
{{- define "graal.siteHost" -}}
{{- $host := .Values.site.ingress.host | default (printf "%s%s" .Values.hostPrefix .Values.domain) }}
{{- if and (ne .Values.environment "prod") (eq $host .Values.domain) }}
{{-   fail (printf "graal: the site of environment %q would request a certificate for the BARE APEX %q, that is, the PRODUCTION one. Two consequences, neither visible at sync: (1) Let's Encrypt caps per name — a renewal from this environment consumes the prod quota, which prod will be refused the day it needs it; (2) both clusters would write the SAME _acme-challenge.%s in the same OVH zone, and the first one that cleans up its TXT makes the other's validation fail. Remove site.ingress.host from values-%s.yaml (the default, hostPrefix + domain, already gives the right host), or set a prefixed host there." .Values.environment $host .Values.domain .Values.environment) }}
{{- end }}
{{- $host -}}
{{- end -}}

{{/*
══════════════════════════════════════════════════════════════════════════════
ICEBERG REST CATALOG (ADR 0084, product: ADR 0087) — Apache Polaris.
══════════════════════════════════════════════════════════════════════════════
The internal OIDC issuer of graal-api: the SAME string for graal-api (the `iss` it signs,
GRAAL_ICEBERG_OIDC_ISSUER) and for Polaris (QUARKUS_OIDC_AUTH_SERVER_URL, which reads
`<uri>/.well-known/openid-configuration`). graal-api Service, QUALIFIED name, port 80.
*/}}
{{- define "graal.icebergOidcIssuer" -}}
{{- printf "http://%s-api-svc.%s.svc/iceberg/oidc" (include "graal.fullname" .) .Release.Namespace -}}
{{- end -}}

{{/* Polaris, as seen by graal-api, Trino AND the runs: name qualified by the namespace, `http` port only. */}}
{{- define "graal.polarisUrl" -}}
{{- printf "http://%s-polaris.%s.svc:%v" (include "graal.fullname" .) .Release.Namespace .Values.polaris.port -}}
{{- end -}}

{{/*
The COMMON environment of Polaris, identical for the bootstrap (admin tool) and the server:
persistence. DEDICATED `polaris` database (deploy/postgres, `catalogueRest.enabled`), credentials from
the Zalando operator (ADR 0003). Host and TLS mode: those of all the chart's databases (Spilo refuses
every `hostnossl`).
`currentSchema=public`: upstream sets `currentSchema=POLARIS_SCHEMA` by default, a schema that
nobody creates (a DBA action). `public` belongs to the database owner since PostgreSQL 15
(`pg_database_owner`): the `polaris` role creates its tables there itself. Measured on 2026-10-23 on
PostgreSQL 17, NON-superuser owner role: eight tables in `public`, no other schema,
the URL takes precedence over upstream's additional property.
  {{ include "graal.polarisEnv" (dict "ctx" . "secret" <Secret of the role>) }}
*/}}
{{- define "graal.polarisEnv" -}}
{{- $ctx := .ctx -}}
{{- $p := $ctx.Values.polaris -}}
- name: POLARIS_PERSISTENCE_TYPE
  value: relational-jdbc
- name: QUARKUS_DATASOURCE_JDBC_URL
  value: {{ printf "jdbc:postgresql://%s:%v/%s?sslmode=%s&currentSchema=public" (include "graal.dbHost" $ctx) (include "graal.dbPort" $ctx) $p.database.name (include "graal.dbSslMode" $ctx) | quote }}
- name: QUARKUS_DATASOURCE_USERNAME
  valueFrom:
    secretKeyRef: { name: {{ .secret }}, key: {{ include "graal.dbUsernameKey" $ctx }} }
- name: QUARKUS_DATASOURCE_PASSWORD
  valueFrom:
    secretKeyRef: { name: {{ .secret }}, key: {{ include "graal.dbPasswordKey" $ctx }} }
# JVM heap bounded on the container LIMIT (deploy/CLAUDE.md, rule 2): the image's run-java.sh
# translates this ratio into -XX:MaxRAMPercentage (80 by default, too close to the limit for a whole JVM).
- name: JAVA_MAX_MEM_RATIO
  value: {{ $p.javaMaxMemRatio | quote }}
{{- end -}}

{{/*
The Trino catalog on Polaris (ADR 0087; measured on Trino 483 against Polaris 1.8.0:
CREATE, INSERT, SELECT, CTAS, $snapshots, DROP — dev/k3d/catalog-alternatives/trino/catalog/),
for `catalog.properties` in `rest` mode and for the `iceberg_rest` shadow catalog (step 3).
No S3 key: the credentials are VENDED by Polaris, table by table
(`vended-credentials-enabled`, AssumeRole on the RGW's STS).
The token of the `trino-catalog` client comes from graal-api (single issuer, ADR 0084 §2), not from the
`/api/catalog/v1/oauth/tokens` endpoint of Polaris: Polaris is in EXTERNAL authentication only.
*/}}
{{- define "graal.trinoRestCatalog" -}}
{{- $t := .Values.trino -}}
{{- $s3Endpoint := $t.catalog.s3Endpoint | default .Values.api.s3.endpointInternal -}}
connector.name=iceberg
iceberg.catalog.type=rest
iceberg.rest-catalog.uri={{ include "graal.polarisUrl" . }}/api/catalog
iceberg.rest-catalog.warehouse={{ .Values.polaris.catalog }}
iceberg.rest-catalog.security=OAUTH2
iceberg.rest-catalog.oauth2.credential=${ENV:TRINO_CATALOG_CREDENTIAL}
iceberg.rest-catalog.oauth2.server-uri={{ include "graal.icebergOidcIssuer" . }}/token
iceberg.rest-catalog.oauth2.scope=polaris
# client_credentials only (lot 1 review, point 4): graal-api refuses the RFC 8693 exchange to technical
# clients; Iceberg then asks for a token again with the secret (measured in OAuth2Util, iceberg 1.11).
iceberg.rest-catalog.oauth2.token-exchange-enabled=false
iceberg.rest-catalog.vended-credentials-enabled=true
iceberg.rest-catalog.nested-namespace-enabled=true
# No REST views (security review of the Polaris lot, point 1): SQL isolation is graal-api's EXPLAIN
# check (ADR 0087 §5); a view redefined between the EXPLAIN and the execution would let another tenant be read.
iceberg.rest-catalog.view-endpoints-enabled=false
fs.s3.enabled=true
s3.endpoint={{ required "graal: trino.catalog.s3Endpoint (or api.s3.endpointInternal) is required — the RGW that holds the Iceberg tables." $s3Endpoint }}
s3.region={{ $t.catalog.s3Region }}
s3.path-style-access={{ $t.catalog.s3PathStyleAccess }}
{{- end -}}
