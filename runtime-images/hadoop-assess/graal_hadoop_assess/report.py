# SPDX-License-Identifier: Apache-2.0
"""Du brut des sources au rapport : le résumé (``GRAAL_RUN_RESULTS``, ≤ 64 Kio), les étapes
(``GRAAL_RUN_REPORT``, ≤ 1 Mio) et un texte Markdown pour le journal du run.

Le rapport ne porte que des NOMS (applications, files, workflows, répertoires) et des chiffres : jamais un
argument de commande, une configuration ou un contenu de fichier.
"""

import json
import re
from collections import defaultdict

from .classify import CLASSES, LABELS, ORCHESTRATION, classify_application, classify_oozie_action, family

RESULTS_MAX = 60 * 1024
REPORT_MAX = 1000 * 1024
TOP = 15
SMALL_FILE_BYTES = 16 * 1024 * 1024

SOURCES = ("resource_manager", "job_history", "oozie", "webhdfs", "ranger")
SOURCE_LABELS = {
    "resource_manager": "ResourceManager",
    "job_history": "JobHistory",
    "oozie": "Oozie",
    "webhdfs": "WebHDFS",
    "ranger": "Ranger",
}


def distribution(version):
    """La distribution d'après la version Hadoop du ResourceManager (``3.1.1.7.1.7.0-551`` : CDP 7.1.7)."""
    if not version:
        return None
    if re.search(r"cdh", version, re.IGNORECASE):
        return "CDH"
    m = re.match(r"^\d+\.\d+\.\d+\.(7\.\d+\.\d+)", version)
    if m:
        return "CDP " + m.group(1)
    if re.match(r"^\d+\.\d+\.\d+\.3\.\d+", version):
        return "HDP/ODP"
    return "Apache Hadoop"


def applications(rm):
    """Les applications regroupées par famille de nom : classe, cible, exécutions, vCore·h, Go·h, files."""
    groups = {}
    for app in rm.get("applications") or []:
        cls, target, reason = classify_application(app)
        key = (cls, target, app.get("applicationType"), family(app.get("name")))
        g = groups.get(key)
        if g is None:
            g = groups[key] = {"name": key[3], "type": app.get("applicationType"), "class": cls, "target": target,
                               "reason": reason, "runs": 0, "failed": 0, "vcore_hours": 0.0, "gb_hours": 0.0,
                               "elapsed_seconds": 0.0, "queues": set(), "users": set()}
        g["runs"] += 1
        if (app.get("finalStatus") or "").upper() in ("FAILED", "KILLED"):
            g["failed"] += 1
        g["vcore_hours"] += (app.get("vcoreSeconds") or 0) / 3600
        g["gb_hours"] += (app.get("memorySeconds") or 0) / 1024 / 3600
        g["elapsed_seconds"] += (app.get("elapsedTime") or 0) / 1000
        if app.get("queue"):
            g["queues"].add(app["queue"])
        if app.get("user"):
            g["users"].add(app["user"])
    out = []
    for g in groups.values():
        g["queues"], g["users"] = sorted(g["queues"]), sorted(g["users"])
        g["vcore_hours"], g["gb_hours"] = round(g["vcore_hours"], 2), round(g["gb_hours"], 2)
        g["mean_seconds"] = round(g["elapsed_seconds"] / g["runs"], 1)
        del g["elapsed_seconds"]
        out.append(g)
    return sorted(out, key=lambda g: (-g["vcore_hours"], -g["runs"], g["name"]))


def oozie_translatability(oz):
    """Par workflow : actions traduisibles ou non (estimation par type, le traducteur H5 n'étant pas livré)."""
    workflows = []
    for wf in oz.get("workflows") or []:
        translatable, blocking = 0, []
        for action in wf.get("actions") or []:
            verdict = classify_oozie_action(action.get("type"))
            if verdict is None:
                continue
            if verdict[0]:
                translatable += 1
            else:
                blocking.append(action.get("type") or "?")
        total = translatable + len(blocking)
        workflows.append({"name": wf["name"], "actions": total, "translatable": translatable,
                          "blocking": sorted(set(blocking)), "fully_translatable": not blocking})
    return workflows


