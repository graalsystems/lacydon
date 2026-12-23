<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- A MANAGED Neo4j 5.26 data store (ADR 0120, lot 7; Neo4jEngine, KubernetesDataStoreSchedulerAdapter), in the
     namespace of the tenant's TRUSTED and private infrastructure, Harbor image `library/neo4j:5.26-<edition>`
     (uid 7474).
     - Community: ONE replica, a single account (neo4j, NEO4J_AUTH from Secret `${secretName}`, set at first
       start-up);
     - Enterprise (license ATTESTED for the tenant, otherwise 501 before any rendering):
       NEO4J_ACCEPT_LICENSE_AGREEMENT=yes, LIST v2 discovery on the names of the headless Service, primaries =
       copies, the rest as secondaries, cluster traffic over MUTUAL TLS; `accounts` container (same image):
       graal_rw (publisher), graal_ro (reader), reached over neo4j+s on the pod's headless name,
       certificate verified by a trust store built in /tmp from `tls-public`;
     - bolt REQUIRED in TLS and HTTPS only (HTTP turned off), on the data store's SELF-SIGNED certificate
       (`${tlsSecretName}`);
     - `conf` init container: the image configuration copied into an emptyDir (the entrypoint writes the
       NEO4J_* there);
     - PSA restricted: non-root (7474), all capabilities dropped, seccomp RuntimeDefault, READ-ONLY root
       (emptyDir: conf, run, logs, /tmp; measured under Docker on 2026-11-14 for Community);
     - `data` volume (PVC, /data), `Retain` policy on deletion AND on scaling.
     No ServiceAccount, no Ingress, no ConfigMap. The user's labels and free options NOT rendered. -->
---
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datastore_id: ${dataStore.id}
    engine: ${engine}
    instance_type: "${instanceType?json_string}"
spec:
  replicas: ${replicas?c}
  serviceName: ${headlessName}
  podManagementPolicy: Parallel
  updateStrategy:
    type: RollingUpdate
  persistentVolumeClaimRetentionPolicy:
    whenDeleted: Retain
    whenScaled: Retain
  selector:
    matchLabels:
      app: ${name}
  template:
    metadata:
      annotations:
        # The log container of GET /datastores/{id}/logs: the engine, not `accounts` (graal-api NAMES it from
        # this annotation, KubernetesDataStoreSchedulerAdapter.logContainer; the apiserver does not read it).
        kubectl.kubernetes.io/default-container: neo4j
      labels:
        tenant_id: "${tenant.id?json_string}"
        datastore_id: ${dataStore.id}
        engine: ${engine}
        app: ${name}
    spec:
      automountServiceAccountToken: false
      enableServiceLinks: false
      terminationGracePeriodSeconds: 120
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      affinity:
        podAntiAffinity:
          preferredDuringSchedulingIgnoredDuringExecution:
            - weight: 100
              podAffinityTerm:
                topologyKey: kubernetes.io/hostname
                labelSelector:
                  matchLabels:
                    app: ${name}
      volumes:
        - name: tmp
          emptyDir:
            sizeLimit: 512Mi
        - name: conf
          emptyDir:
            sizeLimit: 16Mi
        - name: run
          emptyDir:
            sizeLimit: 16Mi
        - name: logs
          emptyDir:
            sizeLimit: 1Gi
        <#-- 288 = 0440; the kubelet renders the files root:fsGroup, readable by the engine (uid 7474, group 7474). -->
        - name: tls
          secret:
            secretName: ${tlsSecretName}
            defaultMode: 288
            items:
              - key: tls.crt
                path: tls.crt
              - key: tls.key
                path: tls.key
<#if enterprise>
              - key: tls.crt
                path: trusted/graal.crt
        <#-- The PUBLIC certificate only, for the trust store of the accounts container (never the private key). -->
        - name: tls-public
          secret:
            secretName: ${tlsSecretName}
            defaultMode: 288
            items:
              - key: tls.crt
                path: tls.crt
</#if>
      initContainers:
        - name: conf
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          command:
            - /bin/sh
            - "-c"
          args:
            - "${confScript?json_string}"
          resources:
            limits:
              cpu: 100m
              memory: 64Mi
            requests:
              cpu: 100m
              memory: 64Mi
          volumeMounts:
            - name: conf
              mountPath: /graal-conf
      containers:
        - name: neo4j
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          env:
            - name: GRAAL_POD_NAME
              valueFrom:
                fieldRef:
                  fieldPath: metadata.name
            - name: NEO4J_AUTH
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: auth
            - name: NEO4J_server_memory_heap_initial__size
              value: "${(memoryMi * 2 / 5)?floor?c}m"
            - name: NEO4J_server_memory_heap_max__size
              value: "${(memoryMi * 2 / 5)?floor?c}m"
            - name: NEO4J_server_memory_pagecache_size
              value: "${(memoryMi * 3 / 10)?floor?c}m"
            - name: NEO4J_server_default__listen__address
              value: "0.0.0.0"
            - name: NEO4J_server_default__advertised__address
              value: "$(GRAAL_POD_NAME).${headlessName}.${namespace}.svc"
            - name: NEO4J_dbms_usage__report_enabled
              value: "false"
            - name: NEO4J_server_bolt_tls__level
              value: "REQUIRED"
            - name: NEO4J_server_http_enabled
              value: "false"
            - name: NEO4J_server_https_enabled
              value: "true"
