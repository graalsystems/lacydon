<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
#!/bin/bash
<#-- ADR 0071, addendum of 2026-11-04: the run of an http CONNECTION TEST. Nothing comes from the job: no
 debug, no
     job secrets, no catalog, no user code. The probe (graal_probe_http.py, standard library
     only) is written here then executed; it prints ONE GRAAL_PROBE line, never a body or a header
     value. URL, authentication type, user and header name: one inert shell word each (`shq`);
     the secret arrives through the environment (secretKeyRef of the run's Secret, job.yaml.ftl), never in
     this script. -->
<#if (connectionProbe.kind!'') == "kerberos">
<#-- ADR 0114, lot K4 (2026-11-25): the test of a KERBERIZED connection, the type's operation on the run's ticket. -->
<#include "connection-probe-kerberos.sh.ftl">
<#else>
set -o errexit
mkdir -p /tmp/graal-probe
cat > /tmp/graal-probe/probe_http.py <<'GRAAL_PROBE_PY'
<#include "graal_probe_http.py" parse=false>
GRAAL_PROBE_PY
exec python3 -I /tmp/graal-probe/probe_http.py ${shq(connectionProbe.url)} ${shq(connectionProbe.authType)} ${shq(connectionProbe.username)} ${shq(connectionProbe.header)} ${shq(connectionProbe.secretEnv)} ${shq(connectionProbe.tokenUrl!'')} ${shq(connectionProbe.clientId!'')} ${shq(connectionProbe.scope!'')}
</#if>
