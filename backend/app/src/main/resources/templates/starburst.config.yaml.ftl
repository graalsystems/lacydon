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
  name: ${key}-config
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    datawarehouse_id: ${datawarehouse.id}
data:
  values.yaml: |-
    additionalVolumes: []
    cache:
      diskUsagePercentage: 80
      enabled: false
      ttl: 7d
      volume:
        emptyDir: {}
    catalogs:
      tpch: |
        connector.name=tpch
<#list layers as layer>
      ${layer['name']}: |
        connector.name=hive
        hive.metastore=thrift
        hive.metastore.uri=thrift://localhost:${layer['tcpPort']?c}
</#list>
    commonLabels: {}
    coordinator:
      additionalExposedPorts: {}
      additionalProperties: |
        insights.persistence-enabled=true
        insights.metrics-persistence-enabled=true
        insights.query-history.store-query-plan=false
        insights.jdbc.url=jdbc:postgresql://postgres-${datawarehouse.id}.${namespace}.svc.cluster.local:5432/insights
        insights.jdbc.user=devuser
        insights.jdbc.password=${insightsDbPassword}
      affinity: {}
      deploymentAnnotations: {}
      envFrom: []
      etcFiles:
        jvm.config: |
          -server
          -XX:G1HeapRegionSize=32M
          -XX:+ExplicitGCInvokesConcurrent
          -XX:+HeapDumpOnOutOfMemoryError
          -XX:-OmitStackTraceInFastThrow
          -XX:ReservedCodeCacheSize=512M
          -XX:PerMethodRecompilationCutoff=10000
          -XX:PerBytecodeRecompilationCutoff=10000
          -Djdk.attach.allowAttachSelf=true
          -Djdk.nio.maxCachedBufferSize=2000000
          -XX:+UnlockDiagnosticVMOptions
          -XX:+UseAESCTRIntrinsics
          -Dfile.encoding=UTF-8
          --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
          --add-opens=java.base/java.nio=ALL-UNNAMED
          --add-opens=java.base/java.lang=ALL-UNNAMED
          --add-opens=java.security.jgss/sun.security.krb5=ALL-UNNAMED
          -XX:+UseG1GC
          -agentpath:/usr/lib/starburst/bin/libjvmkill.so
        other: {}
        properties:
          config.properties: |
            http-server.process-forwarded=true
          log.properties: |
            # Enable verbose logging from Starburst Enterprise
            #io.trino=DEBUG
            #com.starburstdata.presto=DEBUG
          node.properties: |
            node.environment=sepdev
            node.data-dir=/data/starburst
            plugin.dir=/usr/lib/starburst/plugin
            node.server-log-file=/var/log/starburst/server.log
            node.launcher-log-file=/var/log/starburst/launcher.log
      heapHeadroomPercentage: 30
      heapSizePercentage: 90
      initContainers: []
      nodeMemoryHeadroom: 2Gi
      nodeSelector: {}
      podAnnotations: {}
      priorityClassName: null
      resources:
        cpu: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].cpus}
        memory: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].memory.toMegabytes()?c + 'M'}
        requests:
          cpu: ${instanceTypes[datawarehouse.options.coordinatorInstanceType].cpus}
      securityContext: {}
      sidecars: []
      tolerations: []
    environment: sep-dev
    expose:
      clusterIp:
        name: starburst
        ports:
          http:
            port: 8080
      ingress:
        annotations:
          cert-manager.io/cluster-issuer: selfsigned-certificate-cluster-issuer
        host: ${publicHost}
        ingressClassName: nginx
        ingressName: ${key}-coordinator
        path: /
        pathType: Prefix
        serviceName: ${key}-coordinator
        servicePort: 8080
        tls:
          enabled: false
          secretName: null
      loadBalancer:
        IP: ""
        annotations: {}
        name: starburst
        ports:
          http:
            port: 8080
        sourceRanges: []
      nodePort:
        extraLabels: {}
        name: starburst
        ports:
          http:
            nodePort: 30080
            port: 8080
      type: ingress
    externalSecrets:
      enabled: false
      goDaddy:
        backendType: secretsManager
      secretPrefix: external0
      type: goDaddy
    extraArguments: []
    extraSecret:
      file: null
      name: null
    image:
      pullPolicy: IfNotPresent
      repository: ${registry}/${image}
      tag: ${version}
    imagePullSecrets: null
    initFile: ""
    initImage:
      pullPolicy: IfNotPresent
      repository: ${registry}/starburst-enterprise-init
      tag: 1.5.6
    internal:
      ports:
        http:
          port: 8080
        https:
          port: 8443
    internalTls: false
    livenessProbe: null
    prometheus:
      agent:
        config: /etc/starburst/telemetry/prometheus.yaml
        port: 8081
        version: 0.20.0
      enabled: true
      rules:
      - attrNameSnakeCase: true
        name: $1
        pattern: trino.execution<name=QueryManager><>(running_queries|queued_queries)
        type: GAUGE
      - name: failed_queries
        pattern: trino.execution<name=QueryManager><>FailedQueries\.TotalCount
        type: COUNTER
    query:
      maxConcurrentQueries: 3
    readinessProbe: null
    registryCredentials:
      enabled: true
      password: "${starburstRegistryPassword}"
      registry: harbor.starburstdata.net/starburstdata
      username: "${starburstRegistryUsername}"
    securityContext: {}
    sharedSecret: ${sharedSecret}
    spilling:
      enabled: false
      volume:
        emptyDir: {}
    starburst-charts-common:
      global: {}
    starburstEnterpriseInit:
      securityContext: {}
    starburstPlatformLicense: starburstlicense
    startupProbe: null
    usageMetrics:
      enabled: false
      usageClient:
        initialDelay: 1m
        interval: 1m
    userDatabase:
      enabled: true
      name: password.db
      users:
      - password: "${adminPassword}"
        username: "${datawarehouse.username}"
    warpSpeed:
      additionalHeapSizePercentage: 15
      autoConfigure: false
      enabled: false
      fileSystem:
        localStorageMountPath: /opt/data
      image:
        pullPolicy: IfNotPresent
        repository: harbor.starburstdata.net/starburstdata/starburst-warpspeed-init
        tag: 1.0.11
    worker:
      additionalExposedPorts: {}
      additionalProperties: ""
      affinity: {}
      autoscaling:
        enabled: false
        maxReplicas: 100
        minReplicas: 1
        targetCPUUtilizationPercentage: 80
      deploymentAnnotations: {}
      deploymentTerminationGracePeriodSeconds: 300
      envFrom: []
      etcFiles:
        jvm.config: |
          -server
          -XX:G1HeapRegionSize=32M
          -XX:+ExplicitGCInvokesConcurrent
          -XX:+HeapDumpOnOutOfMemoryError
          -XX:-OmitStackTraceInFastThrow
          -XX:ReservedCodeCacheSize=512M
          -XX:PerMethodRecompilationCutoff=10000
          -XX:PerBytecodeRecompilationCutoff=10000
          -Djdk.attach.allowAttachSelf=true
          -Djdk.nio.maxCachedBufferSize=2000000
          -XX:+UnlockDiagnosticVMOptions
          -XX:+UseAESCTRIntrinsics
          -Dfile.encoding=UTF-8
          --add-opens=java.base/sun.nio.ch=ALL-UNNAMED
          --add-opens=java.base/java.nio=ALL-UNNAMED
          --add-opens=java.base/java.lang=ALL-UNNAMED
          --add-opens=java.security.jgss/sun.security.krb5=ALL-UNNAMED
          -XX:+UseG1GC
          -agentpath:/usr/lib/starburst/bin/libjvmkill.so
        other: {}
        properties:
          config.properties: |
            coordinator=false
            http-server.http.port=8080
            discovery.uri=http://coordinator-${datawarehouse.id}:8080
          log.properties: |
            # Enable verbose logging from Starburst Enterprise
            #io.trino=DEBUG
            #com.starburstdata.presto=DEBUG
          node.properties: |
            node.environment=sepdev
            node.data-dir=/data/starburst
            plugin.dir=/usr/lib/starburst/plugin
            node.server-log-file=/var/log/starburst/server.log
            node.launcher-log-file=/var/log/starburst/launcher.log
      heapHeadroomPercentage: 30
      heapSizePercentage: 90
      initContainers: []
      kedaScaler:
        enabled: false
        image:
          pullPolicy: IfNotPresent
          repository: harbor.starburstdata.net/starburstdata/keda-trino-scaler
          tag: 0.1.15
        port: 8021
        scaledObjectSpec:
          advanced: {}
          cooldownPeriod: 300
          idleReplicaCount: 0
          maxReplicaCount: 100
          minReplicaCount: 1
          pollingInterval: 30
          scaleTargetRef:
            name: worker
          triggers:
          - metadata:
              numberOfQueriesPerWorker: "10"
              scaleInToIdleReplicaCountIfNoQueuedQueriesLeft: "true"
              scaleMethod: query_queue
            type: external
      nodeMemoryHeadroom: 2Gi
      nodeSelector: {}
      podAnnotations: {}
      priorityClassName: null
      replicas: 2
      resources:
        cpu: 16
        memory: 10Gi
        requests:
          cpu: 2
      securityContext: {}
      sidecars: []
      starburstWorkerShutdownGracePeriodSeconds: 120
      tolerations: []
