#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Checks graal's alerts and dashboards (10th layer of deploy/check-charts.sh).

What neither `helm lint` nor `kubeconform` sees: a perfectly well-formed VMRule whose
`expr` cites a series that does not exist is a DEAD alert — it evaluates to empty, never
fires, and nothing says so. Same for a dashboard panel.

Checks, on deploy/graal/observability/rules.yaml (single source of the `graal-*` groups):
  1. each `expr` cites only KNOWN series (KNOWN_SERIES below);
  2. each group is called `graal-*`; each rule carries `severity` (warning|critical),
     `owner: graal`, `tenant: graal`, a `summary` and a `runbook_url` whose ANCHOR exists
     in docs/runbooks/observability.md;
  3. `vmalert -dryRun` (MetricsQL syntax, annotation templates) IF docker and the image
     are present on the workstation — never any download; skipped otherwise (CI);
and on deploy/graal/dashboards/*.json:
  4. each query cites only known series, each panel targets `${datasource}`,
     the `uid` are unique;
and finally, WARNING only:
  5. if GRAAL_RULES_COPY_DIR points to the folder where the host platform COPIES the groups
     (case of a vmalert with a single VMRule per scope; the chart then keeps
     `monitoring.rules.enabled: false`), are all the `graal-*` groups there?

Usage:  deploy/check-rules.py            (from the repository root or elsewhere)
         deploy/check-rules.py --autotest  (does the check still see an unknown series?)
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
    sys.exit("PyYAML missing: `pip install pyyaml` or `uv run --with pyyaml`.")

ROOT = pathlib.Path(__file__).resolve().parent.parent
RULES = ROOT / "deploy/graal/observability/rules.yaml"
DASHBOARDS = ROOT / "deploy/graal/dashboards"
RUNBOOK = ROOT / "docs/runbooks/observability.md"
RUNBOOK_URL = "https://github.com/graalsystems/lacydon/blob/main/docs/runbooks/observability.md#"
VMALERT_IMAGE = os.environ.get("VMALERT_IMAGE", "victoriametrics/vmalert:v1.110.0")

# ── The series graal emits ────────────────────────────────────────────────
# graal-api: deploy/graal/observability/metrics.txt, generated from the code by
# MetricsCatalogueContextTest (PR #171); as long as it is not on the branch, the list
# GRAAL_API_FALLBACK (the same, copied on 2026-10-20) stands in for it. The rest is written by
# hand: Boot/Micrometer, the low-code engine (starlette_exporter, prefix `low_code`) and the
# MCP server (web/apps/mcp/src/telemetry.ts). A series that is cited but absent makes the expression empty:
# that is what this check prevents.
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
    # graal-api — Spring Boot / Micrometer (SLO buckets of http.server.requests: PR #171)
    "up",
    *("http_server_requests_seconds" + s for s in _HIST + ("_max",)),
    "r2dbc_pool_acquired_connections", "r2dbc_pool_allocated_connections",
    "r2dbc_pool_idle_connections", "r2dbc_pool_pending_connections",
    "r2dbc_pool_max_allocated_connections", "r2dbc_pool_max_pending_connections",
    "jvm_memory_used_bytes", "jvm_memory_max_bytes", "jvm_memory_committed_bytes",
    "jvm_gc_pause_seconds_count", "jvm_gc_pause_seconds_sum", "jvm_gc_pause_seconds_max",
    "jvm_threads_live_threads", "jvm_threads_states_threads",
    "process_cpu_usage", "process_uptime_seconds",
    # low-code engine — starlette_exporter, prefix `low_code`
    "low_code_requests_total", "low_code_requests_in_progress",
    *("low_code_request_duration_seconds" + s for s in _HIST),
}
ANNOUNCED = GRAAL_API | {
    # server MCP (web/apps/mcp/src/telemetry.ts, listener `metrics`)
    "graal_mcp_tool_calls_total",
    *("graal_mcp_tool_duration_seconds" + s for s in _HIST),
}
KNOWN_SERIES = EXISTING | ANNOUNCED

KEYWORDS = {"and", "or", "unless", "bool", "offset", "by", "without", "on", "ignoring",
            "group_left", "group_right", "inf", "nan", "atan2"}
SEVERITIES = {"warning", "critical"}


def series_in(expr):
    """The series names cited by a PromQL / MetricsQL (or Grafana) expression."""
    e = re.sub(r'"(?:[^"\\]|\\.)*"', '""', expr)          # strings
    e = re.sub(r"\{[^}]*\}", " ", e)                        # label selectors
    e = re.sub(r"\[[^\]]*\]", " ", e)                       # windows [5m], [$__rate_interval]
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
    """The anchor GitHub gives to a Markdown heading."""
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
        errors.append(f"{RULES.relative_to(ROOT)}: no group.")
        return []
    known_anchors = anchors(RUNBOOK)
    if known_anchors is None:
        errors.append(f"{RUNBOOK.relative_to(ROOT)} missing: the runbook_url lead nowhere.")
        known_anchors = set()
    names, alerts = [], set()
    for g in groups:
        gname = g.get("name", "?")
        names.append(gname)
        if not gname.startswith("graal-"):
            errors.append(f"group `{gname}`: the name must start with `graal-`.")
        for r in g.get("rules") or []:
            alert = r.get("alert") or r.get("record") or "?"
            where = f"{gname}/{alert}"
            if alert in alerts:
                errors.append(f"{where}: duplicate alert name.")
            alerts.add(alert)
            labels, ann = r.get("labels") or {}, r.get("annotations") or {}
            if "alert" in r:
                if labels.get("severity") not in SEVERITIES:
                    errors.append(f"{where}: `severity` = {labels.get('severity')!r}, expected "
                                  f"{' | '.join(sorted(SEVERITIES))}.")
                for key in ("owner", "tenant"):
                    if labels.get(key) != "graal":
                        errors.append(f"{where}: label `{key}: graal` missing.")
                if not ann.get("summary"):
                    errors.append(f"{where}: annotation `summary` missing.")
                url = ann.get("runbook_url", "")
                if not url.startswith(RUNBOOK_URL):
                    errors.append(f"{where}: `runbook_url` must target {RUNBOOK_URL}<anchor>.")
                elif url[len(RUNBOOK_URL):] not in known_anchors:
                    errors.append(f"{where}: anchor `#{url[len(RUNBOOK_URL):]}` missing from "
                                  f"{RUNBOOK.relative_to(ROOT)}.")
            unknown = series_in(r.get("expr", "")) - KNOWN_SERIES
            if unknown:
                errors.append(f"{where}: unknown series {sorted(unknown)} — typo, "
                              "or new series to add to KNOWN_SERIES.")
    notes.append(f"{len(groups)} group(s), {len(alerts)} rule(s): {', '.join(names)}.")
    return names


def check_dashboards(errors, notes):
    files = sorted(DASHBOARDS.glob("*.json"))
    if not files:
        errors.append(f"{DASHBOARDS.relative_to(ROOT)}: no dashboard.")
        return
    uids = {}
    for f in files:
        try:
            board = json.loads(f.read_text())
        except json.JSONDecodeError as exc:
            errors.append(f"{f.name}: invalid JSON ({exc}).")
            continue
        uid = board.get("uid")
        if not uid or uid in uids:
            errors.append(f"{f.name}: `uid` missing or already taken by {uids.get(uid)}.")
        uids[uid] = f.name
        var_names = {v.get("name") for v in (board.get("templating") or {}).get("list", [])}
        if "datasource" not in var_names:
            errors.append(f"{f.name}: `datasource` variable missing.")
        exprs = 0
        for p in board.get("panels") or []:
            if p.get("type") == "row":
                continue
            if (p.get("datasource") or {}).get("uid") != "${datasource}":
                errors.append(f"{f.name} {p.get('title')!r}: datasource ≠ ${{datasource}}.")
            for t in p.get("targets") or []:
                exprs += 1
                unknown = series_in(t.get("expr", "")) - KNOWN_SERIES
                if unknown:
                    errors.append(f"{f.name} '{p.get('title')}': unknown series {sorted(unknown)}.")
        notes.append(f"{f.name}: '{board.get('title')}', {exprs} query(ies).")


def vmalert_dry_run(errors, notes):
    if not shutil.which("docker"):
        notes.append("vmalert -dryRun: SKIPPED (no docker).")
        return
    if subprocess.run(["docker", "image", "inspect", VMALERT_IMAGE],
                      capture_output=True).returncode != 0:
        notes.append(f"vmalert -dryRun: SKIPPED ({VMALERT_IMAGE} absent from the workstation; "
                     f"`docker pull {VMALERT_IMAGE}` to arm it).")
        return
    run = subprocess.run(["docker", "run", "--rm", "--network=none",
                          "-v", f"{RULES}:/rules.yaml:ro", VMALERT_IMAGE,
                          "-rule=/rules.yaml", "-dryRun"], capture_output=True, text=True)
    if run.returncode != 0:
        errors.append("vmalert -dryRun refuses the rules:\n    "
                      + "\n    ".join((run.stderr or run.stdout).strip().splitlines()[-3:]))
    else:
        notes.append(f"vmalert -dryRun ({VMALERT_IMAGE}): syntax and templates accepted.")


def check_infra(groups, warnings):
    copy_text = os.environ.get("GRAAL_RULES_COPY_DIR", "")
    if not copy_text:
        return  # standalone installation: the rules are rendered by the chart (monitoring.rules)
    mon = pathlib.Path(copy_text)
    if not mon.is_dir():
        warnings.append(f"{mon} absent: copy of the groups in the platform NOT checked (GRAAL_RULES_COPY_DIR).")
        return
    text = "\n".join(p.read_text(errors="replace") for p in mon.rglob("*.yaml"))
    present = set(re.findall(r"-\s*name:\s*[\"']?(graal-[\w.-]+)", text))
    missing = [g for g in groups if g not in present]
    if missing:
        warnings.append(f"groups absent from {mon}: {', '.join(missing)} — on the host platform they are "
                        "NOT evaluated until they are copied there.")
    else:
        warnings.append(f"graal-* groups present in {mon}.")


def autotest():
    """Does the check still see an invented series, a missing anchor?"""
    assert series_in('sum(rate(foo_total{a="b(c)"}[5m])) by (x) / on() bar') == {"foo_total", "bar"}
    assert series_in('histogram_quantile(0.95, sum by (le) (rate(x_bucket{n="$namespace"}[$__rate_interval])))') == {"x_bucket"}
    assert series_in('max by (name) (graal_cluster_leader{namespace="graal"}) == 0') == {"graal_cluster_leader"}
    assert "graal_typo_total" in series_in("increase(graal_typo_total[15m]) > 0") - KNOWN_SERIES
    assert slug("GraalApiHighErrorRate") == "graalapihigherrorrate"
    assert slug("Summary of the alerts") == "summary-of-the-alerts"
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
        print(f"\n  {len(errors)} defect(s):", file=sys.stderr)
        for e in errors:
            print(f"  ✗ {e}", file=sys.stderr)
        sys.exit(1)
    print("  rules and dashboards compliant.")


if __name__ == "__main__":
    main()
