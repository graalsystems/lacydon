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
<#-- LOCAL dbt (D1, v1.1; record run-orchestrator.md §3.6, LocalRuntimeMode, DbtCommands).
     1. the project arrives as a library (.tar.gz/.tgz/.zip archive, or files) placed in
        /workspace; archives are extracted by Python's tarfile/zipfile, "data" filter (no
        absolute path, no `..`, no link leaving the folder);
     2. the job's secrets (/workspace/secrets/unseal.properties, placed by pull-secrets-and-files
        under the job's IDENTITY) become environment variables: the project's profiles.yml
        reads them through `env_var('…')`. Never a password in a ConfigMap or in the pod spec;
     3. each command of the sequence (`run test`, `build`…) runs in turn, and stops at the
        first that fails; after each one, target/run_results.json is summarized;
     4. the last GRAAL_RUN_RESULTS line carries these summaries: RunEventWatcher reads it back at the end
        of the Job and stores it in the run's metadata (`results`);
     5. (lot L4, ADR 0083 §4) a GRAAL_RUN_REPORT line carries the run's EXECUTION REPORT in the platform's
        format (RunReport: invocations, and per step normalized outcome, duration, rows_affected, message,
        dependencies), which any runtime can emit. It is HERE, and only here, that dbt's words
        (run_results.json, sources.json for `source freshness`, manifest.json) are translated: no
        dbt notion enters the API. CHOICE OF PATH: the log, like GRAAL_RUN_RESULTS and
        GRAAL_OPENLINEAGE — RunEventWatcher already reads it back under its own account (pods/log), hence no
        Secret, no write permission from the pod to graal-api, no extra network access. graal-api stores it
        in the database (30 days); GET .../runs/{runId}/report serves it. These are facts DECLARED by the
        run, bounded to 900,000 bytes (messages then steps removed if needed).
     Two-word commands (`source freshness`, `docs generate`) are ONE element of the sequence; their
     summary file carries the name with `_` (SLUG), never a space.
     6. (2026-11-04) LINEAGE: dbt_openlineage.py reads manifest.json and the run_results.json of each
        command and prints GRAAL_OPENLINEAGE {RunEvent} lines (datasets named like openlineage-dbt:
        `postgres://<host>:<port>`, `<database>.<schema>.<table>`), the channel of low-code runs (ADR 0072):
        no token, no network, no package (PyYAML and Jinja2 come from dbt-core, the customer's image is
        enough). An emission failure NEVER changes the run's exit code.
     No more dbt-ol or OPENLINEAGE_URL=localhost (no collector), no more /root/.dbt.
     Read-only rootfs: logs and target under /tmp. -->
<#assign lr = localRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
export DBT_LOG_PATH=/tmp/dbt/logs
export DBT_TARGET_PATH=/tmp/dbt/target
export DBT_SEND_ANONYMOUS_USAGE_STATS=False
export DBT_VERSION_CHECK=False
mkdir -p "$DBT_LOG_PATH" "$DBT_TARGET_PATH" /tmp/graal-dbt /workspace/project

<#if !(lr.dbtGit!false)>
python3 - <<'GRAAL_DBT_EXTRACT'
<#noparse>
import glob, os, tarfile, zipfile
dest = "/workspace/project"
for archive in sorted(glob.glob("/workspace/*") + glob.glob("/workspace/files/*")):
    if archive.endswith((".tar.gz", ".tgz", ".tar")):
        with tarfile.open(archive) as t:
            t.extractall(dest, filter="data")
        print("extract :", os.path.basename(archive))
    elif archive.endswith(".zip"):
        with zipfile.ZipFile(archive) as z:
            for member in z.namelist():
                target = os.path.realpath(os.path.join(dest, member))
                if not target.startswith(os.path.realpath(dest) + os.sep):
                    raise SystemExit("archive refused, path outside the project: " + member)
            z.extractall(dest)
        print("extract :", os.path.basename(archive))
</#noparse>
GRAAL_DBT_EXTRACT
[ $? -eq 0 ] || exit 2
</#if>

