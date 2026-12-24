<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Assessment of a Hadoop estate (ADR 0105, lot H6): the module of the hadoop-assess image reads the customer's
     sources (GET only) and prints GRAAL_RUN_REPORT and GRAAL_RUN_RESULTS. The configuration is computed by
     graal-api at launch from the VALIDATED connections of the project (HadoopAssessSources: URLs and a user, no
     secret); it is written as is, one shell word between apostrophes (shq). With Kerberos, curl reads the ticket
     of the kinit init container (KRB5CCNAME), never the keytab. Exit code: 0 report (even partial), 1 all
     sources failed, 2 configuration unreadable or without a source. -->
#!/bin/bash
<#include "debug.sh.ftl">
printf '%s' ${shq(hadoopAssessConfig!"{}")} > /tmp/graal-hadoop-assess.json
python3 -m graal_hadoop_assess /tmp/graal-hadoop-assess.json
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
