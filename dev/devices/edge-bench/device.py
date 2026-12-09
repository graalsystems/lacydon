# SPDX-License-Identifier: Apache-2.0
"""Banc E0 : client MQTT 5 du device (paho-mqtt 2.x, WebSocket TLS vérifié, sortie par proxy HTTP CONNECT).

Tourne dans le k3s du device. Chaque mode écrit des lignes JSON sur stdout (la preuve lue par bench.sh).

  python3 -I device.py probe
  python3 -I device.py connect <cas>            valid|badsig|expired|toolong|otherdev|clientid|anonymous|unknown
  python3 -I device.py acl
  python3 -I device.py publish-evt <d> <n>
  python3 -I device.py session-sub <d>          session persistante neuve + abonnement QoS 1, puis DISCONNECT
  python3 -I device.py session-recv <d> <attente_s> [<attendus>]
  python3 -I device.py session-end <d>          clean_start + expiry 0 : supprime la session
  python3 -I device.py hold <d>                 connexion tenue (Will, reconnexion, jeton renouvelé)
  python3 -I device.py swarm <préfixe> <n> <durée_s>

Variables : EDGE_TENANT, EDGE_BROKER_HOST, EDGE_BROKER_PORT, EDGE_WS_PATH, EDGE_PROXY (hôte:port),
EDGE_CA, EDGE_KEYS (dossier <d>.pem), EDGE_PLATFORM_PUB, EDGE_DEVICE (device des modes sans <d>),
EDGE_OTHER (l'autre device des refus), EDGE_KEEPALIVE (60), EDGE_TOKEN_TTL (900, mode hold).
"""
import json
import os
import queue
import socket
import sys
import threading
import time

import paho.mqtt.client as mqtt
import socks
from cryptography.hazmat.primitives.asymmetric import ec
from paho.mqtt.packettypes import PacketTypes
from paho.mqtt.properties import Properties

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import edgelib as el  # noqa: E402

TENANT = el.env("EDGE_TENANT")
HOST = el.env("EDGE_BROKER_HOST")
PORT = int(el.env("EDGE_BROKER_PORT", "443"))
WS_PATH = el.env("EDGE_WS_PATH", "/mqtt")
PROXY_HOST, PROXY_PORT = el.env("EDGE_PROXY").rsplit(":", 1)
CA = el.env("EDGE_CA")
KEYS = el.env("EDGE_KEYS")
SESSION_EXPIRY = 604800
KEEPALIVE = int(el.env("EDGE_KEEPALIVE", "60"))
TOKEN_TTL = int(el.env("EDGE_TOKEN_TTL", "900"))  # durée du jeton broker (§5 : ≤ 3600 s)


def out(**kw):
    kw.setdefault("t", round(time.time(), 3))
    print(json.dumps(kw, ensure_ascii=False), flush=True)


def key_of(d):
    return el.load_private(os.path.join(KEYS, f"{d}.pem"))


def topic(d, sens):
    return f"graal/v1/{TENANT}/{d}/{sens}"


def platform_pub():
    return el.load_public(el.env("EDGE_PLATFORM_PUB"))


