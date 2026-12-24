<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- A MANAGED Milvus 2.5 STANDALONE data store (ADR 0120, lot 8; MilvusEngine,
 KubernetesDataStoreSchedulerAdapter):
     ONE replica (the policy imposes max = 1), etcd EMBEDDED on the pod's loopback, LOCAL storage on the
     `data` volume, in the namespace of the tenant's TRUSTED and private infrastructure, Harbor image
     `milvusdb/milvus:<version>`.
     - authentication (authorizationEnabled), root password set at first start-up (defaultRootPassword, Secret
       `${secretName}`); `accounts` container (same image, curl): graal_rw and graal_ro via REST v2;
     - one-way TLS (tlsMode 1) on the data store's SELF-SIGNED certificate: gRPC ${grpcPort?c} and REST v2 on
       ${restPort?c} (SEPARATE port: on the shared port, Milvus 2.5 refuses TLS); ${metricsPort?c} (health,
       in clear text) for probes only, outside the Service;
     - PSA restricted: uid/gid 1000 NON-root, all capabilities dropped, seccomp RuntimeDefault, READ-ONLY root
       (emptyDir /tmp); SUPPLEMENTARY group 0: the official image is only readable through it (/milvus/lib,
       /milvus/configs in drwxrwxr--, measured on 2026-11-14);
     - `data` volume (/var/lib/milvus: etcd, data), `Retain` policy.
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
        kubectl.kubernetes.io/default-container: milvus
      labels:
        tenant_id: "${tenant.id?json_string}"
        datastore_id: ${dataStore.id}
        engine: ${engine}
        app: ${name}
    spec:
      automountServiceAccountToken: false
      enableServiceLinks: false
      terminationGracePeriodSeconds: 60
      securityContext:
        runAsNonRoot: true
        runAsUser: ${runAsUser?c}
        runAsGroup: ${runAsUser?c}
        fsGroup: ${podFsGroup?c}
        fsGroupChangePolicy: OnRootMismatch
<#if supplementalGroups?size gt 0>
        supplementalGroups:
<#list supplementalGroups as g>
          - ${g?c}
</#list>
</#if>
        seccompProfile:
          type: RuntimeDefault
      volumes:
        - name: tmp
          emptyDir:
            sizeLimit: 1Gi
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
        - name: milvus
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          command:
            - /tini
            - "--"
            - /bin/sh
            - "-c"
          args:
            - "${startScript?json_string}"
          env:
            - name: ETCD_USE_EMBED
              value: "true"
            - name: ETCD_DATA_DIR
              value: "/var/lib/milvus/etcd"
            - name: ETCD_CONFIG_PATH
              value: "/tmp/embedEtcd.yaml"
            - name: COMMON_STORAGETYPE
              value: "local"
            - name: LOCALSTORAGE_PATH
              value: "/var/lib/milvus/data"
            - name: COMMON_SECURITY_AUTHORIZATIONENABLED
              value: "true"
            - name: COMMON_SECURITY_DEFAULTROOTPASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: root-password
            - name: COMMON_SECURITY_TLSMODE
              value: "1"
            - name: TLS_SERVERPEMPATH
              value: "${tlsPath}/tls.crt"
            - name: TLS_SERVERKEYPATH
              value: "${tlsPath}/tls.key"
            - name: TLS_CAPEMPATH
              value: "${tlsPath}/tls.crt"
            - name: PROXY_HTTP_PORT
              value: "${restPort?c}"
          ports:
            - name: grpc
              containerPort: ${grpcPort?c}
              protocol: TCP
            - name: rest
              containerPort: ${restPort?c}
              protocol: TCP
            - name: metrics
              containerPort: ${metricsPort?c}
              protocol: TCP
          readinessProbe:
            httpGet:
              path: /healthz
              port: ${metricsPort?c}
              scheme: HTTP
            initialDelaySeconds: 20
            periodSeconds: 10
            failureThreshold: 30
          livenessProbe:
            httpGet:
              path: /healthz
              port: ${metricsPort?c}
              scheme: HTTP
            initialDelaySeconds: 120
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
              mountPath: /var/lib/milvus
            - name: tmp
              mountPath: /tmp
            - name: tls
              mountPath: ${tlsPath}
              readOnly: true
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
            - name: GRAAL_TLS
              value: "${tlsPath}"
            - name: GRAAL_HOST
              value: "${name}.${namespace}.svc"
            - name: GRAAL_HTTP_PORT
              value: "${restPort?c}"
            - name: GRAAL_ROOT_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: root-password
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
          resources:
            limits:
              cpu: 50m
              memory: 32Mi
            requests:
              cpu: 50m
              memory: 32Mi
          volumeMounts:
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
