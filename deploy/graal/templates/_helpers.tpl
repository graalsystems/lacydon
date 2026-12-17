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
Bloc de labels d'un composant.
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
Labels de SÉLECTION — sous-ensemble stable. Ne jamais y ajouter un label mutable
(`chart`, `env`) : le selector d'un Deployment est immuable, et le jour où la
version du chart change, le sync échoue sur « field is immutable ».
*/}}
{{- define "graal.selectorLabels" -}}
app: {{ include "graal.name" .ctx }}-{{ .component }}
release: {{ .ctx.Release.Name }}
{{- end -}}

{{/*
Hôte public d'un service : la surcharge explicite gagne, sinon
<préfixe>.<hostPrefix><domain>.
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
Domaine des espaces de travail (ADR 0028) : `ws.<hostPrefix><domain>` sauf surcharge. Chaque espace
est servi sur `<id>.<ce domaine>`.
*/}}
{{- define "graal.workspacesDomain" -}}
{{- include "graal.host" (dict "ctx" . "prefix" .Values.workspaces.prefix "override" .Values.workspaces.domain) -}}
{{- end -}}

{{/*
securityContext de POD pour PodSecurity `restricted`. L'uid varie selon l'image :
10001 pour l'API (eclipse-temurin, `USER 10001` dans le Dockerfile) et pour le
low-code, 101 pour nginx-unprivileged.
  securityContext:
    {{- include "graal.podSecurityContext" (dict "ctx" . "uid" 10001) | nindent 8 }}

`podSecurity.assignIds: false` (OpenShift, registre F9.5, 2026-10-10) OMET
runAsUser / runAsGroup / fsGroup : la SCC `restricted-v2` attribue elle-même un
UID (et le fsGroup) pris dans la plage du namespace, et REFUSE un pod qui en
demande un hors plage — 10001 l'est toujours. Le processus tourne alors sous un
UID arbitraire et le GID 0 : les images sont faites pour (fichiers en 10001:0,
chemins inscriptibles `chmod g=u`, voir runtime-images/README.md). Restent dans
tous les cas : runAsNonRoot, seccomp RuntimeDefault (et, par conteneur, drop
ALL + pas d'escalade).

`gid` (facultatif) : le groupe de l'image quand il diffère de l'UID — Polaris tourne en
10000:10001 (mesuré dans les deux images amont, ADR 0087). Absent : le groupe vaut l'UID.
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
securityContext de CONTENEUR pour PodSecurity `restricted`.

┌─ `readOnlyRootFilesystem`, ET POURQUOI IL EST PASSÉ À `true` ────────────────┐
│ PSA `restricted` ne l'exige pas ; il était donc resté à `false`, ce qui rend │
│ inerte tout ce que les trois images font pour s'en passer. Le Dockerfile de  │
│ `graal-api` affirmait même « le chart monte un emptyDir sur /tmp             │
│ (readOnlyRootFilesystem: true) » : c'était FAUX des deux côtés — ni l'un ni  │
│ l'autre n'était fait.                                                        │
│                                                                              │
│ Les trois images ont été lancées en `docker run --read-only --tmpfs /tmp`    │
│ le 2026-09-25, avec l'environnement RENDU PAR CE CHART :                     │
│   graal-api      démarre, /actuator/health 200, r2dbc UP, Liquibase joué     │
│   graal-lowcode  healthy, /health/readiness 200                              │
│   graal-console  200, et son entrypoint calcule `worker_processes 1` depuis  │
│                  le quota CPU du cgroup (essai à `--cpus 0.2`)               │
│                                                                              │
│ Le corollaire est obligatoire : un conteneur en rootfs figé a besoin d'un    │
│ /tmp inscriptible. Les trois en montent un (emptyDir), et cet emptyDir n'est │
│ PAS `noexec` — mesuré aussi : Netty extrait `libnetty_transport_native_epoll` │
│ dans /tmp et l'exécute ; sous `noexec` il bascule en NIO sans rien dire.     │
└──────────────────────────────────────────────────────────────────────────────┘
*/}}
{{- define "graal.containerSecurityContext" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop: ["ALL"]
{{- end -}}

{{/*
Image d'un composant. Le tag VIDE fait échouer le rendu, à dessein (ADR 0004) :
un `image: repo:` serait refusé à l'apply, et un repli sur `latest` rendrait
indéterminable ce qui tourne.
  image: {{ include "graal.image" (dict "ctx" . "img" .Values.api.image "name" "api") }}
*/}}
{{- define "graal.image" -}}
{{- $tag := required (printf "graal: %s.image.tag est requis — c'est le SHA du commit construit par la CI. Le coller dans values-<env>.yaml." .name) .img.tag -}}
{{- /*
LE DIGEST EST OBLIGATOIRE, ET C'EST LUI QUI EST TIRÉ (revue 2026-09-28 §2.4.3).
`repo:tag@digest` : le runtime ignore le tag dès qu'un digest est présent ; le
tag ne reste que pour le lecteur humain. Un tag Harbor se RÉÉCRIT — mesuré le
2026-10-02 : `graal-console:eadd7aeb` et `graal-site:eadd7aeb` ne pointaient
plus sur les digests notés dans values-dev.yaml le jour de l'épinglage. Le
digest est le result `IMAGE_DIGEST` du PipelineRun (task push-registry), ou
`crane digest <repo>:<tag>` ; l'image doit avoir passé la task supply-chain du
même run (scan bloquant, signature).
*/ -}}
{{- /*
Exception : une image LOCALE (dépôt sans registre, ex. `graal-api` de dev/api-image.sh,
chargée dans docker ou k3d) n'a pas de digest de registre. Elle se rend en `repo:tag`.
Toute image d'un registre (chemin avec un `/`, donc Harbor) reste soumise au digest ;
check-rendered.py refuse aussi toute image `graal/` ou `graal-runtime/` sans digest.
*/ -}}
{{- $repo := include "graal.registry" (dict "ctx" .ctx "ref" .img.repository) -}}
{{- if and (not .img.digest) (not (contains "/" .img.repository)) -}}
{{- printf "%s:%s" $repo $tag -}}
{{- else -}}
{{- $digest := required (printf "graal: %s.image.digest est requis — le digest sha256 poussé par Tekton (result IMAGE_DIGEST du run, ou `crane digest %s:%s`). Un tag se réécrit, un digest non." .name .img.repository $tag) .img.digest -}}
{{- if not (regexMatch "^sha256:[0-9a-f]{64}$" $digest) -}}
{{- fail (printf "graal: %s.image.digest vaut %q — attendu sha256:<64 hexadécimaux>." .name $digest) -}}
{{- end -}}
{{- printf "%s:%s@%s" $repo $tag $digest -}}
{{- end -}}
{{- end -}}

{{/*
Registre d'images (DP-1, 2026-11-12 ; avant : installation hors ligne F9.4).
Les références de values.yaml sont RELATIVES au registre (`graal/graal-api`,
`graal-runtime/python:…`) : ce helper les préfixe de `global.imageRegistry`,
OBLIGATOIRE — aucun défaut, parce qu'un défaut serait le registre d'un exploitant
et que graal n'a pas encore de registre public. Vide : le rendu échoue en nommant
la référence. Restent TELLES QUELLES : une référence déjà complète (premier
segment avec `.` ou `:`, ou `localhost` — la règle de Docker) et une image LOCALE
sans `/` (ex. `graal-api` de dev/api-image.sh, chargée dans docker ou k3d).
S'applique aux images des composants (`graal.image`) ET aux images de runtime que
graal-api passe aux jobs (`api.runtimeImages`, GRAAL_RUNTIME_IMAGE_*), au KDC et
au préfixe privé. Le bundle hors ligne et son installation : deploy/airgap/README.md.
  {{ include "graal.registry" (dict "ctx" . "ref" "graal/graal-api") }}
*/}}
{{- define "graal.registry" -}}
{{- $ref := .ref -}}
{{- $premier := first (splitList "/" $ref) -}}
{{- if or (not (contains "/" $ref)) (contains "." $premier) (contains ":" $premier) (eq $premier "localhost") -}}
{{- $ref -}}
{{- else -}}
{{- $reg := trimSuffix "/" ((.ctx.Values.global | default dict).imageRegistry | default "") -}}
{{- if not $reg -}}
{{- fail (printf "graal: global.imageRegistry est requis — le registre d'où se tirent les images de graal (hôte[:port][/chemin], ex. registry.example.com) ; la référence %q lui est relative. Aucun défaut : voir values.yaml." $ref) -}}
{{- end -}}
{{- printf "%s/%s" $reg $ref -}}
{{- end -}}
{{- end -}}

{{- /*
Le registre de la plateforme, sans `/` final, ou rien. Pour les réglages de
graal-api qui en dérivent (api-configmap.yaml) : registres admis d'un
`docker_image`, projet public des runtimes.
*/ -}}
{{- define "graal.imageRegistry" -}}
{{- trimSuffix "/" ((.Values.global | default dict).imageRegistry | default "") -}}
{{- end -}}

{{/*
Marqueur d'auto-reload Infisical, sur la métadonnée de la CHARGE (jamais sur le
template de pod : l'opérateur n'écrit ses marqueurs de version que là).
*/}}
{{- define "graal.secretAutoReload" -}}
secrets.infisical.com/auto-reload: {{ .Values.secretAutoReload | default true | quote }}
{{- end -}}

{{/*
URL r2dbc COMPLÈTE de la base applicative.

L'application lit `spring.r2dbc.url` en UN SEUL morceau : elle n'assemble ni
hôte, ni port, ni base. Un ConfigMap qui pose POSTGRES_HOST / POSTGRES_PORT /
POSTGRES_DATABASE ne configure donc rien du tout, et le défaut du code
(`r2dbc:postgresql://localhost:5432/graal`) s'applique en silence.

`sslMode` est OBLIGATOIRE et vaut `require` : Spilo écrit
`hostnossl all all all reject` dans pg_hba.conf sur tout cluster Zalando — donc
dev et prod aussi. `api.r2dbcUrl` permet de tout court-circuiter (base externe),
et c'est alors à l'auteur de la valeur de porter le sslMode.

AUCUN identifiant dans cette URL : utilisateur et mot de passe sont deux
propriétés séparées, posées en `env:` depuis le Secret de l'opérateur (ADR 0003).
*/}}
{{- define "graal.r2dbcUrl" -}}
{{- if .Values.api.r2dbcUrl -}}
{{- .Values.api.r2dbcUrl -}}
{{- else -}}
{{- printf "r2dbc:postgresql://%s:%v/%s?sslMode=%s" (include "graal.dbHost" .) (include "graal.dbPort" .) (include "graal.dbName" .) (include "graal.dbSslMode" .) -}}
{{- end -}}
{{- end -}}

{{/*
Identifiants PostgreSQL applicatifs, depuis le secret GÉNÉRÉ par l'opérateur
Zalando — jamais depuis Infisical, jamais depuis git (ADR 0003).

Le nom du secret est imposé par l'opérateur :
  <user>.<cluster>.credentials.postgresql.acid.zalan.do

⚠️ LES NOMS DE VARIABLES ONT CHANGÉ, PAS LA SOURCE. L'application lit
`spring.r2dbc.username` = ${GRAAL_DB_USERNAME:graal} et `spring.r2dbc.password`
= ${GRAAL_DB_PASSWORD:}. Les anciens POSTGRES_USERNAME / POSTGRES_PASSWORD
n'avaient aucun lecteur : le pod se connectait donc en `graal` avec un mot de
passe VIDE. L'ADR 0003 n'est pas touchée — la source reste le Secret de
l'opérateur et `env:` continue de l'emporter sur `envFrom:`.

⚠️ ORDRE SIGNIFICATIF : une variable interpolée en `$(GRAAL_DB_PASSWORD)` devrait
être déclarée APRÈS celle-ci — Kubernetes n'étend que les variables DÉJÀ définies
plus haut dans la même liste.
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
Secrets applicatifs : du nom INFISICAL vers le nom que l'application LIT.

┌─ POURQUOI PAS `envFrom: secretRef` ────────────────────────────────────────┐
│ `envFrom` injecte les clés SOUS LE NOM QUE PORTE LE SECRET. Il ne sait pas │
│ renommer. Or le coffre suit `backend/ENV.md` (KEYCLOAK_ADMIN_USERNAME,     │
│ S3_ADMIN_ACCESS_KEY_ID, …) et l'application lit des noms préfixés          │
│ `GRAAL_` (GRAAL_KEYCLOAK_ADMIN_USERNAME, GRAAL_S3_ADMIN_ACCESS_ID, …).     │
│ Sur les 7 clés que surveillait le garde preflight, UNE seule était lue.    │
│                                                                             │
│ Deux issues : renommer ~31 clés dans Infisical — geste manuel de Vincent,  │
│ et `ENV.md` devient faux ; ou mapper ici, explicitement. C'est la seconde  │
│ qui est retenue : elle est locale, relisible, et elle supprime au passage  │
│ l'injection en masse de ~31 secrets dans un processus qui en lit onze.     │
│                                                                             │
│ Contrepartie assumée : ajouter un secret demande une ligne dans            │
│ `api.secretEnv`. C'est le but — le contrat devient VISIBLE.                │
└─────────────────────────────────────────────────────────────────────────────┘

`optional: true` marque ce dont l'absence doit DÉGRADER (fonction non
configurée) plutôt que bloquer le pod en `CreateContainerConfigError`. Les clés
sans lesquelles rien ne marche sont non-optionnelles ET dans
`api.requiredSecretKeys`, où le garde preflight les nomme à l'arrêt.
*/}}
{{- define "graal.appSecretEnv" -}}
{{- range .Values.api.secretEnv }}
- name: {{ .name }}
  valueFrom:
    secretKeyRef:
      name: {{ include "graal.appSecretsName" $ }}
      key: {{ .key }}
      {{- if .optional }}
      optional: true
      {{- end }}
{{- end }}
{{- end -}}

{{/*
Garde « <no value> » (ADR 0005).

L'opérateur Infisical N'ÉCHOUE PAS sur une clé absente du coffre : il matérialise
la chaîne littérale « <no value> » et se déclare `Ready`. Un mot de passe
littéralement faux, un 401 sans cause visible, et un InfisicalSecret vert.

Ce conteneur d'initialisation refuse de laisser démarrer le pod dans cet état. Il
réutilise l'IMAGE DE L'API : aucun pull supplémentaire, aucun projet Harbor de
plus, et `eclipse-temurin:25-jre` a un /bin/sh (socle Java 25 LTS, D5).

Il ne journalise JAMAIS la valeur — seulement le nom de la clé fautive.

⚠️ CE GARDE-LÀ LIT LES NOMS DU COFFRE, PAS CEUX DE L'APPLICATION. Il consomme le
Secret en `envFrom`, donc les clés lui arrivent sous le nom qu'Infisical leur
donne (`backend/ENV.md`). `api.requiredSecretKeys` contient donc des noms
INFISICAL — c'est le seul endroit du chart où c'est le cas, et c'est voulu : le
garde vérifie le COFFRE, pas ce que l'application en fait. Le conteneur `api`,
lui, reçoit ces mêmes valeurs renommées par `graal.appSecretEnv`.
*/}}
{{- define "graal.secretPreflight" -}}
{{- /*
  Les clés SMTP ne sont requises QUE si le relais est configuré, et le
  critère est `api.smtp.auth` : un relais authentifié sans identifiant ne
  démarre pas en erreur — il échoue à l'ENVOI, plus tard, dans le journal
  d'un autre pod. Les mettre en dur dans `requiredSecretKeys` casserait la
  boucle locale et tout déploiement sans courrier ; les laisser dehors
  laisse passer la panne. La condition, elle, dit exactement la règle.
*/ -}}
{{- $requises := .Values.api.requiredSecretKeys }}
{{- if eq (toString .Values.api.smtp.auth) "true" }}
{{- $requises = concat $requises (list "SMTP_USERNAME" "SMTP_PASSWORD") }}
{{- end }}
{{- include "graal.secretPreflightFor" (dict "ctx" . "keys" $requises "resources" .Values.api.preflight.resources) }}
{{- end -}}

{{/*
Le même garde, pour une autre liste de clés (Trino : `trino.requiredSecretKeys`).

`img` / `imgName` (facultatifs) : l'image du garde. Par défaut celle de l'API. Un pod qui n'est
PAS graal-api passe la sienne : sinon chaque nouvelle image de graal-api change son gabarit et
le REDÉMARRE. Mesuré sur dev le 2026-10-16 : chaque déploiement de graal-api redémarrait Trino,
et la première requête SQL suivante prenait 20 s (Trino froid : 12,8 s dont 9,2 s d'attente),
contre 3 s à chaud — l'acte 5 de la démo sortait rouge.
*/}}
{{- define "graal.secretPreflightFor" -}}
{{- $ctx := .ctx -}}
{{- $img := .img | default $ctx.Values.api.image -}}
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
      # ┌─ POURQUOI LA SENTINELLE EST CONSTRUITE ET NON ÉCRITE ────────────────┐
      # │ Helm REMPLACE par la chaîne vide toute occurrence littérale de la    │
      # │ chaîne « <no value> » dans le YAML rendu (engine.go). Écrite en      │
      # │ clair ici, la comparaison arrivait donc dans le pod sous la forme    │
      # │ `[ "$v" = "" ]` — un doublon de `[ -z "$v" ]`, et le cas que cette   │
      # │ garde existe précisément pour attraper passait tout droit.           │
      # │                                                                       │
      # │ Mesuré sur k3d le 2026-09-25 : GRAAL_SECRETS_SALT_KEY posé à la      │
      # │ valeur littérale « <no value> », pod démarré, garde SILENCIEUSE.     │
      # │ Une garde qui ne garde rien est pire que pas de garde : elle rassure.│
      # │                                                                       │
      # │ `printf` compose les dix caractères à l'EXÉCUTION ; le YAML rendu ne │
      # │ les porte jamais contigus, Helm n'a donc rien à remplacer.           │
      # └───────────────────────────────────────────────────────────────────────┘
      sentinel="$(printf '<no%svalue>' ' ')"
      missing=""
      for k in {{ .keys | join " " }}; do
        v=$(printenv "$k" || true)
        if [ -z "$v" ] || [ "$v" = "$sentinel" ]; then
          missing="$missing $k"
        fi
      done
      if [ -n "$missing" ]; then
        echo "preflight: clés absentes ou égales à la sentinelle Infisical dans {{ include "graal.appSecretsName" $ctx }} :$missing" >&2
        {{- if $ctx.Values.existingSecret }}
        echo "preflight: les ajouter au Secret fourni {{ $ctx.Values.existingSecret }} (liste et sens de chaque clé : INSTALL.md, backend/ENV.md)." >&2
        {{- else }}
        echo "preflight: les poser dans Infisical, projet graal, env {{ $ctx.Values.environment }}, dossier /app (backend/ENV.md)." >&2
        {{- end }}
        exit 1
      fi
      echo "preflight: les {{ len .keys }} clés requises sont présentes."
  envFrom:
    - secretRef:
        name: {{ include "graal.appSecretsName" $ctx }}
  resources:
    {{- toYaml .resources | nindent 4 }}
{{- end -}}

{{/*
Identifiants S3 du serveur MLflow : un compte DÉDIÉ au bucket des artefacts, lu dans le
coffre (Infisical /app) sous les noms de `mlflow.artifacts.accessKeyKey` / `secretKeyKey`,
et posé sous les noms que lit boto3. Sans `optional` : sans eux, pas un artefact ne
s'écrit ; le garde `preflight-secrets` du pod MLflow les nomme à l'arrêt.
*/}}
{{- define "graal.mlflowS3Env" -}}
- name: AWS_ACCESS_KEY_ID
  valueFrom:
    secretKeyRef:
      name: {{ include "graal.appSecretsName" . }}
      key: {{ .Values.mlflow.artifacts.accessKeyKey }}
- name: AWS_SECRET_ACCESS_KEY
  valueFrom:
    secretKeyRef:
      name: {{ include "graal.appSecretsName" . }}
      key: {{ .Values.mlflow.artifacts.secretKeyKey }}
{{- end -}}

{{/*
Keycloak vu de l'intérieur du cluster, QUALIFIÉ par le namespace : les pods de `graal-run`
(init-container `pull-secrets-and-files`) l'appellent aussi, et un nom court n'y résout pas.
*/}}
{{- define "graal.keycloakInternalUrl" -}}
{{- .Values.wiring.keycloakInternalUrl | default (printf "http://graal-keycloak-http.%s.svc:80" .Release.Namespace) -}}
{{- end -}}


{{/*
══════════════════════════════════════════════════════════════════════════════
PORTABILITÉ (audit 2026-09-28 §1.13, R3.3) — installer graal sur tout Kubernetes.

Chaque helper ci-dessous rend la valeur de la PLATEFORME par défaut, et celle
de l'installateur quand il en fournit une. Le rendu de values-dev.yaml et de
values-prod.yaml n'en est pas changé : `deploy/check-charts.sh` rend les deux
profils (celui de l'exploitant et vanilla) et contrôle chacun.
══════════════════════════════════════════════════════════════════════════════
*/}}

{{/*
Nom du Secret applicatif. `existingSecret` = un Secret que l'installateur crée
lui-même (kubectl, sealed-secrets, external-secrets, Vault…) ; vide = celui que
la plateforme hôte matérialise depuis Infisical (`appSecretsName`). Ce chart ne CRÉE
ce Secret dans aucun des deux cas (règle 4).
*/}}
{{- define "graal.appSecretsName" -}}
{{- if and .Values.existingSecret .Values.infisical.manageAppSecret -}}
{{- fail "graal: existingSecret et infisical.manageAppSecret sont exclusifs — un Secret fourni ET un InfisicalSecret qui le réécrit, c'est deux propriétaires pour un même objet." -}}
{{- end -}}
{{- .Values.existingSecret | default .Values.appSecretsName -}}
{{- end -}}

{{/*
Fournisseur de la base : `zalando` (le CR de deploy/postgres, défaut) ou
`external` (une base PostgreSQL fournie par l'installateur : managée, un
StatefulSet à lui, CloudNativePG…). Toute autre valeur fait échouer le rendu.
*/}}
{{- define "graal.dbProvider" -}}
{{- $p := .Values.database.provider | default "zalando" -}}
{{- if not (has $p (list "zalando" "external")) -}}
{{- fail (printf "graal: database.provider vaut %q — attendu `zalando` ou `external`." $p) -}}
{{- end -}}
{{- $p -}}
{{- end -}}

{{- define "graal.dbHost" -}}
{{- if eq (include "graal.dbProvider" .) "external" -}}
{{- required "graal: database.external.host est requis quand database.provider vaut `external` (nom DNS ou IP du serveur PostgreSQL)." .Values.database.external.host -}}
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
sslMode : `require` est imposé sur Zalando (Spilo rejette tout `hostnossl`). Sur
une base externe, l'installateur choisit : `disable` pour un PostgreSQL sans TLS
dans le cluster, `require` / `verify-full` pour une base managée.
*/}}
{{- define "graal.dbSslMode" -}}
{{- if eq (include "graal.dbProvider" .) "external" -}}
{{- required "graal: database.external.sslMode ne peut pas être vide (disable, require, verify-full…) — vide, le pilote prendrait un défaut que personne n'a choisi." .Values.database.external.sslMode -}}
{{- else -}}
{{- required "graal: wiring.postgresSslMode ne peut pas être vide — Spilo écrit `hostnossl all all all reject` et refuserait toute connexion." .Values.wiring.postgresSslMode -}}
{{- end -}}
{{- end -}}

