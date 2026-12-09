<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- Un magasin GÉRÉ Neo4j 5.26 (ADR 0120, lot 7 ; Neo4jEngine, KubernetesDataStoreSchedulerAdapter), dans le namespace de
     l'infrastructure FIABLE et privée du locataire, image Harbor `library/neo4j:5.26-<édition>` (uid 7474).
     - Community : UNE réplique, un seul compte (neo4j, NEO4J_AUTH du Secret `${secretName}`, posé au premier démarrage) ;
     - Enterprise (licence ATTESTÉE pour le locataire, sinon 501 avant tout rendu) : NEO4J_ACCEPT_LICENSE_AGREEMENT=yes,
       découverte LIST v2 sur les noms du Service headless, primaires = copies, le reste en secondaires, trafic de cluster
       en TLS MUTUEL ; conteneur `accounts` (même image) : graal_rw (publisher), graal_ro (reader), joints en neo4j+s
       sur le nom headless du pod, certificat vérifié par un magasin de confiance bâti dans /tmp depuis `tls-public` ;
     - bolt REQUIRED en TLS et HTTPS seul (HTTP coupé), sur le certificat AUTO-SIGNÉ du magasin (`${tlsSecretName}`) ;
     - init-container `conf` : la configuration de l'image recopiée dans un emptyDir (l'entrypoint y écrit les NEO4J_*) ;
     - PSA restricted : non-root (7474), toutes capacités retirées, seccomp RuntimeDefault, racine en LECTURE SEULE
       (emptyDir : conf, run, logs, /tmp ; mesuré sous Docker le 2026-11-14 pour Community) ;
     - volume `data` (PVC, /data), politique `Retain` à la suppression ET à la mise à l'échelle.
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
      annotations:
        # Le conteneur des journaux de GET /datastores/{id}/logs : le moteur, pas `accounts` (graal-api le NOMME d'après
        # cette annotation, KubernetesDataStoreSchedulerAdapter.logContainer ; l'apiserver ne la lit pas).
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
        <#-- 288 = 0440 ; le kubelet rend les fichiers root:fsGroup, lisibles par le moteur (uid 7474, groupe 7474). -->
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
        <#-- Le certificat PUBLIC seul, pour le magasin de confiance du conteneur accounts (jamais la clé privée). -->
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
            <#-- Le nom du serveur du pod, couvert par *.<headless>.<ns>.svc : neo4j+s vérifie chaîne ET nom. -->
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
