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
<#-- java.util.Properties format (what Liquibase reads): `\`, CR and LF of the value are escaped. The pinned
     certificate of a managed MySQL / MariaDB database is in the URL (serverSslCert, inline PEM:
     JdbcUtils), on several lines; a user value (host, database, account) cannot add a key either. -->
<#function prop value>
  <#return value?replace("\\", "\\\\")?replace("\r", "\\r")?replace("\n", "\\n")>
</#function>
driver: ${prop(driver)}
url: ${prop(url)}
username: ${prop(dataWarehouse.username)}
# password: LIQUIBASE_COMMAND_PASSWORD, from the run's Secret (never in this ConfigMap).

liquibase.showBanner: false
logLevel: debug
strict: true
