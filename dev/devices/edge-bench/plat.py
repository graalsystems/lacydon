# SPDX-License-Identifier: Apache-2.0
"""E0 test bench: platform side (graal-api), AMQP 0.9.1 client (pika) on amq.topic and the quorum queue.

  python3 -I plat.py setup                         graal.edge.events quorum queue bound to graal.v1.*.*.evt.#
  python3 -I plat.py purge
  python3 -I plat.py publish <d> <n> [<expiration_ms>] signed `run` commands, key graal.v1.<t>.<d>.cmd
  python3 -I plat.py wait <d> <kind> <timeout_s> [online=false]   waits for an event; acknowledges the rest
  python3 -I plat.py count <key> <s>                 counts the messages of a key (all are acknowledged)
  python3 -I plat.py stats                         depth and type of the queue

Variables: EDGE_TENANT, EDGE_AMQP_HOST, EDGE_AMQP_PASSWORD_FILE, EDGE_PLATFORM_KEY, EDGE_DEVICE_PUBS
(<d>.pub.pem folder).
"""
import json
import os
import sys
import time

import pika

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import edgelib as el  # noqa: E402

TENANT = el.env("EDGE_TENANT")
QUEUE = "graal.edge.events"
BINDING = "graal.v1.*.*.evt.#"


def out(**kw):
    kw.setdefault("t", round(time.time(), 3))
    print(json.dumps(kw, ensure_ascii=False), flush=True)


def channel():
    with open(el.env("EDGE_AMQP_PASSWORD_FILE")) as f:
        pwd = f.read().strip()
    params = pika.ConnectionParameters(host=el.env("EDGE_AMQP_HOST"), port=5672,
                                       credentials=pika.PlainCredentials("graal-api", pwd), heartbeat=30)
    conn = pika.BlockingConnection(params)
    return conn, conn.channel()


def m_setup():
    conn, ch = channel()
    ch.queue_declare(QUEUE, durable=True, arguments={"x-queue-type": "quorum"})
    ch.queue_bind(QUEUE, "amq.topic", routing_key=BINDING)
    conn.close()
    out(mode="setup", queue=QUEUE, binding=BINDING)


def m_purge():
    conn, ch = channel()
    n = ch.queue_purge(QUEUE).method.message_count
    conn.close()
    out(mode="purge", purged=n)


def m_publish(d, n, expiration_ms=None):
    key = el.load_private(el.env("EDGE_PLATFORM_KEY"))
    conn, ch = channel()
    ch.confirm_delivery()
    ids, t_pub = [], []
    for i in range(int(n)):
        t_pub.append(round(time.time(), 3))
        not_after = int(time.time()) + (int(expiration_ms) // 1000 if expiration_ms else 86400)
        m = el.message("run", TENANT, d, {"run_id": f"run-{i + 1}", "job_id": "j", "project_id": "p", "spec": {}},
                       not_after=not_after, seq=i + 1)
        props = pika.BasicProperties(delivery_mode=2, content_type="application/json", message_id=m["id"],
                                     expiration=str(expiration_ms) if expiration_ms else None)
        ch.basic_publish("amq.topic", f"graal.v1.{TENANT}.{d}.cmd", el.seal(m, key), props, mandatory=True)
        ids.append(m["id"])
    conn.close()
    out(mode="publish", device=d, ids=ids, t_pub=t_pub, expiration_ms=expiration_ms)


def m_count(routing_key, seconds):
    """Consumes the queue for <seconds> and counts the messages with key <routing_key> (without verifying)."""
    conn, ch = channel()
    n, seen, end = 0, {}, time.time() + float(seconds)
    for method, props, body in ch.consume(QUEUE, inactivity_timeout=0.5):
        if time.time() > end:
            break
        if method is None:
            continue
        ch.basic_ack(method.delivery_tag)
        seen[method.routing_key] = seen.get(method.routing_key, 0) + 1
        if method.routing_key == routing_key:
            n += 1
    ch.cancel()
    conn.close()
    out(mode="count", routing_key=routing_key, count=n, seen=seen)


def m_wait(d, kind, timeout_s, cond=None):
    pub = el.load_public(os.path.join(el.env("EDGE_DEVICE_PUBS"), f"{d}.pub.pem"))
    want_online = None if cond is None else (cond.split("=", 1)[1] == "true")
    conn, ch = channel()
    end, others, ready = time.time() + float(timeout_s), [], False
    try:
        for method, props, body in ch.consume(QUEUE, inactivity_timeout=0.5):
            if time.time() > end:
                break
            if method is None:
                if not ready:  # first empty round: the consumer is registered (bench.sh waits for this line)
                    print("READY", flush=True)
                    ready = True
                continue
            ch.basic_ack(method.delivery_tag)
            try:
                env_ = json.loads(body)
                if not method.routing_key.startswith(f"graal.v1.{TENANT}.{d}.evt"):
                    others.append(method.routing_key)
                    continue
                msg = el.open_envelope(body, pub)
            except Exception as e:
                others.append(f"{method.routing_key} ({e})")
                continue
            if msg["kind"] == kind and (want_online is None or msg["body"].get("online") == want_online):
                out(mode="wait", found=True, routing_key=method.routing_key, id=msg["id"], kind=msg["kind"],
                    body=msg["body"], sig="ok", kid=env_["kid"], at=msg["at"], recv=round(time.time(), 3),
                    skipped=others)
                return
            others.append(f"{msg['kind']} {json.dumps(msg['body'])}")
    finally:
        try:
            ch.cancel()
            conn.close()
        except Exception:
            pass
    out(mode="wait", found=False, skipped=others)
    sys.exit(1)


def m_stats():
    conn, ch = channel()
    q = ch.queue_declare(QUEUE, passive=True).method
    conn.close()
    out(mode="stats", queue=QUEUE, messages=q.message_count, consumers=q.consumer_count)


if __name__ == "__main__":
    mode, args = sys.argv[1], sys.argv[2:]
    {"setup": m_setup, "purge": m_purge, "publish": m_publish, "wait": m_wait, "count": m_count, "stats": m_stats}[mode](*args)
