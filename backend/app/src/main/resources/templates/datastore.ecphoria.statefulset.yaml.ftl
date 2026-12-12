<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- Un magasin GÉRÉ Ecphoria (ADR 0120 ; EcphoriaEngine, KubernetesDataStoreSchedulerAdapter) : UN StatefulSet de
     `replicas` nœuds dans le namespace de l'infrastructure FIABLE et privée du locataire (jamais graal-run, jamais le
     namespace de la plateforme), image `ecphoria` fournie par l'exploitant (aucune image par défaut dans le code), uid 1000.
     - REST + MCP sur ${httpPort?c} en HTTP CLAIR par défaut (`tls` faux : la NetworkPolicy du magasin et les clés d'API sont
       la frontière) ; `tls` vrai (réglage d'exploitant graal.datastore.ecphoria.tls) : le certificat AUTO-SIGNÉ du magasin
       (Secret `${tlsSecretName}`) est monté sous `${tlsPath}`, ECPHORIA_GATEWAY__TLS__CERT_PATH et _KEY_PATH le désignent,
       les sondes passent en HTTPS. Rendu de gabarit seulement : voir EcphoriaEngine ;
     - `podManagementPolicy: Parallel` : un groupe Raft démarre tous ses nœuds ensemble, le plus petit identifiant fonde le
       groupe, les autres sont tirés dedans par le chef ;
     - groupe Raft seulement au-delà d'une réplique (`clusterSize` > 1) : le script de EcphoriaEngine bâtit la liste des
       voteurs sur le Service headless ; le secret partagé des RPC vient du Secret `${secretName}` ;
     - clés d'API : seules les EMPREINTES (`gateway-api-keys`) vont à Ecphoria, par secretKeyRef, jamais en clair dans le
       gabarit ; `/health` (vivacité) et `/ready` (prêt : un chef Raft existe) répondent sans clé ;
     - PSA restricted : non-root (1000), toutes capacités retirées, seccomp RuntimeDefault, pas d'élévation, racine en
       LECTURE SEULE : le moteur n'écrit que sous /data (le volume) et /tmp (emptyDir : préparation des sauvegardes) ;
       répertoire de travail /data (les chemins relatifs du moteur, audit et journal Raft, y tombent) ;
     - volumes : un volumeClaimTemplate `data`, politique `Retain` à la suppression ET à la mise à l'échelle : arrêter
       (0 réplique) ou supprimer garde les données, seul `?purge=true` les retire.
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
