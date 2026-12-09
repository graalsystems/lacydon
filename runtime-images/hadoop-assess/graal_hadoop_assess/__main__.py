# SPDX-License-Identifier: Apache-2.0
"""``python3 -m graal_hadoop_assess <config.json>`` : la configuration est écrite par graal-api au lancement
(gabarit ``hadoop-assess.run.sh.ftl``) depuis les connexions VALIDÉES du projet.

Configuration ::

    {"kerberos": false, "window_days": 30, "max_applications": 1000, "hdfs_paths": ["/data"],
     "sources": {"resource_manager": {"url": "http://rm:8088"}, "job_history": {"url": "..."},
                 "oozie": {"url": "http://oozie:11000"}, "ranger": {"url": "..."},
                 "webhdfs": {"url": "http://nn:9870", "user": "hdfs"}}}

Code de sortie : 0 si au moins une source a répondu (un rapport partiel est un résultat), 1 si toutes ont échoué,
2 si la configuration est illisible ou ne désigne aucune source.
"""

import json
import sys
import time

from . import collectors, report
from .fetch import Fetcher, FetchError


def run(config, fetcher=None, now_ms=None, out=print):
    fetcher = fetcher or Fetcher(kerberos=bool(config.get("kerberos")))
    sources = config.get("sources") or {}
    window_days = int(config.get("window_days") or 30)
    max_apps = int(config.get("max_applications") or 1000)
    now_ms = now_ms if now_ms is not None else int(time.time() * 1000)
    started_after = now_ms - window_days * 86_400_000

    calls = {
        "resource_manager": lambda s: collectors.resource_manager(fetcher, s["url"], max_apps, started_after),
        "job_history": lambda s: collectors.job_history(fetcher, s["url"], max_apps),
        "oozie": lambda s: collectors.oozie(fetcher, s["url"].rstrip("/") + "/oozie", max_apps),
        "webhdfs": lambda s: collectors.webhdfs(fetcher, s["url"], s.get("user"), config.get("hdfs_paths") or ["/"]),
        "ranger": lambda s: collectors.ranger(fetcher, s["url"]),
    }
    outcomes = {}
    for name in report.SOURCES:
        source = sources.get(name)
        if not source or not source.get("url"):
            outcomes[name] = {"status": "absent", "message": "source non désignée dans le job"}
            out(f"hadoop-assess : {report.SOURCE_LABELS[name]} — non désignée")
            continue
        out(f"hadoop-assess : {report.SOURCE_LABELS[name]} — lecture de {source['url']}")
        started = time.monotonic()
        try:
            data = calls[name](source)
            outcomes[name] = {"status": "ok", "data": data,
                              "message": f"lue en {time.monotonic() - started:.1f} s"}
        except FetchError as e:
            outcomes[name] = {"status": "failed", "message": f"{e.kind} : {e}"}
            out(f"hadoop-assess : {report.SOURCE_LABELS[name]} — échec : {e}")
        except (KeyError, TypeError, ValueError, AttributeError) as e:
            # Une réponse d'une forme inattendue (autre version de l'API) : la source échoue, pas le run.
            outcomes[name] = {"status": "failed", "message": f"réponse inattendue : {type(e).__name__} {e}"[:300]}
            out(f"hadoop-assess : {report.SOURCE_LABELS[name]} — réponse inattendue : {e}")

    summary, steps = report.build({"window_days": window_days}, outcomes)
    out(report.markdown(summary))
    out("GRAAL_RUN_REPORT " + report.bounded_report(steps))
    out("GRAAL_RUN_RESULTS " + report.bounded_results(summary))
    statuses = [o["status"] for o in outcomes.values()]
    if all(s == "absent" for s in statuses):
        return 2
    return 0 if "ok" in statuses else 1


def main(argv):
    if len(argv) != 2:
        print("usage : python3 -m graal_hadoop_assess <config.json>", file=sys.stderr)
        return 2
    try:
        with open(argv[1], encoding="utf-8") as f:
            config = json.load(f)
    except (OSError, ValueError) as e:
        print(f"hadoop-assess : configuration illisible : {e}", file=sys.stderr)
        return 2
    code = run(config, out=lambda line: print(line, flush=True))
    print(f"hadoop-assess : fin, code {code}", flush=True)
    return code


if __name__ == "__main__":
    sys.exit(main(sys.argv))
