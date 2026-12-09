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
<#-- Un flux GÉRÉ (dettes 53 et 57, KubernetesStreamSchedulerAdapter) : UN conteneur, le moteur, sur
     l'image du dépôt (runtime-images/kafka ou runtime-images/pulsar, Harbor, tirée par digest).
     - kafka : un nœud KRaft combiné (broker + contrôleur), sans ZooKeeper ; PLAINTEXT sur 9092, annoncé
       sous le nom du Service ; contrôleur sur localhost:9093 (jamais hors du pod) ; données dans un
       emptyDir. Les scripts de l'image amont traduisent les KAFKA_* en server.properties sous /tmp.
     - pulsar : `pulsar standalone` (broker, BookKeeper, métadonnées), 6650 et 8080, annoncé sous le nom
       du Service ; données dans un emptyDir sous /pulsar/data.
     Ni Secret, ni ServiceAccount dédié, ni Ingress, ni ConfigMap, ni PVC ; racine en lecture seule.
     Les labels, l'affinité et l'environnement libres du flux (metadata) ne sont PAS rendus : le label
     `graal.systems/run-id` choisit la NetworkPolicy, et un `env` libre injectait du YAML. Une réplique,
     `Recreate` : deux nœuds d'un même flux sur deux emptyDir seraient deux clusters. -->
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
      <#-- Le moteur s'appelle LUI-MÊME par son adresse annoncée (Pulsar standalone crée `public/default`
           par son admin HTTP sur <service>:8080). Dans graal-run, la connexion d'un pod à son propre Service
           est refusée (« Operation not permitted », dev, 2026-10-20) : le namespace n'était jamais créé et
           le flux restait `starting`. Dans le pod, le nom annoncé se résout donc en local ; les clients,
           eux, résolvent le Service par le DNS. -->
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
          <#-- L'ENTRYPOINT de l'image (tini) reste ; `args` remplace son CMD, graal-pulsar-start, qui
               transmet les arguments à `pulsar standalone`. -->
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
          <#-- Le broker n'ouvre 9092 qu'une fois le quorum KRaft formé et le stockage chargé. -->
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
          <#-- Prêt = le namespace public/default existe (l'API admin répond avant sa création),
               même critère que runtime-images/pulsar/smoke.sh. -->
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
