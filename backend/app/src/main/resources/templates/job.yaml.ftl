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
<#import "labels.ftl" as labels>
<#import "_otel-env.ftl" as otelenv>
<#import "_cpu-env.ftl" as cpuenv>
<#import "_kerberos.ftl" as krb5>
<#-- C4: `jobType` is the JSON name (@JsonTypeName) of the job's options: spark, python,
     database-migration... Set by KubernetesJobSchedulerAdapter (TemplateTypes), it replaces the
     Java class name, which changed with the package without the compiler seeing it. -->
---
apiVersion: batch/v1
kind: Job
metadata:
  name: ${key}-job
  namespace: ${namespace}
  labels:
    instance_type: "${job.options.instanceType?json_string}"
    tenant_id: "${tenant.id?json_string}"
    project_id: "${job.projectId?json_string}"
    job_id: "${job.id?json_string}"
    run_id: "${run.id?json_string}"
<#if jobType == "spark">
    type: spark
</#if>
<#if jobType == "flink">
    type: flink
</#if>
<#if jobType == "python">
    type: python
</#if>
<#if jobType == "dask">
    type: dask
</#if>
<#if jobType == "dbt">
    type: dbt
</#if>
<#-- Distributed Ray: the `type` label is set by the `distributed??` block below (a duplicate key gets the Job rejected). -->
<#if jobType == "ray" && !distributed??>
    type: ray
</#if>
<#if jobType == "airflow">
    type: airflow
</#if>
<#if jobType == "bash">
    type: bash
</#if>
<#if jobType == "knime">
    type: knime
</#if>
<#if jobType == "sas">
    type: sas
</#if>
<#if jobType == "jupyter">
    type: jupyter
</#if>
<#if jobType == "database-migration">
    type: database-migration
</#if>
<#-- Lot L04 (2026-10-10): JVM, stream, Hadoop and docker types of registry §0. -->
<#if ["spring-batch", "spring-cloud-data-flow", "akka-data-pipeline", "beam", "pulsar", "apachehadoop", "apachemapreduce", "apachesqoop", "hive", "docker", "hadoop-assess", "hdfs-copy", "iceberg-migration", "compare", "kafka-mirror", "dlt", "dbmate"]?seq_contains(jobType)>
    type: "${jobType?json_string}"
</#if>
<#if jobType == "notebook">
    type: notebook
</#if>
<#if distributed??>
    type: "${jobType?json_string}"
</#if>
<#if job.metadata.any()['labels']?has_content>
  <#list job.metadata.any()['labels'] as k, v>
    <#if labels.isUserLabel(k)>
    "${k?json_string}": "${labels.text(v)?json_string}"
    </#if>
  </#list>
</#if>
<#if run.metadata.any()['labels']?has_content>
  <#list run.metadata.any()['labels'] as k, v>
    <#if labels.isUserLabel(k)>
    "${k?json_string}": "${labels.text(v)?json_string}"
    </#if>
  </#list>
</#if>
spec:
<#if jobType == "jupyter">
  replicas: 1
  selector:
    matchLabels:
      app: "jupyter-${run.id?json_string}"
</#if>
<#if distributed??>
<#-- ADR 0048: ONE indexed Job of `pods` pods (index 0 coordinates). Complete when ALL indexes
     are; Failed at the first failed pod (backoffLimit 0): a run fails if one member fails, and it
     can be rerun (ADR 0018). maxRetries does not recreate a member: the rendezvous would be broken. -->
  parallelism: ${distributed.pods?c}
  completions: ${distributed.pods?c}
  completionMode: Indexed
  backoffLimit: 0
  activeDeadlineSeconds: ${job.timeoutSeconds?c}
  ttlSecondsAfterFinished: 3600
<#elseif jobType != "jupyter">
  parallelism: 1
  completions: 1
  backoffLimit: ${job.maxRetries?c}
<#if jobType == "sas" || (kerberos?? && runCredentialsSecret??)>
  podFailurePolicy:
    rules:
</#if>
<#if jobType == "sas">
  <#-- A SAS program in ERROR (2) or off the list (3) is not fixed by rerunning it: the Job fails
       at once, even with max_retries > 0. An engine failure (1) or an OOM (137) keep their attempts. -->
      - action: FailJob
        onExitCodes:
          containerName: ${key}-driver
          operator: In
          values: [2, 3]
</#if>
<#if kerberos?? && runCredentialsSecret??>
<#-- ADR 0114, K1: a Kerberos failure that rerunning cannot fix (kinit exits with 3) fails the Job at once. -->
<@krb5.failurePolicyRule pad="      "/>
</#if>
  activeDeadlineSeconds: ${job.timeoutSeconds?c}
