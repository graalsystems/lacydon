<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- Un magasin GÉRÉ Qdrant (ADR 0120, lot 3 ; QdrantEngine, KubernetesDataStoreSchedulerAdapter) : UN StatefulSet de
     `replicas` pairs dans le namespace de l'infrastructure FIABLE et privée du locataire (jamais graal-run, jamais le
     namespace de la plateforme), image Harbor `qdrant/qdrant:<version>-unprivileged` (uid 1000).
     - `podManagementPolicy: Parallel` : avec OrderedReady, le pod 1 attendrait que le pod 0 soit prêt, et un pod 0
       relancé attendrait un quorum qui ne vient jamais ;
     - cluster dès une réplique (QDRANT__CLUSTER__ENABLED) : le pod 0 démarre en `--uri` sur son nom du Service headless,
       les autres en `--bootstrap` vers le pod 0 (script de QdrantEngine, POSIX sh) ; un pod relancé retrouve son état
       Raft sur son volume et ignore l'amorçage ;
     - REST ${httpPort?c} et gRPC ${grpcPort?c} en TLS sur le certificat AUTO-SIGNÉ du magasin (Secret `${tlsSecretName}`) ;
       p2p ${p2pPort?c} en TLS MUTUEL (`clientAuth`) sur ce même certificat, autorité de lui-même ;
     - clés d'API : écriture (`api-key`) et lecture seule (`read-only-api-key`) du Secret `${secretName}`, par
       secretKeyRef, jamais en clair dans le gabarit ; `/healthz` et `/readyz` répondent sans clé (sondes) ;
     - PSA restricted : non-root (1000), toutes capacités retirées, seccomp RuntimeDefault, pas d'élévation, racine en
       LECTURE SEULE (emptyDir sur /tmp, où va aussi le fichier d'initialisation de l'entrypoint) ; mesuré le 2026-11-14 ;
     - volumes : un volumeClaimTemplate `data` (données et instantanés, sans subPath : un sous-dossier créé par le kubelet pourrait
       être à root, non inscriptible par l'uid 1000 (non mesuré) ; instantanés sous storage/snapshots, mesuré le 2026-11-14), politique `Retain` à la suppression
       ET à la mise à l'échelle : arrêter (0 réplique) ou supprimer garde les données, seul `?purge=true` les retire.
     Ni ServiceAccount (aucun jeton monté), ni Ingress, ni ConfigMap. Labels et options libres de l'utilisateur NON rendus. -->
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
        <#-- 288 = 0440 ; le kubelet rend les fichiers root:fsGroup, lisibles par le moteur (uid 1000, groupe 1000). -->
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