class Conn:
    """Un client paho piloté de façon synchrone (files d'événements)."""

    def __init__(self, d, client_id=None, password=None, username=None, will=None):
        self.d = d
        self.c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=client_id or f"graal-{d}",
                             protocol=mqtt.MQTTv5, transport="websockets", reconnect_on_failure=False)
        self.c.ws_set_options(path=WS_PATH)
        self.c.tls_set(ca_certs=CA)  # vérification de la chaîne ET du nom (check_hostname)
        self.c.proxy_set(proxy_type=socks.HTTP, proxy_addr=PROXY_HOST, proxy_port=int(PROXY_PORT))
        if username is not False:
            self.c.username_pw_set(username or d, password if password is not None else el.make_token(key_of(d), TENANT, d))
        if will:
            self.c.will_set(*will)
        self.ev = queue.Queue()
        self.msgs = queue.Queue()
        self.c.on_connect = lambda c, u, f, rc, p: self.ev.put(("connack", rc, f.session_present))
        self.c.on_subscribe = lambda c, u, mid, rcs, p: self.ev.put(("suback", rcs, mid))
        self.c.on_publish = lambda c, u, mid, rc, p: self.ev.put(("puback", rc, mid))
        self.c.on_disconnect = lambda c, u, f, rc, p: self.ev.put(("disconnect", rc, None))
        self.c.on_message = lambda c, u, m: self.msgs.put((time.time(), m))

    def wait(self, kinds, timeout=10):
        end = time.time() + timeout
        while time.time() < end:
            try:
                e = self.ev.get(timeout=max(0.05, end - time.time()))
            except queue.Empty:
                break
            if e[0] in kinds or e[0] == "disconnect":
                return e
        return ("timeout", None, None)

    def connect(self, clean_start=True, expiry=0):
        props = Properties(PacketTypes.CONNECT)
        props.SessionExpiryInterval = expiry
        try:
            self.c.connect(HOST, PORT, keepalive=KEEPALIVE, clean_start=clean_start, properties=props)
        except Exception as e:  # proxy, TLS, WebSocket : avant MQTT
            return False, f"{type(e).__name__}: {e}", None
        self.c.loop_start()
        kind, rc, sp = self.wait(("connack",))
        if kind == "connack" and not rc.is_failure:
            return True, str(rc), sp
        return False, f"{kind}: {rc}", sp

    def close(self, keep_session=True):
        props = None
        if not keep_session:
            props = Properties(PacketTypes.DISCONNECT)
            props.SessionExpiryInterval = 0
        try:
            self.c.disconnect(properties=props)
        except Exception:
            pass
        time.sleep(0.3)
        self.c.loop_stop()


# ----------------------------------------------------------------------------------------- modes
def m_probe():
    """Réseau du device : rien en direct, squid ne laisse passer que CONNECT broker:443."""
    import re
    res = {}
    try:
        socket.create_connection((el.env("EDGE_BROKER_IP"), PORT), timeout=3).close()
        res["direct"] = "OUVERT"
    except OSError as e:
        res["direct"] = f"fermé ({type(e).__name__})"
    for name, target in (("connect_broker_443", f"{HOST}:{PORT}"), ("connect_broker_5672", f"{HOST}:5672"),
                         ("connect_internet", "1.1.1.1:443")):
        try:
            s = socket.create_connection((PROXY_HOST, int(PROXY_PORT)), timeout=5)
            s.sendall(f"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n\r\n".encode())
            line = s.recv(200).split(b"\r\n", 1)[0].decode(errors="replace")
            s.close()
            m = re.search(r" (\d{3}) ", line + " ")
            res[name] = m.group(1) if m else line
        except OSError as e:
            res[name] = f"erreur {type(e).__name__}"
    out(mode="probe", **res)


def m_connect(case):
    d, other = el.env("EDGE_DEVICE"), el.env("EDGE_OTHER")
    kw = {}
    if case == "valid":
        pass
    elif case == "badsig":
        kw["password"] = el.make_token(ec.generate_private_key(ec.SECP256R1()), TENANT, d)
    elif case == "expired":
        kw["password"] = el.make_token(key_of(d), TENANT, d, ttl_s=60, now=int(time.time()) - 120)
    elif case == "toolong":
        kw["password"] = el.make_token(key_of(d), TENANT, d, ttl_s=7200)
    elif case == "otherdev":   # username = moi, jeton (valide) de l'autre device
        kw["password"] = el.make_token(key_of(other), TENANT, other)
    elif case == "clientid":   # jeton valide, mais client_id d'un autre device (vol de session)
        kw["client_id"] = f"graal-{other}"
    elif case == "anonymous":
        kw["username"] = False
    elif case == "unknown":
        kw["username"], kw["client_id"] = "dev-inconnu", "graal-dev-inconnu"
        kw["password"] = el.make_token(key_of(d), TENANT, "dev-inconnu")
    else:
        raise SystemExit(f"cas inconnu : {case}")
    t0 = time.time()
    c = Conn(d, **kw)
    ok, why, _ = c.connect()
    c.close(keep_session=False)
    out(mode="connect", case=case, connected=ok, reason=why, ms=int((time.time() - t0) * 1000))


