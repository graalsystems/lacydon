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
<#if job.metadata.any()['lowcode']??>
- name: "low-code"
  <@indent count=2><@securitycontext.containerSecurityContext/></@indent>
  image: "${lowcodeImage}"
  <#-- SEC-5 (2026-10-06) : le script ci-dessous est FIXE. Toute valeur variable (identifiants, URL, mode
       low-code) arrive par l'environnement, échappée pour YAML par `?json_string`, et le script ne
       la lit que par "$VARIABLE" entre guillemets : rien de ce qui vient du job n'est écrit dans le
       heredoc, donc rien ne peut le fermer (ligne `EOF`) ni y être interprété. -->
  env:
    - name: GRAAL_TENANT_ID
      value: "${tenant.id?json_string}"
    - name: GRAAL_PROJECT_ID
      value: "${job.projectId?json_string}"
    - name: GRAAL_JOB_ID
      value: "${job.id?json_string}"
    - name: GRAAL_RUN_ID
      value: "${run.id?json_string}"
    - name: GRAAL_TOKEN_URL
      value: "${(authUrl + "/realms/" + tenant.realm + "/protocol/openid-connect/token")?json_string}"
    - name: GRAAL_API_URL
      value: "${((apiInternalUrl)!((tenant.metadata.any()['api-endpoint-internal'])!(tenant.metadata.any()['api-endpoint'])))?json_string}"
    - name: GRAAL_LOWCODE_MODE
      value: "${(job.metadata.any()['mode']!"")?json_string}"
<#if runCredentialsSecret?? && identity??>
  <#-- R0.3 : l'identité vient du Secret du run, jamais de la spec du pod (args lisibles par `kubectl get pod -o yaml`). -->
    - name: GRAAL_IDENTITY_ID
      valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_IDENTITY_ID } }
    - name: GRAAL_IDENTITY_SECRET
      valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_IDENTITY_SECRET } }
</#if>
  command:
    - "/bin/sh"
    - "-c"
    - |
      /bin/sh <<'EOF'
      # Ni trace du shell ni curl verbeux (R0.3) : ils écrivaient le secret de l'identité et le jeton
      # dans les logs du pod.
      set -e
      set -o errexit

      # Download code
      <#if runCredentialsSecret?? && identity??>export BEARER=$(printf '%s:%s' "$GRAAL_IDENTITY_ID" "$GRAAL_IDENTITY_SECRET" | base64 | tr -d '\n')<#else>export BEARER=$(echo -n ${identity.id}:${identity.secret} | base64 | tr -d '\n')</#if>
      USER_AGENT="container: low-code/tenant_id: $GRAAL_TENANT_ID/project_id: $GRAAL_PROJECT_ID/job_id: $GRAAL_JOB_ID/run_id: $GRAAL_RUN_ID"
      curl -o response.json -sS --location --request POST --user-agent "$USER_AGENT" "$GRAAL_TOKEN_URL" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials"
      export TOKEN=$(cat response.json | jq -r -c '.access_token')

      # Correctif du 2026-09-29 : le DAG (sa DÉFINITION) n'est plus dans ce pod. Il était
      # collé ici (heredoc), donc lisible par `kubectl get pod -o yaml`, clés S3 comprises. Le pod
      # n'envoie que la référence de son run ; graal-api relit la définition stockée dans le job et
      # ne rend le code qu'à l'identité de ce job.
      curl -XPOST --form "job_id=$GRAAL_JOB_ID" --form "run_id=$GRAAL_RUN_ID" --user-agent "$USER_AGENT" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:$GRAAL_TENANT_ID" "$GRAAL_API_URL/api/v1/code?download&source=etl&destination=$GRAAL_LOWCODE_MODE" --output /workspace/etl_code_archive.zip -S -f

      # Uncompress archive
      unzip /workspace/etl_code_archive.zip -d /workspace/

      <#-- Pas de changement de mode : les fichiers sont écrits par le même uid que le conteneur du job,
           et /workspace (emptyDir) n'appartient pas à ce uid : le changement y échoue (« Operation not
           permitted », run k3d du 2026-09-29), comme l'option longue recursive sous BusyBox avant lui. -->
      echo "- Low code:"
      ls -allR /workspace/

      echo "- After prepare:"
      ls -allR /workspace/
      EOF
  volumeMounts:
    - name: workspace-volume
      mountPath: /workspace
<#-- Lot L04 (2026-10-10, dette 54 fermée) : le code JVM généré (java, flink) est COMPILÉ dans le pod, sans
     Maven ni réseau. Le javac est celui de l'image spark (JDK 17, la seule image de runtime-images/ qui en
     porte un) ; le classpath : /opt/spark/jars pour java, les jars de l'image flink (copiés par un
     init-container) pour flink. Script FIXE ; les chemins arrivent par l'environnement. pom.xml n'est pas lu. -->
<#if lowcodeBuild??>
<#if lowcodeBuild.flinkImage??>
- name: "low-code-flink-lib"
  <@indent count=2><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
  image: "${lowcodeBuild.flinkImage}"
  command:
    - "/bin/sh"
    - "-c"
    - "mkdir -p /workspace/.graal-build/lib && cp /opt/flink/lib/*.jar /workspace/.graal-build/lib/ && ls /workspace/.graal-build/lib"
  volumeMounts:
    - name: workspace-volume
      mountPath: /workspace
</#if>
- name: "low-code-build"
  <@indent count=2><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
  image: "${lowcodeBuild.compilerImage}"
  env:
    - name: HOME
      value: "/tmp"
    - name: GRAAL_LOWCODE_CLASSPATH
      value: "<#if lowcodeBuild.flinkImage??>/workspace/.graal-build/lib/*<#else>/opt/spark/jars/*</#if>"
    - name: GRAAL_LOWCODE_JAR
      value: "/workspace/${lowcodeBuild.jar}"
  command:
    - "/bin/bash"
    - "-c"
    - |
      set -euo pipefail
      mkdir -p /workspace/.graal-build/classes "$(dirname "$GRAAL_LOWCODE_JAR")"
      find /workspace/src/main/java -name '*.java' > /workspace/.graal-build/sources.txt
      echo "- Low code : compilation de $(wc -l < /workspace/.graal-build/sources.txt) source(s) Java"
      javac --release 17 -nowarn -encoding UTF-8 -cp "$GRAAL_LOWCODE_CLASSPATH" \
        -d /workspace/.graal-build/classes @/workspace/.graal-build/sources.txt
      jar --create --file "$GRAAL_LOWCODE_JAR" -C /workspace/.graal-build/classes .
      rm -rf /workspace/.graal-build
      ls -al "$GRAAL_LOWCODE_JAR"
  volumeMounts:
    - name: workspace-volume
      mountPath: /workspace
    - name: tmp-volume
      mountPath: /tmp
</#if>
</#if>
