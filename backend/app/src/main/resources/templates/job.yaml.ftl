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
<#-- C4 : `jobType` est le nom JSON (@JsonTypeName) des options du job : spark, python,
     database-migration... Pose par KubernetesJobSchedulerAdapter (TemplateTypes), il remplace le
     nom de classe Java, qui changeait avec le paquet sans que le compilateur le voie. -->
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
<#-- Ray réparti : le label `type` est posé par le bloc `distributed??` plus bas (une clé en double fait refuser le Job). -->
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
<#-- Lot L04 (2026-10-10) : types JVM, flux, Hadoop et docker du registre §0. -->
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
<#-- ADR 0048 : UN Job indexé de `pods` pods (l'index 0 coordonne). Complete quand TOUS les index le
     sont ; Failed au premier pod en échec (backoffLimit 0) : un run échoue si un membre échoue, et il
     est relançable (ADR 0018). maxRetries ne recrée pas un membre : le rendez-vous serait rompu. -->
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
  <#-- Un programme SAS en ERROR (2) ou hors liste (3) ne se corrige pas en le relançant : le Job échoue
       aussitôt, même avec max_retries > 0. Une panne du moteur (1) ou un OOM (137) gardent les essais. -->
      - action: FailJob
        onExitCodes:
          containerName: ${key}-driver
          operator: In
          values: [2, 3]
</#if>
<#if kerberos?? && runCredentialsSecret??>
<#-- ADR 0114, K1 : une panne Kerberos qui ne se corrige pas en relançant (kinit sort en 3) échoue le Job aussitôt. -->
<@krb5.failurePolicyRule pad="      "/>
</#if>
  activeDeadlineSeconds: ${job.timeoutSeconds?c}
<#-- Revue sécurité de K4 (2026-11-25) : le run d'un TEST de connexion (sa keytab ou le secret de la sonde au Secret du
     run, parti avec le Job par ownerReference) ne vit pas une heure après sa fin. graal-api le supprime dès le résultat
     lu (ConnectionTestRunManager#stop) ; ce TTL ne sert que si personne ne l'a fait. -->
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
<#-- S3 : le ServiceAccount est FOURNI par la plateforme, il n'est plus cree par job.
     `${job.id}-sa` demandait un SA par job, que le Role `graal-scheduler` interdit justement de
     creer (`dev/keycloak/README.md`, verbes Kubernetes) : le pod n'aurait jamais demarre. Et le
     jeton d'API n'est pas monte — un job utilisateur n'a rien a demander a l'apiserver. -->
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
<#if runHostAliases?has_content>
      <#-- Connexions `http` épinglées (2026-10-27, DataConnection#address) : le nom de base_url résolu dans le pod
           vers l'adresse déclarée ; l'egress /32 correspondant est dans la NetworkPolicy du run. -->
      hostAliases:
<#list runHostAliases as alias>
        - ip: "${alias.ip?json_string}"
          hostnames:
            - "${alias.host?json_string}"
</#list>
</#if>
<#-- docker : l'image du PROJET. Son utilisateur est inconnu (souvent root) : l'UID est IMPOSÉ (10001),
     runAsNonRoot ferait sinon refuser un conteneur root par le kubelet — panne visible, mais évitable. -->
      <@indent count=6><@securitycontext.podSecurityContext runAsUser=(jobType == "docker")/></@indent>
      restartPolicy: Never
<#if distributed??>
      <#-- Le nom DNS stable de chaque pod : <clé>-job-<index>.<service>.<ns>.svc (Service headless). -->
      subdomain: ${distributed.service}
</#if>
<#-- F4.3 (lot L05) : un pod GPU va sur les nœuds que DÉCLARE son infrastructure (metadata.gpu :
     GpuScheduling), jamais sur un label codé en dur. Valeurs de l'administrateur, échappées quand même. -->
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
<#-- Un job docker n'a pas de run.sh (son image, ou `command` en ligne) : ni ConfigMap ni volume (2026-11-25). -->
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
        <#-- Ray local (D1, v1.1) : son magasin d'objets vit dans /dev/shm, que le runtime de conteneurs
             limite à 64 Mio. Un emptyDir en mémoire, borné à la taille du magasin (LocalRuntimeMode),
             compté dans la limite mémoire du conteneur. -->
        - name: dshm
          emptyDir:
            medium: Memory
            sizeLimit: ${localRuntime.shmMb?c}Mi
        </#if>
        <#if distributed??>
        <#-- /dev/shm en mémoire (DataLoader de PyTorch, magasins partagés), borné, compté dans la limite. -->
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
        <#-- L'aide GIT_ASKPASS (mot de passe git) vit en mémoire, montée dans l'init-container git-clone SEUL. -->
        - name: git-askpass
          emptyDir:
            medium: Memory
            sizeLimit: 1Mi
        </#if>
        <#if kerberos?? && runCredentialsSecret??>
        <#-- Kerberos (ADR 0105 H1, ADR 0114 K1) : le cache du ticket et le krb5.conf du run, en mémoire, bornés ; la
             keytab, elle, ne vit que dans le second volume, monté dans l'init-container kinit et le sidecar krb5-renew. -->
