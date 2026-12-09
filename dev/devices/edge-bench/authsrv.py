# SPDX-License-Identifier: Apache-2.0
"""Banc E0 : serveur d'auth HTTP pour rabbitmq_auth_backend_http, §5 de devices/protocole-v1.md.

Bibliothèque standard SEULEMENT (la vérification ECDSA P-256 est écrite ici, ~40 lignes). Il joue le
rôle de `/internal/edge/broker/{user,vhost,resource,topic}` de graal-api :
  - user     : jeton GRAAL-EDGE-V1.<t>.<d>.<exp>.<nonce>.<sig> vérifié contre la clé publique du device ;
               username = <d> ; client_id (envoyé par le plugin MQTT) = graal-<d> ;
  - vhost    : « / » seulement ;
  - resource : échange amq.topic (read/write) et files de session mqtt-subscription-graal-<d>qos{0,1} ;
  - topic    : read sur graal.v1.<t>.<d>.cmd, write sur graal.v1.<t>.<d>.evt, rien d'autre.
Chaque requête est journalisée en JSON sur stdout (sans le mot de passe) : c'est la preuve de ce que
RabbitMQ demande réellement.

  python3 -I authsrv.py <registre.json> [port]
registre : {"devices": {"<d>": {"tenant": "<t>", "public_key_pem": "-----BEGIN PUBLIC KEY-----…"}}}
"""
import base64
import hashlib
import json
import re
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs

# --------------------------------------------------------------------------- ECDSA P-256 (FIPS 186-4)
P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
A = P - 3
B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
G = (0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
     0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5)
OID_P256 = bytes.fromhex("06082a8648ce3d030107")
OID_EC = bytes.fromhex("06072a8648ce3d0201")


def _add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    (x1, y1), (x2, y2) = p1, p2
    if x1 == x2 and (y1 + y2) % P == 0:
        return None
    if p1 == p2:
        lam = (3 * x1 * x1 + A) * pow(2 * y1, -1, P) % P
    else:
        lam = (y2 - y1) * pow(x2 - x1, -1, P) % P
    x3 = (lam * lam - x1 - x2) % P
    return x3, (lam * (x1 - x3) - y1) % P


def _mul(k, pt):
    acc = None
    while k:
        if k & 1:
            acc = _add(acc, pt)
        pt = _add(pt, pt)
        k >>= 1
    return acc


def spki_point(pem: str):
    der = base64.b64decode("".join(l for l in pem.strip().splitlines() if not l.startswith("-----")))
    if OID_EC not in der or OID_P256 not in der or len(der) != 91 or der[-65] != 4:
        raise ValueError("clé publique : P-256 non compressée attendue")
    x, y = int.from_bytes(der[-64:-32], "big"), int.from_bytes(der[-32:], "big")
    if (y * y - (x * x * x + A * x + B)) % P:
        raise ValueError("point hors courbe")
    return x, y


def _der_sig(sig: bytes):
    if len(sig) < 8 or sig[0] != 0x30 or sig[1] != len(sig) - 2 or sig[2] != 2:
        raise ValueError("signature DER illisible")
    lr = sig[3]
    r = int.from_bytes(sig[4:4 + lr], "big")
    if sig[4 + lr] != 2:
        raise ValueError("signature DER illisible")
    ls = sig[5 + lr]
    if 6 + lr + ls != len(sig):
        raise ValueError("signature DER illisible")
    return r, int.from_bytes(sig[6 + lr:6 + lr + ls], "big")


def ecdsa_verify(q, msg: bytes, sig_der: bytes) -> bool:
    r, s = _der_sig(sig_der)
    if not (1 <= r < N and 1 <= s < N):
        return False
    z = int.from_bytes(hashlib.sha256(msg).digest(), "big")
    w = pow(s, -1, N)
    pt = _add(_mul(z * w % N, G), _mul(r * w % N, q))
    return pt is not None and pt[0] % N == r


# --------------------------------------------------------------------------------------- politique §5
ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
NONCE_RE = re.compile(r"^[A-Za-z0-9_-]{16,64}$")
MAX_TTL = 3600


