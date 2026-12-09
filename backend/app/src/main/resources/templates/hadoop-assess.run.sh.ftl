<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Évaluation d'un parc Hadoop (ADR 0105, lot H6) : le module de l'image hadoop-assess lit les sources du client
     (GET seulement) et imprime GRAAL_RUN_REPORT et GRAAL_RUN_RESULTS. La configuration est calculée par graal-api
     au lancement depuis les connexions VALIDÉES du projet (HadoopAssessSources : des URL et un utilisateur, aucun
     secret) ; elle est écrite telle quelle, un mot shell entre apostrophes (shq). Avec Kerberos, curl lit le ticket
     de l'init-container kinit (KRB5CCNAME), jamais la keytab. Code de sortie : 0 rapport (même partiel), 1 toutes
     les sources en échec, 2 configuration illisible ou sans source. -->
#!/bin/bash
<#include "debug.sh.ftl">
printf '%s' ${shq(hadoopAssessConfig!"{}")} > /tmp/graal-hadoop-assess.json
python3 -m graal_hadoop_assess /tmp/graal-hadoop-assess.json
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