<#-- project_dir (2026-10-21): the project is IN the job's image (a customer's docker_image), not in a
     library. Path validated by JobManager (absolute, safe characters, no `..`), passed between apostrophes. -->
<#if (lr.dbtGit!false)>
<#-- ADR 0118: the project comes from a git repository cloned by the platform's init container; project_dir and
 profile
     are RELATIVE to the repository (validated by DbtGit: no /, no ..), passed through shq. -->
REPO=/workspace/repo
if [ ! -d "$REPO/.git" ]; then
  echo "dbt: the repository was not cloned into $REPO (see the log of the git-clone init container)" >&2
  exit 2
fi
<#if (lr.dbtProjectDir!"")?has_content>
PROJECT_DIR="$REPO"/${shq(lr.dbtProjectDir)}
<#else>
PROJECT_DIR="$REPO"
</#if>
if [ ! -f "$PROJECT_DIR/dbt_project.yml" ]; then
  echo "dbt: no dbt_project.yml in $PROJECT_DIR (option project_dir: folder relative to the repository)" >&2
  exit 2
fi
<#elseif (lr.dbtProjectDir!"")?has_content>
PROJECT_DIR=${shq(lr.dbtProjectDir)}
if [ ! -f "$PROJECT_DIR/dbt_project.yml" ]; then
  echo "dbt: no dbt_project.yml in $PROJECT_DIR (option project_dir: the project in the image)" >&2
  exit 2
fi
<#else>
PROJECT_FILE=$(find /workspace/project /workspace -maxdepth 4 -name dbt_project.yml -not -path '*/dbt_packages/*' 2>/dev/null | sort | head -1)
if [ -z "$PROJECT_FILE" ]; then
  echo "dbt: no dbt_project.yml in /workspace (library expected: the project, as an archive or files)" >&2
  exit 2
fi
PROJECT_DIR=$(dirname "$PROJECT_FILE")
</#if>
<#if (lr.dbtGit!false) && lr.dbtProfilesDir?has_content>
PROFILES_DIR="$REPO"/${shq(lr.dbtProfilesDir)}
<#elseif lr.dbtProfilesDir?has_content && lr.dbtProfilesDir?starts_with("/")>
PROFILES_DIR=${shq(lr.dbtProfilesDir)}
<#elseif lr.dbtProfilesDir?has_content>
PROFILES_DIR="$PROJECT_DIR"/${shq(lr.dbtProfilesDir)}
<#else>
PROFILES_DIR="$PROJECT_DIR"
</#if>
if [ ! -f "$PROFILES_DIR/profiles.yml" ]; then
  echo "dbt: no profiles.yml in $PROFILES_DIR (option profile: folder relative to the project)" >&2
  exit 2
fi
<#-- SEC-5 (2026-10-06): the target OUTSIDE double quotes. Between double quotes, the apostrophes
     of `shq` are text, and a `$(…)` in the target was executed (found by ShellInjectionTemplatesTest). -->
echo "dbt: project $PROJECT_DIR, profiles $PROFILES_DIR, target "${shq(job.options.target!"dev")}

<#-- Lot L1: the job's secrets are exposed (env_var()) by the common fragment, included by local.prelude.sh.ftl. -->

