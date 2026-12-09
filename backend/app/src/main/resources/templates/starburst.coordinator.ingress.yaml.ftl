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
kind: Ingress
apiVersion: networking.k8s.io/v1
metadata:
  name: ${key}-coordinator
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    datawarehouse_id: ${datawarehouse.id}
  annotations:
    nginx.ingress.kubernetes.io/proxy-buffer-size: "16k"
    nginx.org/proxy-buffer-size: "16k"          # 16k of buffers from pool used for headers
    nginx.org/proxy-buffers: "8 16k"            # Buffer pool = 8 buffers of 16k
    nginx.org/websocket-services: coordinator-${datawarehouse.id}
    cert-manager.io/cluster-issuer: selfsigned-certificate-cluster-issuer
spec:
  ingressClassName: nginx
  rules:
  - host: ${publicHost}
    http:
      paths:
      - backend:
          service:
            name: coordinator-${datawarehouse.id}
            port:
              number: 8080
        path: /
        pathType: Prefix
  tls:
    - secretName: ${key}-tls-dwh
      hosts:
        - ${publicHost}
