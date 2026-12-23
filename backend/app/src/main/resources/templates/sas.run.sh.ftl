<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
#!/bin/bash
<#include "debug.sh.ftl">
set -o errexit
<#-- L12 (2026-10-10, ADR 0052): graal-sas interprets the program. graal-sas is the LAST command, under
     errexit: its code (0 complete, 1 failure, 2 ERROR, 3 off-list construct) is that of the script, hence of the
     container, which the Job's podFailurePolicy reads (tini relays signals to the group). The job and
     run parameters arrive in &SYSPARM, separated by blanks, as DATA (shq); the job's environment
     variables (options.env) are those of the container (SYSGET).
     SAS project (2026-10-19, SasRunModel): the main program is a path INSIDE the project (zip archive
     dropped by prepare-s3 into /workspace, or git repository cloned by graal-sas, password in
     GRAAL_GIT_PASSWORD through the run's Secret); the job lines, if any, run before it
     (--autoexec). --files /workspace: the job libraries arrive there, and a relative path resolves there even
     from the project. --publish: the outputs (listing, ODS reports, exports) are copied at the end of the run,
     success or failure, under <output>/<job name>/<run id>; graal-sas lists them in GRAAL_RUN_RESULTS (outputs).
     Each value goes through shq; those that start with a user value are written
     --option=value, which argparse never reads back as an option. -->
<#-- Without a model (rendered outside preSAS): the inline program, as before projects. -->
<#assign sas = sasRun!{"inline": true, "program": "/etc/graal-sas/program.sas", "autoexec": false}>
[ -w "${r"${HOME:-/nonexistent}"}" ] || export HOME=/tmp/graal-home
mkdir -p "$HOME" /workspace/out
export GRAAL_SAS_SYSPARM=${shq(((job.parameters![]) + (run.parameters![]))?join(" "))}
cd /workspace
graal-sas run ${shq(sas.program)}<#if sas.autoexec> --autoexec /etc/graal-sas/program.sas</#if> --out /workspace/out --files /workspace --secrets /workspace/secrets/unseal.properties<#if sas.archive??> --project-zip ${shq("/workspace/" + sas.archive)} --project-dir /workspace/project</#if><#if sas.git??> --project-git ${shq(sas.git.url)}<#if sas.git.revision??> ${shq("--git-revision=" + sas.git.revision)}</#if><#if sas.git.path??> ${shq("--git-subdir=" + sas.git.path)}</#if><#if sas.git.username??> ${shq("--git-user=" + sas.git.username)}</#if> --project-dir /workspace/project</#if><#if sas.publish??> --publish ${shq(sas.publish)}</#if>
