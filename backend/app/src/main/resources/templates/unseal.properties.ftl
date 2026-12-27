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
<#-- One line per secret: whoever reads this file (secrets.env.sh.ftl, dlt_results.py, graal-sas) takes each line for a
     secret of its own. Of a value of several lines, the job gets the first one. -->
<#if secrets?has_content>
<#list secrets as secret>
<#if secret.name?matches("[^=\\r\\n]+")>
${secret.name}=${secret.data?keep_before("\n")?keep_before("\r")}
</#if>
</#list>
</#if>
