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
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: ${key}-proxy-config
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    datawarehouse_id: ${datawarehouse.id}
data:
  platform-meta-proxy.yml: |-
    ---
    spring:
      application:
        name: <#noparse>${info.app.description}</#noparse>

    thrift:
      use-compact-protocol: false
      bind-address: "0.0.0.0"
      listen-port: <#noparse>${GRAAL_PROXY_TCP_PORT}</#noparse>
      default-catalog: <#noparse>${GRAAL_CATALOG_ID}</#noparse>
      proxy:
        client-host: "${thriftHost}"
        client-port: ${thriftPort?c}
        access-token-uri: "${authUrl}/realms/${tenant.realm}/protocol/openid-connect/token"
        client-id: "${identity.id}"
        client-secret: "${identity.secret}"

    management:
      health:
        azure-key-vault:
          enabled: false
        probes:
          enabled: true
    #  endpoint:
    #    health:
    #      roles: ADMIN
    #      show-components: when-authorized
    #      show-details: when-authorized
      endpoints:
        enabled-by-default: true
        web:
          exposure:
            include: "*"

    banner:
      location: classpath:banner.txt

    server:
      shutdown: graceful
      port: <#noparse>${GRAAL_PROXY_HTTP_PORT}</#noparse>
      undertow:
        accesslog:
          enabled: true
          pattern: '%t %a "%r" %s (%D ms)'

    logging:
      level:
        org.springframework.security: INFO
        org.springframework.security.web: INFO
        fr.layer4.data.job: DEBUG
        graal.systems: DEBUG
        reactor.netty.http.server.AccessLog: DEBUG
