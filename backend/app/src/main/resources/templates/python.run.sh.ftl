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
<#-- SEC-5 (2026-10-06): module, file and parameters are user values, each set
     as ONE inert shell word by `shq` (FreemarkerRenderer) — never interpreted by bash. -->

<#include "secrets.env.sh.ftl">
<#include "mlflow.env.sh.ftl">
<#include "catalog.python.sh.ftl">
echo "Using ${workspaceDir!"/workspace"}, containing:"
ls ${workspaceDir!"/workspace"}

<#if job.options.module?has_content>
echo "Installing libraries"
ls ${workspaceDir!"/workspace"}/*.whl >/dev/null 2>&1 && pip3 install ${workspaceDir!"/workspace"}/*.whl
ls ${workspaceDir!"/workspace"}/*.tar.gz >/dev/null 2>&1 && pip3 install ${workspaceDir!"/workspace"}/*.tar.gz
echo "Module execution"
python3 -m ${shq(job.options.module)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
</#if>
<#if job.options.file?has_content>
<#-- requirements.txt OFFLINE first: the runtime image already ships the essentials, and graal-run has
     no network egress (connections there are dropped, not refused). A pip going to the
     network waited for its timeout on every attempt: ~400 s lost per low-code run, measured on dev on
     2026-10-01. The network now only serves a truly missing dependency, bounded (1 attempt, 10 s).
     Non-blocking, as before: the code then runs and says itself what it lacks. -->
if [ -f ${workspaceDir!"/workspace"}/requirements.txt ]; then
  if ! pip3 install --no-index -r ${workspaceDir!"/workspace"}/requirements.txt >/dev/null 2>&1; then
    echo "requirements.txt: dependencies missing from the image, trying over the network (bounded)"
    pip3 install --retries 1 --timeout 10 -r ${workspaceDir!"/workspace"}/requirements.txt
  fi
fi
python3 ${workspaceDir!"/workspace"}/${shq(job.options.file)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
</#if>
