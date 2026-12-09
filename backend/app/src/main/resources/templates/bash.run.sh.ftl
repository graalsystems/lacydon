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
<#-- SEC-5 (2026-10-06) : `lines` EST le script de l'utilisateur (le code du job, exécuté par
     conception, comme le `command` de docker et hadoop). Les paramètres du job et du run, eux, sont
     des DONNÉES : un mot shell chacun, entre apostrophes (`shq`), lus par main() dans "$@". -->
<#include "secrets.env.sh.ftl">
<#include "mlflow.env.sh.ftl">
<#-- Les lignes de l'utilisateur en COLONNE 0, jamais indentées : un heredoc ne se termine que sur son terminateur
     en début de ligne, et un littéral multiligne (python3 -c) ne doit pas recevoir d'espaces (2026-11-08). -->
main() {
<#list job.options.lines as line>
${line}
</#list>
}
main<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