def b64url_dec(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


class Policy:
    def __init__(self, registry_path):
        with open(registry_path) as f:
            reg = json.load(f)
        self.devices = {d: {"tenant": v["tenant"], "q": spki_point(v["public_key_pem"])} for d, v in reg["devices"].items()}

    def user(self, p):
        d, pwd, cid = p.get("username", ""), p.get("password", ""), p.get("client_id")
        dev = self.devices.get(d)
        if dev is None:
            return "deny", "device inconnu"
        if cid is None:
            return "deny", "client_id absent (MQTT seulement)"
        if cid != f"graal-{d}":
            return "deny", f"client_id {cid} != graal-{d}"
        parts = pwd.split(".")
        if len(parts) != 6 or parts[0] != "GRAAL-EDGE-V1":
            return "deny", "jeton mal formé"
        _, t, td, exp, nonce, sig = parts
        if td != d or t != dev["tenant"]:
            return "deny", "jeton d'un autre device ou locataire"
        if not exp.isdigit():
            return "deny", "exp illisible"
        now = int(time.time())
        if int(exp) <= now:
            return "deny", "jeton expiré"
        if int(exp) > now + MAX_TTL:
            return "deny", "exp au-delà de 3600 s"
        if not NONCE_RE.match(nonce):
            return "deny", "nonce invalide"
        try:
            ok = ecdsa_verify(dev["q"], f"GRAAL-EDGE-MQTT-V1\n{t}\n{d}\n{exp}\n{nonce}".encode(), b64url_dec(sig))
        except ValueError as e:
            return "deny", str(e)
        return ("allow", "jeton valide") if ok else ("deny", "signature invalide")

    def vhost(self, p):
        if p.get("username") not in self.devices:
            return "deny", "device inconnu"
        return ("allow", "") if p.get("vhost") == "/" else ("deny", "vhost")

    def resource(self, p):
        d = p.get("username", "")
        if d not in self.devices or p.get("vhost") != "/":
            return "deny", "device ou vhost"
        kind, name, perm = p.get("resource"), p.get("name"), p.get("permission")
        if kind == "exchange" and name == "amq.topic" and perm in ("read", "write"):
            return "allow", ""
        if kind == "queue" and name in (f"mqtt-subscription-graal-{d}qos0", f"mqtt-subscription-graal-{d}qos1") \
                and perm in ("configure", "read", "write"):
            return "allow", ""
        return "deny", f"{kind} {name} {perm}"

    def topic(self, p):
        d = p.get("username", "")
        dev = self.devices.get(d)
        if dev is None or p.get("vhost") != "/" or p.get("name") != "amq.topic":
            return "deny", "device, vhost ou échange"
        base = f"graal.v1.{dev['tenant']}.{d}"
        rk, perm = p.get("routing_key"), p.get("permission")
        if perm == "read" and rk == f"{base}.cmd":
            return "allow", ""
        if perm == "write" and rk == f"{base}.evt":
            return "allow", ""
        return "deny", f"{perm} {rk}"


class Handler(BaseHTTPRequestHandler):
    policy: Policy = None
    protocol_version = "HTTP/1.1"

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        params = {k: v[0] for k, v in parse_qs(self.rfile.read(n).decode(), keep_blank_values=True).items()}
        what = self.path.rsplit("/", 1)[-1]
        fn = {"user": self.policy.user, "vhost": self.policy.vhost, "resource": self.policy.resource,
              "topic": self.policy.topic}.get(what) if self.path.startswith("/internal/edge/broker/") else None
        decision, why = fn(params) if fn else ("deny", "route inconnue")
        logged = {k: v for k, v in params.items() if k != "password"}
        print(json.dumps({"t": round(time.time(), 3), "route": what, "decision": decision, "why": why, **logged},
                         ensure_ascii=False), flush=True)
        body = decision.encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    Handler.policy = Policy(sys.argv[1])
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 8000
    print(json.dumps({"t": time.time(), "route": "start", "devices": sorted(Handler.policy.devices)}), flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
