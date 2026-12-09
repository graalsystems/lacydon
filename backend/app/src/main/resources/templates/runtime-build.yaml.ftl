<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0097 (2026-10-27) — le Job d'une CONSTRUCTION d'image de runtime par le locataire. Remplace le chemin
 kaniko retiré par la dette 53 (root, ubuntu:xenial, identifiants en ligne de commande) : PSA `restricted`
 de bout en bout, sans privilège, sans démon, sans user namespace.

 Deux conteneurs, et leur séparation EST la sécurité :
   - `install` (init) : l'image de BASE de la plateforme, le code du locataire (pip) ; ni Secret, ni jeton,
     rootfs en lecture seule ; écrit dans /layer et /tmp seulement ;
   - `<clé>-driver` : l'outil de la plateforme (crane) ; SEUL à monter l'identifiant de poussée, la clé
     GRAAL_REGISTRY_AUTH du Secret du run (ADR 0025, possédé par le Job), en lecture pour le groupe du pod.
 Labels : ceux d'un run (le watcher, la NetworkPolicy et la CiliumNetworkPolicy du run les lisent).
-->
<#import "securitycontext.ftl" as securitycontext>
<#assign podInstanceType = job.options.instanceType>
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
    type: runtime-build
spec:
  parallelism: 1
  completions: 1
  backoffLimit: 0
  activeDeadlineSeconds: ${job.timeoutSeconds?c}
  ttlSecondsAfterFinished: 3600
  template:
    metadata:
      labels:
        pod_type: main
        tenant_id: "${tenant.id?json_string}"
        project_id: "${job.projectId?json_string}"
        job_id: "${job.id?json_string}"
        run_id: "${run.id?json_string}"
        graal.systems/run-id: "${run.id?json_string}"
        graal.systems/tenant: "${tenant.id?json_string}"
        graal.systems/project: "${job.projectId?json_string}"
        type: runtime-build
    spec:
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
      enableServiceLinks: false
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      restartPolicy: Never
      volumes:
        - name: run-command-volume
          configMap:
            defaultMode: 365
            name: ${key}-run-configmap
        - name: layer-volume
          emptyDir:
            sizeLimit: ${runtimeBuild.layerSizeLimit}
        - name: install-tmp
          emptyDir:
            sizeLimit: 2Gi
        - name: driver-tmp
          emptyDir:
            sizeLimit: ${runtimeBuild.layerSizeLimit}
        - name: registry-auth
          secret:
            secretName: "${runCredentialsSecret}"
            defaultMode: 288
            items:
              - key: GRAAL_REGISTRY_AUTH
                path: config.json
      initContainers:
        - name: install
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          image: "${runtimeBuild.baseImage?json_string}"
          imagePullPolicy: IfNotPresent
          command:
            - /bin/sh
            - /graal-build/scripts/install.sh
          env:
            - name: GRAAL_PIP_INDEX_URL
              value: "${runtimeBuild.pipIndexUrl?json_string}"
            - name: GRAAL_PIP_TRUSTED_HOST
              value: "${runtimeBuild.pipTrustedHost?json_string}"
            - name: PYTHONUNBUFFERED
              value: "1"
          resources:
            limits:
              cpu: ${instanceTypes[podInstanceType].cpus?c}
              memory: ${instanceTypes[podInstanceType].memory.toMegabytes()?c + 'M'}
            requests:
              cpu: ${instanceTypes[podInstanceType].cpus?c}
              memory: ${instanceTypes[podInstanceType].memory.toMegabytes()?c + 'M'}
          volumeMounts:
            - name: run-command-volume
              mountPath: /graal-build/scripts
              readOnly: true
            - name: layer-volume
              mountPath: /layer
            - name: install-tmp
              mountPath: /tmp
      containers:
        - name: ${key}-driver
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          image: ${image}
          imagePullPolicy: IfNotPresent
          command:
            - /bin/bash
            - /graal-build/scripts/run.sh
          env:
            - name: HOME
              value: /tmp
            - name: DOCKER_CONFIG
              value: /graal-build/auth
            - name: GRAAL_BUILD_BASE
              value: "${runtimeBuild.baseImage?json_string}"
            - name: GRAAL_BUILD_TARGET
              value: "${runtimeBuild.target?json_string}"
            - name: GRAAL_BUILD_PLATFORM
              value: "${runtimeBuild.platform?json_string}"
            - name: GRAAL_BUILD_INSECURE
              value: "${runtimeBuild.insecure?c}"
            - name: GRAAL_TENANT
              value: "${tenant.id?json_string}"
            - name: GRAAL_RUNTIME
              value: "${runtimeBuild.runtimeId?json_string}"
            - name: GRAAL_RUNTIME_VERSION
              value: "${runtimeBuild.versionId?json_string}"
            - name: GRAAL_RUN
              value: "${run.id?json_string}"
          resources:
            limits:
              cpu: ${instanceTypes[podInstanceType].cpus?c}
              memory: ${instanceTypes[podInstanceType].memory.toMegabytes()?c + 'M'}
            requests:
              cpu: ${instanceTypes[podInstanceType].cpus?c}
              memory: ${instanceTypes[podInstanceType].memory.toMegabytes()?c + 'M'}
          volumeMounts:
            - name: run-command-volume
              mountPath: /graal-build/scripts
              readOnly: true
            - name: layer-volume
              mountPath: /layer
              readOnly: true
            - name: driver-tmp
              mountPath: /tmp
            - name: registry-auth
              mountPath: /graal-build/auth
              readOnly: true
