<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- ADR 0133: with `decisions`, the engine asks graal-api before each read. graal-api still authenticates with its two
     accounts, which may only take a session that says who reads; their rights move to those session users. -->
<#if iceberg??>
<#assign lakeReader = (decisions??)?then("(lake|plan)~.*", iceberg.reader)>
<#assign lakeWriter = (decisions??)?then("lakew~.*", iceberg.writer)>
</#if>
<#-- ADR 0139: a SQL driver reads its lists of catalogs, schemas, tables and columns in system.jdbc. The sessions of the
     lake may, when the engine asks graal-api, which filters each of these lists. -->
<#assign lakeMetadata = iceberg?? && decisions?? && (decisions.metadata)!false>
<#-- Configuration of a DEDICATED SQL engine (ADR 0100, lot 2 — KubernetesManagedSqlEngineSchedulerAdapter): a Trino
     (or a Starburst, same files under /etc/starburst) in the namespace of a trusted infrastructure of the tenant.
     Rewritten from the legacy dwh.configmap.yaml.ftl, on the hardened configuration of the platform's Trino
     (deploy/graal/templates/trino.yaml):
     - HTTPS only for clients: Trino authenticates a password only on HTTPS, and in HTTP believes the X-Trino-User
       header (measured on k3d on 2026-09-30). HTTP 8080 serves the internal exchanges of the nodes, signed by the
       shared secret; a client is refused there (allow-insecure-over-http=false) and the NetworkPolicy keeps it out;
     - PASSWORD authentication, password file (bcrypt hash only, in the Secret ${secretName}): ONE account,
       ${username}, read-only by the file access control (rules.json). No administrator account at all;
     - the lake `iceberg` is NEVER readable by ${username} (its password leaves graal through the `managed` connection):
       only the graal-api account `graal_writer`, whose password never leaves the Secret, reads and writes there
       (SELECT, INSERT, OWNERSHIP: what CREATE TABLE AS and DROP TABLE need; no DELETE, no UPDATE);
     - the catalog ${catalog} (generated data), plus, when wired (ADR 0104, lot 2), the tenant's lake `iceberg` through
       the graal-api relay under the engine's OWN principal (read + edit on t_<tenant> only, S3 credentials vended by
       Polaris); the account `graal_writer` writes there, only in that schema;
     - no web UI, logs on stdout, heap bounded by the container limit.
     No secret here: the shared secret is read from the environment (${'$'}{ENV:TRINO_SHARED_SECRET}). -->
apiVersion: v1
kind: ConfigMap
metadata:
  name: ${configName}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: "${dataWarehouse.id?json_string}"
    type: ${engine}
data:
  config-coordinator.properties: |
    coordinator=true
    node-scheduler.include-coordinator=${(workers == 0)?c}
    http-server.http.port=${httpPort?c}
    discovery.uri=http://localhost:${httpPort?c}
    http-server.https.enabled=true
    http-server.https.port=${httpsPort?c}
    http-server.https.keystore.path=/etc/graal-auth/keystore.pem
    internal-communication.shared-secret=${'$'}{ENV:TRINO_SHARED_SECRET}
    http-server.authentication.type=PASSWORD
    http-server.authentication.allow-insecure-over-http=false
    web-ui.enabled=false
<#if decisions??>
    access-control.config-files=${confDir}/access-control.properties,${confDir}/access-control-opa.properties
</#if>
  config-worker.properties: |
    coordinator=false
    http-server.http.port=${httpPort?c}
    discovery.uri=http://${name}:${httpPort?c}
    internal-communication.shared-secret=${'$'}{ENV:TRINO_SHARED_SECRET}
  node.properties: |
    node.environment=graal
    node.data-dir=/data/engine
  password-authenticator.properties: |
    password-authenticator.name=file
    file.password-file=/etc/graal-auth/password.db
  access-control.properties: |
    access-control.name=file
    security.config-file=${confDir}/rules.json
