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
set -o errexit
set -o pipefail
<#-- SEC-5 (2026-10-06): `lines` IS the user's script (the job's code, executed by
     design, like the `command` of docker and hadoop). The job and run parameters, on the other hand,
     are DATA: one shell word each, between apostrophes (`shq`), read by main() in "$@". -->
<#include "secrets.env.sh.ftl">
<#include "mlflow.env.sh.ftl">
<#-- The user's lines in COLUMN 0, never indented: a heredoc only ends on its terminator
     at the start of a line, and a multiline literal (python3 -c) must not receive spaces (2026-11-08). -->
main() {
<#list job.options.lines as line>
${line}
</#list>
}
main<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
