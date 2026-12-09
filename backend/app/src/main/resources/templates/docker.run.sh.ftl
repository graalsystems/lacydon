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
#!/bin/bash
<#include "debug.sh.ftl">
<#include "secrets.env.sh.ftl">
<#-- SEC-5 (2026-10-06) : `command` EST le code de l'utilisateur (le programme du job continu), exécuté
     par conception — pas une donnée. -->
${job.options.command}