def hdfs_volumes(hd):
    paths = []
    for p in hd.get("paths") or []:
        files = p.get("files") or 0
        mean = (p.get("bytes") or 0) / files if files else None
        paths.append({**{k: p.get(k) for k in ("path", "bytes", "files", "directories", "space_consumed")},
                      "mean_file_bytes": round(mean) if mean is not None else None,
                      "small_files": mean is not None and mean < SMALL_FILE_BYTES,
                      "children": p.get("children") or []})
    return paths


def ranger_summary(rg):
    by_type = defaultdict(int)
    users, groups = set(), set()
    deny = 0
    for p in rg.get("policies") or []:
        by_type[p.get("service_type") or "?"] += 1
        users.update(p.get("users") or [])
        groups.update(p.get("groups") or [])
        deny += 1 if p.get("deny") else 0
    return {"policies": len(rg.get("policies") or []), "by_service_type": dict(sorted(by_type.items())),
            "users": len(users), "groups": len(groups), "deny_policies": deny}


def waves(apps, workflows):
    """La proposition de vagues (méthode, phases 2 à 4) : d'abord ce qui passe par le pont sans changement, puis
    les types natifs et les workflows traduisibles, enfin ce qui se réécrit. Hors périmètre : à part."""
    def names(cls):
        return [a["name"] for a in apps if a["class"] == cls][:TOP]

    def count(cls):
        return sum(1 for a in apps if a["class"] == cls)

    return [
        {"wave": 1, "title": "Cohabitation : pont YARN sans changement", "class": "bridge",
         "families": count("bridge"), "examples": names("bridge")},
        {"wave": 2, "title": "Types natifs et workflows traduisibles", "class": "native",
         "families": count("native"), "examples": names("native"),
         "workflows": sum(1 for w in workflows if w["fully_translatable"])},
        {"wave": 3, "title": "Réécriture", "class": "rewrite", "families": count("rewrite"), "examples": names("rewrite"),
         "workflows": sum(1 for w in workflows if not w["fully_translatable"])},
        {"wave": None, "title": "Hors périmètre (étude au cas par cas)", "class": "out_of_scope",
         "families": count("out_of_scope"), "examples": names("out_of_scope")},
    ]


def build(config, outcomes):
    """``outcomes`` : par source, ``{"status": "ok"|"failed"|"absent", "message", "data"}``."""
    rm = (outcomes.get("resource_manager") or {}).get("data") or {}
    jh = (outcomes.get("job_history") or {}).get("data") or {}
    oz = (outcomes.get("oozie") or {}).get("data") or {}
    hd = (outcomes.get("webhdfs") or {}).get("data") or {}
    rg = (outcomes.get("ranger") or {}).get("data") or {}

    apps = applications(rm)
    treatments = [a for a in apps if a["class"] != ORCHESTRATION]
    workflows = oozie_translatability(oz)
    volumes = hdfs_volumes(hd)
    by_class = {c: {"families": 0, "runs": 0, "vcore_hours": 0.0} for c in CLASSES}
    for a in treatments:
        b = by_class[a["class"]]
        b["families"] += 1
        b["runs"] += a["runs"]
        b["vcore_hours"] = round(b["vcore_hours"] + a["vcore_hours"], 2)

    summary = {
        "assessment": "hadoop",
        "window_days": config.get("window_days"),
        "sources": {s: {"status": (outcomes.get(s) or {}).get("status", "absent"),
                        "message": (outcomes.get(s) or {}).get("message")} for s in SOURCES},
        "cluster": {"hadoop_version": rm.get("hadoop_version"), "distribution": distribution(rm.get("hadoop_version")),
                    "nodes": rm.get("nodes"), "total_vcores": rm.get("total_vcores"), "total_mb": rm.get("total_mb")},
        "applications": {"runs": sum(a["runs"] for a in treatments), "families": len(treatments),
                         "oozie_launchers": sum(a["runs"] for a in apps if a["class"] == ORCHESTRATION),
                         "truncated": bool(rm.get("truncated")), "by_class": by_class,
                         "queues": sorted({q for a in treatments for q in a["queues"]})[:50]},
        "mapreduce_history": {"jobs": len(jh.get("jobs") or []), "truncated": bool(jh.get("truncated"))} if jh else None,
        "oozie": {"workflow_runs": oz.get("workflow_runs", 0), "workflows": len(workflows),
                  "fully_translatable": sum(1 for w in workflows if w["fully_translatable"]),
                  "coordinators": len(oz.get("coordinators") or []), "bundles": len(oz.get("bundles") or []),
                  "estimate": "par type d'action ; le traducteur Oozie (H5) n'est pas livré"} if oz else None,
        "hdfs": {"bytes": sum(p["bytes"] or 0 for p in volumes), "files": sum(p["files"] or 0 for p in volumes),
                 "paths": [{k: p[k] for k in ("path", "bytes", "files", "mean_file_bytes", "small_files")}
                           for p in volumes]} if hd else None,
        "ranger": ranger_summary(rg) if rg else None,
        "waves": waves(treatments, workflows),
    }
    return summary, steps(outcomes, treatments, workflows, volumes, rg)


