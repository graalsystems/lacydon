<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 Un CONTENEUR YARN d'une application soumise au pont (ADR 0054, phase 2) = un pod du run de l'application.
 Créé par graal-api à la demande de l'ordonnanceur émulé (POST /yarn/v1/applications/{id}/containers), un Job
 d'un pod par conteneur, possédé par le Job principal du run (ownerReference posée en Java) : il disparaît avec
 lui. Le pod démarre le NodeManager émulé (NodeManagerShim) qui s'enregistre auprès du pont, reçoit son
 conteneur de l'ApplicationMaster et reste en vie jusqu'à la fin de l'application (shuffle).
 Le label yarn_slot écarte ce Job du suivi des runs (RunEventWatcher ne suit que le Job principal) ; job_id et
 run_id le font supprimer avec le run (tuer le run, supprimer le job).
 Le pod porte graal.systems/run-id : la NetworkPolicy du run le couvre (intra-run, S3, pont).
-->
<#import "securitycontext.ftl" as securitycontext>
<#import "_otel-env.ftl" as otelenv>
---
apiVersion: batch/v1
kind: Job
metadata:
  name: ${key}-yc-${slot}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
    yarn_slot: ${slot}
    graal.systems/run-id: ${run.id}
spec:
  parallelism: 1
  completions: 1
  backoffLimit: 0
  activeDeadlineSeconds: ${job.timeoutSeconds?c}
  ttlSecondsAfterFinished: 600
  template:
    metadata:
      labels:
        pod_type: yarn-container
        tenant_id: ${tenant.id}
        project_id: ${job.projectId}
        job_id: ${job.id}
        run_id: ${run.id}
        yarn_slot: ${slot}
        graal.systems/run-id: ${run.id}
        graal.systems/tenant: "${tenant.id?json_string}"
        graal.systems/project: "${job.projectId?json_string}"
    spec:
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      restartPolicy: Never
      volumes:
        - name: tmp-volume
          emptyDir: {}
        - name: home-volume
          emptyDir: {}
      containers:
        - name: ${key}-yc
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          image: ${image}
          imagePullPolicy: IfNotPresent
          command:
            - /usr/bin/tini
            - -g
            - --
            - /bin/sh
            - -c
            - exec java -Xmx192m -cp "/opt/graal/yarn-bridge/lib/*:$(hadoop classpath)" graal.systems.yarn.NodeManagerShim
          ports:
            - name: nm
              containerPort: 8040
              protocol: TCP
            - name: shuffle
              containerPort: 13562
              protocol: TCP
          resources:
            limits:
              cpu: "${vcores?c}"
              memory: ${podMemoryMb?c}M
            requests:
              cpu: "${vcores?c}"
              memory: ${podMemoryMb?c}M
          volumeMounts:
            - name: tmp-volume
              mountPath: /tmp
            - name: home-volume
              mountPath: /home/graal
          env:
          <@otelenv.env pad="            "/>
            - name: POD_IP
              valueFrom: { fieldRef: { fieldPath: status.podIP } }
            - name: GRAAL_YARN_APPLICATION_ID
              value: "${applicationId?json_string}"
            - name: GRAAL_YARN_SLOT
              value: "${slot}"
            - name: GRAAL_YARN_MEMORY_MB
              value: "${memoryMb?c}"
            - name: GRAAL_YARN_VCORES
              value: "${vcores?c}"
            - name: GRAAL_YARN_BRIDGE_URL
              value: "${bridgeUrl?json_string}"
            - name: GRAAL_YARN_SCHEDULER_ADDRESS
              value: "${schedulerAddress?json_string}"
            - name: GRAAL_YARN_NM_TOKEN
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_YARN_NM_TOKEN } }
            - name: GRAAL_YARN_NM_KEY
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_YARN_NM_KEY } }
            - name: AWS_ACCESS_KEY_ID
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: LOWCODE_S3_ACCESS_KEY_ID } }
            - name: AWS_SECRET_ACCESS_KEY
              valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: LOWCODE_S3_SECRET_ACCESS_KEY } }
            - name: AWS_ENDPOINT_URL
              value: "${s3Endpoint?json_string}"
            - name: HOME
              value: /home/graal
