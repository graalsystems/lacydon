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
- name: proxy-${to_slug(layer.name)}
  image: "docker.io/graalsystems/meta-proxy:${metaProxyVersion}"
  readinessProbe:
    tcpSocket:
      port: 8080
    initialDelaySeconds: 5
    periodSeconds: 10
  livenessProbe:
    tcpSocket:
      port: 8080
    initialDelaySeconds: 15
    periodSeconds: 20
  ports:
    - containerPort: 9093
  terminationMessagePolicy: FallbackToLogsOnError
  resources:
    limits:
      cpu: 200m
      memory: 1G
    requests:
      cpu: 200m
      memory: 1G
  volumeMounts:
    - name: proxy-config
      mountPath: /app/conf/platform-meta-proxy.yml
      readOnly: true
      subPath: platform-meta-proxy.yml
  env:
    - name: GRAAL_TENANT
      value: ${tenant.id}
    - name: GRAAL_DATAWAREHOUSE
      value: ${datawarehouse.id}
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