<#if decisions??>
  <#-- Both access controls must allow. No secret here: the key that proves the engine is in the context file, from the
       Secret. -->
  access-control-opa.properties: |
    access-control.name=opa
    opa.policy.uri=${decisions.url}/allow
    opa.policy.batched-uri=${decisions.url}/batch
    opa.policy.row-filters-uri=${decisions.url}/rows
    opa.policy.batch-column-masking-uri=${decisions.url}/masks
    opa.context-file=/etc/graal-auth/opa-context.properties
    opa.allow-permission-management-operations=false
    opa.log-requests=false
    opa.log-responses=false
    opa.http-client.request-timeout=10s
</#if>
  <#-- catalog_session_properties (ADR 0135): Trino refuses to expire snapshots or to remove orphan files younger than
       7 days, but a session property lowers that floor. Nobody may set it on the lake.
       ${username}: READ-ONLY on ${catalog}; in `system`, only the schemas `jdbc` and `metadata` (what a JDBC driver
       reads to list catalogs, schemas, tables and columns). Explicitly denied (security review of #439, first matching
       rule wins): `system.runtime` (queries, nodes, tasks: the text of every query; measured on k3d: Access Denied),
       `system.information_schema` (Trino keeps information_schema readable anyway, FILTERED by these rules: no runtime
       table shows), every procedure, the system information (`system_information`), and viewing or killing queries (`queries`: execute
       only). Nothing else, for nobody. No impersonation: the user of a query is the authenticated account. -->
  rules.json: |
    {
      "catalogs": [
        {"user": "${username}", "catalog": "(${catalog}<#if hive??>|${hive.catalog}</#if>|system)", "allow": "read-only"},
<#if iceberg??>
        {"user": "${lakeWriter}", "catalog": "${iceberg.catalog}", "allow": "all"},
        {"user": "${lakeReader}", "catalog": "${iceberg.catalog}", "allow": "read-only"},
</#if>
<#if lakeMetadata>
        {"user": "${lakeReader}", "catalog": "system", "allow": "read-only"},
</#if>
        {"catalog": ".*", "allow": "none"}
      ],
      "schemas": [
        {"owner": false}
      ],
      "tables": [
        {"catalog": "system", "schema": "(runtime|information_schema)", "privileges": []},
<#if lakeMetadata>
        {"user": "${lakeReader}", "catalog": "system", "schema": "(jdbc|metadata)", "privileges": ["SELECT"]},
</#if>
        {"user": "${username}", "catalog": "system", "schema": "(jdbc|metadata)", "privileges": ["SELECT"]},
        {"user": "${username}", "catalog": "${catalog}", "privileges": ["SELECT"]},
<#if hive??>
        {"user": "${username}", "catalog": "${hive.catalog}", "privileges": ["SELECT"]},
</#if>
<#if iceberg??>
        {"user": "${lakeWriter}", "catalog": "${iceberg.catalog}", "schema": "${iceberg.schema}", "privileges": ["SELECT", "INSERT", "OWNERSHIP"]},
        {"user": "${lakeWriter}", "catalog": "${iceberg.catalog}", "privileges": []},
        {"user": "${lakeReader}", "catalog": "${iceberg.catalog}", "schema": "${iceberg.schema}", "privileges": ["SELECT"]},
        {"user": "${lakeReader}", "catalog": "${iceberg.catalog}", "privileges": []},
</#if>
        {"privileges": []}
      ],
      "procedures": [
        {"privileges": []}
      ],
<#if iceberg??>
      "catalog_session_properties": [
        {"catalog": "${iceberg.catalog}", "property": "(expire_snapshots_min_retention|remove_orphan_files_min_retention)", "allow": false},
        {"allow": true}
      ],
</#if>
      "system_information": [
        {"allow": []}
      ],
      "queries": [
<#if iceberg??>
        {"user": "${iceberg.writer}", "allow": ["execute"]},
        {"user": "${iceberg.reader}", "allow": ["execute"]},
</#if>
<#if decisions??>
        {"user": "${lakeWriter}", "allow": ["execute"]},
        {"user": "${lakeReader}", "allow": ["execute"]},
</#if>
        {"user": "${username}", "allow": ["execute"]}
      ],
      "impersonation": [
<#if decisions??>
        {"original_user": "${iceberg.reader}", "new_user": "${lakeReader}", "allow": true},
        {"original_user": "${iceberg.writer}", "new_user": "${lakeWriter}", "allow": true},
</#if>
        {"original_user": ".*", "new_user": ".*", "allow": false}
      ]
    }
  ${catalog}.properties: |
    connector.name=tpch
