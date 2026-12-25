<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- One role (`role`: coordinator or worker) of a DEDICATED SQL engine (ADR 0100, lot 2 —
     KubernetesManagedSqlEngineSchedulerAdapter), rewritten from the legacy dwh.deployment.yaml.ftl:
     - in the namespace of a trusted infrastructure of the tenant, never graal-run;
     - image from Harbor only (graal.datawarehouse.managed.trino.image: graal-runtime/trino, public, so no pull
       secret goes to the tenant's namespace; Starburst: graal.datawarehouse.starburst.image), no other container:
       no metastore proxy, no init image;
     - PSA restricted: non-root (uid ${runAsUser?c} of the image), every capability dropped, seccomp RuntimeDefault,
       no privilege escalation, root filesystem read-only (emptyDir on the data dir and /tmp), no ServiceAccount
       token, no service links;
     - created at ZERO replica (`replicas`), scaled once its NetworkPolicy exists;
     - the coordinator mounts the TLS keystore and the password file (bcrypt) from the Secret ${secretName}; the
       shared secret of the nodes arrives by secretKeyRef, never as a literal;
     - the free labels and environment of the user are NOT rendered (no tolerations, no node selector either);
     - Starburst (2026-10-30): the image comes from a PRIVATE Harbor proxy project, so the pod names ONE pull secret,
       `${name}-pull` (kubernetes.io/dockerconfigjson, the platform's pull-only robot, created by graal-api, owned by the
       coordinator), only when the image is under graal.datawarehouse.starburst.pull.image-prefix (`pullSecretName`); the SEP image carries neither curl nor grep (measured on
       starburst-enterprise:482-e.6), so its probes are httpGet on /v1/info; SEP reads its licence from the RELATIVE
       path etc/starburstdata.license (string of JSONLicenseProvider, 482-e.6), resolved against the launcher's working
       directory, the data dir: the launcher itself links <data dir>/etc to the configuration dir, which carries the
       file, and refuses to start if <data dir>/etc already exists (measured on dev, 2026-10-30) — so the file is
       mounted under the configuration dir and the install dir, never under the data dir. -->
<#assign coordinator = (role == 'coordinator')>
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${name}-${role}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: "${dataWarehouse.id?json_string}"
    type: ${engine}
    component: ${role}
    instance_type: "${(coordinator?then(coordinatorInstanceType, workerInstanceType))?json_string}"
spec:
  replicas: ${replicas?c}
  revisionHistoryLimit: 2
  strategy:
    type: ${coordinator?then('Recreate', 'RollingUpdate')}
  selector:
    matchLabels:
      app: ${name}
      component: ${role}
  template:
    metadata:
      labels:
        tenant_id: "${tenant.id?json_string}"
        datawarehouse_id: "${dataWarehouse.id?json_string}"
        type: ${engine}
        app: ${name}
        component: ${role}
    spec:
      automountServiceAccountToken: false
      enableServiceLinks: false
      terminationGracePeriodSeconds: 30
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
<#if pullSecretName??>
      imagePullSecrets:
        - name: ${pullSecretName}
</#if>
      containers:
        - name: ${engine}
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=runAsUser/></@indent>
          ports:
            - name: http
              containerPort: ${httpPort?c}
              protocol: TCP
<#if coordinator>
            - name: https
              containerPort: ${httpsPort?c}
              protocol: TCP
</#if>
          <#-- /v1/info answers without authentication on the node port; it says 200 as soon as HTTP listens, with
               "starting":true — wait for "starting":false (measured on dev on 2026-10-05, deploy/graal trino.yaml). -->
<#if engine == 'starburst'>
          <#-- No curl in the SEP image: /v1/info answers 200 as soon as HTTP listens ("starting" not read). -->
          startupProbe:
            httpGet:
              path: /v1/info
              port: http
            periodSeconds: 5
            timeoutSeconds: 3
            failureThreshold: 60
          readinessProbe:
            httpGet:
              path: /v1/info
              port: http
            periodSeconds: 10
            timeoutSeconds: 3
<#else>
          startupProbe:
            exec:
              command: ["sh", "-c", "curl -sf http://localhost:${httpPort?c}/v1/info | grep -q '\"starting\":false'"]
            periodSeconds: 5
            timeoutSeconds: 3
            failureThreshold: 60
          readinessProbe:
            exec:
              command: ["sh", "-c", "curl -sf http://localhost:${httpPort?c}/v1/info | grep -q '\"starting\":false'"]
            periodSeconds: 10
            timeoutSeconds: 3
</#if>
          livenessProbe:
            httpGet:
              path: /v1/info
              port: http
            periodSeconds: 20
            timeoutSeconds: 5
            failureThreshold: 3
          env:
            - name: TRINO_SHARED_SECRET
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: shared-secret
<#if iceberg??>
            <#-- ADR 0104, lot 2: client_id:client_secret of the engine's own principal (Polaris, through the graal-api
                 relay). Read by the catalog file (${'$'}{ENV:ICEBERG_CREDENTIAL}); never written in a manifest. -->
            - name: ICEBERG_CREDENTIAL
              valueFrom:
                secretKeyRef:
                  name: ${secretName}
                  key: iceberg-credential