{{/*
Secret d'identifiants d'un rôle PostgreSQL. Zalando : celui que génère
l'opérateur (ADR 0003, nom imposé). Externe : celui que fournit l'installateur.
  {{ include "graal.dbSecretName" (dict "ctx" . "user" "graal" "secret" "<valeur>" "what" "<clé de values>") }}
*/}}
{{- define "graal.dbSecretName" -}}
{{- if eq (include "graal.dbProvider" .ctx) "external" -}}
{{- required (printf "graal: %s est requis quand database.provider vaut `external` — le Secret (créé par vous) qui porte l'utilisateur et le mot de passe PostgreSQL." .what) .secret -}}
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
Type d'exposition : `virtualserver` (CRD NGINX Inc., défaut) ou `ingress`
(networking.k8s.io/v1, tout contrôleur). Toute autre valeur fait échouer le rendu.
*/}}
{{- define "graal.ingressKind" -}}
{{- $k := .Values.ingress.kind | default "virtualserver" -}}
{{- if not (has $k (list "virtualserver" "ingress")) -}}
{{- fail (printf "graal: ingress.kind vaut %q — attendu `virtualserver` ou `ingress`." $k) -}}
{{- end -}}
{{- $k -}}
{{- end -}}

{{/*
Secret TLS d'un hôte. `ingress.tls.secretName` = UN Secret `kubernetes.io/tls`
fourni pour tous les hôtes (certificat joker ou multi-SAN) ; vide = un Secret par
hôte, `<fullname>-<composant>-certificate-secret`, écrit par cert-manager — ou
créé sous ce nom par l'installateur.
  {{ include "graal.tlsSecret" (dict "ctx" . "component" "app") }}
*/}}
{{- define "graal.tlsSecret" -}}
{{- .ctx.Values.ingress.tls.secretName | default (printf "%s-%s-certificate-secret" (include "graal.fullname" .ctx) .component) -}}
{{- end -}}

