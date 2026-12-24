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
<#-- SEC-5 (2026-10-06): `command` IS the user's code (the program of the continuous job), executed
     by design — not data. -->
${job.options.command}
