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
<#-- ADR 0083, lot L0 : labels, selecteurs et tolerances de l'utilisateur par labels.ftl (cles
     reservees ecartees, valeurs entre guillemets et echappees). -->
<#import "labels.ftl" as labels>
<#--
 Le pod d'un job docker CONTINU (continuous.job.deployment.yaml.ftl), aligné le 2026-11-25 sur la branche docker de
 job.yaml.ftl. deployContinuousJob() n'accepte que `docker` : les branches des autres types (spark, dask, hadoop,
 database-migration…), qui ne pouvaient pas être atteintes, sont retirées.

 Ce qui change, et pourquoi (le gabarit ne pouvait pas tourner dans graal-run, PSA restricted) :
   - securityContext du pod (runAsNonRoot, UID 10001 IMPOSÉ comme pour un job docker ponctuel : l'image est celle du
     projet, son utilisateur est inconnu ; fsGroup, seccomp RuntimeDefault) et de CHAQUE conteneur
     (allowPrivilegeEscalation false, drop ALL) — le conteneur `<clé>-driver` n'en avait aucun ;
   - plus d'init-container `kubeconfig` ni de sidecar `reaper` (retirés de job.yaml.ftl en S6) : ils lisaient le jeton
     du ServiceAccount, qui n'est plus monté (#931). Le reaper signalait la fin du conteneur principal aux sidecars (le
     volume `graveyard`) ; il n'y a plus de sidecar (`metrics` est coupé depuis S3, comme dans job.yaml.ftl), et un
     Deployment ne « finit » pas : son arrêt est la suppression du Deployment par l'API (PATCH du run → cleanForRun,
     par labels ; Secrets, Service et Ingress possédés par lui) ;
   - plus de KUBECONFIG, SERVICE_ACCOUNT_NAME, KUBERNETES_TRUST_CERTIFICATES : rien ne les produit plus ;
   - le programme : `command` du job (précédé du fragment POSIX des secrets), sinon l'entrée de l'image, et les
     paramètres en arguments — comme job.yaml.ftl. Avant, `args: /bin/run.sh` passait le script à l'ENTRÉE de l'image ;
   - `pull-secrets-and-files` seulement avec une identité (sans elle, il attendait des clés absentes du Secret du run).
 Pas de fragment Kerberos (_kerberos.ftl) : un job continu qui cite une connexion kerbérisée est refusé en 400
 (KerberosConnections : un Deployment recréé referait son kinit sans fin). Ni connexions liées (refus nommé,
 KubernetesJobSchedulerAdapter), ni étapes préalables (JobManager#checkInitSteps).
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
  <#-- Comme job.yaml.ftl : le compte de la plateforme, jeton non monté. Plus rien ne crée `<job>-sa` (#926), et un
       code d'utilisateur n'a rien à demander à l'apiserver (2026-11-25). -->
  serviceAccountName: ${runnerServiceAccount!"graal-runner"}
  automountServiceAccountToken: false
  <#-- L'image du PROJET : son utilisateur est inconnu (souvent root), l'UID est IMPOSÉ (10001), comme pour un job docker
       ponctuel (job.yaml.ftl). -->
  <@indent count=2><@securitycontext.podSecurityContext runAsUser=true/></@indent>
  restartPolicy: Always
<#if runHostAliases?has_content || metadataServiceLocalIp??>
  <#-- Champ du POD (il était sous le conteneur, où l'apiserver l'ignore). Connexions `http` épinglées
       (DataConnection#address) et service de métadonnées d'un device. -->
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
<#-- S6 (job.yaml.ftl) : `pull-secrets-and-files` rappelle l'API avec l'IDENTITE du job ; sans identité, rien à
     demander à l'API. -->
<#if identity??>
<@indent count=4>
<#include "pull-secrets-and-files.yaml.ftl">
</@indent>
</#if>
<#-- Les bibliothèques du job (prepare-s3…), rendues par enrichWithInitContainers. -->
<#if initContainers?has_content>
<@indent count=4>
${initContainers}
</@indent>
</#if>
  containers:
    - name: ${key}-driver
      <@indent count=6><@securitycontext.containerSecurityContext/></@indent>
<#-- Comme job.yaml.ftl : `command` est le programme de l'utilisateur, dans SON image, exécuté par conception,
     précédé du fragment POSIX des secrets du job ; sans `command`, l'entrée de l'image. Les paramètres du job et du
     run en arguments positionnels. Valeurs échappées pour YAML (`?json_string`). -->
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
        <#-- Sortie Python non tamponnée (job.yaml.ftl) ; la variable de l'utilisateur gagne (dernière occurrence). -->
        - name: "PYTHONUNBUFFERED"
          value: "1"
    <@cpuenv.env pad="        " cpus=instanceTypes[job.options.instanceType].cpus/>
    <@otelenv.env pad="        "/>
    <#if job.options.env?has_content>
      <#list job.options.env?keys as k>
        <#-- Valeurs UTILISATEUR : entre guillemets et échappées, sinon un saut de ligne injecte du YAML (ex. un secretKeyRef vers le Secret d'un autre run). Revue sécurité du 2026-09-28. -->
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
<#-- S6 : l'image vient du RuntimeImageResolver (pour docker : celle du job, allowlists vérifiées), comme job.yaml.ftl. -->
      image: ${image}
      imagePullPolicy: IfNotPresent
<#-- Lot L1 (ADR 0083) : le seul Secret de pull est `<cle-du-run>-pull`, cree par graal-api (possede par le
     Deployment) quand l'image n'est pas dans le projet public `graal-runtime` ; une image publique n'en cite aucun. -->
  <#if runnerImagePullSecret?has_content>
  imagePullSecrets:
    - name: ${runnerImagePullSecret}
  </#if>