{{/*
Annotations d'un Ingress standard : cert-manager (si demandé), les réglages
ingress-nginx du composant, puis celles de l'installateur (qui gagnent). Les
clés `nginx.ingress.kubernetes.io/*` sont IGNORÉES par les autres contrôleurs :
elles n'y cassent rien, mais n'y règlent rien non plus (INSTALL.md dit
lesquelles reproduire).
  {{ include "graal.ingressAnnotations" (dict "ctx" . "nginx" (dict "proxy-body-size" "0")) }}
*/}}
{{- define "graal.ingressAnnotations" -}}
{{- $a := dict -}}
{{- if and .ctx.Values.ingress.tls.enabled .ctx.Values.ingress.tls.certManager.enabled -}}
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
{{- if $a }}
annotations:
  {{- range $k, $v := $a }}
  {{ $k }}: {{ $v | quote }}
  {{- end }}
{{- end -}}
{{- end -}}

{{/*
Bloc `tls` d'un VirtualServer. Sans TLS : aucun bloc (HTTP seul). Sans
cert-manager : le Secret doit exister (fourni), le contrôleur le lit tel quel.
`secret` (facultatif) : un Secret FOURNI pour ce seul hôte (`api.ingress.tls.secretName`) — jamais de
bloc cert-manager alors, quel que soit `ingress.tls.certManager.enabled`.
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
Schéma des URLs publiques : `https` dès que TLS est servi, `http` sinon. Keycloak
fige le schéma de `KC_HOSTNAME` dans l'`iss` des jetons : graal-api, la console
et Keycloak doivent donc tous le dériver d'ICI, jamais l'écrire chacun.
*/}}
{{- define "graal.scheme" -}}
{{- if .Values.ingress.tls.enabled -}}https{{- else -}}http{{- end -}}
{{- end -}}


