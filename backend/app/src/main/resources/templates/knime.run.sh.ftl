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
<#-- KNIME in batch, one pod (record run-orchestrator.md §3.14, lot L05): the workflow is the ARCHIVE
     (.knwf, or a .zip of ONE workflow) uploaded to the library, placed in /workspace by the init container;
     KNIME reads it directly (-workflowFile), nothing is unpacked by hand. Read-only rootfs:
     HOME, the KNIME workspace (-data) and the OSGi area (knime.ini of the image) live under /tmp.
     The JVM heap is 70% of the instance type memory (never that of the node). The preferences
     (Eclipse key → value) go into an .epf file; keys and values are user
     values, set as inert words (`shq`). -->
<#assign memoryMb = instanceTypes[job.options.instanceType].memory.toMegabytes()>
<#assign heapMb = statics["java.lang.Math"].max(256, (memoryMb * 0.7)?floor)>
#!/bin/bash
<#include "debug.sh.ftl">
# The JVM user.home comes from /etc/passwd (/home/graal, read-only rootfs) and not from $HOME:
# KNIME wrote ~/.knime there ("Read-only file system", dev run of 2026-12-06). -Duser.home below.
export HOME=/tmp/knime-home
mkdir -p "$HOME" /tmp/knime-workspace
cd /workspace
echo "Using /workspace, containing:"
ls /workspace
WORKFLOW=${shq("/workspace/" + archive.name)}
if [ ! -f "$WORKFLOW" ]; then
  echo "knime: workflow archive not found: $WORKFLOW" >&2
  exit 2
fi
PREFERENCES=()
<#if job.options.preferences?has_content>
: > /tmp/knime-preferences.epf
<#list job.options.preferences?keys as key>
printf '%s=%s\n' ${shq(key)} ${shq(job.options.preferences[key])} >> /tmp/knime-preferences.epf
</#list>
PREFERENCES=(-preferences=/tmp/knime-preferences.epf)
</#if>
echo "knime : batch de $WORKFLOW (tas ${heapMb?c} MiB)"
knime -nosplash -consoleLog -reset -nosave -data /tmp/knime-workspace \
  -application org.knime.product.KNIME_BATCH_APPLICATION \
  -workflowFile="$WORKFLOW" "${r"${PREFERENCES[@]}"}" -vmargs -Xmx${heapMb?c}m -Duser.home="$HOME"
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