<@krb5.volumes pad="        "/>
        </#if>
        <#if connectionBindings?? && (connectionBindings.tokens![])?has_content && runCredentialsSecret??>
        <#-- ADR 0112 : les jetons OAuth des connexions liées, écrits par l'init-container connection-token, en mémoire
             et bornés ; le conteneur principal les monte en lecture seule. Ni secret client ni assertion n'y passent. -->
        - name: connection-tokens
          emptyDir:
            medium: Memory
            sizeLimit: 1Mi
        </#if>
        <#if connectionBindings?? && connectionBindings.files?has_content && runCredentialsSecret??>
        <#-- ADR 0109 : les SEULES clés `binding.*` des fichiers d'une liaison (items), jamais tout le Secret du run.
             Un certificat (pas une clé privée) : lisible par l'utilisateur du conteneur (0444). -->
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
<#-- S6 : `pull-secrets-and-files` rappelle l'API avec l'IDENTITE du job (client Keycloak). Sans
     identite, un job n'a rien a demander a l'API : pas d'init-container. L'init `kubeconfig` est
     retire : il lisait le jeton du ServiceAccount — qui n'est plus monte — pour un compte
     (`graal-runner`) qui n'a aucun droit ; il ne pouvait plus produire qu'un kubeconfig vide. -->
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
          <#-- SEC-5 (2026-10-06) : utilisateur hadoop (métadonnée du job) et identifiant de job hadoop
               (option) arrivent par l'environnement ; le script est fixe. -->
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
<#-- Contre-revue du 2026-10-24 (C) : les clés du datalake ne sont plus dans la spec du pod — le Secret du
     run (`datalakeS3Secret`, jamais posé pour un cluster du locataire), par secretKeyRef. -->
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
<#-- ADR 0101 : identifiants TEMPORAIRES bornés au staging du job (lecture) ; aws-cli lit le jeton de session. -->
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
<#-- L12 (2026-10-10, ADR 0052) : l'init-container « sas-code » est RETIRÉ. Il appelait /api/v1/code pour
     transpiler le programme en Java, le compilait par javac dans le pod et « réparait » un échec en ajoutant
     une accolade. Le programme arrive maintenant tel quel par la ConfigMap du run (program.sas), et graal-sas
     l'interprète dans le conteneur principal. -->
<@indent count=8>
  <#include "low-code.yaml.ftl">
</@indent>
<#if kerberos?? && runCredentialsSecret??>
<#-- Kerberos (ADR 0105 H1, ADR 0114 K1) : le premier ticket (init-container kinit, seul lecteur de la keytab du Secret du
     run) puis le sidecar NATIF krb5-renew qui le renouvelle depuis la keytab ; le conteneur principal attend un TGT
     valide (startupProbe du sidecar) et ne monte que le cache, en lecture seule. Fragments : _kerberos.ftl. -->
