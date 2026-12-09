<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#import "_otel-env.ftl" as otelenv>
<#import "_kerberos.ftl" as krb5>
<#-- Le jobmanager du cluster Flink STANDALONE du run (ADR 0044 ; RunFlinkCluster) : créé APRÈS le Job
     du run, qui le possède (ownerReference posée en Java) — le ramasse-miettes le supprime avec lui ;
     RunEventWatcher le supprime dès la fin du run. Labels du run (`graal.systems/run-id` : la
     NetworkPolicy du run l'englobe, seul le run le joint), sans ServiceAccount utile ni jeton monté,
     PSA restricted, rootfs en lecture seule. Aucun label, ni environnement ni affinité de
     l'utilisateur : ils ne regardent que le pod du run. -->
<#assign fc = flinkCluster>
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${fc.jobManagerName}
  namespace: ${namespace}
  labels:
    instance_type: "${fc.jobManager.instanceType?json_string}"
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
    flink_role: jobmanager
<#if kerberos?? && runCredentialsSecret??>
    graal.systems/kerberos-gate: driver
  <#-- Revue sécurité du 2026-11-23, n° 1 : à 0 réplique jusqu'au démarrage du conteneur du client du run (après SON
       kinit réussi), puis remis à ce nombre par RunEventWatcher : une keytab au mauvais kvno ne coûte qu'une demande
       au KDC au démarrage, pas une par pod ; un pod recréé pendant le run dont le kinit échoue pour de bon arrête le
       cluster au premier BackOff (RunEventWatcher#stopKerberosMemberLoop) : pas de boucle de relances. -->
  annotations:
    graal.systems/replicas: "1"
</#if>
spec:
  replicas: <#if kerberos?? && runCredentialsSecret??>0<#else>1</#if>
  selector:
    matchLabels:
      run_id: ${run.id}
      flink_role: jobmanager
  template:
    metadata:
      labels:
        pod_type: flink-jobmanager
        tenant_id: ${tenant.id}
        project_id: ${job.projectId}
        job_id: ${job.id}
        run_id: ${run.id}
        flink_role: jobmanager
        graal.systems/run-id: ${run.id}
        graal.systems/tenant: "${tenant.id?json_string}"
        graal.systems/project: "${job.projectId?json_string}"
    spec:
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
      enableServiceLinks: false
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      volumes:
        - name: flink-scripts
          configMap:
            defaultMode: 493
            name: ${key}-flink-configmap
        - name: tmp-volume
          emptyDir: {}
<#if kerberos?? && runCredentialsSecret??>
<#-- ADR 0114, K1 (2026-11-23) : le ticket de CE pod (la keytab ne passe jamais d'un pod à l'autre). Un kinit en échec
     définitif redémarre ici (Deployment) : le client du run attend le cluster 600 s, puis RunEventWatcher nomme la
     raison (KerberosRunFailures lit tous les pods du run). -->
<@krb5.volumes pad="        "/>
      initContainers:
<@krb5.initContainers pad="        " secret=runCredentialsSecret/>
</#if>
      containers:
        - name: flink-jobmanager
          image: ${fc.image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          args:
            - /graal/jobmanager.sh
          ports:
            - { name: rpc, containerPort: ${fc.rpcPort?c}, protocol: TCP }
            - { name: blob, containerPort: ${fc.blobPort?c}, protocol: TCP }
            - { name: rest, containerPort: ${fc.restPort?c}, protocol: TCP }
          readinessProbe:
            tcpSocket: { port: ${fc.restPort?c} }
            periodSeconds: 5
          env:
          <@otelenv.env pad="            "/>
<#if kerberos?? && runCredentialsSecret??>
<@krb5.env pad="            " javaOptions=true/>
</#if>
            - name: POD_IP
              valueFrom:
                fieldRef:
                  fieldPath: status.podIP
          resources:
            limits:
              cpu: ${instanceTypes[fc.jobManager.instanceType].cpus?c}
              memory: ${instanceTypes[fc.jobManager.instanceType].memory.toMegabytes()?c + 'M'}
            requests:
              cpu: ${instanceTypes[fc.jobManager.instanceType].cpus?c}
              memory: ${instanceTypes[fc.jobManager.instanceType].memory.toMegabytes()?c + 'M'}
          volumeMounts:
            - name: flink-scripts
              mountPath: /graal/jobmanager.sh
              subPath: jobmanager.sh
              readOnly: true
            - name: tmp-volume
              mountPath: /tmp
<#if kerberos?? && runCredentialsSecret??>
<@krb5.mount pad="            "/>
</#if>
<#if runnerImagePullSecret?has_content>
      imagePullSecrets:
      - name: ${runnerImagePullSecret}
</#if>
