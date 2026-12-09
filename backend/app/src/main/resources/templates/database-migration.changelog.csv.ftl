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
ID,AUTHOR,FILENAME,DATEEXECUTED,ORDEREXECUTED,MD5SUM,DESCRIPTION,COMMENTS,EXECTYPE,CONTEXTS,LABELS,LIQUIBASE,DEPLOYMENT_ID
<#list changes as change>
${change.id},${change.author},${change.filename},${change.executed},${change.order},${change.hash},${change.description},${change.comments},EXECUTED,,${change.tag},4.24.0,0
</#list>
