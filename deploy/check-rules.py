#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Contrôle des alertes et des tableaux de bord de graal (10e couche de deploy/check-charts.sh).

Ce que ni `helm lint` ni `kubeconform` ne voient : un VMRule parfaitement bien formé dont
l'`expr` cite une série qui n'existe pas est une alerte MORTE — elle s'évalue à vide, ne
sonne jamais, et rien ne le dit. Même chose pour un panneau de tableau de bord.

Contrôles, sur deploy/graal/observability/rules.yaml (source unique des groupes `graal-*`) :
  1. chaque `expr` ne cite que des séries CONNUES (KNOWN_SERIES ci-dessous) ;
  2. chaque groupe s'appelle `graal-*` ; chaque règle porte `severity` (warning|critical),
     `owner: graal`, `tenant: graal`, un `summary` et un `runbook_url` dont l'ANCRE existe
     dans docs/runbooks/observabilite.md ;
  3. `vmalert -dryRun` (syntaxe MetricsQL, gabarits d'annotations) SI docker et l'image
     sont présents sur le poste — jamais de téléchargement ; sauté sinon (CI) ;
et sur deploy/graal/dashboards/*.json :
  4. chaque requête ne cite que des séries connues, chaque panneau vise `${datasource}`,
     les `uid` sont uniques ;
et enfin, AVERTISSEMENT seulement :
  5. si GRAAL_RULES_COPY_DIR désigne le dossier où la plateforme hôte COPIE les groupes
     (cas d'un vmalert à un seul VMRule par périmètre ; le chart garde alors
     `monitoring.rules.enabled: false`), les groupes `graal-*` y sont-ils tous ?

Usage :  deploy/check-rules.py            (depuis la racine du dépôt ou d'ailleurs)
         deploy/check-rules.py --autotest  (le contrôle voit-il encore une série inconnue ?)
"""
import argparse
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import unicodedata

try:
    import yaml
except ImportError:  # pragma: no cover
    sys.exit("PyYAML manquant : `pip install pyyaml` ou `uv run --with pyyaml`.")

ROOT = pathlib.Path(__file__).resolve().parent.parent
RULES = ROOT / "deploy/graal/observability/rules.yaml"
DASHBOARDS = ROOT / "deploy/graal/dashboards"
RUNBOOK = ROOT / "docs/runbooks/observabilite.md"
RUNBOOK_URL = "https://github.com/graalsystems/lacydon/blob/main/docs/runbooks/observabilite.md#"
VMALERT_IMAGE = os.environ.get("VMALERT_IMAGE", "victoriametrics/vmalert:v1.110.0")

# ── Les séries que graal émet ────────────────────────────────────────────────
# graal-api : deploy/graal/observability/metrics.txt, généré depuis le code par
# MetricsCatalogueContextTest (PR #171) ; tant qu'il n'est pas sur la branche, la liste
# GRAAL_API_FALLBACK (la même, recopiée le 2026-10-20) en tient lieu. Le reste est écrit à la
# main : Boot/Micrometer, le moteur low-code (starlette_exporter, préfixe `low_code`) et le
# serveur MCP (web/apps/mcp/src/telemetry.ts). Une série citée mais absente rend l'expression vide :
# c'est ce que ce contrôle empêche.
_HIST = ("_bucket", "_sum", "_count")
_TIMER = ("_count", "_sum", "_max")
CATALOGUE = ROOT / "deploy/graal/observability/metrics.txt"
GRAAL_API_FALLBACK = {
    "graal_agent_decisions_total", "graal_audit_actions_total", "graal_cluster_leader",
    "graal_k8s_api_requests_total",
    *("graal_llm_requests_seconds" + s for s in _TIMER), "graal_llm_tokens_total",
    "graal_metrics_samples_total", "graal_metrics_sampling_failures_total",
    "graal_notifications_deliveries_total",
    "graal_run_watcher_events_total", "graal_run_watcher_watches",
    *("graal_runs_duration_seconds" + s for s in _HIST + ("_max",)),
    "graal_runs_finished_total", "graal_runs_launched_total",
    *("graal_runs_queue_seconds" + s for s in _HIST + ("_max",)),
    "graal_workflow_steps_total", *("graal_workflow_ticks_seconds" + s for s in _TIMER),
}
GRAAL_API = ({l.split()[0] for l in CATALOGUE.read_text().splitlines() if l.strip() and not l.lstrip().startswith("#")}
             if CATALOGUE.exists() else GRAAL_API_FALLBACK)
EXISTING = {
    # graal-api — Spring Boot / Micrometer (buckets SLO de http.server.requests : PR #171)
    "up",
    *("http_server_requests_seconds" + s for s in _HIST + ("_max",)),
    "r2dbc_pool_acquired_connections", "r2dbc_pool_allocated_connections",
    "r2dbc_pool_idle_connections", "r2dbc_pool_pending_connections",
    "r2dbc_pool_max_allocated_connections", "r2dbc_pool_max_pending_connections",
    "jvm_memory_used_bytes", "jvm_memory_max_bytes", "jvm_memory_committed_bytes",
    "jvm_gc_pause_seconds_count", "jvm_gc_pause_seconds_sum", "jvm_gc_pause_seconds_max",
    "jvm_threads_live_threads", "jvm_threads_states_threads",
    "process_cpu_usage", "process_uptime_seconds",
    # moteur low-code — starlette_exporter, préfixe `low_code`
    "low_code_requests_total", "low_code_requests_in_progress",
    *("low_code_request_duration_seconds" + s for s in _HIST),
}
ANNOUNCED = GRAAL_API | {
    # serveur MCP (web/apps/mcp/src/telemetry.ts, listener `metrics`)
    "graal_mcp_tool_calls_total",
    *("graal_mcp_tool_duration_seconds" + s for s in _HIST),
}
KNOWN_SERIES = EXISTING | ANNOUNCED

KEYWORDS = {"and", "or", "unless", "bool", "offset", "by", "without", "on", "ignoring",
            "group_left", "group_right", "inf", "nan", "atan2"}
SEVERITIES = {"warning", "critical"}


def series_in(expr):
    """Les noms de séries cités par une expression PromQL / MetricsQL (ou Grafana)."""
    e = re.sub(r'"(?:[^"\\]|\\.)*"', '""', expr)          # chaînes
    e = re.sub(r"\{[^}]*\}", " ", e)                        # sélecteurs de labels
    e = re.sub(r"\[[^\]]*\]", " ", e)                       # fenêtres [5m], [$__rate_interval]
    e = re.sub(r"\b(by|without|on|ignoring|group_left|group_right)\s*\([^)]*\)", " ", e)
    e = re.sub(r"\$\w+", " ", e)                            # variables Grafana
    names = set()
    for m in re.finditer(r"(?<![\w.])([A-Za-z_:][A-Za-z0-9_:]*)(\s*\()?", e):
        name, call = m.group(1), m.group(2)
        if call or name.lower() in KEYWORDS:
            continue
        names.add(name)
    return names


def slug(heading):
    """L'ancre que GitHub donne à un titre Markdown."""
    s = heading.strip().lower()
    s = "".join(c for c in unicodedata.normalize("NFC", s))
    s = re.sub(r"[^\w\- ]", "", s)
    return s.replace(" ", "-")


def anchors(md_path):
    if not md_path.is_file():
        return None
    return {slug(m.group(1)) for m in re.finditer(r"^#{1,6}\s+(.+?)\s*$", md_path.read_text(), re.M)}


def check_rules(errors, notes):
    doc = yaml.safe_load(RULES.read_text())
    groups = (doc or {}).get("groups") or []
    if not groups:
        errors.append(f"{RULES.relative_to(ROOT)} : aucun groupe.")
        return []
    known_anchors = anchors(RUNBOOK)
    if known_anchors is None:
        errors.append(f"{RUNBOOK.relative_to(ROOT)} absent : les runbook_url ne mènent nulle part.")
        known_anchors = set()
    names, alerts = [], set()
    for g in groups:
        gname = g.get("name", "?")
        names.append(gname)
        if not gname.startswith("graal-"):
            errors.append(f"groupe `{gname}` : le nom doit commencer par `graal-`.")
        for r in g.get("rules") or []:
            alert = r.get("alert") or r.get("record") or "?"
            where = f"{gname}/{alert}"
            if alert in alerts:
                errors.append(f"{where} : nom d'alerte en double.")
            alerts.add(alert)
            labels, ann = r.get("labels") or {}, r.get("annotations") or {}
            if "alert" in r:
                if labels.get("severity") not in SEVERITIES:
                    errors.append(f"{where} : `severity` = {labels.get('severity')!r}, attendu "
                                  f"{' | '.join(sorted(SEVERITIES))}.")
                for key in ("owner", "tenant"):
                    if labels.get(key) != "graal":
                        errors.append(f"{where} : label `{key}: graal` manquant.")
                if not ann.get("summary"):
                    errors.append(f"{where} : annotation `summary` manquante.")
                url = ann.get("runbook_url", "")
                if not url.startswith(RUNBOOK_URL):
                    errors.append(f"{where} : `runbook_url` doit viser {RUNBOOK_URL}<ancre>.")
                elif url[len(RUNBOOK_URL):] not in known_anchors:
                    errors.append(f"{where} : ancre `#{url[len(RUNBOOK_URL):]}` absente de "
                                  f"{RUNBOOK.relative_to(ROOT)}.")
            unknown = series_in(r.get("expr", "")) - KNOWN_SERIES
            if unknown:
                errors.append(f"{where} : série(s) inconnue(s) {sorted(unknown)} — faute de frappe, "
                              "ou série nouvelle à ajouter à KNOWN_SERIES.")
    notes.append(f"{len(groups)} groupe(s), {len(alerts)} règle(s) : {', '.join(names)}.")
    return names


def check_dashboards(errors, notes):
    files = sorted(DASHBOARDS.glob("*.json"))
    if not files:
        errors.append(f"{DASHBOARDS.relative_to(ROOT)} : aucun tableau de bord.")
        return
    uids = {}
    for f in files:
        try:
            board = json.loads(f.read_text())
        except json.JSONDecodeError as exc:
            errors.append(f"{f.name} : JSON invalide ({exc}).")
            continue
        uid = board.get("uid")
        if not uid or uid in uids:
            errors.append(f"{f.name} : `uid` absent ou déjà pris par {uids.get(uid)}.")
        uids[uid] = f.name
        var_names = {v.get("name") for v in (board.get("templating") or {}).get("list", [])}
        if "datasource" not in var_names:
            errors.append(f"{f.name} : variable `datasource` absente.")
        exprs = 0
        for p in board.get("panels") or []:
            if p.get("type") == "row":
                continue
            if (p.get("datasource") or {}).get("uid") != "${datasource}":
                errors.append(f"{f.name} « {p.get('title')} » : datasource ≠ ${{datasource}}.")
            for t in p.get("targets") or []:
                exprs += 1
                unknown = series_in(t.get("expr", "")) - KNOWN_SERIES
                if unknown:
                    errors.append(f"{f.name} « {p.get('title')} » : série(s) inconnue(s) {sorted(unknown)}.")
        notes.append(f"{f.name} : « {board.get('title')} », {exprs} requête(s).")


def vmalert_dry_run(errors, notes):
    if not shutil.which("docker"):
        notes.append("vmalert -dryRun : SAUTÉ (pas de docker).")
        return
    if subprocess.run(["docker", "image", "inspect", VMALERT_IMAGE],
                      capture_output=True).returncode != 0:
        notes.append(f"vmalert -dryRun : SAUTÉ ({VMALERT_IMAGE} absente du poste ; "
                     f"`docker pull {VMALERT_IMAGE}` pour l'armer).")
        return
    run = subprocess.run(["docker", "run", "--rm", "--network=none",
                          "-v", f"{RULES}:/rules.yaml:ro", VMALERT_IMAGE,
                          "-rule=/rules.yaml", "-dryRun"], capture_output=True, text=True)
    if run.returncode != 0:
        errors.append("vmalert -dryRun refuse les règles :\n    "
                      + "\n    ".join((run.stderr or run.stdout).strip().splitlines()[-3:]))
    else:
        notes.append(f"vmalert -dryRun ({VMALERT_IMAGE}) : syntaxe et gabarits acceptés.")


def check_infra(groups, warnings):
    copie = os.environ.get("GRAAL_RULES_COPY_DIR", "")
    if not copie:
        return  # installation autonome : les règles sont rendues par le chart (monitoring.rules)
    mon = pathlib.Path(copie)
    if not mon.is_dir():
        warnings.append(f"{mon} absent : copie des groupes dans la plateforme NON vérifiée (GRAAL_RULES_COPY_DIR).")
        return
    text = "\n".join(p.read_text(errors="replace") for p in mon.rglob("*.yaml"))
    present = set(re.findall(r"-\s*name:\s*[\"']?(graal-[\w.-]+)", text))
    missing = [g for g in groups if g not in present]
    if missing:
        warnings.append(f"groupes absents de {mon} : {', '.join(missing)} — sur la plateforme hôte ils ne "
                        "sont PAS évalués tant qu'ils n'y sont pas copiés.")
    else:
        warnings.append(f"groupes graal-* présents dans {mon}.")


def autotest():
    """Le contrôle voit-il encore une série inventée, une ancre absente ?"""
    assert series_in('sum(rate(foo_total{a="b(c)"}[5m])) by (x) / on() bar') == {"foo_total", "bar"}
    assert series_in('histogram_quantile(0.95, sum by (le) (rate(x_bucket{n="$namespace"}[$__rate_interval])))') == {"x_bucket"}
    assert series_in('max by (name) (graal_cluster_leader{namespace="graal"}) == 0') == {"graal_cluster_leader"}
    assert "graal_typo_total" in series_in("increase(graal_typo_total[15m]) > 0") - KNOWN_SERIES
    assert slug("GraalApiHighErrorRate") == "graalapihigherrorrate"
    assert slug("Sommaire des alertes") == "sommaire-des-alertes"
    print("check-rules.py --autotest : ok")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--autotest", action="store_true")
    args = ap.parse_args()
    if args.autotest:
        autotest()
        return
    errors, notes, warnings = [], [], []
    groups = check_rules(errors, notes)
    check_dashboards(errors, notes)
    if not errors:
        vmalert_dry_run(errors, notes)
    check_infra(groups, warnings)
    for n in notes:
        print(f"  {n}")
    for w in warnings:
        print(f"  ⚠️  {w}")
    if errors:
        print(f"\n  {len(errors)} défaut(s) :", file=sys.stderr)
        for e in errors:
            print(f"  ✗ {e}", file=sys.stderr)
        sys.exit(1)
    print("  règles et tableaux de bord conformes.")


if __name__ == "__main__":
    main()