<#-- K4 security review (2026-11-25): the run of a connection TEST (its keytab or the probe secret in the run's
     Secret, removed with the Job through ownerReference) does not live for an hour after it ends. graal-api deletes it
     as soon as the result is read (ConnectionTestRunManager#stop); this TTL only matters if nobody did. -->
  ttlSecondsAfterFinished: <#if connectionProbe??>300<#else>3600</#if>
</#if>
  template:
    metadata:
      annotations:
        prometheus.io/scrape: 'true'
      labels:
        pod_type: main
        tenant_id: "${tenant.id?json_string}"
        project_id: "${job.projectId?json_string}"
        job_id: "${job.id?json_string}"
        run_id: "${run.id?json_string}"
        graal.systems/run-id: "${run.id?json_string}"
        graal.systems/tenant: "${tenant.id?json_string}"
        graal.systems/project: "${job.projectId?json_string}"
<#if jobType == "spark">
        type: spark
</#if>
<#if jobType == "flink">
        type: flink
</#if>
<#if jobType == "python">
        type: python
</#if>
<#if jobType == "dask">
        type: dask
</#if>
<#if jobType == "dbt">
        type: dbt
</#if>
<#if jobType == "ray" && !distributed??>
        type: ray
</#if>
<#if jobType == "airflow">
        type: airflow
</#if>
<#if jobType == "knime">
        type: knime
</#if>
<#if jobType == "bash">
        type: bash
</#if>
<#if jobType == "database-migration">
        type: database-migration
</#if>
<#if ["spring-batch", "spring-cloud-data-flow", "akka-data-pipeline", "beam", "pulsar", "apachehadoop", "apachemapreduce", "apachesqoop", "hive", "docker", "hadoop-assess", "hdfs-copy", "iceberg-migration", "compare", "kafka-mirror", "dlt", "dbmate"]?seq_contains(jobType)>
        type: "${jobType?json_string}"
</#if>
<#if jobType == "notebook">
        type: notebook
</#if>
<#if distributed??>
        type: "${jobType?json_string}"
</#if>
<#if jobType == "jupyter">
        type: jupyter
        app: "jupyter-${run.id?json_string}"
</#if>
        <#if job.metadata.any()['labels']?has_content>
          <#list job.metadata.any()['labels'] as k, v>
        <#if labels.isUserLabel(k)>
        "${k?json_string}": "${labels.text(v)?json_string}"
        </#if>
          </#list>
        </#if>
    spec:
<#-- S3: the ServiceAccount is PROVIDED by the platform, it is no longer created per job.
     `${job.id}-sa` required one SA per job, which the `graal-scheduler` Role precisely forbids
     creating (`dev/keycloak/README.md`, Kubernetes verbs): the pod would never have started. And the
     API token is not mounted — a user job has nothing to ask the apiserver. -->
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
<#if runHostAliases?has_content>
      <#-- Pinned `http` connections (2026-10-27, DataConnection#address): the base_url name resolved in the pod
           to the declared address; the matching /32 egress is in the run's NetworkPolicy. -->
      hostAliases:
<#list runHostAliases as alias>
        - ip: "${alias.ip?json_string}"
          hostnames:
            - "${alias.host?json_string}"
</#list>
</#if>
<#-- docker: the PROJECT's image. Its user is unknown (often root): the UID is FORCED (10001),
     otherwise runAsNonRoot would have the kubelet reject a root container — a visible but avoidable failure. -->
      <@indent count=6><@securitycontext.podSecurityContext runAsUser=(jobType == "docker")/></@indent>
      restartPolicy: Never
<#if distributed??>
      <#-- The stable DNS name of each pod: <key>-job-<index>.<service>.<ns>.svc (headless Service). -->
      subdomain: ${distributed.service}
</#if>
<#-- F4.3 (lot L05): a GPU pod goes to the nodes DECLARED by its infrastructure (metadata.gpu:
     GpuScheduling), never to a hard-coded label. Administrator values, escaped all the same. -->
      <#if (gpu?? && gpu.nodeSelector?has_content) || job.metadata.any()['affinity']?has_content>
      nodeSelector:
        <#if gpu??>
        <#list gpu.nodeSelector?keys as key>
        "${key?json_string}": "${gpu.nodeSelector[key]?json_string}"
        </#list>
        </#if>
        <#if job.metadata.any()['affinity']?has_content>
        <#list job.metadata.any()['affinity'] as k, v>
        "${k?json_string}": "${labels.text(v)?json_string}"
        </#list>
        </#if>
      </#if>
      <#if (gpu?? && gpu.tolerations?has_content) || job.metadata.any()['toleration']?has_content>
      tolerations:
        <#if gpu??>
        <#list gpu.tolerations as toleration>
        - operator: "${toleration.operator?json_string}"
          effect: "${toleration.effect?json_string}"
          <#if toleration.key??>
          key: "${toleration.key?json_string}"
          </#if>
          <#if toleration.value??>
          value: "${toleration.value?json_string}"
          </#if>
        </#list>
        </#if>
        <#if job.metadata.any()['toleration']?has_content>
        <#list job.metadata.any()['toleration'] as k, v>
        - effect: "NoSchedule"
          key: "${k?json_string}"
          operator: "Equal"
          value: "${labels.text(v)?json_string}"
        </#list>
        </#if>
      </#if>
      volumes:
        - name: workspace-volume
          emptyDir: {}
<#if jobType != "docker">
<#-- A docker job has no run.sh (its image, or inline `command`): no ConfigMap and no volume (2026-11-25). -->
        - name: run-command-volume
          configMap:
            defaultMode: 493
            name: ${key}-run-configmap
</#if>
<#--        - name: core-site-volume-->
<#--          configMap:-->
<#--            defaultMode: 493-->
<#--            name: ${key}-core-site-xml-->
<#--        - name: yarn-site-volume-->
<#--          configMap:-->
<#--            defaultMode: 493-->
<#--            name: ${key}-yarn-site-xml-->
<#--        - name: mapred-site-volume-->
<#--          configMap:-->
<#--            defaultMode: 493-->
<#--            name: ${key}-mapred-site-xml-->
        <#if jobType == "spark">
        - name: spark-log4j2-volume
          configMap:
            defaultMode: 493
            name: ${key}-log4j2-configmap
        - name: spark-log4j-volume
          configMap:
            defaultMode: 493
            name: ${key}-log4j-configmap
        </#if>
        <#if jobType == "database-migration">
        - name: liquibase-volume
          configMap:
            defaultMode: 493
            name: ${key}-liquibase-configmap
        </#if>
        <#if jobType == "ray" && !distributed??>
        <#-- Local Ray (D1, v1.1): its object store lives in /dev/shm, which the container runtime
             limits to 64 MiB. An in-memory emptyDir, bounded to the store size (LocalRuntimeMode),
             counted in the container's memory limit. -->
        - name: dshm
          emptyDir:
            medium: Memory
            sizeLimit: ${localRuntime.shmMb?c}Mi
        </#if>
        <#if distributed??>
        <#-- /dev/shm in memory (PyTorch DataLoader, shared stores), bounded, counted in the limit. -->
        - name: dshm
          emptyDir:
            medium: Memory
            sizeLimit: ${distributed.shmMb?c}Mi
        </#if>
        - name: podinfo
          downwardAPI:
            items:
              - path: "labels"
                fieldRef:
                  fieldPath: metadata.labels
              - path: "annotations"
                fieldRef:
                  fieldPath: metadata.annotations
        - name: tmp-volume
          emptyDir: {}
        <#if gitClone??>
        <#-- The GIT_ASKPASS helper (git password) lives in memory, mounted in the git-clone init container ONLY. -->
        - name: git-askpass
          emptyDir:
            medium: Memory
            sizeLimit: 1Mi
        </#if>
        <#if kerberos?? && runCredentialsSecret??>
        <#-- Kerberos (ADR 0105 H1, ADR 0114 K1): the run's ticket cache and krb5.conf, in memory, bounded; the
             keytab only lives in the second volume, mounted in the kinit init container and the krb5-renew sidecar. -->
