# SPDX-License-Identifier: Apache-2.0
"""Un faux graal-api pour le banc de compatibilité du pont YARN (ADR 0105, lot H12).

Il sert les routes /yarn/v1 que le pont appelle, avec les règles de graal-api (YarnApplications) :

- soumettre : identifiant et type contrôlés (MAPREDUCE, SPARK), ressources de l'ApplicationMaster hors ``s3a://``
  refusées en 400 nommé, SPARK refusé en mode local ; en mode ``local`` une application MAPREDUCE est EXÉCUTÉE comme
  dans le pod d'un run : ``graal.systems.yarn.LocalReplay <description en base64>`` (même description que graal-api),
  avec les clés S3 du banc dans l'environnement ; l'état suit le run (queued, running, complete ou failed), avec
  ``start``, ``finish``, ``user`` et les compteurs de la dernière ligne ``GRAAL_RUN_RESULTS`` ;
- lister, lire, tuer ; en mode ``distributed`` (application SPARK) la soumission est seulement enregistrée, et l'état
  sauvegardé par l'ApplicationMaster se relit et s'écrit (``GET``/``PUT …/state``, jeton d'application).

Chaque requête est écrite sur stdout (méthode, chemin, présence du jeton), jamais le jeton lui-même.

    python3 fake_graal_api.py <port>

Environnement : ``GRAAL_COMPAT_MODE`` (auto, défaut : MAPREDUCE en local, SPARK en réparti ; local ; distributed), ``GRAAL_COMPAT_JAVA`` et
``GRAAL_COMPAT_REPLAY_CP`` (le JDK et le classpath du côté run : le pont et hadoop-aws), ``GRAAL_YARN_S3_ENDPOINT``,
``AWS_ACCESS_KEY_ID``, ``AWS_SECRET_ACCESS_KEY`` (MinIO du banc), transmis à LocalReplay.
"""
import base64
import json
import os
import re
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

APPS = {}
STATES = {}
LOCK = threading.Lock()
APP_ID = re.compile(r"^application_[0-9]{1,19}_[0-9]{1,10}$")
MODE = os.environ.get("GRAAL_COMPAT_MODE", "auto").lower()


def mode_for(app_type):
    """auto : MAPREDUCE exécuté en local, SPARK accepté comme par un pont `mode=distributed` (soumission seule)."""
    if MODE == "auto":
        return "local" if app_type == "MAPREDUCE" else "distributed"
    return MODE


def now_ms():
    return int(time.time() * 1000)


