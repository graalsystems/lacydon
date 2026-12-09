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
<#-- dbt LOCAL (D1, v1.1 ; fiche orchestrateur-runs.md §3.6, LocalRuntimeMode, DbtCommands).
     1. le projet arrive par une bibliothèque (archive .tar.gz/.tgz/.zip, ou fichiers) déposée dans
        /workspace ; les archives sont extraites par tarfile/zipfile de Python, filtre « data » (aucun
        chemin absolu, aucun `..`, aucun lien qui sorte du dossier) ;
     2. les secrets du job (/workspace/secrets/unseal.properties, déposé par pull-secrets-and-files
        sous l'IDENTITÉ du job) deviennent des variables d'environnement : le profiles.yml du projet
        les lit par `env_var('…')`. Jamais un mot de passe dans une ConfigMap ni dans la spec du pod ;
     3. chaque commande de la suite (`run test`, `build`…) tourne à son tour, et s'arrête à la
        première qui échoue ; après chacune, target/run_results.json est résumé ;
     4. la dernière ligne GRAAL_RUN_RESULTS porte ces résumés : RunEventWatcher la relit à la fin du
        Job et la range dans les métadonnées du run (`results`) ;
     5. (lot L4, ADR 0083 §4) une ligne GRAAL_RUN_REPORT porte le RAPPORT D'EXÉCUTION du run au format de la
        plateforme (RunReport : invocations, et par étape issue normalisée, durée, rows_affected, message,
        dépendances), que n'importe quel runtime peut émettre. C'est ICI, et seulement ici, que les mots de
        dbt (run_results.json, sources.json pour `source freshness`, manifest.json) sont traduits : aucune
        notion de dbt n'entre dans l'API. CHOIX DU CHEMIN : le journal, comme GRAAL_RUN_RESULTS et
        GRAAL_OPENLINEAGE — RunEventWatcher le relit déjà sous son propre compte (pods/log), donc ni Secret,
        ni droit d'écriture du pod vers graal-api, ni accès réseau de plus. graal-api le range en base
        (30 jours) ; GET .../runs/{runId}/report le sert. Ce sont des faits DÉCLARÉS par le run, bornés à
        900 000 octets (messages puis étapes retirés au besoin).
     Les commandes à deux mots (`source freshness`, `docs generate`) sont UN élément de la suite ; leur
     fichier de résumé porte le nom avec `_` (SLUG), jamais un espace.
     6. (2026-11-04) le LIGNAGE : dbt_openlineage.py lit manifest.json et le run_results.json de chaque
        commande et imprime des lignes GRAAL_OPENLINEAGE {RunEvent} (jeux nommés comme openlineage-dbt :
        `postgres://<hôte>:<port>`, `<base>.<schéma>.<table>`), le canal des runs low-code (ADR 0072) :
        ni jeton, ni réseau, ni paquet (PyYAML et Jinja2 viennent de dbt-core, l'image du client suffit).
        Un échec d'émission ne change JAMAIS le code de sortie du run.
     Plus de dbt-ol ni d'OPENLINEAGE_URL=localhost (aucun collecteur), plus de /root/.dbt.
     Rootfs en lecture seule : logs et target sous /tmp. -->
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
        print("extrait :", os.path.basename(archive))
    elif archive.endswith(".zip"):
        with zipfile.ZipFile(archive) as z:
            for member in z.namelist():
                target = os.path.realpath(os.path.join(dest, member))
                if not target.startswith(os.path.realpath(dest) + os.sep):
                    raise SystemExit("archive refusée, chemin hors du projet : " + member)
            z.extractall(dest)
        print("extrait :", os.path.basename(archive))
</#noparse>
GRAAL_DBT_EXTRACT
[ $? -eq 0 ] || exit 2
</#if>

<#-- project_dir (2026-10-21) : le projet est DANS l'image du job (docker_image d'un client), pas dans une
     bibliothèque. Chemin validé par JobManager (absolu, caractères sûrs, pas de `..`), passé entre apostrophes. -->
<#if (lr.dbtGit!false)>
<#-- ADR 0118 : le projet vient d'un dépôt git cloné par l'init-container de la plateforme ; project_dir et profile
     sont RELATIFS au dépôt (validés par DbtGit : sans /, sans ..), passés par shq. -->
REPO=/workspace/repo
if [ ! -d "$REPO/.git" ]; then
  echo "dbt : le dépôt n'a pas été cloné dans $REPO (voir le journal de l'init-container git-clone)" >&2
  exit 2
fi
<#if (lr.dbtProjectDir!"")?has_content>
PROJECT_DIR="$REPO"/${shq(lr.dbtProjectDir)}
<#else>
PROJECT_DIR="$REPO"
</#if>
if [ ! -f "$PROJECT_DIR/dbt_project.yml" ]; then
  echo "dbt : pas de dbt_project.yml dans $PROJECT_DIR (option project_dir : dossier relatif au dépôt)" >&2
  exit 2
fi
<#elseif (lr.dbtProjectDir!"")?has_content>
PROJECT_DIR=${shq(lr.dbtProjectDir)}
if [ ! -f "$PROJECT_DIR/dbt_project.yml" ]; then
  echo "dbt : pas de dbt_project.yml dans $PROJECT_DIR (option project_dir : le projet dans l'image)" >&2
  exit 2
fi
<#else>
PROJECT_FILE=$(find /workspace/project /workspace -maxdepth 4 -name dbt_project.yml -not -path '*/dbt_packages/*' 2>/dev/null | sort | head -1)
if [ -z "$PROJECT_FILE" ]; then
  echo "dbt : aucun dbt_project.yml dans /workspace (bibliothèque attendue : le projet, en archive ou en fichiers)" >&2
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
  echo "dbt : pas de profiles.yml dans $PROFILES_DIR (option profile : dossier relatif au projet)" >&2
  exit 2
fi
<#-- SEC-5 (2026-10-06) : la cible HORS des guillemets doubles. Entre guillemets doubles, les apostrophes
     de `shq` sont du texte, et un `$(…)` dans la cible s'exécutait (trouvé par ShellInjectionTemplatesTest). -->
echo "dbt : projet $PROJECT_DIR, profils $PROFILES_DIR, cible "${shq(job.options.target!"dev")}

<#-- Lot L1 : les secrets du job sont exposes (env_var()) par le fragment commun, inclus par local.prelude.sh.ftl. -->

cat > /tmp/graal-dbt/summary.py <<'GRAAL_DBT_SUMMARY'
<#noparse>
import json, os, sys
command, slug, code = sys.argv[1], sys.argv[2], int(sys.argv[3])
# `source freshness` écrit sources.json ; les autres commandes, run_results.json.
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
        # Pour le lignage (dbt_openlineage.py) : le run_results.json de CHAQUE commande, la suivante l'écrase.
        with open("/tmp/graal-dbt/" + slug + ".run_results.json", "w") as f:
            json.dump(data, f)
except FileNotFoundError:
    summary["error"] = name + " absent"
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
  # $COMMAND sans guillemets : « source freshness » est deux mots pour dbt (valeur de la liste blanche DbtCommands)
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
        commands.append({"command": command, "error": "résumé absent"})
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
<#-- Mesures du run (ADR 0111) : une ligne GRAAL_RUN_METRICS, tirée des mêmes résumés que GRAAL_RUN_RESULTS. Jamais
     bloquante : un résumé illisible ne produit simplement pas de point. -->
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
# Le vocabulaire de dbt traduit en issues de la plateforme (RunReport.OUTCOMES) ; le mot brut reste dans `status`.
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
<#-- Lignage OpenLineage (2026-11-04) : après les commandes, jamais bloquant (le script sort toujours en 0 ;
     un python3 absent ou tué ne fait qu'écrire la ligne de repli). -->
cat > /tmp/graal-dbt/openlineage.py <<'GRAAL_DBT_OPENLINEAGE'
<#include "dbt_openlineage.py" parse=false>
GRAAL_DBT_OPENLINEAGE
GRAAL_DBT_STARTED="$GRAAL_DBT_STARTED" python3 /tmp/graal-dbt/openlineage.py "$PROJECT_DIR" "$PROFILES_DIR" ${shq(job.options.target!"dev")} "$EXIT_CODE" $DONE \
  || echo "dbt : lignage OpenLineage non émis (sans effet sur le run)"
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