<#if iceberg??>
  <#-- ADR 0104, lot 2: the tenant's lake, through the graal-api relay to Polaris, under the engine's OWN principal (rights
       read + edit on ${iceberg.schema} only). The S3 credentials are VENDED by Polaris per table, bounded to the namespace
       prefix: no S3 key here. The principal's secret is read from the environment (Secret ${secretName}). -->
  ${iceberg.catalog}.properties: |
    connector.name=iceberg
    iceberg.catalog.type=rest
    iceberg.rest-catalog.uri=${iceberg.uri}
    iceberg.rest-catalog.warehouse=${iceberg.warehouse}
    iceberg.rest-catalog.security=OAUTH2
    iceberg.rest-catalog.oauth2.credential=${'$'}{ENV:ICEBERG_CREDENTIAL}
    iceberg.rest-catalog.oauth2.server-uri=${iceberg.oauthUri}
    iceberg.rest-catalog.oauth2.scope=${iceberg.scope}
    iceberg.rest-catalog.oauth2.token-exchange-enabled=false
    iceberg.rest-catalog.vended-credentials-enabled=true
    iceberg.rest-catalog.nested-namespace-enabled=true
    iceberg.rest-catalog.view-endpoints-enabled=false
    fs.s3.enabled=true
    s3.endpoint=${iceberg.s3Endpoint}
    s3.region=${iceberg.s3Region}
    s3.path-style-access=${iceberg.pathStyle?c}
</#if>
<#if hive??>
  <#-- ADR 0106, lot H2c: a project's Hive metastore, READ-ONLY (rules.json: SELECT only, no
       procedure, no write allowed by the connector), and HDFS when an hdfs connection is attached. Values
       of a VALIDATED connection (host and principals allowlisted). The keytab is not here: Secret
       ${secretName}, mounted on /etc/graal-krb5. -->
  ${hive.catalog}.properties: |
    connector.name=hive
    hive.metastore.uri=${hive.metastoreUri}
    hive.metastore.thrift.client.connect-timeout=10s
    hive.metastore.thrift.client.read-timeout=60s
    hive.non-managed-table-writes-enabled=false
<#if hive.hdfs>
    fs.hadoop.enabled=true
</#if>
<#if hive.kerberos??>
<#if hive.kerberos.metastore>
    hive.metastore.authentication.type=KERBEROS
    hive.metastore.service.principal=${hive.kerberos.metastorePrincipal}
    hive.metastore.client.principal=${hive.kerberos.principal}
    hive.metastore.client.keytab=/etc/graal-krb5/krb5.keytab
</#if>
<#if hive.kerberos.hdfs>
    hive.hdfs.authentication.type=KERBEROS
    hive.hdfs.trino.principal=${hive.kerberos.principal}
    hive.hdfs.trino.keytab=/etc/graal-krb5/krb5.keytab
</#if>
  krb5.conf: |
    ${hive.kerberos.krb5Conf?trim?replace("\n", "\n    ")}
</#if>
</#if>
  jvm.config: |
    -server
    -XX:InitialRAMPercentage=70
    -XX:MaxRAMPercentage=70
    -XX:G1HeapRegionSize=32M
    -XX:+ExplicitGCInvokesConcurrent
    -XX:+ExitOnOutOfMemoryError
    -XX:-OmitStackTraceInFastThrow
    -XX:ReservedCodeCacheSize=256M
    -XX:PerMethodRecompilationCutoff=10000
    -XX:PerBytecodeRecompilationCutoff=10000
    -XX:-UsePerfData
    -Djava.io.tmpdir=/tmp
    -Djdk.attach.allowAttachSelf=true
    -Djdk.nio.maxCachedBufferSize=2000000
<#if (hive.kerberos)??>
    -Djava.security.krb5.conf=${confDir}/krb5.conf
</#if>
  log.properties: |
    io.trino=INFO