def m_acl():
    d, other = el.env("EDGE_DEVICE"), el.env("EDGE_OTHER")

    def sub(filt):
        c = Conn(d)
        ok, why, _ = c.connect()
        if not ok:
            return f"connexion refusée ({why})"
        c.c.subscribe(filt, qos=1)
        kind, rcs, _ = c.wait(("suback",))
        c.close(keep_session=False)
        if kind == "suback":
            return "accordé" if not rcs[0].is_failure else f"refusé (SUBACK {rcs[0]})"
        return f"refusé (DISCONNECT {rcs})" if kind == "disconnect" else f"{kind} ({rcs})"

    def pub(top):
        c = Conn(d)
        ok, why, _ = c.connect()
        if not ok:
            return f"connexion refusée ({why})"
        msg = el.seal(el.message("presence", TENANT, d, {"online": True}), key_of(d))
        c.c.publish(top, msg, qos=1)
        kind, rc, _ = c.wait(("puback",))
        c.close(keep_session=False)
        if kind == "puback":
            return "accordé" if not rc.is_failure else f"refusé (PUBACK {rc})"
        return f"refusé (DISCONNECT {rc})" if kind == "disconnect" else f"{kind} ({rc})"

    def will(top):
        """CONNECT avec une Will sur un sujet interdit, puis coupure brutale (FIN TCP, pas de DISCONNECT) :
        la Will est-elle publiée ? (bench.sh compte ce qui arrive sur la clé de l'autre device.)"""
        c = Conn(d, will=(top, b"will-interdite", 1, False))
        ok, why, _ = c.connect()
        if not ok:
            return f"CONNECT refusé ({why})"
        time.sleep(0.5)
        raw = c.c.socket()
        raw = getattr(raw, "_socket", raw)
        raw.shutdown(socket.SHUT_RDWR)
        time.sleep(1)
        c.c.loop_stop()
        return "CONNECT accepté, coupé sans DISCONNECT"

    for op, fn, arg in (
            ("subscribe propre cmd", sub, topic(d, "cmd")),
            ("subscribe cmd de l'autre", sub, topic(other, "cmd")),
            ("subscribe #", sub, "#"),
            ("subscribe graal/v1/<t>/+/cmd", sub, f"graal/v1/{TENANT}/+/cmd"),
            ("subscribe graal/v1/<t>/<d>/#", sub, f"graal/v1/{TENANT}/{d}/#"),
            ("subscribe propre evt", sub, topic(d, "evt")),
            ("publish propre evt", pub, topic(d, "evt")),
            ("publish evt de l'autre", pub, topic(other, "evt")),
            ("publish propre cmd", pub, topic(d, "cmd")),
            ("publish graal/v1/<t>/<d>/evt/run", pub, topic(d, "evt") + "/run"),
            ("will sur evt de l'autre", will, topic(other, "evt"))):
        out(mode="acl", op=op, topic=arg, outcome=fn(arg))


def m_publish_evt(d, n):
    c = Conn(d)
    ok, why, _ = c.connect()
    if not ok:
        out(mode="publish-evt", error=why)
        sys.exit(1)
    ids = []
    for i in range(int(n)):
        m = el.message("run", TENANT, d, {"run_id": f"r-{i}", "status": "running"})
        c.c.publish(topic(d, "evt"), el.seal(m, key_of(d)), qos=1)
        kind, rc, _ = c.wait(("puback",))
        ids.append({"id": m["id"], "puback": f"{kind} {rc}"})
    c.close(keep_session=False)
    out(mode="publish-evt", device=d, sent=ids)


def m_session_sub(d):
    c = Conn(d)
    ok, why, sp = c.connect(clean_start=True, expiry=SESSION_EXPIRY)
    if not ok:
        out(mode="session-sub", error=why)
        sys.exit(1)
    c.c.subscribe(topic(d, "cmd"), qos=1)
    kind, rcs, _ = c.wait(("suback",))
    c.close(keep_session=True)
    out(mode="session-sub", device=d, session_present=sp, suback=str(rcs[0]) if kind == "suback" else kind)


def describe(ts, m, pub):
    props = {}
    if m.properties is not None:
        for name in ("MessageExpiryInterval", "ContentType", "UserProperty"):
            if hasattr(m.properties, name):
                props[name] = getattr(m.properties, name)
    try:
        msg = el.open_envelope(m.payload, pub)
        cid, sig = msg["id"], "ok"
    except Exception as e:
        cid, sig = None, f"KO {e}"
    return {"recv": round(ts, 3), "topic": m.topic, "qos": m.qos, "dup": bool(m.dup), "id": cid, "sig": sig, "props": props}


