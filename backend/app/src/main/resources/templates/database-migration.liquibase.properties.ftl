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
<#-- Format java.util.Properties (ce que lit Liquibase) : `\`, CR et LF de la valeur sont échappés. Le certificat
     épinglé d'une base gérée MySQL / MariaDB est dans l'URL (serverSslCert, PEM en ligne : JdbcUtils), sur
     plusieurs lignes ; une valeur de l'utilisateur (hôte, base, compte) ne peut pas non plus ajouter de clé. -->
<#function prop value>
  <#return value?replace("\\", "\\\\")?replace("\r", "\\r")?replace("\n", "\\n")>
</#function>
driver: ${prop(driver)}
url: ${prop(url)}
username: ${prop(dataWarehouse.username)}
# password : LIQUIBASE_COMMAND_PASSWORD, depuis le Secret du run (jamais dans cette ConfigMap).

liquibase.showBanner: false
logLevel: debug
strict: true
