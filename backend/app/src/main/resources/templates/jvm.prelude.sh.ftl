<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Prelude of the JVM, stream and Hadoop runs (lot L04; JvmRuntimeMode). The main container runs with
     readOnlyRootFilesystem: only /tmp and /workspace (emptyDir) are writable, HOME moves under /tmp. The
     job secrets (/workspace/secrets/unseal.properties, dropped by pull-secrets-and-files) become
     environment variables of the program — never a password in a ConfigMap nor in the
     pod spec. A name that is not a shell identifier is ignored. -->
export HOME=/tmp/graal-home
mkdir -p "$HOME" /tmp/graal-tmp
cd /workspace
<#include "secrets.env.sh.ftl">
