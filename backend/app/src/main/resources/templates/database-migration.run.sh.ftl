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

<#-- The git password comes from the run's Secret (GRAAL_GIT_PASSWORD), read by the helper at the moment
     it is needed: it is no longer in this script (a ConfigMap of graal-run).
     SEC-5 (2026-10-06): username, revision, URL, path and warehouse are user
     values, set as inert words (`shq`); `--` before the URL: a URL that would start with
     `-` (`--upload-pack=…`) is not a git option. -->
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

<#-- MariaDB Connector/J (MySQL, MariaDB) returns in DatabaseMetaData.getURL() the URL WITH `password=<value>`:
     Liquibase prints it (output of `status`, and "Connected to …" in debug) — measured on 2026-11-12,
     mysql:8.4 and mariadb:11.4. All Liquibase output therefore goes through this filter, which replaces
     the LITERAL value of the password (ENVIRON: awk -v would interpret its `\`), line by line and
     unbuffered. pipefail keeps Liquibase's exit code. -->
mask() { awk 'BEGIN { s = ENVIRON["LIQUIBASE_COMMAND_PASSWORD"]; n = length(s) }
  { if (n) { while ((i = index($0, s)) > 0) $0 = substr($0, 1, i - 1) "***" substr($0, i + n) } print; fflush() }'; }

echo "Print diff between state and database"
liquibase status --changelog-file=./changelog.yaml --defaults-file=/liquibase/liquibase.properties 2>&1 | mask

echo "Update target database"
liquibase update --changelog-file=./changelog.yaml --defaults-file=/liquibase/liquibase.properties 2>&1 | mask

echo "Sync history"
<#-- DATABASECHANGELOG in uppercase, without quotes: the name that Liquibase creates on MySQL / MariaDB, where
 table
     names are case-sensitive (lower_case_table_names=0, default on Linux) — `databasechangelog` returned
     "Table doesn't exist" there, measured on 2026-11-12; PostgreSQL folds an unquoted name to lowercase:
     unchanged. -->
liquibase execute-sql --defaults-file=/liquibase/liquibase.properties --sql="SELECT AUTHOR,COMMENTS,CONTEXTS,DATEEXECUTED,DEPLOYMENT_ID,DESCRIPTION,EXECTYPE,FILENAME,ID,LABELS,LIQUIBASE,MD5SUM,ORDEREXECUTED,TAG FROM DATABASECHANGELOG" --output-file /workspace/changelog.csv 2>&1 | mask

echo "Submitting changelogs"
cat /workspace/changelog.csv
export RES=$(curl -s --location --request POST ${shq(authUrl + "/realms/" + tenant.realm + "/protocol/openid-connect/token")} -H "Content-Type=x-www-form-urlencoded" --header "Authorization: Basic $BEARER" -d "grant_type=client_credentials")
export TOKEN=$(echo "$RES" | jq -r -c '.access_token')
<#-- The API's URL as seen from graal-run: `graal.api.internal-url` first (S6, like
     pull-secrets-and-files.yaml.ftl), the tenant metadata as fallback. Before 2026-10-06, only
     the metadata was read: a tenant without `api-endpoint` (energie-demo on stack A) made
     the rendering fail, hence `POST /jobs/{id}/runs` in 500. -->
curl -XPOST --form changelog=@/workspace/changelog.csv -sS -H "Authorization:Bearer $TOKEN" -H ${shq("X-Tenant:" + tenant.id)} ${shq(((apiInternalUrl)!((tenant.metadata.any()['api-endpoint-internal'])!(tenant.metadata.any()['api-endpoint']))) + "/api/v1/datawarehouses/" + job.options.dataWarehouseId + "/changes")} -S -f