<@krb5.volumes pad="        "/>
        </#if>
        <#if connectionBindings?? && (connectionBindings.tokens![])?has_content && runCredentialsSecret??>
        <#-- ADR 0112: the OAuth tokens of bound connections, written by the connection-token init container, in memory
             and bounded; the main container mounts them read-only. No client secret or assertion goes through. -->
        - name: connection-tokens
          emptyDir:
            medium: Memory
            sizeLimit: 1Mi
        </#if>
        <#if connectionBindings?? && connectionBindings.files?has_content && runCredentialsSecret??>
        <#-- ADR 0109: ONLY the `binding.*` keys of a binding's files (items), never the whole run Secret.
             A certificate (not a private key): readable by the container user (0444). -->
        - name: connection-files
          secret:
            secretName: ${runCredentialsSecret}
            defaultMode: 292
            items:
<#list connectionBindings.files as file>
              - key: "${file.key?json_string}"
                path: "${file.path?json_string}"
</#list>
        </#if>
      initContainers:
<#-- S6: `pull-secrets-and-files` calls the API back with the job's IDENTITY (Keycloak client). Without
     identity, a job has nothing to ask the API: no init container. The `kubeconfig` init is
     removed: it read the ServiceAccount token — which is no longer mounted — for an account
     (`graal-runner`) that has no permission; it could only produce an empty kubeconfig. -->
<#if identity??>
<@indent count=8>
  <#include "pull-secrets-and-files.yaml.ftl">
</@indent>
</#if>
<#if jobType == "hadoop">
  <#if (tenant.metadata.any()['datalake-blob-storage-type']!"")?lower_case == "s3">
        - name: "fetch-job-xml"
          <@indent count=10><@securitycontext.containerSecurityContext/></@indent>
          image: "amazon/aws-cli:2.7.21"
          <#-- SEC-5 (2026-10-06): hadoop user (job metadata) and hadoop job id
               (option) come through the environment; the script is fixed. -->
          command:
            - "/bin/sh"
            - "-c"
            - |
              /bin/sh <<'EOF'
              touch /hadoop/yarn/local/filecache/.keep
              STAGING="s3://$GRAAL_S3_BUCKET/tmp/hadoop-yarn/staging/$GRAAL_HADOOP_USER/.staging/$GRAAL_HADOOP_JOB_ID"
              aws s3 ls "$STAGING/" --endpoint-url "$GRAAL_S3_ENDPOINT" --no-verify-ssl --output json
              aws s3 cp "$STAGING/job.xml" /hadoop/yarn/local/filecache/job.xml --endpoint-url "$GRAAL_S3_ENDPOINT" --no-verify-ssl
              aws s3 cp "$STAGING/job.split" /hadoop/yarn/local/filecache/job.split --endpoint-url "$GRAAL_S3_ENDPOINT" --no-verify-ssl
              aws s3 cp "$STAGING/job.splitmetainfo" /hadoop/yarn/local/filecache/job.splitmetainfo --endpoint-url "$GRAAL_S3_ENDPOINT" --no-verify-ssl
              echo '* listing /hadoop/yarn/local/filecache/'
              ls -all /hadoop/yarn/local/filecache/
              EOF
          env:
            - name: "GRAAL_S3_BUCKET"
              value: "${tenant.metadata.any()['datalake-blob-storage-bucket']?json_string}"
            - name: "GRAAL_S3_ENDPOINT"
              value: "${(tenant.metadata.any()['datalake-blob-storage-endpoint-internal']!tenant.metadata.any()['datalake-blob-storage-endpoint'])?json_string}"
            - name: "GRAAL_HADOOP_USER"
              value: "${(hadoopStagingUser!(job.metadata.any()['hadoop-user']!""))?json_string}"
            - name: "GRAAL_HADOOP_JOB_ID"
              value: "${(job.options.jobId!"")?json_string}"
<#-- Counter-review of 2026-10-24 (C): the datalake keys are no longer in the pod spec — the run's
     Secret (`datalakeS3Secret`, never set for a tenant cluster), through secretKeyRef. -->
<#if datalakeS3Secret?? && runCredentialsSecret??>
            - name: "AWS_ACCESS_KEY_ID"
              valueFrom:
                secretKeyRef:
                  name: "${runCredentialsSecret}"
                  key: "GRAAL_DATALAKE_ACCESS_KEY_ID"
            - name: "AWS_SECRET_ACCESS_KEY"
              valueFrom:
                secretKeyRef:
                  name: "${runCredentialsSecret}"
                  key: "GRAAL_DATALAKE_SECRET_ACCESS_KEY"
<#if datalakeS3SessionToken??>
<#-- ADR 0101: TEMPORARY credentials limited to the job's staging (read); aws-cli reads the session token. -->
            - name: "AWS_SESSION_TOKEN"
              valueFrom:
                secretKeyRef:
                  name: "${runCredentialsSecret}"
                  key: "GRAAL_DATALAKE_SESSION_TOKEN"