def replay(app_id, description):
    """Le run : LocalReplay dans un processus, comme le pod d'un run (exec java … LocalReplay "$1")."""
    encoded = base64.b64encode(json.dumps(description).encode()).decode()
    with LOCK:
        APPS[app_id]["state"] = "running"
    cmd = [os.environ.get("GRAAL_COMPAT_JAVA", "java"), "-cp", os.environ.get("GRAAL_COMPAT_REPLAY_CP", ""),
           "graal.systems.yarn.LocalReplay", encoded]
    log_path = os.path.join(os.environ.get("GRAAL_COMPAT_WORK", "/tmp"), "replay-%s.log" % app_id)
    with open(log_path, "w") as log:
        process = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=log, text=True)
    results = None
    for line in process.stdout.splitlines():
        if line.startswith("GRAAL_RUN_RESULTS "):
            try:
                results = json.loads(line[len("GRAAL_RUN_RESULTS "):])
            except ValueError:
                results = None
    with LOCK:
        app = APPS[app_id]
        if app["state"] != "killed":
            app["state"] = "complete" if process.returncode == 0 else "failed"
        app["finish"] = now_ms()
        if isinstance(results, dict) and isinstance(results.get("counters"), dict):
            app["counters"] = results["counters"]
    print("API run %s terminé : code %d, état %s, compteurs %s" % (app_id, process.returncode, app["state"],
                                                                   "oui" if "counters" in app else "non"), flush=True)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def reply(self, status, body):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def refuse(self, message):
        return self.reply(400, {"code": "INVALID_DEFINITION", "message": message})

    def trace(self):
        auth = self.headers.get("Authorization", "")
        nm = self.headers.get("X-Graal-NM-Token", "")
        print("API %s %s jeton=%s" % (self.command, self.path.split("?")[0],
                                      "oui" if auth.startswith("GraalYarn ") else ("application" if nm else "non")), flush=True)

    def body(self):
        length = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(length) or b"{}")

    def parts(self):
        return self.path.split("?")[0].strip("/").split("/")

    def do_GET(self):
        self.trace()
        parts = self.parts()
        with LOCK:
            if parts == ["yarn", "v1", "applications"]:
                return self.reply(200, {"applications": [dict(a) for a in APPS.values()]})
            if len(parts) == 4 and parts[:3] == ["yarn", "v1", "applications"]:
                app = APPS.get(parts[3])
                return self.reply(200, dict(app)) if app else self.reply(404, {"code": "APPLICATION_NOT_FOUND",
                                                                                "message": "application inconnue"})
            if len(parts) == 5 and parts[4] == "state" and parts[3] in APPS:
                return self.reply(200, {"application_id": parts[3], "state": STATES.get(parts[3], "")})
        return self.reply(404, {"code": "NOT_FOUND"})

    def do_PUT(self):
        self.trace()
        parts = self.parts()
        if len(parts) == 5 and parts[4] == "state" and parts[3] in APPS and self.headers.get("X-Graal-NM-Token"):
            with LOCK:
                STATES[parts[3]] = str(self.body().get("state", ""))
            return self.reply(200, {"application_id": parts[3]})
        return self.reply(404, {"code": "NOT_FOUND"})

    def do_POST(self):
        self.trace()
        parts = self.parts()
        if parts == ["yarn", "v1", "applications"]:
            body = self.body()
            app_id = body.get("application_id", "")
            app_type = str(body.get("type", "")).upper()
            if not APP_ID.match(app_id):
                return self.refuse("application_id invalide")
            if app_type not in ("MAPREDUCE", "SPARK"):
                return self.refuse("Le type d'application YARN « %s » n'est pas pris en charge par le pont de graal" % app_type)
            mode = mode_for(app_type)
            if app_type != "MAPREDUCE" and mode == "local":
                return self.refuse("Une application %s exige le mode réparti du pont (metadata mode=distributed)" % app_type)
            resources = []
            for r in body.get("am", {}).get("resources", []):
                url = r.get("url", "")
                if not url.startswith("s3a://"):
                    return self.refuse("Ressource « %s » hors du stockage du pont (s3a:// attendu) : %s" % (r.get("name", ""), url))
                resources.append({"name": r.get("name", ""), "url": url, "type": r.get("type", "")})
            description = {"application_id": app_id, "name": body.get("name", "")[:200], "type": app_type,
                           "queue": body.get("queue") or "default", "mode": mode, "am": {"resources": resources}}
            with LOCK:
                APPS[app_id] = {"application_id": app_id, "name": description["name"], "type": app_type,
                                "queue": description["queue"], "user": "identity-1",
                                "state": "queued" if mode == "local" else "running", "run_id": "run-" + app_id[-4:],
                                "job_id": "job-1", "start": now_ms(), "finish": 0,
                                "diagnostics": "run graal run-%s" % app_id[-4:]}
            print("API soumission %s type=%s ressources=%d %s" % (app_id, app_type, len(resources),
                                                                  " ".join(sorted(r["name"] for r in resources))), flush=True)
            if mode == "local":
                threading.Thread(target=replay, args=(app_id, description), daemon=True).start()
            return self.reply(201, {"application_id": app_id, "run_id": APPS[app_id]["run_id"], "mode": mode})
        if len(parts) == 5 and parts[4] == "kill" and parts[3] in APPS:
            with LOCK:
                APPS[parts[3]]["state"] = "killed"
                APPS[parts[3]]["finish"] = now_ms()
            return self.reply(200, {"application_id": parts[3], "killed": True})
        return self.reply(404, {"code": "NOT_FOUND"})


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
