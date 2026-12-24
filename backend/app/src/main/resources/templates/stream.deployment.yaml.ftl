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
<#-- A MANAGED stream (debts 53 and 57, KubernetesStreamSchedulerAdapter): ONE container, the engine, on
     the repository's image (runtime-images/kafka or runtime-images/pulsar, Harbor, pulled by digest).
     - kafka: a combined KRaft node (broker + controller), without ZooKeeper; PLAINTEXT on 9092, advertised
       under the Service name; controller on localhost:9093 (never outside the pod); data in an
       emptyDir. The scripts of the upstream image translate the KAFKA_* into server.properties under /tmp.
     - pulsar: `pulsar standalone` (broker, BookKeeper, metadata), 6650 and 8080, advertised under the name
       of the Service; data in an emptyDir under /pulsar/data.
     No Secret, no dedicated ServiceAccount, no Ingress, no ConfigMap, no PVC; read-only root.
     The free labels, affinity and environment of the stream (metadata) are NOT rendered: the
     `graal.systems/run-id` label picks the NetworkPolicy, and a free `env` injected YAML. One replica,
     `Recreate`: two nodes of one stream on two emptyDirs would be two clusters. -->
<#import "_otel-env.ftl" as otelenv>
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    instance_type: "${instanceType?json_string}"
    tenant_id: ${tenant.id}
    stream_id: ${stream.id}
    type: ${engine}
    graal.systems/run-id: ${stream.id}
spec:
  replicas: 1
  strategy:
    type: Recreate
  selector:
    matchLabels:
      app: ${name}
  template:
    metadata:
      labels:
        tenant_id: ${tenant.id}
        stream_id: ${stream.id}
        type: ${engine}
        app: ${name}
        graal.systems/run-id: ${stream.id}
        graal.systems/tenant: "${tenant.id?json_string}"
    spec:
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
      enableServiceLinks: false
      <#-- The engine calls ITSELF through its advertised address (Pulsar standalone creates `public/default`
           through its HTTP admin on <service>:8080). In graal-run, a pod's connection to its own Service
           is refused ("Operation not permitted", dev, 2026-10-20): the namespace was never created and
           the stream stayed `starting`. Inside the pod, the advertised name therefore resolves locally; the
           clients resolve the Service through DNS. -->
      hostAliases:
        - ip: "127.0.0.1"
          hostnames:
            - "${advertisedHost?json_string}"
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      volumes:
        - name: data
          emptyDir:
            sizeLimit: 10Gi
        - name: tmp
          emptyDir:
            sizeLimit: 1Gi
        - name: home
          emptyDir:
            sizeLimit: 64Mi
      containers:
        - name: stream
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
<#if engine == 'pulsar'>
          <#-- The image ENTRYPOINT (tini) stays; `args` replaces its CMD, graal-pulsar-start, which
               passes the arguments to `pulsar standalone`. -->
          args:
            - /usr/local/bin/graal-pulsar-start
            - --advertised-address
            - "${advertisedHost?json_string}"
            - --no-functions-worker
            - --no-stream-storage
</#if>
          env:
          <@otelenv.env pad="            "/>
<#if engine == 'kafka'>
            - name: CLUSTER_ID
              value: "${clusterId?json_string}"
            - name: KAFKA_NODE_ID
              value: "1"
            - name: KAFKA_PROCESS_ROLES
              value: "broker,controller"
            - name: KAFKA_LISTENERS
              value: "PLAINTEXT://:${ports[0]?c},CONTROLLER://localhost:9093"
            - name: KAFKA_ADVERTISED_LISTENERS
              value: "PLAINTEXT://${advertisedHost?json_string}:${ports[0]?c}"
            - name: KAFKA_LISTENER_SECURITY_PROTOCOL_MAP
              value: "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT"
            - name: KAFKA_CONTROLLER_LISTENER_NAMES
              value: "CONTROLLER"
            - name: KAFKA_INTER_BROKER_LISTENER_NAME
              value: "PLAINTEXT"
            - name: KAFKA_CONTROLLER_QUORUM_VOTERS
              value: "1@localhost:9093"
            - name: KAFKA_LOG_DIRS
              value: "/var/lib/kafka/data"
            - name: KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR
              value: "1"
            - name: KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR
              value: "1"
            - name: KAFKA_TRANSACTION_STATE_LOG_MIN_ISR
              value: "1"
            - name: KAFKA_HEAP_OPTS
              value: "-Xms${heapMi?c}m -Xmx${heapMi?c}m"
<#list kafkaConf as entry>
            - name: ${entry.name}
              value: "${entry.value?json_string}"
</#list>
<#else>
            - name: PULSAR_MEM
              value: "-Xms${heapMi?c}m -Xmx${heapMi?c}m -XX:MaxDirectMemorySize=${directMi?c}m"
</#if>
            - name: GRAAL_TENANT
              value: "${tenant.id}"
            - name: GRAAL_STREAM
              value: "${stream.id}"
          ports:
<#if engine == 'kafka'>
            - name: kafka
              containerPort: ${ports[0]?c}
              protocol: TCP
          <#-- The broker only opens 9092 once the KRaft quorum is formed and the storage loaded. -->
          readinessProbe:
            tcpSocket:
              port: ${ports[0]?c}
            initialDelaySeconds: 10
            periodSeconds: 5
            failureThreshold: 6
          livenessProbe:
            tcpSocket:
              port: ${ports[0]?c}
            initialDelaySeconds: 90
            periodSeconds: 20
            failureThreshold: 6
<#else>
            - name: pulsar
              containerPort: ${ports[0]?c}
              protocol: TCP
            - name: http
              containerPort: ${ports[1]?c}
              protocol: TCP
          <#-- Ready = the public/default namespace exists (the admin API answers before it is created),
               same criterion as runtime-images/pulsar/smoke.sh. -->
          readinessProbe:
            exec:
              command: ["curl", "-fsS", "-o", "/dev/null", "http://127.0.0.1:${ports[1]?c}/admin/v2/namespaces/public/default"]
            initialDelaySeconds: 30
            periodSeconds: 10
            timeoutSeconds: 5
            failureThreshold: 30
          livenessProbe:
            tcpSocket:
              port: ${ports[0]?c}
            initialDelaySeconds: 300
            periodSeconds: 20
            failureThreshold: 6
</#if>
          resources:
            limits:
              cpu: "${cpu}"
              memory: ${memoryMi?c}Mi
            requests:
              cpu: "${cpu}"
              memory: ${memoryMi?c}Mi
          volumeMounts:
            - name: tmp
              mountPath: /tmp
            - name: home
              mountPath: /home/graal
<#if engine == 'kafka'>
            - name: data
              mountPath: /var/lib/kafka/data
<#else>
            - name: data
              mountPath: /pulsar/data
</#if>