{{/*
Hôte public du site (l'APEX `hostPrefix` + `domain`, sauf surcharge), avec la garde
qui refuse l'apex nu de la PRODUCTION hors prod. Partagé par le VirtualServer et
l'Ingress du site : une garde qui ne vivrait que dans l'un sauterait avec l'autre.
*/}}
{{- define "graal.siteHost" -}}
{{- $host := .Values.site.ingress.host | default (printf "%s%s" .Values.hostPrefix .Values.domain) }}
{{- if and (ne .Values.environment "prod") (eq $host .Values.domain) }}
{{-   fail (printf "graal: le site de l'environnement %q demanderait un certificat pour l'APEX NU %q, c'est-a-dire celui de la PRODUCTION. Deux consequences, aucune visible au sync : (1) Let's Encrypt plafonne par nom — un renouvellement depuis cet environnement consomme le quota de la prod, qui se le verra refuser le jour ou elle en a besoin ; (2) les deux clusters ecriraient le MEME _acme-challenge.%s dans la meme zone OVH, et le premier qui nettoie son TXT fait echouer la validation de l'autre. Retirer site.ingress.host de values-%s.yaml (le defaut, hostPrefix + domain, donne deja le bon hote), ou y mettre un hote prefixe." .Values.environment $host .Values.domain .Values.environment) }}
{{- end }}
{{- $host -}}
{{- end -}}