<@krb5.initContainers pad="        " secret=runCredentialsSecret/>
</#if>
<#if connectionBindings?? && (connectionBindings.tokens![])?has_content && runCredentialsSecret??>
<#-- ADR 0112 : le jeton OAuth de chaque connexion http LIÉE, obtenu ICI, par la plateforme : le secret client ou
     l'assertion signée par graal-api (clé `token.<P>` du Secret du run, secretKeyRef) n'est lu que par ce conteneur.
     Le script est FIXE (connection-token.sh, inclus sans interpolation) ; tout arrive par l'environnement. Sortie
     réseau : l'hôte de token_url, ouvert comme base_url (RunConnections). -->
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
<#-- Revue du 2026-11-05 : Kubernetes développe $(NOM) dans un `value` à partir des variables DÉJÀ déclarées. Toutes
     les valeurs en clair d'abord, échappées ($ → $$, rendu littéral), puis, seulement ensuite, les preuves du Secret
     du run : un `scope=$(GRAAL_OAUTH_0_PROOF)` d'une liaison ne lit jamais la preuve d'une autre. -->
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
<#-- ADR 0110 et 0118 : le dépôt git d'un job dlt, dbmate ou dbt (modèle gitClone), cloné par la PLATEFORME (image dlt, qui porte git) dans /workspace/repo
     (emptyDir), en profondeur 1. Ce conteneur est le SEUL porteur de GRAAL_GIT_PASSWORD (Secret du run,
     secretKeyRef), remis à git par un GIT_ASKPASS qui le lit dans l'environnement : jamais dans une URL, ni dans
     .git/config, ni sur une ligne de commande. Le script est FIXE ; URL (https, sans identifiant : DltPrograms),
     révision et utilisateur arrivent par l'environnement. La sortie réseau vers l'hôte du dépôt est celle du run :
     une connexion http du projet vers cet hôte, citée dans options.connections. -->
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
<#-- Dépôt public : ni aide GIT_ASKPASS ni mention du mot de passe dans le pod. -->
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
                echo "git-clone : échec du clone de $GRAAL_GIT_URL ($REF). Vérifier l'URL, la révision (branche, étiquette ou commit complet), l'identifiant, et qu'une connexion http du projet vers l'hôte du dépôt est citée dans options.connections (sortie réseau du run)." >&2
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
<#-- Dette 53 (2026-10-03) : la branche jobType "runtime" (init « render » sur ubuntu:xenial, conteneur
     kaniko qui poussait l'image construite) est RETIREE. La construction d'image de runtime est coupee
     en 501 feature_disabled (runtime-build) : RuntimeManager, JobManager et RuntimeImageResolver. -->
<#if initContainers?has_content>
<@indent count=8>
${initContainers}
</@indent>
  </#if>
<#if jobType == "docker" && job.options.initSteps?has_content>
<#-- Étapes préalables d'un job docker (2026-10-26, DockerInitStep) : chacune dans SON image (allowlists vérifiées à
     la création du job et au lancement), après les init-containers de la plateforme (les secrets du job sont alors
     dans /workspace), l'une après l'autre ; /tmp et /workspace sont ceux du conteneur principal. Le fragment des
     secrets précède la commande, comme pour `command`. Valeurs échappées pour YAML (`?json_string`). -->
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
<#-- S6 : le sidecar `reaper` est RETIRE. Il interrogeait l'apiserver (`kubectl get pod`) avec le
     jeton du ServiceAccount pour signaler aux autres sidecars la fin du conteneur principal. Or le
     jeton n'est plus monte et `graal-runner` n'a aucun droit : la boucle ne pouvait plus que
     tourner pour toujours — et un Job dont un conteneur ne termine jamais ne passe JAMAIS
     `Complete`. Les sidecars qu'il servait (metriques, lineage) sont coupes depuis le S3. -->
