<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Driver of a PYTHON Beam pipeline (docs/design/run-orchestrator.md §3.22, 2026-11-09; JvmRuntimeMode) in
     the `beam-python` image. Entry point: `file` (python3 /workspace/<file>) or `module` (python3 -m
     <module>), one or the other (JobManager.checkBeamLanguage). File, module and parameters: one inert
     word each (`shq`, SEC-5).
       DirectRunner: --direct_num_workers=$GRAAL_CPUS --direct_running_mode=multi_processing, in this pod.
       FlinkRunner : on the run's standalone Flink cluster (RunFlinkCluster: JobManager `flink`, TaskManagers
                     `flink-beam`). --flink_job_server_jar = the jar PRELOADED in the image (without it,
                     the SDK downloads it, which graal-run forbids); --flink_submit_uber_jar: the pipeline
                     artifacts go into the jar submitted to the JobManager's REST API (otherwise they stay
                     in the /tmp of THIS pod, which the TaskManagers do not see); SDK harness in PROCESS
                     mode via `boot` in the TaskManagers. Proven recipe:
                     runtime-images/flink-beam/smoke.sh. The job server runs here, on localhost, on dynamic
                     ports: no additional flow between pods. The uploaded packages (wheels, sdist,
                     setup.py) go to the TaskManagers via --extra_package, offline; requirements.txt stays
                     on the driver ("pipeline packages" block below). -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
mkdir -p /tmp/graal-tmp
<#if jr.runner == "FlinkRunner">
<#include "flink.wait.sh.ftl">
JOB_SERVER_JAR="${r"${BEAM_FLINK_JOB_SERVER_JAR:-}"}"
if [ -z "$JOB_SERVER_JAR" ] || [ ! -f "$JOB_SERVER_JAR" ]; then
  echo "Beam's Flink job server missing from the image (BEAM_FLINK_JOB_SERVER_JAR): beam-python image expected" >&2
  exit 3
fi
<#-- The pipeline packages to the TaskManagers (§3.22, 2026-11-10). What the prelude installs in
     /tmp/graal-pylib stays in THIS pod; a module imported by a DoFn must also exist in the `boot`
     harness of the TaskManager. Measured in the images (beam-python and flink-beam cbdf5342, apache-beam
     2.76.0):
       - `--extra_package`: the stager copies the file as is into the submitted jar (no network); `boot`
         puts it in /tmp/staged then runs `pip install --force-reinstall --no-deps` then `pip install`
         (without --no-deps, for its dependencies) in HOME (the image's PIP_USER=1; HOME=/tmp/graal-home,
         writable). Hence PIP_NO_INDEX=1 and PIP_FIND_LINKS=/tmp/staged in the harness environment: an
         uploaded dependency is found whatever the order, a missing dependency fails AT ONCE instead of
         waiting for the timeout of an unreachable index (graal-run has no network egress);
       - an sdist (.tar.gz) sent as is would be BUILT by the TaskManager, with build isolation: it
         would need setuptools from an index. It is therefore converted HERE into a wheel, offline
         (`pip wheel --no-deps --no-build-isolation --no-index`, setuptools and wheel are in beam-python);
         a .tar.gz that is not a buildable Python sdist (data) is ignored, and the run goes on;
       - `--setup_file` is NOT used: the stager turns it into an sdist (python -m build absent: fallback to
         `setup.py sdist`, offline), but `boot` installs it by rebuilding it, like an sdist. A
         /workspace/setup.py is therefore built HERE into a wheel in the same way, then sent like the others;
       - `--requirements_file` is NOT sent: the stager would run `pip download` (network) and `boot` a
         second `pip install -r` open to the index. On the TaskManagers only the flink-beam image
         and the uploaded packages count.
     One wheel per file name (the stager stores them by name): an uploaded wheel takes precedence over a built
     wheel of the same name. Paths and names are only bash array words: never interpreted. -->
BEAM_BUILT=/tmp/graal-beam-wheels
mkdir -p "$BEAM_BUILT"
EXTRA_PACKAGES=()
graal_beam_package() {
  local p
  for p in "${r"${EXTRA_PACKAGES[@]}"}"; do
    [ "${r"${p##*/}"}" = "${r"${1##*/}"}" ] && return 0
  done
  EXTRA_PACKAGES+=("--extra_package=$1")
}
graal_beam_wheel() {
  pip3 wheel -q --no-cache-dir --disable-pip-version-check --no-deps --no-build-isolation --no-index \
    -w "$BEAM_BUILT" "$1" > /tmp/graal-beam-wheel.log 2>&1
}
for SDIST in /workspace/*.tar.gz /workspace/files/*.tar.gz; do
  [ -f "$SDIST" ] || continue
  if graal_beam_wheel "$SDIST"; then
    echo "TaskManagers: sdist converted to a wheel (offline): $SDIST"
  else
    echo "TaskManagers: ignored (not a Python sdist buildable offline): $SDIST"
    tail -n 3 /tmp/graal-beam-wheel.log
  fi
done
if [ -f /workspace/setup.py ]; then
  if graal_beam_wheel /workspace; then
    echo "TaskManagers: /workspace/setup.py built into a wheel (offline)"
  else
    echo "TaskManagers: /workspace/setup.py not built offline, not sent" >&2
    tail -n 5 /tmp/graal-beam-wheel.log >&2
  fi
fi
BUILT=()
for WHEEL in "$BEAM_BUILT"/*.whl; do
  [ -f "$WHEEL" ] && BUILT+=("$WHEEL")
done
if [ ${r"${#BUILT[@]}"} -gt 0 ]; then
  <#-- The driver too: without them, a pipeline that imports the package at the top would not build. -->
  pip3 install -q --no-cache-dir --disable-pip-version-check --no-index --no-deps --upgrade --target /tmp/graal-pylib "${r"${BUILT[@]}"}"
fi
for WHEEL in /workspace/*.whl /workspace/files/*.whl "${r"${BUILT[@]}"}"; do
  [ -f "$WHEEL" ] && graal_beam_package "$WHEEL"
done
for REQ in /workspace/requirements.txt /workspace/files/requirements.txt; do
  if [ -f "$REQ" ]; then
    echo "$REQ: for the driver only. On the TaskManagers: the flink-beam image and the uploaded packages (.whl, sdist, setup.py), without network"
  fi
done
echo "TaskManagers: ${r"${#EXTRA_PACKAGES[@]}"} package(s) sent"
</#if>
echo "Running (beam python, "${shq(jr.runner)}", ${jr.cpus?c} CPU, parallelism ${jr.parallelism?c})..."
<#if job.options.module?has_content>
python3 -m ${shq(job.options.module?trim)} \
<#else>
python3 ${shq("/workspace/" + job.options.file?trim)} \
</#if>
  ${shq("--runner=" + jr.runner)} \
<#if jr.runner == "FlinkRunner">
  ${shq("--flink_master=" + jr.flinkMaster)} \
  --parallelism=${jr.parallelism?c} \
  --flink_job_server_jar="$JOB_SERVER_JAR" \
  --flink_submit_uber_jar \
  --environment_type=PROCESS \
  --environment_config='{"command":"/opt/apache/beam/boot","env":{"PIP_NO_INDEX":"1","PIP_FIND_LINKS":"/tmp/staged"}}' \
  "${r"${EXTRA_PACKAGES[@]}"}" \
<#else>
  --direct_num_workers=${jr.cpus?c} \
  --direct_running_mode=multi_processing \
</#if>
  <#list (job.parameters![]) + (run.parameters![]) as parameter>
  ${shq(parameter)} \
  </#list>
  ;
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