cat > /tmp/graal-dbt/summary.py <<'GRAAL_DBT_SUMMARY'
<#noparse>
import json, os, sys
command, slug, code = sys.argv[1], sys.argv[2], int(sys.argv[3])
# `source freshness` writes sources.json; the other commands, run_results.json.
name = "sources.json" if command == "source freshness" else "run_results.json"
path = os.path.join(os.environ["DBT_TARGET_PATH"], name)
summary = {"command": command, "exit_code": code}
full = {"command": command, "exit_code": code, "results": []}
try:
    with open(path) as f:
        data = json.load(f)
    counts = {}
    nodes = []
    for r in data.get("results", []):
        status = str(r.get("status"))
        counts[status] = counts.get(status, 0) + 1
        if len(nodes) < 100:
            node = {"unique_id": r.get("unique_id"), "status": status}
            if r.get("failures") is not None:
                node["failures"] = r.get("failures")
            nodes.append(node)
        if len(full["results"]) < 5000:
            entry = {"unique_id": r.get("unique_id"), "status": status,
                     "execution_time": r.get("execution_time")}
            rows = (r.get("adapter_response") or {}).get("rows_affected")
            if rows is not None:
                entry["rows_affected"] = rows
            if r.get("failures") is not None:
                entry["failures"] = r.get("failures")
            if r.get("message"):
                entry["message"] = str(r.get("message"))[:500]
            full["results"].append(entry)
    summary.update({"elapsed": round(float(data.get("elapsed_time") or 0), 3), "counts": counts,
                    "nodes": nodes, "truncated": len(data.get("results", [])) > len(nodes)})
    full["elapsed"] = summary["elapsed"]
    if name == "run_results.json":
        # For lineage (dbt_openlineage.py): the run_results.json of EACH command, the next one overwrites it.
        with open("/tmp/graal-dbt/" + slug + ".run_results.json", "w") as f:
            json.dump(data, f)
except FileNotFoundError:
    summary["error"] = name + " missing"
with open("/tmp/graal-dbt/" + slug + ".json", "w") as f:
    json.dump(summary, f)
with open("/tmp/graal-dbt/" + slug + ".full.json", "w") as f:
    json.dump(full, f)
print("dbt " + command + " : " + json.dumps(summary.get("counts", {})) + ", code " + str(code), flush=True)
</#noparse>
GRAAL_DBT_SUMMARY

EXIT_CODE=0
DONE=""
GRAAL_DBT_STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
for COMMAND in <#list lr.dbtCommands as command>${shq(command)}<#sep> </#sep></#list>; do
  rm -f "$DBT_TARGET_PATH/run_results.json" "$DBT_TARGET_PATH/sources.json"
  SLUG=${r"${COMMAND// /_}"}
  echo "Command: dbt $COMMAND"
  # $COMMAND without quotes: "source freshness" is two words for dbt (value from the DbtCommands allowlist)
  dbt --no-use-colors $COMMAND --project-dir "$PROJECT_DIR" --profiles-dir "$PROFILES_DIR" --target ${shq(job.options.target!"dev")}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
  CODE=$?
  python3 /tmp/graal-dbt/summary.py "$COMMAND" "$SLUG" "$CODE"
  DONE="$DONE $SLUG"
  if [ "$CODE" -ne 0 ]; then
    EXIT_CODE=$CODE
    break
  fi
done

python3 - $DONE <<'GRAAL_DBT_RESULTS'
<#noparse>
import json, sys
commands = []
for command in sys.argv[1:]:
    try:
        with open("/tmp/graal-dbt/" + command + ".json") as f:
            commands.append(json.load(f))
    except FileNotFoundError:
        commands.append({"command": command, "error": "summary missing"})
