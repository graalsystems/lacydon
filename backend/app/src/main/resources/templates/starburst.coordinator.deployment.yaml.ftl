<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- ADR 0083, lot L0 : labels, selecteurs, tolerances et variables de l'utilisateur par labels.ftl. -->
<#import "labels.ftl" as labels>
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${key}-coordinator
  namespace: ${namespace}
  labels:
    role: coordinator
    instance_type: "${datawarehouse.options.coordinatorInstanceType?json_string}"
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: "${datawarehouse.id?json_string}"
spec:
  replicas: 1
  selector:
    matchLabels:
      role: coordinator
      app: ${key}-coordinator
  strategy:
    type: Recreate
  template:
    metadata:
      labels:
        role: coordinator
        tenant_id: "${tenant.id?json_string}"
        datawarehouse_id: "${datawarehouse.id?json_string}"
        app: ${key}-coordinator
        <#if datawarehouse.metadata.any()['labels']?has_content>
          <#list datawarehouse.metadata.any()['labels'] as k, v>
          <#if labels.isUserLabel(k)>
        "${k?json_string}": "${labels.text(v)?json_string}"
          </#if>
          </#list>
        </#if>
    spec:
      <#if datawarehouse.metadata.any()['affinity']?has_content>
      nodeSelector:
        <#list datawarehouse.metadata.any()['affinity'] as k, v>
        "${k?json_string}": "${labels.text(v)?json_string}"
        </#list>
      </#if>
      <#if datawarehouse.metadata.any()['toleration']?has_content>
      tolerations:
        <#list datawarehouse.metadata.any()['toleration'] as k, v>
        - effect: "NoSchedule"
          key: "${k?json_string}"
          operator: "Equal"
          value: "${labels.text(v)?json_string}"
        </#list>
      </#if>
      terminationGracePeriodSeconds: 300
      initContainers:
        - name: starburst-enterprise-init
          image: "${registry}/starburst-enterprise-init:1.5.6"
          imagePullPolicy: IfNotPresent
          resources:
            limits:
              cpu: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].cpus}
              memory: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].memory.toMegabytes()?c + 'M'}
            requests:
              cpu: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].cpus}
              memory: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].memory.toMegabytes()?c + 'M'}
          env:
            - name: POD_IP
              valueFrom:
                fieldRef:
                  fieldPath: status.podIP
            - name: POD_NAMESPACE
              valueFrom:
                fieldRef:
                  fieldPath: metadata.namespace
          volumeMounts:
            - name: starburst-config
              mountPath: /work-dir
            - name: starburst-config-updated
              mountPath: /etc/starburst
            - name: starburst-license-json
              mountPath: /starburst-license-json
          command:
            - starburst-conf-cli
            - generate
            - --values-yaml
            - /work-dir/values.yaml
            - --config-type
            - COORDINATOR
            - --starburst-config-dir
            - /etc/starburst
            - --starburst-license-dir
            - /starburst-license-json
            - --ip
            - $(POD_IP)
            - --k8s-namespace
            - $(POD_NAMESPACE)
            - --chart-version
            - 429.1.0
      containers:
<#list layers as layer>
<@indent count=8>
  <#include "metastore.proxy.container.yaml.ftl">
</@indent>
            - name: GRAAL_CATALOG_ID
              value: ${layer['id']}
            - name: GRAAL_PROXY_TCP_PORT
              value: ${layer['tcpPort']?c}
            - name: GRAAL_PROXY_HTTP_PORT
              value: ${layer['httpPort']?c}
</#list>
        - name: coordinator
          image: "${registry}/${image}:${version}"
          imagePullPolicy: IfNotPresent
          startupProbe:
            httpGet:
              scheme: HTTP
              path: /v1/readiness
              port: 8080
            failureThreshold: 40
            periodSeconds: 10
          readinessProbe:
            httpGet:
              scheme: HTTP
              path: /v1/readiness
              port: 8080
            timeoutSeconds: 5
            periodSeconds: 10
            failureThreshold: 3
          livenessProbe:
            httpGet:
              scheme: HTTP
              path: /v1/info
              port: 8080
            timeoutSeconds: 5
            periodSeconds: 60
            failureThreshold: 3
          ports:
            - containerPort: 8080
            - containerPort: 8443
          terminationMessagePolicy: FallbackToLogsOnError
          resources:
            limits:
              cpu: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].cpus}
              memory: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].memory.toMegabytes()?c + 'M'}
            requests:
              cpu: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].cpus}
              memory: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].memory.toMegabytes()?c + 'M'}
          volumeMounts:
            - name: starburst-config-updated
              mountPath: /etc/starburst
            - name: starburst-license-json
              mountPath: /starburst-license-json
            - name: prometheus-volume
              mountPath: /etc/starburst/telemetry
            - name: podinfo
              mountPath: /etc/podinfo
            - name: tokens-hive-volume
              mountPath: /hadoop/tokens-file
              readOnly: true
              subPath: tokens
          env:
        <#if datawarehouse.metadata.any()['env']?has_content>
          <#list datawarehouse.metadata.any()['env'] as k, v>
            - name: "${k?json_string}"
              value: "${labels.text(v)?json_string}"
          </#list>
        </#if>
            - name: PORT
              value: "8080"
            - name: GRAAL_TENANT
              value: "${tenant.id?json_string}"
            - name: GRAAL_DATAWAREHOUSE
              value: "${datawarehouse.id?json_string}"
            - name: HADOOP_TOKEN_FILE_LOCATION
              value: /hadoop/tokens-file
            - name: NODE_NAME
              valueFrom:
                fieldRef:
                  fieldPath: spec.nodeName
            - name: POD_NAME
              valueFrom:
                fieldRef:
                  fieldPath: metadata.name
            - name: POD_IP
              valueFrom:
                fieldRef:
                  fieldPath: status.podIP
            - name: POD_ID
              valueFrom:
                fieldRef:
                  fieldPath: metadata.uid
            - name: POD_NAMESPACE
              valueFrom:
                fieldRef:
                  fieldPath: metadata.namespace
            - name: NODE_IP
              valueFrom:
                fieldRef:
                  fieldPath: status.hostIP
      volumes:
        - name: starburst-config
          configMap:
            name: ${key}-config
            defaultMode: 493
        - name: proxy-config
          configMap:
            name: ${key}-proxy-config
            defaultMode: 493
        - name: starburst-license-json
          configMap:
            name: ${key}-license
            defaultMode: 493
        - name: starburst-config-updated
          emptyDir: {}
        - name: prometheus-volume
          configMap:
            name: ${key}-coordinator-p8s
        - name: tokens-hive-volume
          configMap:
            defaultMode: 493
            name: ${key}-tokens-hive-configmap
        - name: podinfo
          downwardAPI:
            items:
              - path: "labels"
                fieldRef:
                  fieldPath: metadata.labels
              - path: "annotations"
                fieldRef:
                  fieldPath: metadata.annotations
      imagePullSecrets:
        - name: ${datawarehouse.id}-s
        - name: ${datawarehouse.id}-sb-s
