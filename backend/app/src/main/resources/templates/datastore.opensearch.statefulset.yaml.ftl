<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- A MANAGED OpenSearch data store (ADR 0120, lot 6; OpenSearchEngine, KubernetesDataStoreSchedulerAdapter): ONE
     StatefulSet of `replicas` nodes (1, or 3 and more) in the namespace of the tenant's TRUSTED and private
     infrastructure, Harbor image `opensearchproject/opensearch:<version>` (uid 1000).
     - ALWAYS in cluster mode: seed hosts = the headless Service `${headlessName}` (publishNotReadyAddresses),
       initial managers = the first three members; `podManagementPolicy: Parallel` (OrderedReady would wait
       for a quorum that never comes);
     - `config` init container (same image, read-only root): the image configuration copied into an emptyDir,
       certificate under config/graal-tls, internal users (bcrypt DIGESTS from Secret `${secretName}`), roles
       graal_rw / graal_ro, opensearch.yml — frozen OpenSearchEngine script, no user value;
     - transport ${transportPort?c} and HTTP ${httpPort?c} in TLS on the data store's SELF-SIGNED certificate
       (`${tlsSecretName}`), its own authority; nodes_dn = its subject;
     - node.store.allow_mmap: false (vm.max_map_count out of reach under PSA restricted); the nofile
       bootstrap check (≥ 65535) depends on containerd's LimitNOFILE on the nodes (not verified here);
     - probe: /_plugins/_security/health, without credential (measured: 200 without an account, 401
       elsewhere);
     - PSA restricted: non-root (1000), all capabilities dropped, seccomp RuntimeDefault, READ-ONLY root
       (emptyDir: config, logs, /tmp; measured under Docker on 2026-11-14);
     - `data` volume (PVC), `Retain` policy on deletion AND on scaling.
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
            sizeLimit: 1Gi
        - name: config
          emptyDir:
            sizeLimit: 64Mi
        - name: logs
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
        - name: security
          secret:
            secretName: ${secretName}
            defaultMode: 288
            items:
              - key: ${internalUsersKey}
                path: ${internalUsersKey}
      initContainers:
        - name: config
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          command:
            - /bin/sh
            - "-c"
          args:
            - "${initScript?json_string}"
          env:
            - name: GRAAL_NODE_NAME
              valueFrom:
                fieldRef:
                  fieldPath: metadata.name
            - name: GRAAL_CLUSTER_NAME
              value: "${name}"
            - name: GRAAL_HTTP_PORT
              value: "${httpPort?c}"
            - name: GRAAL_TRANSPORT_PORT
              value: "${transportPort?c}"
            - name: GRAAL_SEED_HOSTS
              value: "${headlessName}.${namespace}.svc:${transportPort?c}"
            - name: GRAAL_INITIAL_MANAGERS
              value: "${initialManagers?json_string}"
            - name: GRAAL_DEFAULT_REPLICAS
              value: "${defaultReplicas?c}"
            - name: GRAAL_NODES_DN
              value: "${certificateSubject?json_string}"
          resources:
            limits:
              cpu: 200m
              memory: 128Mi
            requests:
              cpu: 200m
              memory: 128Mi
          volumeMounts:
            - name: config
              mountPath: /graal-config
            - name: tls
              mountPath: ${tlsPath}
              readOnly: true
            - name: security
              mountPath: /etc/graal-security
              readOnly: true
      containers:
        - name: opensearch
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          command:
            - /bin/sh
            - "-c"
          args:
            - "${startScript?json_string}"
          env:
            - name: DISABLE_INSTALL_DEMO_CONFIG
              value: "true"
            - name: DISABLE_PERFORMANCE_ANALYZER_AGENT_CLI
              value: "true"
            - name: OPENSEARCH_JAVA_OPTS
              value: "-Xms${(memoryMi / 2)?floor?c}m -Xmx${(memoryMi / 2)?floor?c}m"
          ports:
            - name: http
              containerPort: ${httpPort?c}
              protocol: TCP
            - name: transport
              containerPort: ${transportPort?c}
              protocol: TCP
          readinessProbe:
            httpGet:
              path: /_plugins/_security/health
              port: ${httpPort?c}
              scheme: HTTPS
            initialDelaySeconds: 20
            periodSeconds: 10
            failureThreshold: 30
          livenessProbe:
            tcpSocket:
              port: ${httpPort?c}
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
              mountPath: /usr/share/opensearch/data
            - name: config
              mountPath: /usr/share/opensearch/config
            - name: logs
              mountPath: /usr/share/opensearch/logs
            - name: tmp
              mountPath: /tmp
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
