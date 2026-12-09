<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- The MANAGED Kerberos KDC of a tenant (lot KG1 — KubernetesManagedKdcSchedulerAdapter), image runtime-images/kdc:
     - in the namespace of a trusted infrastructure PRIVATE to the tenant, never graal-run;
     - stateless: graal-kdc.sh builds the database IN MEMORY (emptyDir medium Memory) from the root key (Secret
       ${rootSecretName}, key root, mounted read-only, 0440 + fsGroup) and GRAAL_KDC_PRINCIPALS; same root + same list =
       same database, so a new list is a new pod template: RollingUpdate maxUnavailable 0 / maxSurge 1, no outage, and a
       TGT issued by the old pod is honoured by the new one (same krbtgt key);
     - PSA restricted: uid 10001, every capability dropped, seccomp RuntimeDefault, no privilege escalation, root
       filesystem read-only, no ServiceAccount token, no service links;
     - created at ZERO replica (`replicas`), scaled once its NetworkPolicy exists;
     - the template annotation ${generationAnnotation} is the fingerprint of the list: changing the list changes it. -->
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    kerberos_kdc_id: "${kdc.id?json_string}"
    app: ${name}
spec:
  replicas: ${replicas?c}
  revisionHistoryLimit: 2
  <#-- The new pod stays ready a moment before the old one is told to stop (kube-proxy adds its endpoint). -->
  minReadySeconds: 3
  strategy:
    type: RollingUpdate
    rollingUpdate:
      maxUnavailable: 0
      maxSurge: 1
  selector:
    matchLabels:
      app: ${name}
  template:
    metadata:
      labels:
        tenant_id: "${tenant.id?json_string}"
        kerberos_kdc_id: "${kdc.id?json_string}"
        app: ${name}
      annotations:
        ${generationAnnotation}: "${generation}"
    spec:
      automountServiceAccountToken: false
      enableServiceLinks: false
      terminationGracePeriodSeconds: 15
      <@indent count=6><@securitycontext.podSecurityContext runAsUser=true/></@indent>
      containers:
        - name: kdc
          image: ${image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=10001/></@indent>
          env:
            - name: GRAAL_KDC_REALM
              value: "${kdc.realm?json_string}"
            - name: GRAAL_KDC_PRINCIPALS
              value: "${principals?json_string}"
            - name: GRAAL_KDC_PORT
              value: "${kdcPort?c}"
          <#-- Lot KG2a: PKINIT for the users' SSO tickets (sso_users of the KDC). The authority and the KDC certificate are
               derived from the root key IN the pod (graal-kdc.sh), the Secret still carries the root key alone. -->
          <#if pkinit!false>
            - name: GRAAL_KDC_PKINIT
              value: "1"
          </#if>
          <#-- Lot KG3: the cross-realm trusts (PARTNER:in:kvno[:kvno-1]). No secret: the image derives each trust password
               from the root key; absent without trust (the template of a KDC without trust is the one of KG2). -->
          <#if (trusts!"")?has_content>
            - name: GRAAL_KDC_TRUSTS
              value: "${trusts?json_string}"
          </#if>
          <#-- Revue de DK1 (2026-12-06): the maximum life of the users' tickets (-maxlife of the :sso principals), absent at
               the default of the image (8 h): the template of an existing KDC does not change. -->
          <#if (userMaxLife!"")?has_content>
            - name: GRAAL_KDC_USER_MAXLIFE
              value: "${userMaxLife?json_string}"
          </#if>
          ports:
            - name: kerberos-tcp
              containerPort: ${kdcPort?c}
              protocol: TCP
            - name: kerberos-udp
              containerPort: ${kdcPort?c}
              protocol: UDP
          <#-- A rollout without outage (measured on k3d, 2026-11-08: 1 TGS refused out of 16 without it): the old pod keeps
               answering while its endpoint leaves the Service, then krb5kdc gets SIGTERM. -->
          lifecycle:
            preStop:
              exec:
                command: ["sleep", "5"]
          readinessProbe:
            tcpSocket:
              port: ${kdcPort?c}
            periodSeconds: 2
            timeoutSeconds: 2
          livenessProbe:
            tcpSocket:
              port: ${kdcPort?c}
            initialDelaySeconds: 10
            periodSeconds: 20
            timeoutSeconds: 3
          resources:
            requests:
              cpu: 10m
              memory: 32Mi
            limits:
              cpu: 200m
              memory: 64Mi
          volumeMounts:
            - name: root
              mountPath: /etc/graal-kdc
              readOnly: true
            - name: database
              mountPath: /var/lib/graal-kdc
      volumes:
        <#-- 288 = 0440: the group (fsGroup 10001) reads, nobody writes. -->
        - name: root
          secret:
            secretName: ${rootSecretName}
            defaultMode: 288
            items:
              - key: root
                path: root
        - name: database
          emptyDir:
            medium: Memory
            sizeLimit: 32Mi