<#-- S3 : le sidecar de metriques est COUPE, comme le prevoit le plan (« sidecar de metriques
     coupe »). Trois raisons, dans cet ordre :
     1. il pousse vers VictoriaMetrics, retire du perimetre v1 — MetricRepositoryAdapter repond
        deja 501 feature_disabled (graal.systems.app.disabled) ;
     2. il portait `metric-storage-username` et `metric-storage-password` SUR LA LIGNE DE COMMANDE
        du conteneur : visibles dans `ps`, dans le spec du pod, et dans tout `kubectl get pod -o yaml` ;
     3. il faisait `curl -s -k`, donc sans verifier le certificat du collecteur.
     Le retirer supprime un conteneur, deux secrets en clair et un `-k`. A rouvrir avec un vrai
     adaptateur de metriques, pas avant. -->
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
<#-- docker : l'entrée de l'image, ou `command` (le programme de l'utilisateur, dans SON image, exécuté
     par conception) ; les paramètres du job et du run en arguments positionnels. Valeurs échappées pour
     YAML (`?json_string`) : un saut de ligne n'injecte rien dans le manifeste. -->
<#-- 2026-10-21 (ADR 0083, L1 n° 5) : avant `command`, le fragment POSIX des secrets du job les expose en
     variables d'environnement, comme pour python, bash, dbt et la JVM (une image d'un client lit son
     environnement, pas /workspace/secrets). Sans `command`, l'entrée de l'image ne les reçoit pas. -->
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
<#-- Le type d'instance du conteneur : celui du job, ou, pour un entraînement distribué, celui de
     CHAQUE membre (DistributedTraining : workers, puis maître/serveur/scheduler, puis instanceType). -->
<#assign podInstanceType = ((distributed.instanceType)!job.options.instanceType)>
          resources:
            limits:
              cpu: ${instanceTypes[podInstanceType].cpus?c}
              memory: ${instanceTypes[podInstanceType].memory.toMegabytes()?c + 'M'}
<#if gpu??>
              <#-- Une ressource étendue ne se sur-souscrit pas : la limite vaut la demande. -->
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
            <#-- ADR 0114, K1 : le cache (renouvelé par le sidecar krb5-renew) et le krb5.conf, en LECTURE SEULE. MIT 1.20 et
                 1.21 y lisent le TGT sans y ranger les tickets de service (kvno, gss_init_sec_context : mesuré le
                 2026-11-22) ; la keytab n'y est jamais. -->
            <#if kerberos?? && runCredentialsSecret??>
<@krb5.mount pad="            "/>
            </#if>
            <#-- ADR 0112 : les jetons OAuth obtenus par connection-token, en lecture seule (exportés par secrets.env.sh.ftl). -->
            <#if connectionBindings?? && (connectionBindings.tokens![])?has_content && runCredentialsSecret??>
            - name: connection-tokens
              mountPath: "${connectionBindings.tokensMountPath?j_string}"
              readOnly: true
            </#if>
            <#-- ADR 0109 : les fichiers des connexions liées (certificat d'un entrepôt géré), en lecture seule. -->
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
            <#-- Sortie Python non tamponnée : sur un pipe, python bufferise stdout par blocs de plusieurs Kio et
                 le journal du run arrivait par à-coups, ou seulement à la sortie. Posée avant les variables de
                 l'utilisateur : la sienne gagne (la dernière occurrence l'emporte). -->
            - name: "PYTHONUNBUFFERED"
              value: "1"
        <@cpuenv.env pad="            " cpus=instanceTypes[podInstanceType].cpus/>
        <#-- F9.8 (ADR 0053) : OTEL_* et TRACEPARENT du lancement ; une clé posée par l'utilisateur gagne (RunTelemetry). -->
        <@otelenv.env pad="            "/>
        <#if job.options.env?has_content>
          <#list job.options.env?keys as key>
            <#-- Valeurs UTILISATEUR : entre guillemets et échappées, sinon un saut de ligne injecte du YAML (ex. un secretKeyRef vers le Secret d'un autre run). Revue sécurité du 2026-09-28. -->
            - name: "${key?json_string}"
              value: "${job.options.env[key]?json_string}"
          </#list>
        </#if>
