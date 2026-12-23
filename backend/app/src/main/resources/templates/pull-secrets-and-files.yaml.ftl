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
<#-- S6: the API URL seen from graal-run — `graal.api.internal-url` (GRAAL_API_INTERNAL_URL) if
     it is set, otherwise the tenant metadata (the legacy). -->
<#assign apiUrl = (apiInternalUrl)!((tenant.metadata.any()['api-endpoint-internal'])!(tenant.metadata.any()['api-endpoint']))>
<#-- The tenant's Iceberg namespace (TenantSchemas on the Java side): the only one the façade opens to it. -->
<#assign icebergNamespace = "t_" + tenant.id?lower_case?replace('[^a-z0-9_]', '_', 'r')>
- name: pull-secrets-and-files
  <@indent count=2><@securitycontext.containerSecurityContext/></@indent>
  image: "${toolboxImage}"
<#if runCredentialsSecret?? && identity??>
  <#-- R0.3: the identity comes from the run's Secret, never from the pod spec (args readable through `kubectl get
    pod -o yaml`). -->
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
      # No shell trace and no verbose curl: the trace displayed the BEARER line (client secret of
      # the identity, in plain text in `kubectl logs`), verbose mode the Authorization header (the token).
      # Measured on 2026-09-28 on a real run. Errors stay visible through `-S`.
      # Download secrets
      mkdir -p /workspace/secrets
      <#if runCredentialsSecret?? && identity??>export BEARER=$(printf '%s:%s' "$GRAAL_IDENTITY_ID" "$GRAAL_IDENTITY_SECRET" | base64 | tr -d '\n')<#else>export BEARER=$(echo -n ${identity.id}:${identity.secret} | base64 | tr -d '\n')</#if>
      export RES=$(curl --user-agent "container: pull-secrets-and-file/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -s --location --request POST "${authUrl}/realms/${tenant.realm}/protocol/openid-connect/token" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
      export TOKEN=$(echo $RES | jq -r -c '.access_token')
      curl --user-agent "container: pull-secrets-and-files/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:${tenant.id}" "${apiUrl}/api/v1/jobs/${job.id}/runs/${run.id}/files/unseal.properties" --output /workspace/secrets/unseal.properties -S -f

      # Iceberg catalog of the tenant (ADR 0029): the REST façade of graal-api, reachable from the run,
      # and a RUN TOKEN (never an S3 key, never PostgreSQL, never the identity secret),
      # valid as long as the run is not finished — the Keycloak token expires in a few minutes.
      # Without a token (façade disabled, identity without permission on the catalog): neither iceberg.json nor
      # catalog/.
      umask 077
      RUN_TOKEN_RES=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "X-Tenant:${tenant.id}" -H "Content-Type: application/json" -d '{"job_id":"${job.id}","run_id":"${run.id}"}' "${apiUrl}/iceberg/${tenant.id}/run-token")
      RUN_TOKEN=$(printf '%s' "$RUN_TOKEN_RES" | jq -r '.token // empty')
      if [ -n "$RUN_TOKEN" ]; then
        # (1) The ONLY two points specific to the catalog server: its ADDRESS and its AUTHENTICATION
        #     (Iceberg REST catalog properties), read in the `catalog` block that graal-api returns — the
        #     ONLY switching point for runs (ADR 0084 §5, ADR 0087): jdbc mode, the façade and the run
        #     token; rest mode, Polaris, the run token as an OAuth2 `credential` against graal-api and
        #     the S3 credentials VENDED per table. Everything that follows is generic.
        CATALOG_URI=$(printf '%s' "$RUN_TOKEN_RES" | jq -r --arg facade "${apiUrl}/iceberg/${tenant.id}" '.catalog.uri // $facade')
        CATALOG_AUTH=$(printf '%s' "$RUN_TOKEN_RES" | jq -c '(.catalog // {}) as $c | if $c.mode == "rest" then {credential: $c.credential, "oauth2-server-uri": $c["oauth2-server-uri"], scope: $c.scope, warehouse: $c.warehouse, "header.X-Iceberg-Access-Delegation": $c["header.X-Iceberg-Access-Delegation"]} else {token: .token} end')
        if [ -z "$CATALOG_URI" ] || [ -z "$CATALOG_AUTH" ]; then
          # Unreadable response (malformed `catalog` block): no file rather than an empty iceberg.json.
          echo "- Iceberg catalog: unreadable run token response, catalog not configured"
        else
          # (2) The single source, /workspace/secrets/iceberg.json: `properties` = the REST catalog
          #     properties, the same for Spark, Flink and PyIceberg; uri, namespace and token kept for the
          #     earlier readers (low-code, hive, sqoop): the FAÇADE, read-only, in both modes. The
          #     default namespace = the tenant's schema.
          jq -n --arg facade "${apiUrl}/iceberg/${tenant.id}" --arg uri "$CATALOG_URI" --arg token "$RUN_TOKEN" --arg ns "${icebergNamespace}" --argjson auth "$CATALOG_AUTH" '{catalog: "graal", uri: $facade, namespace: $ns, token: $token, properties: ({type: "rest", uri: $uri} + $auth)}' > /workspace/secrets/iceberg.json
          # (3) Its translations per engine, GENERATED here (jq), never written by hand: catalog/spark.conf
          #     (one --conf option per line), catalog/.pyiceberg.yaml (PYICEBERG_HOME) and catalog/flink.sql
          #     (`CREATE CATALOG graal`, doubled single quotes). Read by catalog.*.sh.ftl and flink.run.sh.ftl.
          mkdir -p /workspace/secrets/catalog
          jq -r '.catalog as $c | "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions", "spark.sql.catalog.\($c)=org.apache.iceberg.spark.SparkCatalog", "spark.sql.defaultCatalog=\($c)", "spark.sql.catalog.\($c).io-impl=org.apache.iceberg.aws.s3.S3FileIO", "spark.sql.catalog.\($c).default-namespace=\(.namespace)", (.properties | to_entries[] | "spark.sql.catalog.\($c).\(.key)=\(.value)")' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/spark.conf
          jq -r '"catalog:", "  \(.catalog):", (.properties | to_entries[] | "    \(.key): \(.value | tostring | @json)"), "default-catalog: \(.catalog | @json)"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/.pyiceberg.yaml
          jq -r --arg q "'" 'def lit: $q + (tostring | gsub($q; $q + $q)) + $q; "CREATE CATALOG `\(.catalog)` WITH (" + ([{type: "iceberg", "io-impl": "org.apache.iceberg.aws.s3.S3FileIO", "default-database": .namespace} + (.properties | with_entries(if .key == "type" then .key = "catalog-type" else . end)) | to_entries[] | "\(.key | lit)=\(.value | lit)"] | join(", ")) + ");"' /workspace/secrets/iceberg.json > /workspace/secrets/catalog/flink.sql
          echo "- Iceberg catalog: $CATALOG_URI (namespace ${icebergNamespace}), translations spark.conf, .pyiceberg.yaml, flink.sql"
        fi
      else
        echo "- Iceberg catalog: no run token (façade disabled, or identity without permission on the catalog)"
      fi
      unset RUN_TOKEN RUN_TOKEN_RES CATALOG_AUTH

      # MLflow tracking of the project (ADR 0042 §2): the /mlflow/<tenant>/<project> proxy of graal-api, and the
      # SAME run token, issued to the job identity if it reads the project's experiments. The run code
      # reads /workspace/secrets/mlflow.env (sourced by the launch scripts): the `mlflow` client plugs into it
      # without configuration. Without a token (MLflow absent, identity without permission): no file.
      MLFLOW_RUN_TOKEN=$(curl --user-agent "container: pull-secrets-and-files/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -sS -f -X POST -H "Authorization:Bearer $TOKEN" -H "Content-Type: application/json" -d '{"job_id":"${job.id}","run_id":"${run.id}"}' "${apiUrl}/mlflow/${tenant.id}/${job.projectId}/run-token" | jq -r '.token // empty')
      if [ -n "$MLFLOW_RUN_TOKEN" ]; then
        printf 'export MLFLOW_TRACKING_URI=%s\nexport MLFLOW_TRACKING_TOKEN=%s\n' "${apiUrl}/mlflow/${tenant.id}/${job.projectId}" "$MLFLOW_RUN_TOKEN" > /workspace/secrets/mlflow.env
      else
        echo "- MLflow tracking: no run token (MLflow absent, or identity without permission on the project's experiments)"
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
