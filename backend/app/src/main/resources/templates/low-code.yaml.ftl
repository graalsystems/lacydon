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
  <#-- SEC-5 (2026-10-06): the script below is FIXED. Every variable value (credentials, URL, low-code
       mode) comes through the environment, escaped for YAML by `?json_string`, and the script only
       reads it through a quoted "$VARIABLE": nothing coming from the job is written into the
       heredoc, so nothing can close it (`EOF` line) or be interpreted in it. -->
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
  <#-- R0.3: the identity comes from the run's Secret, never from the pod spec (args readable through `kubectl get
    pod -o yaml`). -->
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
      # No shell trace and no verbose curl (R0.3): they wrote the identity secret and the token
      # into the pod logs.
      set -e
      set -o errexit

      # Download code
      <#if runCredentialsSecret?? && identity??>export BEARER=$(printf '%s:%s' "$GRAAL_IDENTITY_ID" "$GRAAL_IDENTITY_SECRET" | base64 | tr -d '\n')<#else>export BEARER=$(echo -n ${identity.id}:${identity.secret} | base64 | tr -d '\n')</#if>
      USER_AGENT="container: low-code/tenant_id: $GRAAL_TENANT_ID/project_id: $GRAAL_PROJECT_ID/job_id: $GRAAL_JOB_ID/run_id: $GRAAL_RUN_ID"
      curl -o response.json -sS --location --request POST --user-agent "$USER_AGENT" "$GRAAL_TOKEN_URL" -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials"
      export TOKEN=$(cat response.json | jq -r -c '.access_token')

      # Fix of 2026-09-29: the DAG (its DEFINITION) is no longer in this pod. It was
      # pasted here (heredoc), therefore readable through `kubectl get pod -o yaml`, S3 keys included. The pod
      # only sends the reference of its run; graal-api rereads the DAG stored in the job and
      # only returns the code to the identity of that job.
      curl -XPOST --form "job_id=$GRAAL_JOB_ID" --form "run_id=$GRAAL_RUN_ID" --user-agent "$USER_AGENT" -sS -H "Authorization:Bearer $TOKEN" -H "X-Tenant:$GRAAL_TENANT_ID" "$GRAAL_API_URL/api/v1/code?download&source=etl&destination=$GRAAL_LOWCODE_MODE" --output /workspace/etl_code_archive.zip -S -f

      # Uncompress archive
      unzip /workspace/etl_code_archive.zip -d /workspace/

      <#-- No mode change: the files are written by the same uid as the job container,
           and /workspace (emptyDir) does not belong to that uid: the change fails there ("Operation not
           permitted", k3d run of 2026-09-29), as did the long recursive option under BusyBox before it. -->
      echo "- Low code:"
      ls -allR /workspace/

      echo "- After prepare:"
      ls -allR /workspace/
      EOF
  volumeMounts:
    - name: workspace-volume
      mountPath: /workspace
<#-- Lot L04 (2026-10-10, debt 54 closed): the generated JVM code (java, flink) is COMPILED in the pod, without
     Maven or network. The javac is that of the spark image (JDK 17, the only image of runtime-images/ that
     ships one); the classpath: /opt/spark/jars for java, the jars of the flink image (copied by an
     init container) for flink. FIXED script; the paths come through the environment. pom.xml is not read. -->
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
