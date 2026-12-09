<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- Un magasin GÉRÉ OpenSearch (ADR 0120, lot 6 ; OpenSearchEngine, KubernetesDataStoreSchedulerAdapter) : UN StatefulSet de
     `replicas` nœuds (1, ou 3 et plus) dans le namespace de l'infrastructure FIABLE et privée du locataire, image Harbor
     `opensearchproject/opensearch:<version>` (uid 1000).
     - TOUJOURS en mode cluster : seed hosts = le Service headless `${headlessName}` (publishNotReadyAddresses), premiers
       gestionnaires = les trois premiers membres ; `podManagementPolicy: Parallel` (OrderedReady attendrait un quorum
       qui ne vient jamais) ;
     - init-container `config` (même image, racine en lecture seule) : configuration de l'image recopiée dans un emptyDir,
       certificat sous config/graal-tls, utilisateurs internes (CONDENSÉS bcrypt du Secret `${secretName}`), rôles
       graal_rw / graal_ro, opensearch.yml — script figé d'OpenSearchEngine, aucune valeur de l'utilisateur ;
     - transport ${transportPort?c} et HTTP ${httpPort?c} en TLS sur le certificat AUTO-SIGNÉ du magasin (`${tlsSecretName}`),
       autorité de lui-même ; nodes_dn = son sujet ;
     - node.store.allow_mmap: false (vm.max_map_count hors d'atteinte sous PSA restricted) ; le bootstrap check nofile
       (≥ 65535) dépend du LimitNOFILE de containerd sur les nœuds (non vérifié ici) ;
     - sonde : /_plugins/_security/health, sans identifiant (mesuré : 200 sans compte, 401 ailleurs) ;
     - PSA restricted : non-root (1000), toutes capacités retirées, seccomp RuntimeDefault, racine en LECTURE SEULE
       (emptyDir : config, logs, /tmp ; mesuré sous Docker le 2026-11-14) ;
     - volume `data` (PVC), politique `Retain` à la suppression ET à la mise à l'échelle.
     Ni ServiceAccount, ni Ingress, ni ConfigMap. Labels et options libres de l'utilisateur NON rendus. -->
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
