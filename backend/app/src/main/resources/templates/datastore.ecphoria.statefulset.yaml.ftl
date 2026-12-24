<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- A MANAGED Ecphoria data store (ADR 0120; EcphoriaEngine, KubernetesDataStoreSchedulerAdapter): ONE
 StatefulSet of
     `replicas` nodes in the namespace of the tenant's TRUSTED and private infrastructure (never graal-run,
     never the platform namespace), `ecphoria` image provided by the operator (no default image in the
     code), uid 1000.
     - REST + MCP on ${httpPort?c} over PLAIN HTTP by default (`tls` false: the data store's NetworkPolicy
       and the API keys are the boundary); `tls` true (operator setting graal.datastore.ecphoria.tls): the
       data store's SELF-SIGNED certificate (Secret `${tlsSecretName}`) is mounted under `${tlsPath}`,
       ECPHORIA_GATEWAY__TLS__CERT_PATH and _KEY_PATH point to it, the probes switch to HTTPS. Template
       rendering only: see EcphoriaEngine;
     - `podManagementPolicy: Parallel`: a Raft group starts all its nodes together, the smallest identifier
       founds the group, the others are pulled into it by the leader;
     - Raft group only beyond one replica (`clusterSize` > 1): the EcphoriaEngine script builds the list of
       voters on the headless Service; the shared secret of the RPCs comes from the Secret `${secretName}`;
     - API keys: only the FINGERPRINTS (`gateway-api-keys`) go to Ecphoria, by secretKeyRef, never in clear
       text in the template; `/health` (liveness) and `/ready` (ready: a Raft leader exists) answer without
       a key;
     - PSA restricted: non-root (1000), all capabilities dropped, seccomp RuntimeDefault, no escalation,
       READ-ONLY root: the engine only writes under /data (the volume) and /tmp (emptyDir: backup
       preparation); working directory /data (the engine's relative paths, audit and Raft log, land there);
     - volumes: a volumeClaimTemplate `data`, `Retain` policy on deletion AND on scaling: stopping
       (0 replicas) or deleting keeps the data, only `?purge=true` removes it.
     No ServiceAccount (no token mounted), no Ingress, no ConfigMap. The user's labels and free options NOT
     rendered. -->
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
<#if keysChecksum??>
      annotations:
        graal.systems/keys-checksum: "${keysChecksum?json_string}"
</#if>
      labels:
        tenant_id: "${tenant.id?json_string}"
        datastore_id: ${dataStore.id}
        engine: ${engine}
        app: ${name}
    spec:
      automountServiceAccountToken: false
      enableServiceLinks: false
      terminationGracePeriodSeconds: 60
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
            sizeLimit: 1Gi
<#if tls!false>
        <#-- 288 = 0440; the kubelet renders the files root:fsGroup, readable by the engine (uid 1000, group 1000). -->
        - name: tls
          secret:
            secretName: ${tlsSecretName}
            defaultMode: 288
            items:
              - key: tls.crt
                path: tls.crt
              - key: tls.key
                path: tls.key
</#if>
      containers:
        - name: ecphoria
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          workingDir: /data
          command:
            - /bin/sh
            - "-c"
          args:
            - "${startScript?json_string}"
          env:
            - name: GRAAL_NAME
              value: "${name}"
            - name: GRAAL_PEERS_DOMAIN
              value: "${headlessName}.${namespace}.svc"
            - name: GRAAL_REPLICAS
              value: "${clusterSize?c}"
            - name: GRAAL_HTTP_PORT
              value: "${httpPort?c}"
            - name: GRAAL_RAFT_PORT
              value: "${raftPort?c}"
<#if tls!false>
            - name: GRAAL_HTTP_SCHEME
              value: "https"
            - name: ECPHORIA_GATEWAY__TLS__CERT_PATH
              value: "${tlsPath}/tls.crt"
            - name: ECPHORIA_GATEWAY__TLS__KEY_PATH
              value: "${tlsPath}/tls.key"
</#if>
            - name: ECPHORIA_STORAGE__DATA_DIR
              value: "/data"
            - name: ECPHORIA_MEMORY__EPISODIC__DB_PATH
              value: "/data/episodic.duckdb"
            - name: ECPHORIA_MEMORY__STATE__DB_PATH
              value: "/data/state.db"
            - name: ECPHORIA_MEMORY__SEMANTIC__INDEX_DIR
              value: "/data/vectors"
            - name: ECPHORIA_RUNTIME__DB_PATH
              value: "/data/runs.db"
            - name: ECPHORIA_GATEWAY__LISTEN
              value: "0.0.0.0:${httpPort?c}"
            - name: ECPHORIA_GATEWAY__AUTH_ENABLED
              value: "true"
            - name: ECPHORIA_GATEWAY__REQUIRE_TENANT
              value: "true"
            - name: ECPHORIA_GATEWAY__API_KEYS
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: gateway-api-keys
<#if clusterSize gt 1>
            - name: ECPHORIA_CLUSTER__DATA_DIR
              value: "/data/raft"
            - name: ECPHORIA_CLUSTER__SECRET
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: cluster-secret
</#if>
<#list configEnv?keys as key>
            - name: ${key}
              value: "${configEnv[key]?json_string}"
</#list>
          ports:
            - name: rest
              containerPort: ${httpPort?c}
              protocol: TCP
<#if clusterSize gt 1>
            - name: raft
              containerPort: ${raftPort?c}
              protocol: TCP
</#if>
          readinessProbe:
            httpGet:
              path: /ready
              port: ${httpPort?c}
              scheme: <#if tls!false>HTTPS<#else>HTTP</#if>
            initialDelaySeconds: 5
            periodSeconds: 5
            failureThreshold: 24
          livenessProbe:
            httpGet:
              path: /health
              port: ${httpPort?c}
              scheme: <#if tls!false>HTTPS<#else>HTTP</#if>
            initialDelaySeconds: 30
            periodSeconds: 15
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
            - name: tmp
              mountPath: /tmp
<#if tls!false>
            - name: tls
              mountPath: ${tlsPath}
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
