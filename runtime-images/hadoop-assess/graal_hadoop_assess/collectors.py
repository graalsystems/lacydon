# SPDX-License-Identifier: Apache-2.0
"""Les sources, une fonction chacune : elles LISENT (GET seulement) et rendent des données brutes réduites.

Chaque fonction lève ``FetchError`` sur l'appel principal de sa source ; un appel secondaire en échec (le détail
d'un workflow, le contenu d'un sous-répertoire) est noté dans ``warnings`` et n'arrête pas la source.
"""

from .fetch import FetchError, url

MAX_OOZIE_DETAILS = 200
MAX_HDFS_CHILDREN = 100
MAX_RANGER_POLICIES = 10000


def resource_manager(fetcher, base, max_applications, started_after_ms):
    """``/ws/v1/cluster/{info,metrics,apps}`` : version, taille du cluster, applications de la fenêtre."""
    warnings = []
    info = fetcher.get_json(url(base, "ws/v1/cluster/info")).get("clusterInfo") or {}
    metrics = {}
    try:
        metrics = fetcher.get_json(url(base, "ws/v1/cluster/metrics")).get("clusterMetrics") or {}
    except FetchError as e:
        warnings.append(f"métriques du cluster : {e}")
    body = fetcher.get_json(url(base, "ws/v1/cluster/apps",
                                {"limit": max_applications, "startedTimeBegin": started_after_ms}))
    apps = ((body.get("apps") or {}).get("app")) or []
    keep = ("id", "name", "applicationType", "queue", "user", "state", "finalStatus", "startedTime",
            "elapsedTime", "vcoreSeconds", "memorySeconds")
    return {
        "hadoop_version": info.get("hadoopVersion"),
        "resource_manager_version": info.get("resourceManagerVersion"),
        "ha_state": info.get("haState"),
        "nodes": metrics.get("activeNodes"),
        "total_mb": metrics.get("totalMB"),
        "total_vcores": metrics.get("totalVirtualCores"),
        "applications": [{k: a.get(k) for k in keep} for a in apps[:max_applications]],
        "truncated": len(apps) >= max_applications,
        "warnings": warnings,
    }


def job_history(fetcher, base, max_applications):
    """``/ws/v1/history/mapreduce/jobs`` : les jobs MapReduce terminés (cartes et réductions)."""
    body = fetcher.get_json(url(base, "ws/v1/history/mapreduce/jobs", {"limit": max_applications}))
    jobs = ((body.get("jobs") or {}).get("job")) or []
    keep = ("id", "name", "queue", "user", "state", "startTime", "finishTime", "mapsTotal", "reducesTotal")
    return {
        "jobs": [{k: j.get(k) for k in keep} for j in jobs[:max_applications]],
        "truncated": len(jobs) >= max_applications,
        "warnings": [],
    }


def oozie(fetcher, base, max_jobs):
    """``/v2/jobs`` (workflows, coordinateurs, bundles), puis ``/v2/job/<id>?show=info`` pour la DERNIÈRE exécution
    de chaque workflow distinct (ses actions), au plus ``MAX_OOZIE_DETAILS``. ``base`` finit par ``/oozie``."""
    warnings = []
    workflows = (fetcher.get_json(url(base, "v2/jobs", {"jobtype": "wf", "len": max_jobs})).get("workflows")) or []
    coordinators, bundles = [], []
    try:
        coordinators = (fetcher.get_json(url(base, "v2/jobs", {"jobtype": "coordinator", "len": max_jobs}))
                        .get("coordinatorjobs")) or []
    except FetchError as e:
        warnings.append(f"coordinateurs : {e}")
    try:
        bundles = (fetcher.get_json(url(base, "v2/jobs", {"jobtype": "bundle", "len": max_jobs}))
                   .get("bundlejobs")) or []
    except FetchError as e:
        warnings.append(f"bundles : {e}")
    latest = {}
    for wf in workflows:  # Oozie rend les plus récents d'abord
        name = wf.get("appName") or "(sans nom)"
        latest.setdefault(name, wf)
    details = []
    for name, wf in list(latest.items())[:MAX_OOZIE_DETAILS]:
        try:
            info = fetcher.get_json(url(base, "v2/job/" + str(wf.get("id")), {"show": "info"}))
        except FetchError as e:
            warnings.append(f"workflow {name} : {e}")
            continue
        details.append({
            "name": name,
            "user": wf.get("user"),
            "status": wf.get("status"),
            "actions": [{"name": a.get("name"), "type": a.get("type")} for a in (info.get("actions") or [])],
        })
    if len(latest) > MAX_OOZIE_DETAILS:
        warnings.append(f"{len(latest)} workflows distincts : actions lues pour les {MAX_OOZIE_DETAILS} premiers")
    return {
        "workflow_runs": len(workflows),
        "workflows": details,
        "coordinators": [{"name": c.get("coordJobName"), "status": c.get("status"),
                          "frequency": c.get("frequency"), "time_unit": c.get("timeUnit")} for c in coordinators],
        "bundles": [{"name": b.get("bundleJobName"), "status": b.get("status")} for b in bundles],
        "truncated": len(workflows) >= max_jobs,
        "warnings": warnings,
    }


