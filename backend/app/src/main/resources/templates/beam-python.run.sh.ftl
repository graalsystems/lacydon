<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Pilote d'un pipeline Beam PYTHON (docs/design/orchestrateur-runs.md §3.22, 2026-11-09 ; JvmRuntimeMode) dans
     l'image `beam-python`. Point d'entrée : `file` (python3 /workspace/<file>) ou `module` (python3 -m <module>),
     l'un ou l'autre (JobManager.checkBeamLanguage). Fichier, module et paramètres : un mot inerte chacun (`shq`,
     SEC-5).
       DirectRunner : --direct_num_workers=$GRAAL_CPUS --direct_running_mode=multi_processing, dans ce pod.
       FlinkRunner  : sur le cluster Flink standalone du run (RunFlinkCluster : JobManager `flink`, TaskManagers
                      `flink-beam`). --flink_job_server_jar = le jar PRÉCHARGÉ de l'image (sans lui, le SDK le
                      télécharge, ce que graal-run interdit) ; --flink_submit_uber_jar : les artefacts du pipeline
                      partent dans le jar soumis à l'API REST du JobManager (sinon ils restent dans le /tmp de CE
                      pod, que les TaskManagers ne voient pas) ; harnais SDK en mode PROCESS par `boot` dans les
                      TaskManagers. Recette éprouvée : runtime-images/flink-beam/smoke.sh. Le serveur de jobs tourne
                      ici, sur localhost, à des ports dynamiques : aucun flux de plus entre pods. Les paquets
                      déposés (roues, sdist, setup.py) partent aux TaskManagers par --extra_package, hors
                      ligne ; requirements.txt reste au pilote (bloc « paquets du pipeline » ci-dessous). -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
mkdir -p /tmp/graal-tmp
<#if jr.runner == "FlinkRunner">
<#include "flink.wait.sh.ftl">
JOB_SERVER_JAR="${r"${BEAM_FLINK_JOB_SERVER_JAR:-}"}"
if [ -z "$JOB_SERVER_JAR" ] || [ ! -f "$JOB_SERVER_JAR" ]; then
  echo "Serveur de jobs Flink de Beam absent de l'image (BEAM_FLINK_JOB_SERVER_JAR) : image beam-python attendue" >&2
  exit 3
fi
<#-- Les paquets du pipeline vers les TaskManagers (§3.22, 2026-11-10). Ce que le prélude installe dans
     /tmp/graal-pylib reste dans CE pod ; un module importé par une DoFn doit aussi exister dans le harnais
     `boot` du TaskManager. Mesuré dans les images (beam-python et flink-beam cbdf5342, apache-beam 2.76.0) :
       - `--extra_package` : le stager copie le fichier tel quel dans le jar soumis (aucun réseau) ; `boot` le
         pose dans /tmp/staged puis lance `pip install --force-reinstall --no-deps` puis `pip install` (sans
         --no-deps, pour ses dépendances) dans HOME (PIP_USER=1 de l'image ; HOME=/tmp/graal-home, inscriptible).
         D'où PIP_NO_INDEX=1 et PIP_FIND_LINKS=/tmp/staged dans l'environnement du harnais : une dépendance
         déposée est trouvée quel que soit l'ordre, une dépendance absente échoue AUSSITÔT au lieu d'attendre
         le délai d'un index injoignable (graal-run n'a aucune sortie réseau) ;
       - un sdist (.tar.gz) envoyé tel quel serait CONSTRUIT par le TaskManager, avec isolation de build : il
         lui faudrait setuptools depuis un index. Il est donc converti ICI en roue, hors ligne
         (`pip wheel --no-deps --no-build-isolation --no-index`, setuptools et wheel sont dans beam-python) ;
         un .tar.gz qui n'est pas un sdist Python constructible (données) est ignoré, et le run continue ;
       - `--setup_file` n'est PAS utilisé : le stager en fait un sdist (python -m build absent : repli
         `setup.py sdist`, hors ligne), mais `boot` l'installe en le reconstruisant, comme un sdist. Un
         /workspace/setup.py est donc construit ICI en roue de la même façon, puis envoyé comme les autres ;
       - `--requirements_file` n'est PAS envoyé : le stager lancerait `pip download` (réseau) et `boot` un
         second `pip install -r` ouvert sur l'index. Sur les TaskManagers ne comptent que l'image flink-beam
         et les paquets déposés.
     Une roue par nom de fichier (le stager les range par nom) : une roue déposée l'emporte sur une roue
     construite du même nom. Chemins et noms ne sont que des mots de tableau bash : jamais interprétés. -->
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
    echo "TaskManagers : sdist converti en roue (hors ligne) : $SDIST"
  else
    echo "TaskManagers : ignoré (pas un sdist Python constructible hors ligne) : $SDIST"
    tail -n 3 /tmp/graal-beam-wheel.log
  fi
done
if [ -f /workspace/setup.py ]; then
  if graal_beam_wheel /workspace; then
    echo "TaskManagers : /workspace/setup.py construit en roue (hors ligne)"
  else
    echo "TaskManagers : /workspace/setup.py non construit hors ligne, non envoyé" >&2
    tail -n 5 /tmp/graal-beam-wheel.log >&2
  fi
fi
BUILT=()
for WHEEL in "$BEAM_BUILT"/*.whl; do
  [ -f "$WHEEL" ] && BUILT+=("$WHEEL")
done
if [ ${r"${#BUILT[@]}"} -gt 0 ]; then
  <#-- Le pilote aussi : sans eux, un pipeline qui importe le paquet en tête ne se construirait pas. -->
  pip3 install -q --no-cache-dir --disable-pip-version-check --no-index --no-deps --upgrade --target /tmp/graal-pylib "${r"${BUILT[@]}"}"
fi
for WHEEL in /workspace/*.whl /workspace/files/*.whl "${r"${BUILT[@]}"}"; do
  [ -f "$WHEEL" ] && graal_beam_package "$WHEEL"
done
for REQ in /workspace/requirements.txt /workspace/files/requirements.txt; do
  if [ -f "$REQ" ]; then
    echo "$REQ : pour le pilote seulement. Sur les TaskManagers : l'image flink-beam et les paquets déposés (.whl, sdist, setup.py), sans réseau"
  fi
done
echo "TaskManagers : ${r"${#EXTRA_PACKAGES[@]}"} paquet(s) envoyé(s)"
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
