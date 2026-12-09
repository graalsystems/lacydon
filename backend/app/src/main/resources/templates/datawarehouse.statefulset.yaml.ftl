<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- Un entrepôt GÉRÉ postgresql, mysql ou mariadb (ADR 0100, KubernetesManagedDatabaseSchedulerAdapter) : UN
     StatefulSet d'UNE réplique dans le namespace de l'infrastructure FIABLE du locataire (jamais graal-run, jamais
     le namespace de la plateforme), sur l'image Harbor `dockerhub-proxy` (graal.datawarehouse.managed.images.*).
     - le volume vient d'un volumeClaimTemplate ; `Retain` à la suppression ET à la mise à l'échelle : arrêter
       (0 réplique) ou supprimer l'entrepôt ne détruit pas les données, seul `?purge=true` retire les volumes ;
     - le mot de passe du superutilisateur (déploiement et administration, JAMAIS le JDBC de l'entrepôt) et celui du
       compte en lecture seule `graal_ro` (créé par init.sh, monté depuis ce même Secret) viennent du Secret `${secretName}` (créé juste après, possédé par ce
       StatefulSet) par secretKeyRef : jamais en clair dans le gabarit ;
     - PSA restricted : non-root (uid 999 de l'image), toutes les capacités retirées, seccomp RuntimeDefault,
       pas d'élévation de privilège, fsGroup 999 pour que le volume soit inscriptible ;
     - racine en lecture seule pour les trois moteurs (emptyDir sur le dossier d'exécution du moteur et sur /tmp) :
       prouvé sur k3d avec PSA restricted pour postgresql, mysql 8.4 et mariadb 11.4 (0 redémarrage) ;
     - TLS (suite du lot 1, 2026-10-30) : certificat AUTO-SIGNÉ généré par graal-api (noms du Service en SAN), clé et
       certificat dans le Secret `<nom>-tls` (kubernetes.io/tls, possédé par ce StatefulSet), montés en
       0600 : le kubelet y ajoute la lecture du groupe fsGroup (fichier root:fsGroup 0640), ce que postgres
       accepte pour une clé possédée par root (il refuse une clé lisible par « les autres ») et qui laisse le moteur
       (uid 999, groupe fsGroup 999) la lire. Offert, PAS imposé : les clients en `sslmode=disable` (pymysql,
       psycopg sans réglage) continuent de se connecter ; graal-api, lui, se connecte en verify-full contre le
       certificat épinglé. Absent du modèle (`tlsSecretName`) : l'entrepôt d'avant, sans TLS.
     - PostgreSQL, boucle locale fermée (ADR 0100, addendum du 2026-11-12, suite) : l'image officielle met `trust` sur
       la socket et sur 127.0.0.1/::1 — un `kubectl port-forward` ouvrait tout compte sans mot de passe. Le serveur
       lit le `pg_hba.conf` RENDU PAR LA PLATEFORME (`-c hba_file=…`, priorité sur postgresql.conf et ALTER SYSTEM),
       que le kubelet écrit depuis l'annotation `graal.systems/pg-hba` du pod (volume downwardAPI, lecture seule) :
       scram-sha-256 partout, aucune règle `trust`. Le fichier du volume n'est plus lu (une base d'avant est corrigée
       au `start` suivant, qui re-rend ce gabarit quand l'annotation diffère) ; une base neuve l'initialise aussi en
       scram (`POSTGRES_INITDB_ARGS`, défense en profondeur). MySQL et MariaDB : aucun compte sans mot de passe ni
       par socket dans leurs images (mesuré), rien à changer.
     Ni ServiceAccount (aucun jeton monté), ni Ingress, ni ConfigMap. Les labels et l'environnement libres de
     l'utilisateur ne sont PAS rendus. -->
---
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: ${dataWarehouse.id}
    type: ${engine}
    instance_type: "${instanceType?json_string}"
spec:
  replicas: ${replicas?c}
  serviceName: ${name}
  podManagementPolicy: OrderedReady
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
        datawarehouse_id: ${dataWarehouse.id}
        type: ${engine}
        app: ${name}
<#if pgHba??>
      annotations:
        ${pgHbaAnnotation}: "${pgHba?json_string}"
</#if>
    spec:
      automountServiceAccountToken: false
      enableServiceLinks: false
      terminationGracePeriodSeconds: 60
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      volumes:
        - name: run
          emptyDir:
            sizeLimit: 64Mi
        - name: tmp
          emptyDir:
            sizeLimit: 1Gi
        <#-- init.sh (read-only account) comes from the Secret, not from a ConfigMap: 365 = 0555. -->
        - name: init
          secret:
            secretName: ${secretName}
            defaultMode: 365
            items:
              - key: init.sh
                path: init.sh
<#if tlsSecretName??>
        <#-- 384 = 0600 ; le kubelet ajoute la lecture du groupe fsGroup (0640, root:fsGroup). -->
        - name: tls
          secret:
            secretName: ${tlsSecretName}
            defaultMode: 384
            items:
              - key: tls.crt
                path: tls.crt
              - key: tls.key
                path: tls.key
</#if>
<#if pgHba??>
        <#-- Le pg_hba.conf de la plateforme, écrit par le kubelet depuis l'annotation du pod : ni ConfigMap, ni Secret
             (le Role n'a pas `patch secrets`, une base d'avant n'aurait pas pu le recevoir). 292 = 0444. -->
        - name: hba
          downwardAPI:
            defaultMode: 292
            items:
              - path: pg_hba.conf
                fieldRef:
                  fieldPath: metadata.annotations['${pgHbaAnnotation}']
</#if>
<#if migrationSecretName??>
        - name: accounts-tmp
          emptyDir:
            sizeLimit: 16Mi
</#if>
      containers:
        - name: database
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=readOnlyRootFilesystem runAsUser=runAsUser/></@indent>
          <#-- `args` remplace le CMD de l'image : il en reprend le premier mot (postgres, mysqld, mariadbd), et
               l'entrypoint officiel passe les mêmes options au serveur temporaire de l'initialisation (le pg_hba.conf
               de la plateforme vaut donc dès l'init : init.sh s'y connecte par la socket avec PGPASSWORD, que
               l'entrypoint exporte). -->
<#if engine == 'postgresql'>
          args:
            - postgres
            - "-c"
            - hba_file=${pgHbaPath}/pg_hba.conf
<#if tlsSecretName??>
            - "-c"
            - ssl=on
            - "-c"
            - ssl_cert_file=${tlsPath}/tls.crt
            - "-c"
            - ssl_key_file=${tlsPath}/tls.key
</#if>
<#elseif tlsSecretName??>
          args:
            - ${(engine == 'mysql')?then('mysqld', 'mariadbd')}
            - --ssl-cert=${tlsPath}/tls.crt
            - --ssl-key=${tlsPath}/tls.key
</#if>
          env:
<#if engine == 'postgresql'>
            - name: POSTGRES_USER
              value: "${adminUser?json_string}"
            - name: POSTGRES_DB
              value: "${database?json_string}"
            - name: PGDATA
              value: "/var/lib/postgresql/data/pgdata"
            <#-- Un volume NEUF s'initialise sans `trust` (sa propre copie de pg_hba.conf, que hba_file rend inutile :
                 défense en profondeur si le volume est un jour relu sans le fichier de la plateforme). -->
            - name: POSTGRES_INITDB_ARGS
              value: "${pgInitdbArgs?json_string}"
            - name: POSTGRES_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: password
<#elseif engine == 'mysql'>
            - name: MYSQL_DATABASE
              value: "${database?json_string}"
            - name: MYSQL_ROOT_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: password
<#else>
            - name: MARIADB_DATABASE
              value: "${database?json_string}"
            - name: MARIADB_ROOT_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: password
</#if>
            - name: GRAAL_RO_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: ro-password
          ports:
            - name: db
              containerPort: ${port?c}
              protocol: TCP
          <#-- TCP : pendant l'initialisation, le serveur temporaire n'écoute que sur son socket Unix. -->
          readinessProbe:
            tcpSocket:
              port: ${port?c}
            initialDelaySeconds: 10
            periodSeconds: 5
            failureThreshold: 24
          livenessProbe:
            tcpSocket:
              port: ${port?c}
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
              mountPath: ${dataPath}
            - name: run
              mountPath: ${runPath}
            - name: tmp
              mountPath: /tmp
            - name: init
              mountPath: /docker-entrypoint-initdb.d
              readOnly: true
<#if tlsSecretName??>
            - name: tls
              mountPath: ${tlsPath}
              readOnly: true
</#if>
<#if pgHba??>
            - name: hba
              mountPath: ${pgHbaPath}
              readOnly: true
</#if>
<#if migrationSecretName??>
        <#-- Le compte de MIGRATION (ADR 0100, addendum du 2026-11-12) : ce conteneur attend le serveur sur la boucle du
             pod, crée ou réaligne `graal_migrate` (écriture, jamais superutilisateur) à CHAQUE démarrage du pod, puis
             attend. Même image et mêmes variables du superutilisateur que le moteur (le superutilisateur ne sort pas du
             namespace) ; mot de passe du compte depuis `${migrationSecretName}`. Aucune sonde : un compte absent ne rend
             ni la base `failed` ni son pod non prêt. Script : KubernetesManagedDatabaseSchedulerAdapter.accountsContainerScript. -->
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
<#if engine == 'postgresql'>
            - name: POSTGRES_USER
              value: "${adminUser?json_string}"
            - name: POSTGRES_DB
              value: "${database?json_string}"
            - name: POSTGRES_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: password
<#elseif engine == 'mysql'>
            - name: MYSQL_DATABASE
              value: "${database?json_string}"
            - name: MYSQL_ROOT_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: password
<#else>
            - name: MARIADB_DATABASE
              value: "${database?json_string}"
            - name: MARIADB_ROOT_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: password
</#if>
            - name: GRAAL_MIGRATE_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: ${migrationSecretName}
                  key: password
          resources:
            limits:
              cpu: 50m
              memory: 64Mi
            requests:
              cpu: 50m
              memory: 64Mi
          volumeMounts:
            - name: accounts-tmp
              mountPath: /tmp
</#if>
  volumeClaimTemplates:
    - metadata:
        name: data
        labels:
          tenant_id: "${tenant.id?json_string}"
          datawarehouse_id: ${dataWarehouse.id}
          type: ${engine}
      spec:
        accessModes:
          - ReadWriteOnce
<#if storageClass??>
        storageClassName: "${storageClass?json_string}"
</#if>
        resources:
          requests:
            storage: ${storageSize}
