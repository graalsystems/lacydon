<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
#!/bin/bash
<#-- ADR 0071, addendum du 2026-11-04 : le run d'un TEST DE CONNEXION http. Rien ne vient du job : ni debug, ni
     secrets du job, ni catalogue, ni code de l'utilisateur. La sonde (graal_probe_http.py, bibliothèque standard
     seule) est écrite ici puis exécutée ; elle imprime UNE ligne GRAAL_PROBE, jamais un corps ni une valeur
     d'en-tête. URL, type d'authentification, utilisateur et nom d'en-tête : un mot shell inerte chacun (`shq`) ;
     le secret arrive par l'environnement (secretKeyRef du Secret du run, job.yaml.ftl), jamais dans ce script. -->
<#if (connectionProbe.kind!'') == "kerberos">
<#-- ADR 0114, lot K4 (2026-11-25) : le test d'une connexion KERBÉRISÉE, geste du type sur le ticket du run. -->
<#include "connection-probe-kerberos.sh.ftl">
<#else>
set -o errexit
mkdir -p /tmp/graal-probe
cat > /tmp/graal-probe/probe_http.py <<'GRAAL_PROBE_PY'
<#include "graal_probe_http.py" parse=false>
GRAAL_PROBE_PY
exec python3 -I /tmp/graal-probe/probe_http.py ${shq(connectionProbe.url)} ${shq(connectionProbe.authType)} ${shq(connectionProbe.username)} ${shq(connectionProbe.header)} ${shq(connectionProbe.secretEnv)} ${shq(connectionProbe.tokenUrl!'')} ${shq(connectionProbe.clientId!'')} ${shq(connectionProbe.scope!'')}
</#if>