payload = json.dumps({"type": "dbt", "commands": commands}, separators=(",", ":"))
while len(payload) > 60000 and any(c.get("nodes") for c in commands):
    for c in commands:
        if c.get("nodes"):
            c["nodes"] = c["nodes"][: len(c["nodes"]) // 2]
            c["truncated"] = True
    payload = json.dumps({"type": "dbt", "commands": commands}, separators=(",", ":"))
print("GRAAL_RUN_RESULTS " + payload, flush=True)
</#noparse>
GRAAL_DBT_RESULTS
<#-- Run metrics (ADR 0111): one GRAAL_RUN_METRICS line, drawn from the same summaries as GRAAL_RUN_RESULTS. Never
     blocking: an unreadable summary simply produces no point. -->
python3 - $DONE <<'GRAAL_DBT_METRICS'
<#noparse>
import json, sys
metrics = []
for slug in sys.argv[1:]:
    try:
        with open("/tmp/graal-dbt/" + slug + ".full.json") as f:
            full = json.load(f)
    except (OSError, ValueError):
        continue
    command = slug[:64]
    counts, rows, seconds = {}, 0, 0.0
    for r in full.get("results", []):
        status = str(r.get("status"))
        counts[status] = counts.get(status, 0) + 1
        rows += int(r.get("rows_affected") or 0)
        seconds += float(r.get("execution_time") or 0)
    for status, n in sorted(counts.items()):
        metrics.append({"name": "dbt.nodes", "value": n, "unit": "count",
                        "dimensions": {"command": command, "status": status[:64]}})
    if "elapsed" in full:
        metrics.append({"name": "dbt.elapsed_seconds", "value": full["elapsed"], "unit": "seconds",
                        "dimensions": {"command": command}})
    if rows:
        metrics.append({"name": "dbt.rows_affected", "value": rows, "unit": "rows", "dimensions": {"command": command}})
    if seconds:
        metrics.append({"name": "dbt.nodes_seconds", "value": round(seconds, 3), "unit": "seconds",
                        "dimensions": {"command": command}})
if metrics:
    print("GRAAL_RUN_METRICS " + json.dumps({"metrics": metrics}, separators=(",", ":")), flush=True)
</#noparse>
GRAAL_DBT_METRICS
python3 - $DONE <<'GRAAL_DBT_REPORT'
<#noparse>
import json, os, sys
LIMIT = 900000
# dbt's vocabulary translated into platform outcomes (RunReport.OUTCOMES); the raw word stays in `status`.
OUTCOMES = {"success": "success", "pass": "success", "error": "failure", "fail": "failure",
            "runtime error": "failure", "warn": "warning", "skipped": "skipped"}
commands = []
for slug in sys.argv[1:]:
    try:
        with open("/tmp/graal-dbt/" + slug + ".full.json") as f:
            commands.append(json.load(f))
    except FileNotFoundError:
        pass
described = {}
try:
    with open(os.path.join(os.environ["DBT_TARGET_PATH"], "manifest.json")) as f:
        manifest = json.load(f)
    for section in ("nodes", "sources", "exposures", "metrics"):
        described.update(manifest.get(section) or {})
except (FileNotFoundError, ValueError):
    pass
invocations = []
steps = []
for c in commands:
    invocations.append({"command": c["command"], "exit_code": c.get("exit_code"), "elapsed": c.get("elapsed"),
                        "truncated": False})
    for r in c["results"]:
        uid = r.get("unique_id")
        node = described.get(uid) or {}
        step = {"id": uid, "name": node.get("name"), "kind": node.get("resource_type"),
                "invocation": c["command"], "status": r.get("status"),
                "outcome": OUTCOMES.get(str(r.get("status")).lower(), "unknown"),
                "duration_seconds": r.get("execution_time"),
                "depends_on": (node.get("depends_on") or {}).get("nodes") or []}
        for key in ("rows_affected", "failures", "message"):
            if r.get(key) is not None:
                step[key] = r[key]
        steps.append(step)
def render():
    return json.dumps({"producer": "dbt", "invocations": invocations, "steps": steps}, separators=(",", ":"))
payload = render()
if len(payload) > LIMIT:
    for s in steps:
        s.pop("message", None)
    payload = render()
while len(payload) > LIMIT and steps:
    steps = steps[: len(steps) // 2]
    for i in invocations:
        i["truncated"] = True
    payload = render()
if invocations:
    print("GRAAL_RUN_REPORT " + payload, flush=True)
</#noparse>
GRAAL_DBT_REPORT
<#-- OpenLineage lineage (2026-11-04): after the commands, never blocking (the script always exits 0;
     an absent or killed python3 only writes the fallback line). -->
cat > /tmp/graal-dbt/openlineage.py <<'GRAAL_DBT_OPENLINEAGE'
<#include "dbt_openlineage.py" parse=false>
GRAAL_DBT_OPENLINEAGE
GRAAL_DBT_STARTED="$GRAAL_DBT_STARTED" python3 /tmp/graal-dbt/openlineage.py "$PROJECT_DIR" "$PROFILES_DIR" ${shq(job.options.target!"dev")} "$EXIT_CODE" $DONE \
  || echo "dbt: OpenLineage lineage not emitted (no effect on the run)"
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
