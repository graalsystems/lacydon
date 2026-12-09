<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Prélude des runs JVM, flux et Hadoop (lot L04 ; JvmRuntimeMode). Le conteneur principal tourne en
     readOnlyRootFilesystem : seuls /tmp et /workspace (emptyDir) s'écrivent, HOME passe sous /tmp. Les
     secrets du job (/workspace/secrets/unseal.properties, déposé par pull-secrets-and-files) deviennent
     des variables d'environnement du programme — jamais un mot de passe dans une ConfigMap ni dans la
     spec du pod. Un nom qui n'est pas un identifiant shell est ignoré. -->
export HOME=/tmp/graal-home
mkdir -p "$HOME" /tmp/graal-tmp
cd /workspace
<#include "secrets.env.sh.ftl">