<#list ["bolt", "https"] as policy>
            - name: NEO4J_dbms_ssl_policy_${policy}_enabled
              value: "true"
            - name: NEO4J_dbms_ssl_policy_${policy}_base__directory
              value: "${tlsPath}"
            - name: NEO4J_dbms_ssl_policy_${policy}_private__key
              value: "tls.key"
            - name: NEO4J_dbms_ssl_policy_${policy}_public__certificate
              value: "tls.crt"
            - name: NEO4J_dbms_ssl_policy_${policy}_client__auth
              value: "NONE"
</#list>
<#if enterprise>
            - name: NEO4J_ACCEPT_LICENSE_AGREEMENT
              value: "yes"
            - name: NEO4J_initial_server_mode__constraint
              value: "NONE"
            - name: NEO4J_dbms_cluster_discovery_resolver__type
              value: "LIST"
            - name: NEO4J_dbms_cluster_discovery_version
              value: "V2_ONLY"
            - name: NEO4J_dbms_cluster_endpoints
              value: "<#list 0..<clusterMembers as i>${name}-${i?c}.${headlessName}.${namespace}.svc:${clusterPort?c}<#sep>,</#sep></#list>"
            - name: NEO4J_dbms_cluster_minimum__initial__system__primaries__count
              value: "${systemPrimaries?c}"
            - name: NEO4J_initial_dbms_default__primaries__count
              value: "${primaries?c}"
            - name: NEO4J_initial_dbms_default__secondaries__count
              value: "${secondaries?c}"
            - name: NEO4J_initial_dbms_automatically__enable__free__servers
              value: "true"
            - name: NEO4J_dbms_ssl_policy_cluster_enabled
              value: "true"
            - name: NEO4J_dbms_ssl_policy_cluster_base__directory
              value: "${tlsPath}"
            - name: NEO4J_dbms_ssl_policy_cluster_private__key
              value: "tls.key"
            - name: NEO4J_dbms_ssl_policy_cluster_public__certificate
              value: "tls.crt"
            - name: NEO4J_dbms_ssl_policy_cluster_client__auth
              value: "REQUIRE"
</#if>
          ports:
            - name: bolt
              containerPort: ${boltPort?c}
              protocol: TCP
            - name: https
              containerPort: ${httpsPort?c}
              protocol: TCP
<#list peerPorts as p>
            - name: ${p.name}
              containerPort: ${p.port?c}
              protocol: TCP
</#list>
          readinessProbe:
            httpGet:
              path: /
              port: ${httpsPort?c}
              scheme: HTTPS
            initialDelaySeconds: 15
            periodSeconds: 10
            failureThreshold: 30
          livenessProbe:
            tcpSocket:
              port: ${boltPort?c}
            initialDelaySeconds: 180
            periodSeconds: 20
            failureThreshold: 6
          resources:
            limits:
              cpu: "${cpu}"
              memory: ${memoryMi?c}Mi
            requests:
              cpu: "${cpu}"
              memory: ${memoryMi?c}Mi
          volumeMounts:
            - name: data
              mountPath: /data
            - name: conf
              mountPath: /var/lib/neo4j/conf
            - name: run
              mountPath: /var/lib/neo4j/run
            - name: logs
              mountPath: /logs
            - name: tmp
              mountPath: /tmp
            - name: tls
              mountPath: ${tlsPath}
              readOnly: true
<#if enterprise>
        - name: accounts
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          command:
            - /bin/bash
            - "-c"
          args:
            - "${accountsScript?json_string}"
          env:
            - name: GRAAL_POD_NAME
              valueFrom:
                fieldRef:
                  fieldPath: metadata.name
            <#-- The pod's server name, covered by *.<headless>.<ns>.svc: neo4j+s verifies chain AND name. -->
            - name: GRAAL_BOLT_HOST
              value: "$(GRAAL_POD_NAME).${headlessName}.${namespace}.svc"
            - name: GRAAL_ADMIN_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: admin-password
            - name: GRAAL_RW_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: rw-password
            - name: GRAAL_RO_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: ro-password
            - name: JAVA_TOOL_OPTIONS
              value: "-Djava.io.tmpdir=/tmp -XX:-UsePerfData -Xmx128m"
          resources:
            limits:
              cpu: 200m
              memory: 256Mi
            requests:
              cpu: 200m
              memory: 256Mi
          volumeMounts:
            - name: tmp
              mountPath: /tmp
            - name: tls-public
              mountPath: /graal-tls-public
              readOnly: true
</#if>
  volumeClaimTemplates:
    - metadata:
        name: data
        labels:
          tenant_id: "${tenant.id?json_string}"
          datastore_id: ${dataStore.id}
          engine: ${engine}
      spec:
        accessModes:
          - ReadWriteOnce
<#if storageClass??>
        storageClassName: "${storageClass?json_string}"
</#if>
        resources:
          requests:
            storage: ${storageSize}