</#if>
</#if>
            - name: "AWS_DEFAULT_REGION"
              value: "${tenant.metadata.any()['datalake-blob-storage-region']?json_string}"
          volumeMounts:
            - mountPath: "/hadoop/yarn/local/filecache"
              name: "hadoop-filecache-volume"
  </#if>
</#if>
<#-- L12 (2026-10-10, ADR 0052): the "sas-code" init container is REMOVED. It called /api/v1/code to
     transpile the program into Java, compiled it with javac in the pod and "repaired" a failure by adding
     a brace. The program now arrives as is through the run's ConfigMap (program.sas), and graal-sas
     interprets it in the main container. -->
<@indent count=8>
  <#include "low-code.yaml.ftl">
</@indent>
<#if kerberos?? && runCredentialsSecret??>
<#-- Kerberos (ADR 0105 H1, ADR 0114 K1): the first ticket (kinit init container, the only reader of the keytab
     of the run's Secret), then the NATIVE krb5-renew sidecar that renews it from the keytab; the main
     container waits for a valid TGT (startupProbe of the sidecar) and only mounts the cache, read-only.
     Fragments: _kerberos.ftl. -->
<@krb5.initContainers pad="        " secret=runCredentialsSecret/>
</#if>
<#if connectionBindings?? && (connectionBindings.tokens![])?has_content && runCredentialsSecret??>
<#-- ADR 0112: the OAuth token of each BOUND http connection, obtained HERE, by the platform: the client secret
     or the assertion signed by graal-api (key `token.<P>` of the run's Secret, secretKeyRef) is only read
     by this container. The script is FIXED (connection-token.sh, included without interpolation);
     everything comes through the environment. Network egress: the host of token_url, opened like base_url
     (RunConnections). -->
        - name: connection-token
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          image: "${toolboxImage}"
          command:
            - "/bin/bash"
            - "-c"
            - |
<@indent count=14>
<#include "connection-token.sh" parse=false>
</@indent>
          env:
            - name: "GRAAL_OAUTH_COUNT"
              value: "${connectionBindings.tokens?size?c}"
<#-- Review of 2026-11-05: Kubernetes expands $(NAME) in a `value` from the variables ALREADY declared. All
     plain values first, escaped ($ → $$, rendered literally), then, only afterwards, the proofs from the run's
     Secret: a `scope=$(GRAAL_OAUTH_0_PROOF)` of one binding never reads the proof of another. -->
<#list connectionBindings.tokens as t>
            - name: "GRAAL_OAUTH_${t?index?c}_GRANT"
              value: "${t.grant?json_string?replace("$", "$$")}"
            - name: "GRAAL_OAUTH_${t?index?c}_URL"
              value: "${t.url?j_string?replace("$", "$$")}"
            - name: "GRAAL_OAUTH_${t?index?c}_CLIENT"
              value: "${t.clientId?j_string?replace("$", "$$")}"
            - name: "GRAAL_OAUTH_${t?index?c}_SCOPE"
              value: "${t.scope?j_string?replace("$", "$$")}"
            - name: "GRAAL_OAUTH_${t?index?c}_NAME"
              value: "${t.tokenName?json_string}"
            - name: "GRAAL_OAUTH_${t?index?c}_HEADER"
              value: "${t.headerName?json_string}"
            - name: "GRAAL_OAUTH_${t?index?c}_EXPIRES"
              value: "${t.expiresName?json_string}"
</#list>
<#list connectionBindings.tokens as t>
            - name: "GRAAL_OAUTH_${t?index?c}_PROOF"
              valueFrom:
                secretKeyRef:
                  name: "${runCredentialsSecret}"
                  key: "${t.key?json_string}"
</#list>
          volumeMounts:
            - name: connection-tokens
              mountPath: /graal-tokens
</#if>
<#if gitClone??>
<#-- ADR 0110 and 0118: the git repository of a dlt, dbmate or dbt job (gitClone model), cloned by the PLATFORM
     (dlt image, which ships git) into /workspace/repo (emptyDir), at depth 1. This container is the ONLY
     holder of GRAAL_GIT_PASSWORD (run Secret, secretKeyRef), handed to git by a GIT_ASKPASS that reads it
     from the environment: never in a URL, nor in .git/config, nor on a command line. The script is FIXED;
     URL (https, without credentials: DltPrograms), revision and user come through the environment. Network
     egress to the repository host is that of the run: an http connection of the project to that host,
     listed in options.connections. -->
        - name: git-clone
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          image: "${gitClone.gitImage?json_string}"
          imagePullPolicy: IfNotPresent
          command:
            - "/bin/sh"
            - "-c"
            - |
<#noparse>
              set -eu
              umask 022
              export HOME=/tmp/graal-git/home GIT_CONFIG_NOSYSTEM=1 GIT_TERMINAL_PROMPT=0
              mkdir -p "$HOME"
              ASKPASS=/tmp/graal-git/askpass
              trap 'rm -f "$ASKPASS"' EXIT
</#noparse>
<#-- Public repository: neither a GIT_ASKPASS helper nor any mention of the password in the pod. -->
<#if gitClone.gitPassword && runCredentialsSecret??>
<#noparse>
              if [ -n "${GRAAL_GIT_PASSWORD:-}" ]; then
                printf '%s\n' '#!/bin/sh' 'case "$1" in Username*) printf "%s\n" "${GRAAL_GIT_USERNAME:-graal}" ;; *) printf "%s\n" "$GRAAL_GIT_PASSWORD" ;; esac' > "$ASKPASS"
                chmod 0700 "$ASKPASS"
                export GIT_ASKPASS="$ASKPASS"
              fi
</#noparse>
</#if>
<#noparse>
              rm -rf /workspace/repo
              mkdir -p /workspace/repo
              cd /workspace/repo
              git init -q
              git remote add origin "$GRAAL_GIT_URL"
              REF="${GRAAL_GIT_REVISION:-HEAD}"
              if ! git -c credential.helper= -c protocol.allow=never -c protocol.https.allow=always -c http.followRedirects=false fetch -q --depth 1 --no-tags origin "$REF"; then
                echo "git-clone: failed to clone $GRAAL_GIT_URL ($REF). Check the URL, the revision (branch, tag or full commit), the credentials, and that an http connection of the project to the repository host is listed in options.connections (run network egress)." >&2
                exit 1
              fi
              git -c advice.detachedHead=false checkout -q --detach FETCH_HEAD
              rm -f "$ASKPASS" .git/FETCH_HEAD
              git rev-parse HEAD > /workspace/.graal-git-commit
              echo "git-clone : $GRAAL_GIT_URL ($REF) @ $(cat /workspace/.graal-git-commit)"
</#noparse>
          env:
            - name: GRAAL_GIT_URL
              value: "${gitClone.gitUrl?json_string}"
<#if (gitClone.gitRevision!"")?has_content>
            - name: GRAAL_GIT_REVISION
              value: "${gitClone.gitRevision?json_string}"
</#if>
<#if (gitClone.gitUsername!"")?has_content>
            - name: GRAAL_GIT_USERNAME
              value: "${gitClone.gitUsername?json_string}"
</#if>
<#if gitClone.gitPassword && runCredentialsSecret??>
            - name: GRAAL_GIT_PASSWORD
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_GIT_PASSWORD } }
</#if>
          volumeMounts:
            - name: tmp-volume
              mountPath: /tmp
            - name: git-askpass
              mountPath: /tmp/graal-git
            - name: workspace-volume
              mountPath: /workspace
