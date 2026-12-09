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
<#if secrets?has_content>
<#list secrets as secret>
${secret.name}=${secret.data}
</#list>
</#if>