<#if connectionBindings??>
            <#-- ADR 0109 : les valeurs EN CLAIR des connexions LIÉES (hôte, port, URL d'API, chemin d'un fichier monté),
                 APRÈS options.env (une liaison gagne ; JobManager refuse déjà un nom posé des deux côtés) et AVANT toute
                 variable lue d'un Secret (revue du 2026-11-05) ; échappées $ → $$ : Kubernetes ne développe jamais un
                 $(NOM) venu d'une connexion. Valeurs par ?j_string : ?json_string écrit « \/ » en tête d'un chemin, que
                 SnakeYAML refuse dans une chaîne entre guillemets. -->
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
            <#-- Migration de base (2026-10-02) : le mot de passe de la base cible (Liquibase le lit dans
                 LIQUIBASE_COMMAND_PASSWORD), l'identité qui publie le changelog, et le mot de passe git,
                 par le Secret du run (ADR 0025) — ils étaient en clair dans des ConfigMaps du run. -->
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
            <#-- Projet SAS en dépôt git privé (2026-10-19) : le mot de passe, scellé dans le job, ouvert au
                 lancement pour le seul Secret du run (ADR 0025) ; graal-sas le lit dans GRAAL_GIT_PASSWORD. -->
            - name: GRAAL_GIT_PASSWORD
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_GIT_PASSWORD } }
</#if>
<#if lowcodeS3?? && runCredentialsSecret??>
            <#-- fix/lowcode-definition (2026-09-29) : le code low-code généré lit ses identifiants S3
                 dans l'environnement (lowcode/, règle 10), jamais un littéral. Ils viennent du secret
                 du bucket, par le Secret du run (ADR 0025, mise à jour du 2026-09-29). Même chemin, depuis le
                 2026-10-19, pour un run apachehadoop / apachemapreduce / apachesqoop qui nomme un s3a://<bucket>
                 (HadoopS3Access) : S3A les lit dans l'environnement (fournisseur EnvironmentVariableCredentialsProvider) ; et pour
                 un run sas qui publie (output) ou nomme un LIBNAME S3 sans clés (SasRunModel) : s3fs les lit de même. -->
            - name: AWS_ACCESS_KEY_ID
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: LOWCODE_S3_ACCESS_KEY_ID } }
            - name: AWS_SECRET_ACCESS_KEY
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: LOWCODE_S3_SECRET_ACCESS_KEY } }
            - name: AWS_ENDPOINT_URL
              value: "${(lowcodeS3Endpoint!'')?json_string}"
</#if>
<#if lowcodeSecrets?? && runCredentialsSecret??>
            <#-- Dette 34 (2026-10-02) : le mot de passe SQL et le jeton SAS d'un DAG low-code sont des
                 références ${r"${secret:<id>}"} ; le code généré lit LOWCODE_SECRET_<ID>, posée ici depuis
                 le Secret du run (LowCodeSecrets). Les noms viennent d'ids validés ([A-Z0-9_]). -->
<#list lowcodeSecrets as secretEnv>
            - name: ${secretEnv}
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: ${secretEnv} } }
</#list>
</#if>
<#if connectionBindings??>
            <#-- ADR 0109 : les connexions LIÉES au job. Posées APRÈS options.env (une liaison gagne ; JobManager refuse
                 déjà un nom posé des deux côtés). En clair : ce qui n'est pas secret (hôte, port, URL d'API, chemin d'un
                 fichier monté) ; par secretKeyRef du Secret du run : mot de passe, jeton, clés, DSN. Noms validés à
                 l'écriture ([A-Z][A-Z0-9_]*), cités quand même. Valeurs par ?j_string : ?json_string écrit « \/ » en tête
                 d'un chemin, que SnakeYAML refuse dans une chaîne entre guillemets. -->
