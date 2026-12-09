<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Lot L1 (ADR 0083, 2026-10-21) : LE fragment qui expose les secrets du job (/workspace/secrets/unseal.properties,
     depose par pull-secrets-and-files) en variables d'environnement du programme — jamais un mot de passe
     dans une ConfigMap ni dans la spec du pod. Un nom qui n'est pas un identifiant shell est ignore. Avant,
     dbt et la JVM en portaient chacun une copie, python et bash aucune : un script python ne pouvait pas lire
     le secret qu'il referencait. Un seul texte, inclus par jvm.prelude.sh.ftl, local.prelude.sh.ftl (dbt, dask,
     ray, pytorch...), python.run.sh.ftl et bash.run.sh.ftl : ShellInjectionTemplatesTest le rejoue en vrai bash.
     Les valeurs sont posees par `export "NOM=valeur"` : jamais evaluees (pas d'eval, pas d'expansion).
     Shell POSIX (2026-10-21) : un job docker l'execute par /bin/sh dans SON image (dash, busybox), avant sa
     commande ; SecretsEnvHostileTest le rejoue en bash ET en sh. -->
if [ -f ${workspaceDir!"/workspace"}/secrets/unseal.properties ]; then
  COUNT=0
  while IFS= read -r LINE || [ -n "$LINE" ]; do
    # Une ligne sans signe egal (suite d'une valeur a saut de ligne) n'est pas une entree : sans ce garde-fou,
    # elle devenait la variable NOM=NOM (la ligne entiere servait de nom ET de valeur).
    case "$LINE" in *=*) ;; *) continue ;; esac
    NAME=${r"${LINE%%=*}"}
    case "$NAME" in ''|[0-9]*|*[!A-Za-z0-9_]*) continue ;; esac
    export "$NAME=${r"${LINE#*=}"}"
    COUNT=$((COUNT + 1))
  done < ${workspaceDir!"/workspace"}/secrets/unseal.properties
  echo "$COUNT secret(s) du job exposé(s) en variables d'environnement"
fi
<#-- ADR 0112 : les jetons OAuth des connexions LIÉES, obtenus par l'init-container connection-token et montés en
     lecture seule : <P>_TOKEN, <P>_AUTH_HEADER, <P>_TOKEN_EXPIRES_AT deviennent des variables du programme. Même règle
     que ci-dessus : un nom qui n'est pas un identifiant shell est ignoré, la valeur (une ligne) n'est jamais évaluée. -->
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
