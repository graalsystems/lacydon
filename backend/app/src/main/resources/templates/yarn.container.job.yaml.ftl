<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 A YARN CONTAINER of an application submitted to the bridge (ADR 0054, phase 2) = a pod of the application's
 run. Created by graal-api at the request of the emulated scheduler (POST
 /yarn/v1/applications/{id}/containers), a Job of one pod per container, owned by the main Job of the run
 (ownerReference set in Java): it disappears with it. The pod starts the emulated NodeManager
 (NodeManagerShim), which registers with the bridge, receives its container from the ApplicationMaster and
 stays alive until the end of the application (shuffle). The yarn_slot label keeps this Job out of run
 tracking (RunEventWatcher only follows the main Job); job_id and run_id get it deleted with the run (kill
 the run, delete the job). The pod carries graal.systems/run-id: the run's NetworkPolicy covers it
 (intra-run, S3, bridge).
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