def _outcome(status):
    return {"ok": "success", "failed": "failure", "absent": "skipped", "partial": "warning"}.get(status, "unknown")


def steps(outcomes, apps, workflows, volumes, rg):
    """Les étapes du rapport : une par source (son issue), puis une par famille d'applications, workflow,
    répertoire HDFS et service Ranger. ``depends_on`` relie chaque détail à sa source."""
    out = []
    for s in SOURCES:
        o = outcomes.get(s) or {"status": "absent", "message": "source non désignée dans le job"}
        warnings = ((o.get("data") or {}).get("warnings")) or []
        status = "partial" if o["status"] == "ok" and warnings else o["status"]
        message = o.get("message") or ""
        if warnings:
            message = (message + " ; " if message else "") + " ; ".join(warnings[:20])
        out.append({"id": "source." + s, "name": SOURCE_LABELS[s], "kind": "source", "status": o["status"],
                    "outcome": _outcome(status), "message": message[:2000] or None})
    for a in apps:
        out.append({"id": "app." + a["class"] + "." + a["name"], "name": a["name"], "kind": "application",
                    "status": LABELS[a["class"]], "outcome": "success" if a["class"] in ("bridge", "native") else "warning",
                    "duration_seconds": a["mean_seconds"], "rows_affected": a["runs"], "failures": a["failed"],
                    "message": f"{a['type']} → {a['target'] or '—'} : {a['reason']} ; {a['vcore_hours']} vCore·h, "
                               f"{a['gb_hours']} Go·h ; files {', '.join(a['queues'][:5]) or '—'}",
                    "depends_on": ["source.resource_manager"]})
    for w in workflows:
        out.append({"id": "oozie." + w["name"], "name": w["name"], "kind": "oozie-workflow",
                    "status": "traduisible" if w["fully_translatable"] else "à reprendre",
                    "outcome": "success" if w["fully_translatable"] else "warning",
                    "rows_affected": w["actions"], "failures": w["actions"] - w["translatable"],
                    "message": f"{w['translatable']}/{w['actions']} actions traduisibles (estimation)"
                               + (f" ; bloquantes : {', '.join(w['blocking'])}" if w["blocking"] else ""),
                    "depends_on": ["source.oozie"]})
    for p in volumes:
        for entry in [p] + p["children"]:
            out.append({"id": "hdfs." + entry["path"], "name": entry["path"], "kind": "hdfs-path", "status": "lu",
                        "outcome": "success", "rows_affected": entry.get("files"),
                        "message": f"{_size(entry.get('bytes'))}, {entry.get('files')} fichiers, "
                                   f"{entry.get('directories')} répertoires"
                                   + (" ; petits fichiers (moyenne < 16 Mio)" if entry is p and p["small_files"] else ""),
                        "depends_on": ["source.webhdfs"]})
    services = defaultdict(lambda: {"policies": 0, "users": set(), "groups": set(), "type": None})
    for pol in rg.get("policies") or []:
        sv = services[pol.get("service") or "?"]
        sv["policies"] += 1
        sv["type"] = pol.get("service_type")
        sv["users"].update(pol.get("users") or [])
        sv["groups"].update(pol.get("groups") or [])
    for name, sv in sorted(services.items()):
        out.append({"id": "ranger." + name, "name": name, "kind": "ranger-service", "status": sv["type"],
                    "outcome": "success", "rows_affected": sv["policies"],
                    "message": f"{sv['policies']} politiques, {len(sv['users'])} utilisateurs, "
                               f"{len(sv['groups'])} groupes (import en propositions : lot H9)",
                    "depends_on": ["source.ranger"]})
    return out