<#-- Les valeurs en clair des liaisons sont posées plus haut, avant toute référence à un Secret. -->
<#if runCredentialsSecret??>
<#list connectionBindings.secretEnv as bindingSecret>
            - name: "${bindingSecret.name?json_string}"
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: "${bindingSecret.key?json_string}" } }
</#list>
</#if>
</#if>
<#if connectionProbe?? && (connectionProbe.secretEnv!'')?has_content && runCredentialsSecret??>
            <#-- Test d'une connexion http par un run (ADR 0071, addendum du 2026-11-04) : le secret de la connexion,
                 lu par la sonde de la plateforme (connection-probe.run.sh.ftl) et elle seule. -->
            - name: ${connectionProbe.secretEnv}
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: ${connectionProbe.secretEnv} } }
</#if>
<#if yarnNode?? && runCredentialsSecret??>
            <#-- Pont YARN, mode réparti (ADR 0054, phase 2) : ce pod est le NodeManager émulé qui porte
                 l'ApplicationMaster ; jeton d'enregistrement et clé des NMTokens de L'APPLICATION par le Secret du run. -->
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
            <#-- Date LOGIQUE du run (rattrapage, backfill ; 2026-10-06) : ISO-8601 relu comme Instant
                 en Java (LogicalDate), quoté ici. Absente d'un run lancé à la main. -->
            - name: GRAAL_LOGICAL_DATE
              value: "${logicalDate?json_string}"
</#if>
<#if attempt??>
            <#-- Tentative d'une étape de workflow (reprise, 2026-10-10) : entier 1-99 (RunAttempt). -->
            - name: GRAAL_ATTEMPT
              value: "${attempt?c}"
</#if>
<#if workflowRunId??>
            - name: GRAAL_WORKFLOW_RUN
              value: "${workflowRunId?json_string}"
</#if>
<#if workflowParameters??>
            <#-- Paramètres du run de workflow (lot L2, 2026-10-21) : objet JSON borné (RunAttempt), cité. -->
            - name: GRAAL_WORKFLOW_PARAMETERS
              value: "${workflowParameters?json_string}"
</#if>
<#if triggerId??>
            <#-- Déclencheur sur événement (2026-10-10, F3.11) : identifiant et événement (JSON borné, cité). -->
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
            <#-- Kerberos (ADR 0105 H1, ADR 0114 K1) : le cache du ticket (MIT, Python ; Hadoop le lit par KRB5CCNAME) et
                 le krb5.conf — les outils MIT lisent KRB5_CONFIG, la JVM java.security.krb5.conf, posée par
                 JDK_JAVA_OPTIONS (lanceur `java` seul) sauf si l'utilisateur pose déjà cette variable. -->
<@krb5.env pad="            " javaOptions=!((job.options.env['JDK_JAVA_OPTIONS'])??)/>
            </#if>
            <#if jobType == "spark">
            - name: SPARK_HOME
              value: /opt/spark
            </#if>
            <#if sparkDistributed?? && runCredentialsSecret??>
            <#-- Spark distribué (2026-10-10, ADR 0047) : le secret de spark.authenticate du RUN, lu par
                 Spark dans _SPARK_AUTH_SECRET (jamais en ligne de commande). Exception bornée à la règle 9 :
                 une seule clé, générée pour ce run, partagée par ses seuls master, workers et driver. -->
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
<#-- S6 : l'image vient du RuntimeImageResolver (type -> image, GRAAL_RUNTIME_IMAGE_*), jamais du
     gabarit ni de Docker Hub. Le suffixe -gpu du legacy est applique par le resolveur. -->
          image: ${image}
          imagePullPolicy: IfNotPresent
<#-- S3 : plus d'imagePullSecrets. Il pointait sur un Secret `${job.id}-s` cree par job dans le
     namespace d'execution — or `graal-run` ne doit recevoir AUCUN Secret, c'est la decision qui
     protege du code utilisateur qui irait lire les cles. Les images de runtime vivent dans le
     projet Harbor PUBLIC `graal-runtime` et se tirent anonymement.
     Lot L1 (ADR 0083) : une image d'un registre PRIVE du locataire (allowlist du locataire) se tire avec
     `runnerImagePullSecret` = `<cle-du-run>-pull`, le SEUL Secret de pull que graal-api cree (possede par
     le Job, jamais un identifiant porte par le job) ; il est pose dans le modele par l'adaptateur. -->
<#if runnerImagePullSecret?has_content>
      imagePullSecrets:
      - name: ${runnerImagePullSecret}
</#if>
