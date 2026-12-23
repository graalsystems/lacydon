<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- dbmate pulled from git (ADR 0118, DbmateRunModel). The repository is ALREADY there: the `git-clone` init
    container of job.yaml.ftl (platform image, sole holder of GRAAL_GIT_PASSWORD) cloned it at depth 1 into
    /workspace/repo.
     1. the job's secrets (unseal.properties) and the linked connections (ADR 0109) are the program's
        environment;
     2. the target database: the <prefix>_URL variable of the `destination` link becomes DATABASE_URL (read by
        dbmate, NEVER passed as an argument: an argument can be read in the process list); without a link,
        DATABASE_URL from the environment or the job's secrets. A link must be a PostgreSQL database (the
        DSN is postgresql://…);
     3. dbmate --env-file /dev/null (no .env from the repository) --migrations-dir <repo>/<migrations_dir>
        [--no-dump-schema] <up|status|rollback>: the repository is mounted write-only in the emptyDir, never a
        schema.sql;
     4. dbmate's output is kept (tee) for GRAAL_RUN_RESULTS: migrations applied or rolled back, read by
        `python3 -I` (no customer PYTHONPATH either); never blocking;
     5. with `after` (command up) and if dbmate succeeded: `python3 <repo>/<after>` in the repository,
        PYTHONPATH = <repo>/<python_path>; the exit code is that of dbmate, then that of the `after` script.
     Read-only rootfs: HOME under /tmp. -->
<#assign dm = dbmateRun>
#!/bin/bash
<#include "debug.sh.ftl">
[ -w "${r"${HOME:-/nonexistent}"}" ] || export HOME=/tmp/graal-home
export PYTHONDONTWRITEBYTECODE=1
mkdir -p "$HOME" /tmp/graal-dbmate
REPO=/workspace/repo
if [ ! -d "$REPO/.git" ]; then
  echo "dbmate: the repository was not cloned into $REPO (see the log of the git-clone init container)" >&2
  exit 2
fi
<#include "secrets.env.sh.ftl">
<#if (dm.urlVar!"")?has_content>
GRAAL_DM_URL_VAR=${shq(dm.urlVar)}
DATABASE_URL="${r"${!GRAAL_DM_URL_VAR:-}"}"
case "$DATABASE_URL" in
  postgres://*|postgresql://*) ;;
  *) echo "dbmate: the destination link is not a PostgreSQL database (variable $GRAAL_DM_URL_VAR)" >&2; exit 2 ;;
esac
export DATABASE_URL
</#if>
if [ -z "${r"${DATABASE_URL:-}"}" ]; then
  echo "dbmate: no target database (destination link, env or secret DATABASE_URL)" >&2
  exit 2
fi
<#-- Paths validated by DbmatePrograms (relative, [A-Za-z0-9._/-], no .. segment), still passed through shq. -->
MIGRATIONS="$REPO/"${shq(dm.migrationsDir)}
if [ ! -d "$MIGRATIONS" ]; then
  echo "dbmate: migrations folder missing from the repository: $MIGRATIONS (option migrations_dir)" >&2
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

echo "dbmate: repository $(cat /workspace/.graal-git-commit 2>/dev/null || echo '?'), migrations $MIGRATIONS, command "${shq(dm.command)}
dbmate --env-file /dev/null --migrations-dir "$MIGRATIONS"<#if dm.noDumpSchema> --no-dump-schema</#if> ${shq(dm.command)} 2>&1 | tee /tmp/graal-dbmate/out.txt
EXIT_CODE=${r"${PIPESTATUS[0]}"}
python3 -I /tmp/graal-dbmate/graal-results.py ${shq(dm.command)} "$EXIT_CODE" || echo "dbmate: results not emitted (no effect on the run)"
<#if (dm.after!"")?has_content>
if [ "$EXIT_CODE" -eq 0 ]; then
  cd "$REPO" || exit 2
  export PYTHONPATH="$REPO<#if (dm.pythonPath!"")?has_content>/"${shq(dm.pythonPath)}"</#if>"
  echo "dbmate: script after the migrations: "${shq(dm.after)}
  python3 ${shq(dm.after)}
  EXIT_CODE=$?
fi
</#if>
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
