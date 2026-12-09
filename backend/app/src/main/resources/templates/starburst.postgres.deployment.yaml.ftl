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
<#--Non persistent postgres data base used only for test purposes
-->
apiVersion: v1
kind: Deployment
metadata:
  name: ${key}-postgres
  namespace: ${namespace}
  labels:
    instance_type: "${datawarehouse.options.databaseInstanceType?json_string}"
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: "${datawarehouse.id?json_string}"
spec:
  replicas: 1
  selector:
    matchLabels:
      app: ${key}-postgres
  template:
    metadata:
      labels:
        tenant_id: "${tenant.id?json_string}"
        datawarehouse_id: "${datawarehouse.id?json_string}"
        app: ${key}-postgres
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
      containers:
        - name: postgres
          image: postgres:13
          imagePullPolicy: IfNotPresent
          resources:
            requests:
              memory: ${instanceTypes[datawarehouse.options.databaseInstanceType].memory.toMegabytes()?c + 'M'}
              cpu: ${instanceTypes[datawarehouse.options.databaseInstanceType].cpus}
            limits:
              memory: ${instanceTypes[datawarehouse.options.databaseInstanceType].memory.toMegabytes()?c + 'M'}
              cpu: ${instanceTypes[datawarehouse.options.databaseInstanceType].cpus}
          env:
            - name: POSTGRES_DB
              value: mydatabase
            - name: POSTGRES_USER
              value: devuser
            - name: POSTGRES_PASSWORD
              value: "${insightsDbPassword}"
          ports:
            - containerPort: 5432
          volumeMounts:
            - name: postgres-storage
              mountPath: /var/lib/postgresql/data
            - name: postgresql-initdb
              mountPath: /docker-entrypoint-initdb.d
      volumes:
        - name: postgres-storage
          emptydir: {}
        - name: postgresql-initdb
          configMap:
            name: ${key}-postgres-init
      imagePullSecrets:
      - name: ${datawarehouse.id}-s
