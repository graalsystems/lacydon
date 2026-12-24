<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- dlt pulled from git (ADR 0110, DltRunModel). The repository is ALREADY there: the `git-clone` init
 container of
     job.yaml.ftl (same image, sole holder of GRAAL_GIT_PASSWORD) cloned it at depth 1 into /workspace/repo
     (emptyDir). This container sees neither the password nor a URL that carries one.
     1. the job's secrets (/workspace/secrets/unseal.properties, placed under the job's IDENTITY) and the
        linked connections (ADR 0109, container variables) are the program's environment: dlt reads its
        credentials from the environment (DESTINATION__POSTGRES__CREDENTIALS…) and from the `.dlt/` of the
        working directory;
     2. cd <project_dir> (relative to the repository), PYTHONPATH = <repo>/<python_path>, preceded by the
        platform folder that holds `sitecustomize.py`: it captures EVERY pipeline.run() through dlt's tracking
        hook (TRACKING_MODULES) and writes its traces into $GRAAL_DLT_TRACES, without touching the
        customer's code;
     3. `python -m <module> <parameters>` or `python <file> <parameters>` (job parameters, then job and
        run ones), each value passed through shq;
     4. whatever its code: GRAAL_RUN_RESULTS, GRAAL_RUN_METRICS (ADR 0111: dlt.rows_loaded, rows per table,
        tables, packages, failed jobs, duration per phase) and GRAAL_RUN_REPORT (dlt_results.py),
        GRAAL_OPENLINEAGE (dlt_openlineage.py), launched by `python3 -I` (no customer PYTHONPATH, no
        sitecustomize) and never blocking. A failure BEFORE any pipeline.run() has its report: a failed
        `program` step, with the last line of the exception recorded by the sitecustomize
        ($GRAAL_DLT_EXCEPTION), redacted and truncated;
     5. the exit code is that of the customer's program.
     Read-only rootfs: dlt's state under DLT_DATA_DIR=/tmp/graal-dlt, HOME under /tmp. Telemetry turned off. -->
<#assign dlt = dltRun>
#!/bin/bash
<#include "debug.sh.ftl">
[ -w "${r"${HOME:-/nonexistent}"}" ] || export HOME=/tmp/graal-home
export DLT_DATA_DIR=/tmp/graal-dlt
export RUNTIME__DLTHUB_TELEMETRY=false
export PYTHONDONTWRITEBYTECODE=1
<#-- NORMALIZE__WORKERS stays at dlt's default (1): beyond it, dlt starts a "spawn" pool that RE-IMPORTS the
     customer's main module — a script without an `if __name__ == "__main__"` guard would rerun its
     pipeline. The instance's cores are in OMP_NUM_THREADS and the like (_cpu-env.ftl, set by job.yaml.ftl). -->
export GRAAL_DLT_TRACES=/tmp/graal-dlt/graal/traces.jsonl
export GRAAL_DLT_EXCEPTION=/tmp/graal-dlt/graal/exception.json
<#if (dlt.pipelineName!"")?has_content>
export GRAAL_DLT_PIPELINE_NAME=${shq(dlt.pipelineName)}
</#if>
mkdir -p "$HOME" /tmp/graal-dlt/graal
rm -f "$GRAAL_DLT_TRACES" "$GRAAL_DLT_EXCEPTION"
REPO=/workspace/repo
if [ ! -d "$REPO/.git" ]; then
  echo "dlt: the repository was not cloned into $REPO (see the log of the git-clone init container)" >&2
  exit 2
fi
<#include "secrets.env.sh.ftl">

cat > /tmp/graal-dlt/graal/sitecustomize.py <<'GRAAL_DLT_SITECUSTOMIZE'
<#include "dlt_sitecustomize.py" parse=false>
GRAAL_DLT_SITECUSTOMIZE
cat > /tmp/graal-dlt/graal-results.py <<'GRAAL_DLT_RESULTS'
<#include "dlt_results.py" parse=false>
GRAAL_DLT_RESULTS
cat > /tmp/graal-dlt/graal-openlineage.py <<'GRAAL_DLT_OPENLINEAGE'
<#include "dlt_openlineage.py" parse=false>
GRAAL_DLT_OPENLINEAGE

<#-- Paths validated by DltPrograms (relative, [A-Za-z0-9._/-], no .. segment), still passed through shq. -->
WORKDIR="$REPO"<#if (dlt.projectDir!"")?has_content>/${shq(dlt.projectDir)}</#if>
if ! cd "$WORKDIR"; then
  echo "dlt: working directory missing from the repository: $WORKDIR (option project_dir)" >&2
  exit 2
fi
export PYTHONPATH="/tmp/graal-dlt/graal:$REPO<#if (dlt.pythonPath!"")?has_content>/"${shq(dlt.pythonPath)}"</#if>"
echo "dlt: repository $(cat /workspace/.graal-git-commit 2>/dev/null || echo '?'), directory $WORKDIR"
GRAAL_DLT_STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
export GRAAL_DLT_STARTED
<#-- The program name for the report (without its parameters): the invocation of a failure before any pipeline.run(). -->
<#if (dlt.module!"")?has_content>
export GRAAL_DLT_PROGRAM=${shq("python -m " + dlt.module)}
<#else>
export GRAAL_DLT_PROGRAM=${shq("python " + (dlt.file!""))}
</#if>
<#if (dlt.module!"")?has_content>
python -m ${shq(dlt.module)}<#list dlt.arguments as argument> ${shq(argument)}</#list>
<#else>
python ${shq(dlt.file)}<#list dlt.arguments as argument> ${shq(argument)}</#list>
</#if>
EXIT_CODE=$?
python3 -I /tmp/graal-dlt/graal-results.py "$EXIT_CODE" || echo "dlt: results not emitted (no effect on the run)"
python3 -I /tmp/graal-dlt/graal-openlineage.py "$EXIT_CODE" || echo "dlt: OpenLineage lineage not emitted (no effect on the run)"
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
