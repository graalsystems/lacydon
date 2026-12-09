<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- dbmate tiré de git (ADR 0118, DbmateRunModel). Le dépôt est DÉJÀ là : l'init-container `git-clone` de job.yaml.ftl
     (image de la plateforme, seul porteur de GRAAL_GIT_PASSWORD) l'a cloné en profondeur 1 dans /workspace/repo.
     1. les secrets du job (unseal.properties) et les connexions liées (ADR 0109) sont l'environnement du programme ;
     2. la base visée : la variable <préfixe>_URL de la liaison `destination` devient DATABASE_URL (lue par dbmate, JAMAIS
        passée en argument : un argument se lit dans la liste des processus) ; sans liaison, DATABASE_URL de l'environnement
        ou des secrets du job. Une liaison doit être une base PostgreSQL (le DSN est postgresql://…) ;
     3. dbmate --env-file /dev/null (aucun .env du dépôt) --migrations-dir <dépôt>/<migrations_dir> [--no-dump-schema]
        <up|status|rollback> : le dépôt est monté en écriture seule dans l'emptyDir, jamais de schema.sql ;
     4. la sortie de dbmate est gardée (tee) pour GRAAL_RUN_RESULTS : migrations appliquées ou annulées, lues par
        `python3 -I` (ni PYTHONPATH du client) ; jamais bloquant ;
     5. avec `after` (commande up) et si dbmate a réussi : `python3 <dépôt>/<after>` dans le dépôt, PYTHONPATH =
        <dépôt>/<python_path> ; le code de sortie est celui de dbmate, puis celui du script `after`.
     Rootfs en lecture seule : HOME sous /tmp. -->
<#assign dm = dbmateRun>
#!/bin/bash
<#include "debug.sh.ftl">
[ -w "${r"${HOME:-/nonexistent}"}" ] || export HOME=/tmp/graal-home
export PYTHONDONTWRITEBYTECODE=1
mkdir -p "$HOME" /tmp/graal-dbmate
REPO=/workspace/repo
if [ ! -d "$REPO/.git" ]; then
  echo "dbmate : le dépôt n'a pas été cloné dans $REPO (voir le journal de l'init-container git-clone)" >&2
  exit 2
fi
<#include "secrets.env.sh.ftl">
<#if (dm.urlVar!"")?has_content>
GRAAL_DM_URL_VAR=${shq(dm.urlVar)}
DATABASE_URL="${r"${!GRAAL_DM_URL_VAR:-}"}"
case "$DATABASE_URL" in
  postgres://*|postgresql://*) ;;
  *) echo "dbmate : la liaison destination n'est pas une base PostgreSQL (variable $GRAAL_DM_URL_VAR)" >&2; exit 2 ;;
esac
export DATABASE_URL
</#if>
if [ -z "${r"${DATABASE_URL:-}"}" ]; then
  echo "dbmate : aucune base visée (liaison destination, env ou secret DATABASE_URL)" >&2
  exit 2
fi
<#-- Chemins validés par DbmatePrograms (relatifs, [A-Za-z0-9._/-], sans segment ..), passés quand même par shq. -->
MIGRATIONS="$REPO/"${shq(dm.migrationsDir)}
if [ ! -d "$MIGRATIONS" ]; then
  echo "dbmate : dossier des migrations absent du dépôt : $MIGRATIONS (option migrations_dir)" >&2
  exit 2
fi
cat > /tmp/graal-dbmate/graal-results.py <<'GRAAL_DBMATE_RESULTS'
import json, re, sys
command = sys.argv[1]
exit_code = int(sys.argv[2])
applied, rolled = [], []
summary = {}
try:
    with open("/tmp/graal-dbmate/out.txt", errors="replace") as f:
        for line in f:
            line = line.rstrip("\n")
            m = re.match(r"^Applied: (\S+) in ", line)
            if m:
                applied.append(m.group(1))
                continue
            m = re.match(r"^Rolled back: (\S+) in ", line)
            if m:
                rolled.append(m.group(1))
                continue
            m = re.match(r"^(Applied|Pending): (\d+)$", line)
            if m:
                summary[m.group(1).lower()] = int(m.group(2))
except OSError:
    pass
payload = {"tool": "dbmate", "command": command, "exit_code": exit_code,
           "status": "complete" if exit_code == 0 else "failed"}
if command == "status":
    payload.update(summary)
elif command == "rollback":
    payload["rolled_back"] = len(rolled)
    payload["migrations"] = rolled[:200]
else:
    payload["applied"] = len(applied)
    payload["migrations"] = applied[:200]
print("GRAAL_RUN_RESULTS " + json.dumps(payload), flush=True)
GRAAL_DBMATE_RESULTS

echo "dbmate : dépôt $(cat /workspace/.graal-git-commit 2>/dev/null || echo '?'), migrations $MIGRATIONS, commande "${shq(dm.command)}
dbmate --env-file /dev/null --migrations-dir "$MIGRATIONS"<#if dm.noDumpSchema> --no-dump-schema</#if> ${shq(dm.command)} 2>&1 | tee /tmp/graal-dbmate/out.txt
EXIT_CODE=${r"${PIPESTATUS[0]}"}
python3 -I /tmp/graal-dbmate/graal-results.py ${shq(dm.command)} "$EXIT_CODE" || echo "dbmate : résultats non émis (sans effet sur le run)"
<#if (dm.after!"")?has_content>
if [ "$EXIT_CODE" -eq 0 ]; then
  cd "$REPO" || exit 2
  export PYTHONPATH="$REPO<#if (dm.pythonPath!"")?has_content>/"${shq(dm.pythonPath)}"</#if>"
  echo "dbmate : script après les migrations : "${shq(dm.after)}
  python3 ${shq(dm.after)}
  EXIT_CODE=$?
fi
</#if>
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