</#if>
<#-- Debt 53 (2026-10-03): the jobType "runtime" branch ("render" init on ubuntu:xenial, kaniko
     container that pushed the built image) is REMOVED. Runtime image build is disabled
     with 501 feature_disabled (runtime-build): RuntimeManager, JobManager and RuntimeImageResolver. -->
<#if initContainers?has_content>
<@indent count=8>
${initContainers}
</@indent>
  </#if>
<#if jobType == "docker" && job.options.initSteps?has_content>
<#-- Preliminary steps of a docker job (2026-10-26, DockerInitStep): each in ITS OWN image (allowlists checked at
     job creation and at launch), after the platform's init containers (the job secrets are then in
     /workspace), one after the other; /tmp and /workspace are those of the main container. The secrets fragment
     precedes the command, as for `command`. Values escaped for YAML (`?json_string`). -->
<#assign stepInstanceType = job.options.instanceType>
<#list job.options.initSteps as step>
<#assign stepScript><#include "secrets.env.sh.ftl">
${step.command}</#assign>
        - name: "step-${step.name?json_string}"
          <@indent count=10><@securitycontext.containerSecurityContext runAsUser=(step.runAsUser!0)/></@indent>
          image: "${step.image?json_string}"
          imagePullPolicy: IfNotPresent
          command:
            - "/bin/sh"
            - "-c"
            - "${stepScript?json_string}"
            - "graal-docker"
          resources:
            limits:
              cpu: ${instanceTypes[stepInstanceType].cpus?c}
              memory: ${instanceTypes[stepInstanceType].memory.toMegabytes()?c + 'M'}
            requests:
              cpu: ${instanceTypes[stepInstanceType].cpus?c}
              memory: ${instanceTypes[stepInstanceType].memory.toMegabytes()?c + 'M'}
          volumeMounts:
            - name: podinfo
              mountPath: /etc/podinfo
            - name: tmp-volume
              mountPath: /tmp
            - name: workspace-volume
              mountPath: /workspace
          env:
            - name: "PYTHONUNBUFFERED"
              value: "1"
        <@cpuenv.env pad="            " cpus=instanceTypes[stepInstanceType].cpus/>
        <#if job.options.env?has_content>
          <#list job.options.env?keys as envKey>
            - name: "${envKey?json_string}"
              value: "${job.options.env[envKey]?json_string}"
          </#list>
        </#if>
            - name: GRAAL_TENANT
              value: "${tenant.id?json_string}"
            - name: GRAAL_PROJECT
              value: "${job.projectId?json_string}"
            - name: GRAAL_JOB
              value: "${job.id?json_string}"
            - name: GRAAL_RUN
              value: "${run.id?json_string}"
            - name: GRAAL_STEP
              value: "${step.name?json_string}"
<#if logicalDate??>
            - name: GRAAL_LOGICAL_DATE
              value: "${logicalDate?json_string}"
</#if>
<#if workflowRunId??>
            - name: GRAAL_WORKFLOW_RUN
              value: "${workflowRunId?json_string}"
</#if>
</#list>
</#if>
      containers:
<#-- S6: the `reaper` sidecar is REMOVED. It queried the apiserver (`kubectl get pod`) with the
     ServiceAccount token to tell the other sidecars that the main container had ended. But the
     token is no longer mounted and `graal-runner` has no permission: the loop could only
     run forever — and a Job with a container that never terminates NEVER becomes
     `Complete`. The sidecars it served (metrics, lineage) have been disabled since S3. -->
<#-- S3: the metrics sidecar is DISABLED, as the plan provides ("metrics sidecar
     disabled"). Three reasons, in this order:
     1. it pushes to VictoriaMetrics, removed from the v1 scope — MetricRepositoryAdapter already
        answers 501 feature_disabled (graal.systems.app.disabled);
     2. it carried `metric-storage-username` and `metric-storage-password` ON THE COMMAND LINE
        of the container: visible in `ps`, in the pod spec, and in any `kubectl get pod -o yaml`;
     3. it ran `curl -s -k`, so without verifying the collector's certificate.
     Removing it removes one container, two plaintext secrets and a `-k`. To be reopened with a real
     metrics adapter, not before. -->
