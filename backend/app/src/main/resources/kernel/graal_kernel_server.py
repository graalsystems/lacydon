# SPDX-License-Identifier: Apache-2.0
"""Le serveur de noyau d'une SESSION graal (ADR 0042 §5) : un noyau Jupyter (ipykernel) vivant, piloté
par HTTP par graal-api, et par lui seul.

Lancé dans l'image jupyter de la plateforme, comme pod d'un espace de travail de type `kernel`
(Deployment, Service et NetworkPolicy de l'ADR 0028 : entrée depuis les pods de graal-api seulement).
Chaque requête porte `Authorization: token <identifiant dérivé de l'espace>` (GRAAL_KERNEL_TOKEN, le
même mécanisme que JUPYTER_TOKEN d'un espace jupyter) ; sans lui, 403.

  GET  /health      l'état du noyau (sans corps sensible)
  POST /execute     {"code": "...", "timeout_seconds": 60} -> {"status", "execution_count", "outputs", "duration_ms"}
  POST /interrupt   interrompt la cellule en cours
  POST /restart     redémarre le noyau (l'état est perdu)

Une cellule à la fois (verrou) : l'ordre des cellules est celui des appels, comme dans un notebook.
Sorties bornées : 1 Mio de texte par cellule, au-delà « … ».
Bibliothèque standard + jupyter_client seulement (présents dans l'image) : rien à installer.
"""
import hmac
import json
import os
import queue
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from jupyter_client import KernelManager

TOKEN = os.environ.get("GRAAL_KERNEL_TOKEN", "")
PORT = int(os.environ.get("GRAAL_KERNEL_PORT", "8080"))
KERNEL = os.environ.get("GRAAL_KERNEL", "python3")
WORKDIR = os.environ.get("GRAAL_KERNEL_WORKDIR", "/home/jovyan/work")
MAX_BODY = 4 * 1024 * 1024
MAX_TEXT = 1024 * 1024
KEPT_MIME = ("text/plain", "text/html", "text/markdown", "image/png", "image/svg+xml", "application/json")

if len(TOKEN) < 16:
    sys.exit("GRAAL_KERNEL_TOKEN absent ou trop court : le serveur de noyau refuse de démarrer")

os.makedirs(WORKDIR, exist_ok=True)
lock = threading.Lock()
state = {"km": None, "kc": None, "started": None}


def start():
    km = KernelManager(kernel_name=KERNEL)
    km.start_kernel(cwd=WORKDIR)
    kc = km.client()
    kc.start_channels()
    kc.wait_for_ready(timeout=120)
    state.update(km=km, kc=kc, started=time.time())


def execute(code, timeout):
    kc, km = state["kc"], state["km"]
    begin = time.time()
    msg_id = kc.execute(code, store_history=True, allow_stdin=False)
    outputs, status, count, size = [], "ok", None, 0
    deadline = begin + timeout
    while True:
        remaining = deadline - time.time()
        if remaining <= 0:
            km.interrupt_kernel()
            status = "timeout"
            outputs.append({"output_type": "error", "ename": "TimeoutError",
                            "evalue": "cell interrupted after %d s" % timeout, "traceback": []})
            break
        try:
            msg = kc.get_iopub_msg(timeout=min(remaining, 1.0))
        except queue.Empty:
            if not km.is_alive():
                status = "dead"
                break
            continue
        if msg.get("parent_header", {}).get("msg_id") != msg_id:
            continue
        kind, content = msg["msg_type"], msg["content"]
        if kind == "status" and content.get("execution_state") == "idle":
            break
        if kind == "execute_input":
            count = content.get("execution_count")
        elif kind == "stream":
            text = content.get("text", "")
            size += len(text)
            outputs.append({"output_type": "stream", "name": content.get("name"),
                            "text": text if size <= MAX_TEXT else "…"})
        elif kind in ("execute_result", "display_data"):
            data = {k: v for k, v in content.get("data", {}).items() if k in KEPT_MIME}
            size += sum(len(str(v)) for v in data.values())
            outputs.append({"output_type": kind, "data": data if size <= MAX_TEXT else {"text/plain": "…"}})
        elif kind == "error":
            status = "error"
            outputs.append({"output_type": "error", "ename": content.get("ename"), "evalue": content.get("evalue"),
                            "traceback": content.get("traceback", [])[-50:]})
    try:
        reply = kc.get_shell_msg(timeout=5)
        if reply.get("parent_header", {}).get("msg_id") == msg_id:
            count = reply["content"].get("execution_count", count)
    except queue.Empty:
        pass
    return {"status": status, "execution_count": count, "outputs": outputs,
            "duration_ms": int((time.time() - begin) * 1000)}


class Handler(BaseHTTPRequestHandler):
    server_version = "graal-kernel"

    def log_message(self, fmt, *args):  # une ligne par requête, jamais le corps (le code de l'utilisateur)
        sys.stderr.write("%s %s\n" % (self.command, self.path))

    def reply(self, status, body):
        payload = json.dumps(body).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def authorized(self):
        given = self.headers.get("Authorization", "")
        return given.startswith("token ") and hmac.compare_digest(given[6:].encode(), TOKEN.encode())

    def do_GET(self):
        if not self.authorized():
            return self.reply(403, {"error": "forbidden"})
        if self.path == "/health":
            km = state["km"]
            return self.reply(200, {"kernel": KERNEL, "alive": bool(km and km.is_alive()),
                                    "uptime_s": int(time.time() - (state["started"] or time.time()))})
        return self.reply(404, {"error": "not found"})

    def do_POST(self):
        if not self.authorized():
            return self.reply(403, {"error": "forbidden"})
        length = int(self.headers.get("Content-Length") or 0)
        if length > MAX_BODY:
            return self.reply(413, {"error": "body too large"})
        try:
            body = json.loads(self.rfile.read(length) or b"{}")
        except ValueError:
            return self.reply(400, {"error": "invalid JSON"})
        if self.path == "/execute":
            code = body.get("code")
            if not isinstance(code, str):
                return self.reply(400, {"error": "code is required"})
            timeout = body.get("timeout_seconds") or 60
            timeout = max(1, min(int(timeout), 3600))
            with lock:
                return self.reply(200, execute(code, timeout))
        if self.path == "/interrupt":
            state["km"].interrupt_kernel()
            return self.reply(200, {"status": "interrupted"})
        if self.path == "/restart":
            with lock:
                state["km"].restart_kernel(now=True)
                state["kc"].wait_for_ready(timeout=120)
                state["started"] = time.time()
            return self.reply(200, {"status": "restarted"})
        return self.reply(404, {"error": "not found"})


if __name__ == "__main__":
    start()
    print("graal-kernel : noyau %s prêt, port %d" % (KERNEL, PORT), flush=True)
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
