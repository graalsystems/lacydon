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

set -e
set -o pipefail

<#include "debug.sh.ftl">
echo "Using /workspace"

<#-- Le mot de passe git vient du Secret du run (GRAAL_GIT_PASSWORD), lu par le helper au moment
     voulu : il n'est plus dans ce script (une ConfigMap de graal-run).
     SEC-5 (2026-10-06) : identifiant, révision, URL, chemin et entrepôt sont des valeurs de
     l'utilisateur, posées en mots inertes (`shq`) ; `--` devant l'URL : une URL qui commencerait par
     `-` (`--upload-pack=…`) n'est pas une option de git. -->
git clone <#if job.options.repository.username?has_content>-c ${shq("credential.username=" + job.options.repository.username)} <#if job.options.repository.password?has_content>-c credential.helper='!f() { test "$1" = get && printf "password=%s\n" "$GRAAL_GIT_PASSWORD"; }; f'</#if></#if> <#if job.options.repository.revision?has_content>--branch ${shq(job.options.repository.revision)}</#if> --depth 1 -- ${shq(job.options.repository.url)} /workspace/repository
cd /workspace/repository
<#if job.options.repository.path?has_content>
cd ./${shq(job.options.repository.path)}
</#if>

export BEARER=$(printf '%s:%s' "$GRAAL_IDENTITY_ID" "$GRAAL_IDENTITY_SECRET" | base64 | tr -d '\n')
export RES=$(curl -s --location --request POST ${shq(authUrl + "/realms/" + tenant.realm + "/protocol/openid-connect/token")} -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
export TOKEN=$(echo "$RES" | jq -r -c '.access_token')

# https://docs.liquibase.com/commands/home.html
# https://docs.liquibase.com/workflows/liquibase-community/offline.html
ls -all .

<#-- MariaDB Connector/J (MySQL, MariaDB) rend dans DatabaseMetaData.getURL() l'URL AVEC `password=<valeur>` : Liquibase
     l'imprime (sortie de `status`, et « Connected to … » en debug) — mesuré le 2026-11-12, mysql:8.4 et mariadb:11.4.
     Toute sortie de Liquibase passe donc par ce filtre, qui remplace la valeur LITTÉRALE du mot de passe (ENVIRON : awk
     -v interpréterait ses `\`), ligne à ligne et sans tampon. pipefail garde le code de sortie de Liquibase. -->
masque() { awk 'BEGIN { s = ENVIRON["LIQUIBASE_COMMAND_PASSWORD"]; n = length(s) }
  { if (n) { while ((i = index($0, s)) > 0) $0 = substr($0, 1, i - 1) "***" substr($0, i + n) } print; fflush() }'; }

echo "Print diff between state and database"
liquibase status --changelog-file=./changelog.yaml --defaults-file=/liquibase/liquibase.properties 2>&1 | masque

echo "Update target database"
liquibase update --changelog-file=./changelog.yaml --defaults-file=/liquibase/liquibase.properties 2>&1 | masque

echo "Sync history"
<#-- DATABASECHANGELOG en majuscules, sans guillemets : le nom que Liquibase crée sur MySQL / MariaDB, où les noms de
     table distinguent la casse (lower_case_table_names=0, défaut sous Linux) — `databasechangelog` y rendait « Table
     doesn't exist », mesuré le 2026-11-12 ; PostgreSQL replie un nom sans guillemets en minuscules : inchangé. -->
liquibase execute-sql --defaults-file=/liquibase/liquibase.properties --sql="SELECT AUTHOR,COMMENTS,CONTEXTS,DATEEXECUTED,DEPLOYMENT_ID,DESCRIPTION,EXECTYPE,FILENAME,ID,LABELS,LIQUIBASE,MD5SUM,ORDEREXECUTED,TAG FROM DATABASECHANGELOG" --output-file /workspace/changelog.csv 2>&1 | masque

echo "Submitting changelogs"
cat /workspace/changelog.csv
export RES=$(curl -s --location --request POST ${shq(authUrl + "/realms/" + tenant.realm + "/protocol/openid-connect/token")} -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
export TOKEN=$(echo "$RES" | jq -r -c '.access_token')
<#-- L'URL de l'API vue depuis graal-run : `graal.api.internal-url` d'abord (S6, comme
     pull-secrets-and-files.yaml.ftl), les métadonnées du locataire en repli. Avant le 2026-10-06, seules
     les métadonnées étaient lues : un locataire sans `api-endpoint` (energie-demo sur la pile A) faisait
     échouer le rendu, donc `POST /jobs/{id}/runs` en 500. -->
curl -XPOST --form changelog=@/workspace/changelog.csv -sS -H "Authorization:Bearer $TOKEN" -H ${shq("X-Tenant:" + tenant.id)} ${shq(((apiInternalUrl)!((tenant.metadata.any()['api-endpoint-internal'])!(tenant.metadata.any()['api-endpoint']))) + "/api/v1/datawarehouses/" + job.options.dataWarehouseId + "/changes")} -S -f