<#--        - name : sidecar-container-->
<#--          image: graalsystems/openlineage-api:latest-->
<#--          ports:-->
<#--            - containerPort : 8000-->
<#--          env :-->
<#--            - name: PULSAR_URL-->
<#--              value: pulsar+ssl://stream.dev.admin.graal.systems:6651-->
<#--            - name: PULSAR_TOPIC-->
<#--              value: admin/metadata/lineage-->
<#--            - name: PULSAR_AUTH_TOKEN-->
<#--              value: ${PULSAR_AUTH_TOKEN}-->
<#--            - name : GRAAL_TENANT-->
<#--              value: ${tenant.id}-->
<#--            - name : GRAAL_PROJECT-->
<#--              value: ${job.projectId}-->
<#--            - name : GRAAL_JOB-->
<#--              value: ${job.id}-->
<#--            - name : GRAAL_RUN-->
<#--              value: ${run.id}-->
        - name: ${key}-driver
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=(jobType == "spark" || jobType == "dbt" || jobType == "dask" || jobType == "ray" || jobType == "sas" || jobType == "knime" || jobType == "airflow" || jobType == "hadoop-assess" || jobType == "dlt" || jobType == "dbmate" || distributed?? || jobType == "flink" || (["spring-batch", "spring-cloud-data-flow", "akka-data-pipeline", "beam", "pulsar", "apachehadoop", "apachemapreduce", "apachesqoop", "hive", "docker", "hdfs-copy", "iceberg-migration", "compare", "kafka-mirror"]?seq_contains(jobType) && jobType != "docker"))/></@indent>
<#if jobType == "docker">
<#-- docker: the image entrypoint, or `command` (the user's program, in THEIR image, executed
     by design); the job and run parameters as positional arguments. Values escaped for
     YAML (`?json_string`): a line break injects nothing into the manifest. -->
<#-- 2026-10-21 (ADR 0083, L1 no. 5): before `command`, the POSIX fragment of the job secrets exposes them as
     environment variables, as for python, bash, dbt and the JVM (a customer image reads its
     environment, not /workspace/secrets). Without `command`, the image entrypoint does not receive them. -->
<#if job.options.command?has_content>
<#assign dockerScript><#include "secrets.env.sh.ftl">
${job.options.command}</#assign>
          command:
            - "/bin/sh"
            - "-c"
            - "${dockerScript?json_string}"
            - "graal-docker"
</#if>
<#assign dockerArgs = (job.parameters![]) + (run.parameters![])>
<#if dockerArgs?has_content>
          args:
<#list dockerArgs as parameter>
            - "${parameter?json_string}"
</#list>
</#if>
<#else>
          args:
            - /bin/run.sh
</#if>
<#-- The container's instance type: that of the job, or, for distributed training, that of
     EACH member (DistributedTraining: workers, then master/server/scheduler, then instanceType). -->
<#assign podInstanceType = ((distributed.instanceType)!job.options.instanceType)>
          resources:
            limits:
              cpu: ${instanceTypes[podInstanceType].cpus?c}
              memory: ${instanceTypes[podInstanceType].memory.toMegabytes()?c + 'M'}
<#if gpu??>
              <#-- An extended resource cannot be oversubscribed: the limit equals the request. -->
              "${gpu.resource?json_string}": ${gpu.count?c}
</#if>
            requests:
              cpu: ${instanceTypes[podInstanceType].cpus?c}
              memory: ${instanceTypes[podInstanceType].memory.toMegabytes()?c + 'M'}
          volumeMounts:
<#if jobType != "docker">
            - name: run-command-volume
              mountPath: /bin/run.sh
              subPath: run.sh
              readOnly: true
</#if>
<#--            - name: core-site-volume-->
<#--              mountPath: /etc/hadoop/conf/core-site.xml-->
<#--              readOnly: true-->
<#--              subPath: core-site.xml-->
<#--            - name: yarn-site-volume-->
<#--              mountPath: /etc/hadoop/conf/yarn-site.xml-->
<#--              readOnly: true-->
<#--              subPath: yarn-site.xml-->
<#--            - name: mapred-site-volume-->
<#--              mountPath: /etc/hadoop/conf/mapred-site.xml-->
<#--              readOnly: true-->
<#--              subPath: mapred-site.xml-->
            <#if jobType == "spark">
            - name: spark-log4j-volume
              mountPath: /opt/spark/conf/log4j.properties
              readOnly: true
              subPath: log4j.properties
            - name: spark-log4j2-volume
              mountPath: /opt/spark/conf/log4j2.properties
              readOnly: true
              subPath: log4j2.properties
            </#if>
            <#if jobType == "sas" && ((sasRun.inline)!true)>
            - name: run-command-volume
              mountPath: /etc/graal-sas/program.sas
              subPath: program.sas
              readOnly: true
            </#if>
            <#if jobType == "database-migration">
            - name: liquibase-volume
              mountPath: /liquibase/liquibase.properties
              readOnly: true
              subPath: liquibase.properties
            - name: liquibase-volume
              mountPath: /liquibase/changelog.csv
              readOnly: true
              subPath: changelog.csv
            </#if>
            <#if jobType == "ray" || distributed??>
            - name: dshm
              mountPath: /dev/shm
            </#if>
            - name: podinfo
              mountPath: /etc/podinfo
            - name: tmp-volume
              mountPath: /tmp
            - name: workspace-volume
              mountPath: /workspace
            <#-- ADR 0114, K1: the cache (renewed by the krb5-renew sidecar) and krb5.conf, READ-ONLY. MIT 1.20 and
                 1.21 read the TGT from it without storing service tickets there (kvno,
                 gss_init_sec_context: measured on 2026-11-22); the keytab is never there. -->
            <#if kerberos?? && runCredentialsSecret??>