</#if>
          resources:
            limits:
              cpu: "${coordinator?then(coordinatorCpu, workerCpu)}"
              memory: ${(coordinator?then(coordinatorMemoryMi, workerMemoryMi))?c}Mi
            requests:
              cpu: "${coordinator?then(coordinatorCpu, workerCpu)}"
              memory: ${(coordinator?then(coordinatorMemoryMi, workerMemoryMi))?c}Mi
          volumeMounts:
            - name: config
              mountPath: ${confDir}
              readOnly: true
<#if coordinator>
            - name: auth
              mountPath: /etc/graal-auth
              readOnly: true
</#if>
<#if (hive.kerberos)??>
            <#-- ADR 0106, H2c: the keytab of the hive catalog, on ALL nodes (workers read HDFS). -->
            - name: kerberos
              mountPath: /etc/graal-krb5
              readOnly: true
</#if>
            - name: data
              mountPath: /data/engine
<#if engine == 'starburst'>
            <#-- etc/starburstdata.license, relative: the launcher's <data dir>/etc link reaches it in the
                 configuration dir; the install dir follows the layout of Starburst's documentation. -->
            - name: licence
              mountPath: /usr/lib/starburst/etc
              readOnly: true
</#if>
            - name: tmp
              mountPath: /tmp
      volumes:
        <#-- Projected: the ConfigMap, plus (Starburst) the operator's licence from the Secret, in the SAME
             configuration directory, where the engine looks for starburstdata.license. -->
        - name: config
          projected:
            sources:
              - configMap:
                  name: ${configName}
                  items:
                    - key: config-${role}.properties
                      path: config.properties
                    - key: node.properties
                      path: node.properties
                    - key: jvm.config
                      path: jvm.config
                    - key: log.properties
                      path: log.properties
                    - key: ${catalog}.properties
                      path: catalog/${catalog}.properties
<#if hive??>
                    - key: ${hive.catalog}.properties
                      path: catalog/${hive.catalog}.properties
</#if>
<#if iceberg??>
                    - key: ${iceberg.catalog}.properties
                      path: catalog/${iceberg.catalog}.properties
</#if>
<#if (hive.kerberos)??>
                    - key: krb5.conf
                      path: krb5.conf
</#if>
<#if coordinator>
                    - key: password-authenticator.properties
                      path: password-authenticator.properties
                    - key: access-control.properties
                      path: access-control.properties
                    - key: rules.json
                      path: rules.json
<#if decisions??>
                    - key: access-control-opa.properties
                      path: access-control-opa.properties
</#if>
</#if>
<#if engine == 'starburst'>
              - secret:
                  name: ${secretName}
                  items:
                    - key: starburstdata.license
                      path: starburstdata.license
</#if>
<#if coordinator>
        <#-- 288 = 0440: the group (fsGroup ${podFsGroup?c}) reads, nobody writes. -->
        - name: auth
          secret:
            secretName: ${secretName}
            defaultMode: 288
            items:
              - key: password.db
                path: password.db
              - key: keystore.pem
                path: keystore.pem
<#if decisions??>
              - key: opa-context.properties
                path: opa-context.properties
</#if>
</#if>
<#if (hive.kerberos)??>
        <#-- 288 = 0440: the group (fsGroup ${podFsGroup?c}) reads, nobody writes. -->
        - name: kerberos
          secret:
            secretName: ${secretName}
            defaultMode: 288
            items:
              - key: krb5.keytab
                path: krb5.keytab
</#if>
<#if engine == 'starburst'>
        <#-- 288 = 0440: the group (fsGroup ${podFsGroup?c}) reads, nobody writes. -->
        - name: licence
          secret:
            secretName: ${secretName}
            defaultMode: 288
            items:
              - key: starburstdata.license
                path: starburstdata.license
</#if>
        - name: data
          emptyDir:
            sizeLimit: 2Gi
        - name: tmp
          emptyDir:
            sizeLimit: 1Gi