{{/*
══════════════════════════════════════════════════════════════════════════════
CATALOGUE ICEBERG REST (ADR 0084, produit : ADR 0087) — Apache Polaris.
══════════════════════════════════════════════════════════════════════════════
L'émetteur OIDC interne de graal-api : la MÊME chaîne pour graal-api (l'`iss` qu'il signe,
GRAAL_ICEBERG_OIDC_ISSUER) et pour Polaris (QUARKUS_OIDC_AUTH_SERVER_URL, qui lit
`<uri>/.well-known/openid-configuration`). Service de graal-api, nom QUALIFIÉ, port 80.
*/}}
{{- define "graal.icebergOidcIssuer" -}}
{{- printf "http://%s-api-svc.%s.svc/iceberg/oidc" (include "graal.fullname" .) .Release.Namespace -}}
{{- end -}}

{{/* Polaris, vu de graal-api, de Trino ET des runs : nom qualifié par le namespace, port `http` seul. */}}
{{- define "graal.polarisUrl" -}}
{{- printf "http://%s-polaris.%s.svc:%v" (include "graal.fullname" .) .Release.Namespace .Values.polaris.port -}}
{{- end -}}

{{/*
L'environnement COMMUN de Polaris, identique pour l'amorce (outil d'administration) et le serveur :
la persistance. Base DÉDIÉE `polaris` (deploy/postgres, `catalogueRest.enabled`), identifiants de
l'opérateur Zalando (ADR 0003). Hôte et mode TLS : ceux de toutes les bases du chart (Spilo refuse
tout `hostnossl`).
`currentSchema=public` : l'amont pose `currentSchema=POLARIS_SCHEMA` par défaut, un schéma que
personne ne crée (geste de DBA). `public` appartient au propriétaire de la base depuis PostgreSQL 15
(`pg_database_owner`) : le rôle `polaris` y crée ses tables lui-même. Mesuré le 2026-10-23 sur
PostgreSQL 17, rôle propriétaire NON superutilisateur : huit tables dans `public`, aucun autre schéma,
l'URL l'emporte sur la propriété additionnelle de l'amont.
  {{ include "graal.polarisEnv" (dict "ctx" . "secret" <Secret du rôle>) }}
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
# Tas de la JVM borné sur la LIMITE du conteneur (deploy/CLAUDE.md, règle 2) : run-java.sh de l'image
# traduit ce ratio en -XX:MaxRAMPercentage (80 par défaut, trop près de la limite pour une JVM entière).
- name: JAVA_MAX_MEM_RATIO
  value: {{ $p.javaMaxMemRatio | quote }}
{{- end -}}

{{/*
Le catalogue Trino sur Polaris (ADR 0087 ; mesuré sur Trino 483 contre Polaris 1.8.0 :
CREATE, INSERT, SELECT, CTAS, $snapshots, DROP — dev/k3d/catalogue-alternatives/trino/catalog/),
pour `catalog.properties` en mode `rest` et pour le catalogue d'ombre `iceberg_rest` (étape 3).
Aucune clé S3 : les identifiants sont VENDUS par Polaris, table par table
(`vended-credentials-enabled`, AssumeRole sur le STS du RGW).
Le jeton du client `trino-catalog` vient de graal-api (émetteur unique, ADR 0084 §2), pas du point
`/api/catalog/v1/oauth/tokens` de Polaris : Polaris est en authentification EXTERNE seule.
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
# client_credentials seul (revue du lot 1, point 4) : graal-api refuse l'échange RFC 8693 aux clients
# techniques ; Iceberg redemande alors un jeton avec le secret (mesuré dans OAuth2Util, iceberg 1.11).
iceberg.rest-catalog.oauth2.token-exchange-enabled=false
iceberg.rest-catalog.vended-credentials-enabled=true
iceberg.rest-catalog.nested-namespace-enabled=true
# Pas de vues REST (revue de sécurité du lot Polaris, point 1) : l'isolation SQL est le contrôle EXPLAIN de
# graal-api (ADR 0087 §5) ; une vue redéfinie entre l'EXPLAIN et l'exécution ferait lire un autre locataire.
iceberg.rest-catalog.view-endpoints-enabled=false
fs.s3.enabled=true
s3.endpoint={{ required "graal: trino.catalog.s3Endpoint (ou api.s3.endpointInternal) est requis — le RGW qui porte les tables Iceberg." $s3Endpoint }}
s3.region={{ $t.catalog.s3Region }}
s3.path-style-access={{ $t.catalog.s3PathStyleAccess }}
{{- end -}}