<@krb5.mount pad="            "/>
            </#if>
            <#-- ADR 0112: the OAuth tokens obtained by connection-token, read-only (exported by secrets.env.sh.ftl). -->
            <#if connectionBindings?? && (connectionBindings.tokens![])?has_content && runCredentialsSecret??>
            - name: connection-tokens
              mountPath: "${connectionBindings.tokensMountPath?j_string}"
              readOnly: true
            </#if>
            <#-- ADR 0109: the files of bound connections (certificate of a managed warehouse), read-only. -->
            <#if connectionBindings?? && connectionBindings.files?has_content && runCredentialsSecret??>
            - name: connection-files
              mountPath: "${connectionBindings.mountPath?j_string}"
              readOnly: true
            </#if>
      <#if metadataServiceLocalIp??>
          hostAliases:
            - ip: "${metadataServiceLocalIp?json_string}"
              hostnames:
              - "metadata.local"
      </#if>
          env:
            <#-- Unbuffered Python output: on a pipe, python buffers stdout in blocks of several KiB and
                 the run log arrived in bursts, or only at exit. Set before the user's variables:
                 theirs wins (the last occurrence takes precedence). -->
            - name: "PYTHONUNBUFFERED"
              value: "1"
        <@cpuenv.env pad="            " cpus=instanceTypes[podInstanceType].cpus/>
        <#-- F9.8 (ADR 0053): OTEL_* and TRACEPARENT of the launch; a key set by the user wins (RunTelemetry). -->
        <@otelenv.env pad="            "/>
        <#if job.options.env?has_content>
          <#list job.options.env?keys as key>
            <#-- USER values: quoted and escaped, otherwise a line break injects YAML (e.g. a secretKeyRef to the Secret of another run). Security review of 2026-09-28. -->
            - name: "${key?json_string}"
              value: "${job.options.env[key]?json_string}"
          </#list>
        </#if>
<#if connectionBindings??>
            <#-- ADR 0109: the PLAIN values of BOUND connections (host, port, API URL, path of a mounted file),
                 AFTER options.env (a binding wins; JobManager already rejects a name set on both sides) and BEFORE any
                 variable read from a Secret (review of 2026-11-05); escaped $ → $$: Kubernetes never expands a
                 $(NAME) coming from a connection. Values through ?j_string: ?json_string writes "\/" at the start of a
                 path, which SnakeYAML rejects in a quoted string. -->
<#list connectionBindings.env as bindingEnv>
            - name: "${bindingEnv.name?json_string}"
              value: "${bindingEnv.value?j_string?replace("$", "$$")}"
</#list>
</#if>
      <#if videoBrokerServiceLocalIp??>
            - name: VIDEO_BROKER_IP
              value: "${videoBrokerServiceLocalIp?json_string}"
      </#if>
<#if jobType == "database-migration" && runCredentialsSecret??>
            <#-- Database migration (2026-10-02): the password of the target database (Liquibase reads it from
                 LIQUIBASE_COMMAND_PASSWORD), the identity that publishes the changelog, and the git password,
                 through the run's Secret (ADR 0025) — they were in plain text in the run's ConfigMaps. -->
            - name: LIQUIBASE_COMMAND_PASSWORD
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_DATABASE_PASSWORD } }
            - name: GRAAL_IDENTITY_ID
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_IDENTITY_ID } }
            - name: GRAAL_IDENTITY_SECRET
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_IDENTITY_SECRET } }
            - name: GRAAL_GIT_PASSWORD
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_GIT_PASSWORD, optional: true } }
</#if>
<#if jobType == "sas" && runCredentialsSecret?? && ((sasRun.gitPassword)!false)>
            <#-- SAS project in a private git repository (2026-10-19): the password, sealed in the job, opened at
                 launch for the run's Secret only (ADR 0025); graal-sas reads it from GRAAL_GIT_PASSWORD. -->
            - name: GRAAL_GIT_PASSWORD
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_GIT_PASSWORD } }
</#if>
<#if lowcodeS3?? && runCredentialsSecret??>
            <#-- fix/lowcode-definition (2026-09-29): the generated low-code reads its S3 credentials
                from the environment (lowcode/, rule 10), never a literal. They come from the bucket's
                secret, through the run's Secret (ADR 0025, update of 2026-09-29). Same path, since
                2026-10-19, for an apachehadoop / apachemapreduce / apachesqoop run that names an s3a://<bucket>
                (HadoopS3Access): S3A reads them from the environment (EnvironmentVariableCredentialsProvider); and for
                a sas run that publishes (output) or names an S3 LIBNAME without keys (SasRunModel): s3fs reads them alike. -->
            - name: AWS_ACCESS_KEY_ID
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: LOWCODE_S3_ACCESS_KEY_ID } }
            - name: AWS_SECRET_ACCESS_KEY
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: LOWCODE_S3_SECRET_ACCESS_KEY } }
            - name: AWS_ENDPOINT_URL
              value: "${(lowcodeS3Endpoint!'')?json_string}"
</#if>
<#if lowcodeSecrets?? && runCredentialsSecret??>
            <#-- Debt 34 (2026-10-02): the SQL password and SAS token of a low-code DAG are
                 ${r"${secret:<id>}"} references; the generated code reads LOWCODE_SECRET_<ID>, set here from
                 the run's Secret (LowCodeSecrets). The names come from validated ids ([A-Z0-9_]). -->
<#list lowcodeSecrets as secretEnv>
            - name: ${secretEnv}
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: ${secretEnv} } }
</#list>
</#if>
<#if connectionBindings??>
            <#-- ADR 0109: the connections BOUND to the job. Set AFTER options.env (a binding wins; JobManager already
                 rejects a name set on both sides). Plain: what is not secret (host, port, API URL, path of a
                 mounted file); through secretKeyRef of the run's Secret: password, token, keys, DSN. Names validated on
                 write ([A-Z][A-Z0-9_]*), quoted all the same. Values through ?j_string: ?json_string writes "\/" at the
                 start of a path, which SnakeYAML rejects in a quoted string. -->