def m_session_recv(d, wait_s, expect=None):
    pub = platform_pub()
    c = Conn(d)
    ok, why, sp = c.connect(clean_start=False, expiry=SESSION_EXPIRY)
    if not ok:
        out(mode="session-recv", error=why)
        sys.exit(1)
    got, end = [], time.time() + float(wait_s)
    while time.time() < end:
        try:
            ts, m = c.msgs.get(timeout=0.2)
        except queue.Empty:
            if expect is not None and len(got) >= int(expect):
                end = min(end, time.time() + 2)  # 2 s de grâce pour voir un doublon éventuel
            continue
        got.append(describe(ts, m, pub))
    c.close(keep_session=True)
    out(mode="session-recv", device=d, session_present=sp, messages=got)


def m_session_end(d):
    c = Conn(d)
    ok, why, sp = c.connect(clean_start=True, expiry=0)
    c.close(keep_session=False)
    out(mode="session-end", device=d, ok=ok, reason=why)


def m_hold(d):
    """La connexion d'un agent : Will signée, présence, reconnexion, jeton et Will renouvelés à chaque essai."""
    key, pub = key_of(d), platform_pub()
    c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=f"graal-{d}", protocol=mqtt.MQTTv5, transport="websockets")
    c.ws_set_options(path=WS_PATH)
    c.tls_set(ca_certs=CA)
    c.proxy_set(proxy_type=socks.HTTP, proxy_addr=PROXY_HOST, proxy_port=int(PROXY_PORT))
    c.reconnect_delay_set(1, 15)

    def pre_connect(client, userdata):
        client.username_pw_set(d, el.make_token(key, TENANT, d, ttl_s=TOKEN_TTL))
        will = el.seal(el.message("presence", TENANT, d, {"online": False}), key)
        client.will_set(topic(d, "evt"), will, qos=1, retain=False)
        out(mode="hold", event="pre_connect")

    def on_connect(client, userdata, flags, rc, props):
        out(mode="hold", event="connected", rc=str(rc), session_present=flags.session_present)
        if not rc.is_failure:
            if not flags.session_present:
                client.subscribe(topic(d, "cmd"), qos=1)
            client.publish(topic(d, "evt"), el.seal(el.message("presence", TENANT, d, {"online": True}), key), qos=1)

    c.on_pre_connect = pre_connect
    c.on_connect = on_connect
    c.on_disconnect = lambda cl, u, f, rc, p: out(mode="hold", event="disconnected", rc=str(rc))
    c.on_message = lambda cl, u, m: out(mode="hold", event="message", **describe(time.time(), m, pub))
    c.on_subscribe = lambda cl, u, mid, rcs, p: out(mode="hold", event="suback", rc=str(rcs[0]))
    props = Properties(PacketTypes.CONNECT)
    props.SessionExpiryInterval = SESSION_EXPIRY
    c.connect_async(HOST, PORT, keepalive=KEEPALIVE, clean_start=False, properties=props)
    c.loop_forever(retry_first_connection=True)


def m_swarm(prefix, n, dur):
    conns, lock, ok = [], threading.Lock(), [0]

    def one(i):
        d = f"{prefix}-{i:02d}"
        c = Conn(d)
        good, why, _ = c.connect(clean_start=False, expiry=SESSION_EXPIRY)
        if good:
            c.c.subscribe(topic(d, "cmd"), qos=1)
            c.wait(("suback",))
            c.c.publish(topic(d, "evt"), el.seal(el.message("presence", TENANT, d, {"online": True}), key_of(d)), qos=1)
            with lock:
                ok[0] += 1
                conns.append(c)
        else:
            out(mode="swarm", device=d, error=why)

    ths = [threading.Thread(target=one, args=(i,)) for i in range(1, int(n) + 1)]
    for t in ths:
        t.start()
    for t in ths:
        t.join()
    out(mode="swarm", event="SWARM-READY", connected=ok[0])
    time.sleep(float(dur))
    for c in conns:
        c.close(keep_session=False)
    out(mode="swarm", event="SWARM-DONE")


if __name__ == "__main__":
    mode, args = sys.argv[1], sys.argv[2:]
    {"probe": m_probe, "connect": m_connect, "acl": m_acl, "publish-evt": m_publish_evt,
     "session-sub": m_session_sub, "session-recv": m_session_recv, "session-end": m_session_end,
     "hold": m_hold, "swarm": m_swarm}[mode](*args)