def _summary(fetcher, base, path, user):
    params = {"op": "GETCONTENTSUMMARY"}
    if user:
        params["user.name"] = user
    s = fetcher.get_json(url(base, "webhdfs/v1" + path, params)).get("ContentSummary") or {}
    return {"path": path, "bytes": s.get("length"), "files": s.get("fileCount"),
            "directories": s.get("directoryCount"), "space_consumed": s.get("spaceConsumed")}


def webhdfs(fetcher, base, user, paths):
    """Par chemin demandé : ``GETCONTENTSUMMARY``, puis celui de chaque sous-répertoire direct (``LISTSTATUS``),
    au plus ``MAX_HDFS_CHILDREN``. ``user`` : l'utilisateur simple (``user.name``), absent avec Kerberos."""
    warnings, results = [], []
    for path in paths:
        try:
            top = _summary(fetcher, base, path, user)
        except FetchError as e:
            if e.kind == "not_found":
                warnings.append(f"{path} : absent")
                continue
            raise
        children = []
        params = {"op": "LISTSTATUS"}
        if user:
            params["user.name"] = user
        try:
            statuses = ((fetcher.get_json(url(base, "webhdfs/v1" + path, params)).get("FileStatuses") or {})
                        .get("FileStatus")) or []
            dirs = [s.get("pathSuffix") for s in statuses if s.get("type") == "DIRECTORY" and s.get("pathSuffix")]
            if len(dirs) > MAX_HDFS_CHILDREN:
                warnings.append(f"{path} : {len(dirs)} sous-répertoires, {MAX_HDFS_CHILDREN} détaillés")
            for d in dirs[:MAX_HDFS_CHILDREN]:
                child = path.rstrip("/") + "/" + d
                try:
                    children.append(_summary(fetcher, base, child, user))
                except FetchError as e:
                    warnings.append(f"{child} : {e}")
        except FetchError as e:
            warnings.append(f"{path} (liste) : {e}")
        top["children"] = sorted(children, key=lambda c: -(c.get("bytes") or 0))
        results.append(top)
    return {"paths": results, "warnings": warnings}


def ranger(fetcher, base):
    """``/service/public/v2/api/policy`` : les politiques, réduites à ce que la migration des droits demande."""
    body = fetcher.get_json(url(base, "service/public/v2/api/policy"))
    policies = body if isinstance(body, list) else (body.get("policies") or [])
    reduced = []
    for p in policies[:MAX_RANGER_POLICIES]:
        users, groups, accesses = set(), set(), set()
        for item in (p.get("policyItems") or []) + (p.get("allowExceptions") or []):
            users.update(item.get("users") or [])
            groups.update(item.get("groups") or [])
            accesses.update(a.get("type") for a in (item.get("accesses") or []) if a.get("type"))
        reduced.append({
            "service": p.get("service"),
            "service_type": p.get("serviceType"),
            "name": p.get("name"),
            "enabled": p.get("isEnabled", True),
            "resources": sorted((p.get("resources") or {}).keys()),
            "users": sorted(users),
            "groups": sorted(groups),
            "accesses": sorted(accesses),
            "deny": bool(p.get("denyPolicyItems")),
        })
    return {"policies": reduced, "truncated": len(policies) > MAX_RANGER_POLICIES, "warnings": []}