<#-- The plain values of bindings are set higher up, before any reference to a Secret. -->
<#if runCredentialsSecret??>
<#list connectionBindings.secretEnv as bindingSecret>
            - name: "${bindingSecret.name?json_string}"
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: "${bindingSecret.key?json_string}" } }
</#list>
</#if>
</#if>
<#if connectionProbe?? && (connectionProbe.secretEnv!'')?has_content && runCredentialsSecret??>
            <#-- Test of an http connection by a run (ADR 0071, addendum of 2026-11-04): the connection secret,
                 read by the platform probe (connection-probe.run.sh.ftl) and by it alone. -->
            - name: ${connectionProbe.secretEnv}
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: ${connectionProbe.secretEnv} } }
</#if>
<#if yarnNode?? && runCredentialsSecret??>
            <#-- YARN bridge, distributed mode (ADR 0054, phase 2): this pod is the emulated NodeManager that hosts
                 the ApplicationMaster; registration token and NMTokens key of THE APPLICATION through the run's Secret. -->
            - name: POD_IP
              valueFrom: { fieldRef: { fieldPath: status.podIP } }
            - name: GRAAL_YARN_APPLICATION_ID
              value: "${yarnNode.applicationId?json_string}"
            - name: GRAAL_YARN_BRIDGE_URL
              value: "${yarnNode.bridgeUrl?json_string}"
            - name: GRAAL_YARN_SCHEDULER_ADDRESS
              value: "${yarnNode.schedulerAddress?json_string}"
            - name: GRAAL_YARN_NM_TOKEN
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_YARN_NM_TOKEN } }
            - name: GRAAL_YARN_NM_KEY
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_YARN_NM_KEY } }
</#if>
            - name: GRAAL_TENANT
              value: "${tenant.id?json_string}"
            - name: GRAAL_BRIDGE
              value: "${(job.bridgeId!'')?json_string}"
            - name: GRAAL_PROJECT
              value: "${job.projectId?json_string}"
            - name: GRAAL_JOB
              value: "${job.id?json_string}"
            - name: GRAAL_RUN
              value: "${run.id?json_string}"
<#if logicalDate??>
            <#-- LOGICAL date of the run (backfill; 2026-10-06): ISO-8601 read back as an Instant
                 in Java (LogicalDate), quoted here. Absent from a run started by hand. -->
            - name: GRAAL_LOGICAL_DATE
              value: "${logicalDate?json_string}"
</#if>
<#if attempt??>
            <#-- Attempt of a workflow step (retry, 2026-10-10): integer 1-99 (RunAttempt). -->
            - name: GRAAL_ATTEMPT
              value: "${attempt?c}"
</#if>
<#if workflowRunId??>
            - name: GRAAL_WORKFLOW_RUN
              value: "${workflowRunId?json_string}"
</#if>
<#if workflowParameters??>
            <#-- Workflow run parameters (lot L2, 2026-10-21): bounded JSON object (RunAttempt), quoted. -->
            - name: GRAAL_WORKFLOW_PARAMETERS
              value: "${workflowParameters?json_string}"
</#if>
<#if triggerId??>
            <#-- Event trigger (2026-10-10, F3.11): identifier and event (bounded JSON, quoted). -->
            - name: GRAAL_TRIGGER
              value: "${triggerId?json_string}"
</#if>
<#if triggerEvent??>
            - name: GRAAL_TRIGGER_EVENT
              value: "${triggerEvent?json_string}"
</#if>
            - name: HADOOP_CONF_DIR
              value: /etc/hadoop/conf
            - name: NODE_NAME
              valueFrom:
                fieldRef:
                  fieldPath: spec.nodeName
            - name: POD_NAME
              valueFrom:
                fieldRef:
                  fieldPath: metadata.name
<#--            - name: POD_NAMESPACE-->
<#--              valueFrom:-->
<#--                fieldRef:-->
<#--                  fieldPath: metadata.namespace-->
            - name: POD_IP
              valueFrom:
                fieldRef:
                  fieldPath: status.podIP
            <#if kerberos?? && runCredentialsSecret??>
            <#-- Kerberos (ADR 0105 H1, ADR 0114 K1): the ticket cache (MIT, Python; Hadoop reads it through KRB5CCNAME) and
                 krb5.conf — the MIT tools read KRB5_CONFIG, the JVM java.security.krb5.conf, set by
                 JDK_JAVA_OPTIONS (`java` launcher only) unless the user already sets that variable. -->
<@krb5.env pad="            " javaOptions=!((job.options.env['JDK_JAVA_OPTIONS'])??)/>
            </#if>
            <#if jobType == "spark">
            - name: SPARK_HOME
              value: /opt/spark
            </#if>
            <#if sparkDistributed?? && runCredentialsSecret??>
            <#-- Distributed Spark (2026-10-10, ADR 0047): the RUN's spark.authenticate secret, read by
                Spark from _SPARK_AUTH_SECRET (never on the command line). Bounded exception to rule 9:
                a single key, generated for this run, shared only by its master, workers and driver. -->
            - name: _SPARK_AUTH_SECRET
              valueFrom:
                secretKeyRef:
                  name: ${runCredentialsSecret}
                  key: ${sparkDistributed.authSecretKey}
            </#if>
            <#if jobType == "flink">
            - name: FLINK_HOME
              value: /opt/flink
            </#if>
<#-- S6: the image comes from RuntimeImageResolver (type -> image, GRAAL_RUNTIME_IMAGE_*), never from the
     template nor from Docker Hub. The legacy -gpu suffix is applied by the resolver. -->
          image: ${image}
          imagePullPolicy: IfNotPresent
<#-- S3: no more imagePullSecrets. It pointed to a `${job.id}-s` Secret created per job in the
     execution namespace — but `graal-run` must receive NO Secret, this is the decision that
     protects against user code that would go and read the keys. The runtime images live in the
     PUBLIC Harbor project `graal-runtime` and are pulled anonymously.
     Lot L1 (ADR 0083): an image from a PRIVATE registry of the tenant (tenant allowlist) is pulled with
     `runnerImagePullSecret` = `<run-key>-pull`, the ONLY pull Secret that graal-api creates (owned by
     the Job, never a credential carried by the job); the adapter puts it in the model. -->
<#if runnerImagePullSecret?has_content>
      imagePullSecrets:
      - name: ${runnerImagePullSecret}
</#if>