def _size(n):
    if n is None:
        return "taille inconnue"
    for unit in ("o", "Kio", "Mio", "Gio", "Tio", "Pio"):
        if n < 1024 or unit == "Pio":
            return f"{n:.0f} {unit}" if unit == "o" else f"{n:.1f} {unit}"
        n /= 1024
    return str(n)


def bounded_results(summary):
    """Le résumé en une ligne JSON de moins de ``RESULTS_MAX`` octets : les listes d'exemples raccourcies d'abord."""
    doc = json.loads(json.dumps(summary))
    line = json.dumps(doc, ensure_ascii=False, separators=(",", ":"))
    for keep in (5, 1, 0):
        if len(line.encode()) <= RESULTS_MAX:
            break
        for w in doc.get("waves") or []:
            w["examples"] = w["examples"][:keep]
        if doc.get("hdfs"):
            doc["hdfs"]["paths"] = doc["hdfs"]["paths"][:max(keep, 1)]
        doc["applications"]["queues"] = doc["applications"]["queues"][:keep]
        line = json.dumps(doc, ensure_ascii=False, separators=(",", ":"))
    return line


def bounded_report(report_steps):
    """Le rapport en une ligne JSON de moins de ``REPORT_MAX`` octets : les détails coupés à la fin, les étapes
    des sources toujours gardées, la coupure dite dans l'invocation (``truncated``)."""
    keep = list(report_steps)
    while True:
        doc = {"producer": "graal-hadoop-assess",
               "invocations": [{"command": "assess", "exit_code": 0, "truncated": len(keep) < len(report_steps)}],
               "steps": keep}
        line = json.dumps(doc, ensure_ascii=False, separators=(",", ":"))
        if len(line.encode()) <= REPORT_MAX or len(keep) <= len(SOURCES):
            return line
        keep = keep[:max(len(SOURCES), int(len(keep) * 0.8))]


def markdown(summary):
    """Le résumé lisible, imprimé dans le journal du run."""
    lines = ["# Évaluation du parc Hadoop", ""]
    c = summary["cluster"]
    if c.get("hadoop_version"):
        lines.append(f"Cluster : Hadoop {c['hadoop_version']} ({c['distribution']}), {c.get('nodes')} nœuds, "
                     f"{c.get('total_vcores')} vCores, {c.get('total_mb')} Mo.")
    lines += ["", "| Source | État | Note |", "|---|---|---|"]
    for s in SOURCES:
        src = summary["sources"][s]
        lines.append(f"| {SOURCE_LABELS[s]} | {src['status']} | {(src['message'] or '').replace('|', '/')} |")
    a = summary["applications"]
    lines += ["", f"Applications : {a['runs']} exécutions, {a['families']} familles"
                  + (" (fenêtre tronquée)" if a["truncated"] else "") + ".", "",
              "| Classe | Familles | Exécutions | vCore·h |", "|---|---|---|---|"]
    for cls in CLASSES:
        b = a["by_class"][cls]
        lines.append(f"| {LABELS[cls]} | {b['families']} | {b['runs']} | {b['vcore_hours']} |")
    if summary.get("oozie"):
        o = summary["oozie"]
        lines += ["", f"Oozie : {o['workflows']} workflows ({o['fully_translatable']} traduisibles, estimation), "
                      f"{o['coordinators']} coordinateurs, {o['bundles']} bundles."]
    if summary.get("hdfs"):
        h = summary["hdfs"]
        lines += ["", f"HDFS : {_size(h['bytes'])}, {h['files']} fichiers."]
    if summary.get("ranger"):
        r = summary["ranger"]
        lines += ["", f"Ranger : {r['policies']} politiques, {r['users']} utilisateurs, {r['groups']} groupes."]
    lines += ["", "Vagues proposées :"]
    for w in summary["waves"]:
        label = f"vague {w['wave']}" if w["wave"] else "à part"
        lines.append(f"- {label} — {w['title']} : {w['families']} familles")
    return "\n".join(lines)
