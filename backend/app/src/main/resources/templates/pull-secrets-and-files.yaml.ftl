<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- S6 : l'URL de l'API vue depuis graal-run — `graal.api.internal-url` (GRAAL_API_INTERNAL_URL) si
     elle est posee, sinon les metadonnees du locataire (le legacy). -->
<#assign apiUrl = (apiInternalUrl)!((tenant.metadata.any()['api-endpoint-internal'])!(tenant.metadata.any()['api-endpoint']))>
<#-- Le namespace Iceberg du locataire (TenantSchemas côté Java) : le seul que la façade lui ouvre. -->
<#assign icebergNamespace = "t_" + tenant.id?lower_case?replace('[^a-z0-9_]', '_', 'r')>
- name: pull-secrets-and-files
  <@indent count=2><@securitycontext.containerSecurityContext/></@indent>
  image: "${toolboxImage}"
<#if runCredentialsSecret?? && identity??>
  <#-- R0.3 : l'identité vient du Secret du run, jamais de la spec du pod (args lisibles par `kubectl get pod -o yaml`). -->
  env:
    - name: GRAAL_IDENTITY_ID
      valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_IDENTITY_ID } }
    - name: GRAAL_IDENTITY_SECRET
      valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_IDENTITY_SECRET } }
</#if>
  args:
    - /bin/sh
    - -c
    - |
      # Ni trace du shell ni curl verbeux : la trace affichait la ligne BEARER (secret client de
      # l'identité, en clair dans `kubectl logs`), le mode verbeux l'en-tête Authorization (le jeton).
      # Mesuré le 2026-09-28 sur un run réel. Les erreurs restent visibles par `-S`.
      # Download secrets
      mkdir -p /workspace/secrets
      <#if runCredentialsSecret?? && identity??>export BEARER=$(printf '%s:%s' "$GRAAL_IDENTITY_ID" "$GRAAL_IDENTITY_SECRET" | base64 | tr -d '\n')<#else>export BEARER=$(echo -n ${identity.id}:${identity.secret} | base64 | tr -d '\n')</#if>
      export RES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -s --location --request POST "${authUrl}/realms/${tenant.realm}/protocol/openid-connect/token" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
      export TOKEN=$(echo $RES | jq -r -c '.access_token')
      curl --user-agent "container: pull-secrets-and-files/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:${tenant.id}" "${apiUrl}/api/v1/jobs/${job.id}/runs/${run.id}/files/unseal.properties" --output /workspace/secrets/unseal.properties -S -f

      # Catalogue Iceberg du locataire (ADR 0029) : la façade REST de graal-api, joignable du run,
      # et un JETON DE RUN (jamais une clé S3, jamais PostgreSQL, jamais le secret de l'identité),
      # valable tant que le run n'est pas terminé — le jeton Keycloak, lui, expire en quelques minutes.
      # Sans jeton (façade coupée, identité sans droit sur le catalogue) : ni iceberg.json, ni catalog/.
      umask 077
      RUN_TOKEN_RES=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "X-Tenant:${tenant.id}" -H "Content-Type: application/json" -d '{"job_id":"${job.id}","run_id":"${run.id}"}' "${apiUrl}/iceberg/${tenant.id}/run-token")
      RUN_TOKEN=$(printf '%s' "$RUN_TOKEN_RES" | jq -r '.token // empty')
      if [ -n "$RUN_TOKEN" ]; then
        # (1) Les DEUX seuls points propres au serveur de catalogue : son ADRESSE et son AUTHENTIFICATION
        #     (propriétés de catalogue REST Iceberg), lues dans le bloc `catalog` que rend graal-api — le
        #     SEUL point de bascule des runs (ADR 0084 §5, ADR 0087) : mode jdbc, la façade et le jeton de
        #     run ; mode rest, Polaris, le jeton de run comme `credential` OAuth2 auprès de graal-api et
        #     les identifiants S3 VENDUS par table. Tout ce qui suit est générique.
        CATALOG_URI=$(printf '%s' "$RUN_TOKEN_RES" | jq -r --arg facade "${apiUrl}/iceberg/${tenant.id}" '.catalog.uri // $facade')
        CATALOG_AUTH=$(printf '%s' "$RUN_TOKEN_RES" | jq -c '(.catalog // {}) as $c | if $c.mode == "rest" then {credential: $c.credential, "oauth2-server-uri": $c["oauth2-server-uri"], scope: $c.scope, warehouse: $c.warehouse, "header.X-Iceberg-Access-Delegation": $c["header.X-Iceberg-Access-Delegation"]} else {token: .token} end')
        if [ -z "$CATALOG_URI" ] || [ -z "$CATALOG_AUTH" ]; then
          # Réponse illisible (bloc `catalog` malformé) : aucun fichier plutôt qu'un iceberg.json vide.
          echo "- Catalogue Iceberg : réponse du jeton de run illisible, catalogue non configuré"
        else
          # (2) La source unique, /workspace/secrets/iceberg.json : `properties` = les propriétés du catalogue
          #     REST, les mêmes pour Spark, Flink et PyIceberg ; uri, namespace et token gardés pour les
          #     lecteurs d'avant (low-code, hive, sqoop) : la FAÇADE, en lecture, dans les deux modes. Le
          #     namespace par défaut = le schéma du locataire.
          jq -n --arg facade "${apiUrl}/iceberg/${tenant.id}" --arg uri "$CATALOG_URI" --arg token "$RUN_TOKEN" --arg ns "${icebergNamespace}" --argjson auth "$CATALOG_AUTH" '{catalog: "graal", uri: $facade, namespace: $ns, token: $token, properties: ({type: "rest", uri: $uri} + $auth)}' > /workspace/secrets/iceberg.json
          # (3) Ses traductions par moteur, GÉNÉRÉES ici (jq), jamais écrites à la main : catalog/spark.conf
          #     (une option --conf par ligne), catalog/.pyiceberg.yaml (PYICEBERG_HOME) et catalog/flink.sql
          #     (`CREATE CATALOG graal`, apostrophes doublées). Lues par catalog.*.sh.ftl et flink.run.sh.ftl.
          mkdir -p /workspace/secrets/catalog
          jq -r '.catalog as $c | "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions", "spark.sql.catalog.\($c)=org.apache.iceberg.spark.SparkCatalog", "spark.sql.defaultCatalog=\($c)", "spark.sql.catalog.\($c).io-impl=org.apache.iceberg.aws.s3.S3FileIO", "spark.sql.catalog.\($c).default-namespace=\(.namespace)", (.properties | to_entries[] | "spark.sql.catalog.\($c).\(.key)=\(.value)")' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/spark.conf
          jq -r '"catalog:", "  \(.catalog):", (.properties | to_entries[] | "    \(.key): \(.value | tostring | @json)"), "default-catalog: \(.catalog | @json)"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/.pyiceberg.yaml
          jq -r --arg q "'" 'def lit: $q + (tostring | gsub($q; $q + $q)) + $q; "CREATE CATALOG `\(.catalog)` WITH (" + ([{type: "iceberg", "io-impl": "org.apache.iceberg.aws.s3.S3FileIO", "default-database": .namespace} + (.properties | with_entries(if .key == "type" then .key = "catalog-type" else . end)) | to_entries[] | "\(.key | lit)=\(.value | lit)"] | join(", ")) + ");"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/flink.sql
          echo "- Catalogue Iceberg : $CATALOG_URI (namespace ${icebergNamespace}), traductions spark.conf, .pyiceberg.yaml, flink.sql"
        fi
      else
        echo "- Catalogue Iceberg : aucun jeton de run (façade coupée, ou identité sans droit sur le catalogue)"
      fi
      unset RUN_TOKEN RUN_TOKEN_RES CATALOG_AUTH

      # Suivi MLflow du projet (ADR 0042 §2) : le proxy /mlflow/<locataire>/<projet> de graal-api, et le
      # MÊME jeton de run, émis à l'identité du job si elle lit les expériences du projet. Le code du run
      # lit /workspace/secrets/mlflow.env (sourcé par les scripts de lancement) : le client `mlflow` s'y
      # branche sans configuration. Sans jeton (MLflow absent, identité sans droit) : pas de fichier.
      MLFLOW_RUN_TOKEN=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "Content-Type: application/json" -d '{"job_id":"${job.id}","run_id":"${run.id}"}' "${apiUrl}/mlflow/${tenant.id}/${job.projectId}/run-token" | jq -r '.token // empty')
      if [ -n "$MLFLOW_RUN_TOKEN" ]; then
        printf 'export MLFLOW_TRACKING_URI=%s\nexport MLFLOW_TRACKING_TOKEN=%s\n' "${apiUrl}/mlflow/${tenant.id}/${job.projectId}" "$MLFLOW_RUN_TOKEN" > /workspace/secrets/mlflow.env
      else
        echo "- Suivi MLflow : aucun jeton de run (MLflow absent, ou identité sans droit sur les expériences du projet)"
      fi
      unset MLFLOW_RUN_TOKEN

      # Download files
      mkdir -p /workspace/files
      FILES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -s -H "Authorization:Bearer $TOKEN" -H "X-Tenant:${tenant.id}" "${apiUrl}/api/v1/jobs/${job.id}/runs/${run.id}/files")
      LIST=$(echo $FILES | jq -r -c .[])
      for file in $LIST; do
        curl --user-agent "container: pull-secrets-and-file/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:${tenant.id}" "${apiUrl}/api/v1/jobs/${job.id}/runs/${run.id}/files/$file" --output "/workspace/files/$file" -S -f
      done
      echo "- Secrets:"
      ls /workspace/secrets
      echo "- Files:"
      ls /workspace/files
  volumeMounts:
    - name: workspace-volume
      mountPath: /workspace
