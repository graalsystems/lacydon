<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Lot L1 (ADR 0083, 2026-10-21): THE fragment that exposes the job secrets
     (/workspace/secrets/unseal.properties, dropped by pull-secrets-and-files) as environment variables of
     the program — never a password in a ConfigMap or in the pod spec. A name that is not a shell identifier
     is ignored. Before, dbt and the JVM each carried a copy, python and bash none: a python script could
     not read the secret it referenced. A single text, included by jvm.prelude.sh.ftl, local.prelude.sh.ftl
     (dbt, dask, ray, pytorch...), python.run.sh.ftl and bash.run.sh.ftl: ShellInjectionTemplatesTest
     replays it in real bash. The values are set by `export "NAME=value"`: never evaluated (no eval, no
     expansion). POSIX shell (2026-10-21): a docker job runs it through /bin/sh in ITS image (dash,
     busybox), before its command; SecretsEnvHostileTest replays it in bash AND in sh. -->
if [ -f ${workspaceDir!"/workspace"}/secrets/unseal.properties ]; then
  COUNT=0
  while IFS= read -r LINE || [ -n "$LINE" ]; do
    # A line without an equals sign (continuation of a value with a line break) is not an entry: without this
    # guardrail, it became the variable NAME=NAME (the whole line served as name AND value).
    case "$LINE" in *=*) ;; *) continue ;; esac
    NAME=${r"${LINE%%=*}"}
    case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
    export "$NAME=${r"${LINE#*=}"}"
    COUNT=$((COUNT + 1))
  done < ${workspaceDir!"/workspace"}/secrets/unseal.properties
  echo "$COUNT job secret(s) exposed as environment variables"
fi
<#-- ADR 0112: the OAuth tokens of BOUND connections, obtained by the connection-token init container and mounted
     read-only: <P>_TOKEN, <P>_AUTH_HEADER, <P>_TOKEN_EXPIRES_AT become variables of the program. Same rule
     as above: a name that is not a shell identifier is ignored, the value (one line) is never evaluated. -->
if [ -d /var/run/graal-connection-tokens ]; then
  for GRAAL_TOKEN_FILE in /var/run/graal-connection-tokens/*; do
    [ -f "$GRAAL_TOKEN_FILE" ] || continue
    NAME=${r"${GRAAL_TOKEN_FILE##*/}"}
    case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
    IFS= read -r VALUE < "$GRAAL_TOKEN_FILE" || [ -n "$VALUE" ] || continue
    export "$NAME=$VALUE"
  done
  unset GRAAL_TOKEN_FILE VALUE
fi
