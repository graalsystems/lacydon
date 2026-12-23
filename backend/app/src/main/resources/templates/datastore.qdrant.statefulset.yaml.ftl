<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- A MANAGED Qdrant data store (ADR 0120, lot 3; QdrantEngine, KubernetesDataStoreSchedulerAdapter): ONE
 StatefulSet of
     `replicas` peers in the namespace of the tenant's TRUSTED and private infrastructure (never graal-run,
     never the platform namespace), Harbor image `qdrant/qdrant:<version>-unprivileged` (uid 1000).
     - `podManagementPolicy: Parallel`: with OrderedReady, pod 1 would wait for pod 0 to be ready, and a
       restarted pod 0 would wait for a quorum that never comes;
     - cluster from one replica (QDRANT__CLUSTER__ENABLED): pod 0 starts with `--uri` on its headless
       Service name, the others with `--bootstrap` towards pod 0 (QdrantEngine script, POSIX sh); a
       restarted pod finds its Raft state on its volume again and ignores the bootstrap;
     - REST ${httpPort?c} and gRPC ${grpcPort?c} in TLS on the data store's SELF-SIGNED certificate (Secret
       `${tlsSecretName}`); p2p ${p2pPort?c} in MUTUAL TLS (`clientAuth`) on this same certificate, its own
       authority;
     - API keys: write (`api-key`) and read-only (`read-only-api-key`) from Secret `${secretName}`, by
       secretKeyRef, never in clear text in the template; `/healthz` and `/readyz` answer without a key
       (probes);
     - PSA restricted: non-root (1000), all capabilities dropped, seccomp RuntimeDefault, no escalation,
       READ-ONLY root (emptyDir on /tmp, where the entrypoint's init file also goes); measured on 2026-11-14;
     - volumes: a volumeClaimTemplate `data` (data and snapshots, without subPath: a subfolder created by
       the kubelet could belong to root, not writable by uid 1000 (not measured); snapshots under
       storage/snapshots, measured on 2026-11-14), `Retain` policy on deletion
       AND on scaling: stopping (0 replicas) or deleting keeps the data, only `?purge=true` removes it.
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
            sizeLimit: 256Mi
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
      containers:
        - name: qdrant
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          command:
            - /bin/sh
            - "-c"
          args:
            - "${startScript?json_string}"
          env:
            - name: GRAAL_PEERS_DOMAIN
              value: "${headlessName}.${namespace}.svc"
            - name: GRAAL_SEED
              value: "${name}-0"
            - name: GRAAL_PEER_SCHEME
              value: "${peerScheme}"
            - name: GRAAL_P2P_PORT
              value: "${p2pPort?c}"
            - name: QDRANT_INIT_FILE_PATH
              value: "/tmp/.qdrant-initialized"
            - name: QDRANT__TELEMETRY_DISABLED
              value: "true"
            - name: QDRANT__CLUSTER__ENABLED
              value: "true"
            - name: QDRANT__STORAGE__COLLECTION__REPLICATION_FACTOR
              value: "${defaultReplicationFactor?c}"
            - name: QDRANT__CLUSTER__P2P__PORT
              value: "${p2pPort?c}"
            - name: QDRANT__CLUSTER__P2P__ENABLE_TLS
              value: "${p2pTls?c}"
            - name: QDRANT__SERVICE__HTTP_PORT
              value: "${httpPort?c}"
            - name: QDRANT__SERVICE__GRPC_PORT
              value: "${grpcPort?c}"
            - name: QDRANT__SERVICE__ENABLE_TLS
              value: "true"
            - name: QDRANT__TLS__CERT
              value: "${tlsPath}/tls.crt"
            - name: QDRANT__TLS__KEY
              value: "${tlsPath}/tls.key"
            - name: QDRANT__TLS__CA_CERT
              value: "${tlsPath}/tls.crt"
            - name: QDRANT__STORAGE__STORAGE_PATH
              value: "/qdrant/storage"
            - name: QDRANT__STORAGE__SNAPSHOTS_PATH
              value: "/qdrant/storage/snapshots"
            - name: QDRANT__SERVICE__API_KEY
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: api-key
            - name: QDRANT__SERVICE__READ_ONLY_API_KEY
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: read-only-api-key
          ports:
            - name: http
              containerPort: ${httpPort?c}
              protocol: TCP
            - name: grpc
              containerPort: ${grpcPort?c}
              protocol: TCP
            - name: p2p
              containerPort: ${p2pPort?c}
              protocol: TCP
          readinessProbe:
            httpGet:
              path: /readyz
              port: ${httpPort?c}
              scheme: HTTPS
            initialDelaySeconds: 5
            periodSeconds: 5
            failureThreshold: 24
          livenessProbe:
            httpGet:
              path: /healthz
              port: ${httpPort?c}
              scheme: HTTPS
            initialDelaySeconds: 60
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
              mountPath: /qdrant/storage
            - name: tmp
              mountPath: /tmp
            - name: tls
              mountPath: ${tlsPath}
              readOnly: true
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
