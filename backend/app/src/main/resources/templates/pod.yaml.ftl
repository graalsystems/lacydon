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
<#import "_otel-env.ftl" as otelenv>
<#import "_cpu-env.ftl" as cpuenv>
<#-- ADR 0083, lot L0: the user's labels, selectors and tolerations through labels.ftl (reserved
     keys discarded, values quoted and escaped). -->
<#import "labels.ftl" as labels>
<#--
 The pod of a CONTINUOUS docker job (continuous.job.deployment.yaml.ftl), aligned on 2026-11-25 with the
 docker branch of job.yaml.ftl. deployContinuousJob() only accepts `docker`: the branches of the other types
 (spark, dask, hadoop, database-migration…), which could not be reached, are removed.

 What changes, and why (the template could not run in graal-run, PSA restricted):
   - pod securityContext (runAsNonRoot, UID 10001 FORCED as for a one-off docker job: the image is the
     project's, its user is unknown; fsGroup, seccomp RuntimeDefault) and of EACH container
     (allowPrivilegeEscalation false, drop ALL) — the `<key>-driver` container had none;
   - no more `kubeconfig` init container nor `reaper` sidecar (removed from job.yaml.ftl in S6): they read the
     ServiceAccount token, which is no longer mounted (#931). The reaper signaled the end of the main
     container to the sidecars (the `graveyard` volume); there is no sidecar anymore (`metrics` has been
     disabled since S3, as in job.yaml.ftl), and a Deployment does not "finish": stopping it means the API
     deleting the Deployment (PATCH of the run → cleanForRun, by labels; Secrets, Service and Ingress owned
     by it);
   - no more KUBECONFIG, SERVICE_ACCOUNT_NAME, KUBERNETES_TRUST_CERTIFICATES: nothing produces them anymore;
   - the program: the job's `command` (preceded by the POSIX secrets fragment), otherwise the image
     entrypoint, and the parameters as arguments — like job.yaml.ftl. Before, `args: /bin/run.sh` passed the
     script to the image ENTRYPOINT;
   - `pull-secrets-and-files` only with an identity (without it, it waited for keys absent from the run
   Secret).
 No Kerberos fragment (_kerberos.ftl): a continuous job that lists a kerberized connection is rejected with
 400 (KerberosConnections: a recreated Deployment would redo its kinit endlessly). No bound connections
 either (explicit refusal, KubernetesJobSchedulerAdapter), nor preliminary steps (JobManager#checkInitSteps).
-->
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
    app: "${key?json_string}-continuous-job"
    type: docker
    <#if job.metadata.any()['labels']?has_content>
      <#list job.metadata.any()['labels'] as k, v>
    <#if labels.isUserLabel(k)>
    "${k?json_string}": "${labels.text(v)?json_string}"
    </#if>
      </#list>
    </#if>
spec:
  <#-- Like job.yaml.ftl: the platform account, token not mounted. Nothing creates `<job>-sa` anymore (#926), and
       user code has nothing to ask the apiserver (2026-11-25). -->
  serviceAccountName: ${runnerServiceAccount!"graal-runner"}
  automountServiceAccountToken: false
  <#-- The PROJECT's image: its user is unknown (often root), the UID is FORCED (10001), as for a one-off docker
       job (job.yaml.ftl). -->
  <@indent count=2><@securitycontext.podSecurityContext runAsUser=true/></@indent>
  restartPolicy: Always
<#if runHostAliases?has_content || metadataServiceLocalIp??>
  <#-- POD field (it was under the container, where the apiserver ignores it). Pinned `http` connections
       (DataConnection#address) and metadata service of a device. -->
  hostAliases:
<#list (runHostAliases![]) as alias>
    - ip: "${alias.ip?json_string}"
      hostnames:
        - "${alias.host?json_string}"
</#list>
<#if metadataServiceLocalIp??>
    - ip: "${metadataServiceLocalIp?json_string}"
      hostnames:
        - "metadata.local"
</#if>
</#if>
  <#if job.metadata.any()['affinity']?has_content>
  nodeSelector:
    <#list job.metadata.any()['affinity'] as k, v>
    "${k?json_string}": "${labels.text(v)?json_string}"
    </#list>
  </#if>
  <#if job.metadata.any()['toleration']?has_content>
  tolerations:
    <#list job.metadata.any()['toleration'] as k, v>
    - effect: "NoSchedule"
      key: "${k?json_string}"
      operator: "Equal"
      value: "${labels.text(v)?json_string}"
    </#list>
  </#if>
  volumes:
    - name: workspace-volume
      emptyDir: {}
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
  initContainers:
<#-- S6 (job.yaml.ftl): `pull-secrets-and-files` calls the API back with the job's IDENTITY; without identity,
     nothing to ask the API. -->
<#if identity??>
<@indent count=4>
<#include "pull-secrets-and-files.yaml.ftl">
</@indent>
</#if>
<#-- The job libraries (prepare-s3…), rendered by enrichWithInitContainers. -->
<#if initContainers?has_content>
<@indent count=4>
${initContainers}
</@indent>
</#if>
  containers:
    - name: ${key}-driver
      <@indent count=6><@securitycontext.containerSecurityContext/></@indent>
<#-- Like job.yaml.ftl: `command` is the user's program, in THEIR image, executed by design,
     preceded by the POSIX fragment of the job secrets; without `command`, the image entrypoint. The job and
     run parameters as positional arguments. Values escaped for YAML (`?json_string`). -->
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
      resources:
        limits:
          cpu: ${instanceTypes[job.options.instanceType].cpus?c}
          memory: ${instanceTypes[job.options.instanceType].memory.toMegabytes()?c + 'M'}
        requests:
          cpu: ${instanceTypes[job.options.instanceType].cpus?c}
          memory: ${instanceTypes[job.options.instanceType].memory.toMegabytes()?c + 'M'}
<#if (job.options.port!"")?has_content>
      ports:
        - containerPort: ${job.options.port}
</#if>
      volumeMounts:
        - name: podinfo
          mountPath: /etc/podinfo
        - name: tmp-volume
          mountPath: /tmp
        - name: workspace-volume
          mountPath: /workspace
      env:
        <#-- Unbuffered Python output (job.yaml.ftl); the user's variable wins (last occurrence). -->
        - name: "PYTHONUNBUFFERED"
          value: "1"
    <@cpuenv.env pad="        " cpus=instanceTypes[job.options.instanceType].cpus/>
    <@otelenv.env pad="        "/>
    <#if job.options.env?has_content>
      <#list job.options.env?keys as k>
        <#-- USER values: quoted and escaped, otherwise a line break injects YAML (e.g. a secretKeyRef to the Secret of another run). Security review of 2026-09-28. -->
        - name: "${k?json_string}"
          value: "${job.options.env[k]?json_string}"
      </#list>
    </#if>
  <#if videoBrokerServiceLocalIp??>
        - name: VIDEO_BROKER_IP
          value: "${videoBrokerServiceLocalIp?json_string}"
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
        - name: NODE_NAME
          valueFrom:
            fieldRef:
              fieldPath: spec.nodeName
        - name: POD_NAME
          valueFrom:
            fieldRef:
              fieldPath: metadata.name
        - name: POD_IP
          valueFrom:
            fieldRef:
              fieldPath: status.podIP
<#-- S6: the image comes from RuntimeImageResolver (for docker: that of the job, allowlists checked), like job.yaml.ftl. -->
      image: ${image}
      imagePullPolicy: IfNotPresent
<#-- Lot L1 (ADR 0083): the only pull Secret is `<run-key>-pull`, created by graal-api (owned by the
     Deployment) when the image is not in the public `graal-runtime` project; a public image lists none. -->
  <#if runnerImagePullSecret?has_content>
  imagePullSecrets:
    - name: ${runnerImagePullSecret}
  </#if>
