# SPDX-License-Identifier: Apache-2.0
"""MQTT 5 link to the platform (protocol §1 and §5).

- WSS 443 (``wss://<API host>/mqtt``), TLS verified by the host store + addable CA.
- ``client_id = graal-<device_id>``, ``clean_start = false``, *session expiry* 604800 s, QoS 1,
  *keep alive* 60 s.
- User ``<d>``, password = short signed token (§5), regenerated at EVERY connection and
  renewed before ``exp`` by a clean disconnection followed by a reconnection (the session persists,
  no command is lost, the Will is not published).
- Will = signed ``presence`` ``online:false``, remade at every connection.
- Corporate proxy: ``HTTP CONNECT`` tunnel (``HTTPS_PROXY``, ``NO_PROXY`` honored).
- Manual PUBACK of commands: a command is only acknowledged to the broker once stored in the database.

The network loop runs in the main thread (``tick``): paho callbacks are called there, the
SQLite database has a single writer. No automatic paho reconnection: ``tick`` is what
reconnects, with a fresh token and an exponential delay.
"""

from __future__ import annotations

import base64
import logging
import random
import socket
import time
import urllib.parse
import urllib.request
from collections.abc import Callable
from dataclasses import dataclass

import paho.mqtt.client as paho
from paho.mqtt.enums import CallbackAPIVersion
from paho.mqtt.packettypes import PacketTypes
from paho.mqtt.properties import Properties
from paho.mqtt.reasoncodes import ReasonCode

from . import keys
from .config import Config
from .enroll import Identity, ssl_context

log = logging.getLogger("graal_edge_agent.mqtt")

SESSION_EXPIRY_S = 604800
CONNACK_TIMEOUT_S = 30
BACKOFF_MIN_S, BACKOFF_MAX_S = 1.0, 120.0


class ProxyError(OSError):
    pass


def http_connect_tunnel(proxy_url: str, host: str, port: int, timeout: float) -> socket.socket:
    """Opens a ``CONNECT host:port`` tunnel through an HTTP proxy (Basic if the URL carries an account)."""
    p = urllib.parse.urlsplit(proxy_url if "://" in proxy_url else f"http://{proxy_url}")
    if p.scheme != "http" or not p.hostname:
        raise ProxyError(f"unsupported proxy: {p.scheme}:// (http:// expected)")
    sock = socket.create_connection((p.hostname, p.port or 3128), timeout=timeout)
    try:
        lines = [f"CONNECT {host}:{port} HTTP/1.1", f"Host: {host}:{port}"]
        if p.username:
            user = urllib.parse.unquote(p.username)
            password = urllib.parse.unquote(p.password or "")
            token = base64.b64encode(f"{user}:{password}".encode()).decode("ascii")
            lines.append(f"Proxy-Authorization: Basic {token}")
        sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode("ascii"))
        # Byte by byte until the end of the headers: nothing of what follows (TLS) is consumed.
        response = bytearray()
        while not response.endswith(b"\r\n\r\n"):
            chunk = sock.recv(1)
            if not chunk:
                raise ProxyError("the proxy closed the connection during CONNECT")
            response += chunk
            if len(response) > 16384:
                raise ProxyError("proxy response too long")
        status_line = response.split(b"\r\n", 1)[0].decode("latin-1")
        parts = status_line.split(" ", 2)
        if len(parts) < 2 or parts[1] != "200":
            raise ProxyError(f"CONNECT refused by the proxy: {status_line}")
        return sock
    except BaseException:
        sock.close()
        raise


class GraalMqttClient(paho.Client):
    """paho 2.1.0 can only go through a proxy with PySocks and the ``mqtt_proxy`` variable: we replace
    its TCP socket factory (internal method, hence the exact pinning of paho and its guard test)."""

    graal_proxy: str | None = None

    def _create_socket_connection(self) -> socket.socket:  # type: ignore[override]
        host, port = self._host, self._port
        if self.graal_proxy and not urllib.request.proxy_bypass_environment(host):
            return http_connect_tunnel(self.graal_proxy, host, port, self._connect_timeout)
        return socket.create_connection((host, port), timeout=self._connect_timeout)


@dataclass(frozen=True)
class Endpoint:
    host: str
    port: int
    path: str
    tls: bool

    @classmethod
    def parse(cls, url: str) -> Endpoint:
        p = urllib.parse.urlsplit(url)
        if p.scheme not in ("wss", "ws") or not p.hostname:
            raise ValueError(f"invalid MQTT url: {url}")
        tls = p.scheme == "wss"
        return cls(p.hostname, p.port or (443 if tls else 80), p.path or "/mqtt", tls)


class MqttLink:
    def __init__(
        self,
        config: Config,
        identity: Identity,
        key,
        *,
        on_command: Callable[[str, bytes], bool],
        on_delivered: Callable[[int], None],
        on_connected: Callable[[], None],
        on_disconnected: Callable[[], None] = lambda: None,
        will_payload: Callable[[], bytes],
        clock: Callable[[], float] = time.time,
        client_factory: Callable[..., paho.Client] | None = None,
    ):
        self.config, self.identity, self.key = config, identity, key
        self.on_command, self.on_delivered = on_command, on_delivered
        self.on_connected, self.on_disconnected = on_connected, on_disconnected
        self.will_payload, self.clock = will_payload, clock
        self.endpoint = Endpoint.parse(identity.mqtt_url)
        self.connected = False
        self.token_exp = 0
        self._started = False
        self._connecting_since: float | None = None
        self._next_attempt = 0.0
        self._backoff = BACKOFF_MIN_S
        self._renewing = False
        factory = client_factory or GraalMqttClient
        self.client = factory(
            CallbackAPIVersion.VERSION2,
            client_id=f"graal-{identity.device_id}",
            protocol=paho.MQTTv5,
            transport="websockets",
            manual_ack=True,
            reconnect_on_failure=False,
        )
        if isinstance(self.client, GraalMqttClient):
            self.client.graal_proxy = config.proxy
        self.client.ws_set_options(path=self.endpoint.path)
        if self.endpoint.tls:
            self.client.tls_set_context(ssl_context(config.ca_file))
        self.client.max_inflight_messages_set(config.max_inflight)
        self.client.connect_timeout = 30.0
        self.client.on_connect = self._on_connect
        self.client.on_disconnect = self._on_disconnect
        self.client.on_message = self._on_message
        self.client.on_publish = self._on_publish
        self.client.on_subscribe = self._on_subscribe

    # ── connection ─────────────────────────────────────────────────────────────

    def _credentials(self) -> None:
        now = int(self.clock())
        self.token_exp = now + self.config.token_ttl_s
        token = keys.broker_token(
            self.key, self.identity.tenant, self.identity.device_id, self.token_exp
        )
        self.client.username_pw_set(self.identity.username, token)
        self.client.will_set(self.identity.topic_evt, self.will_payload(), qos=1, retain=False)

    def _connect(self) -> None:
        self._credentials()
        props = Properties(PacketTypes.CONNECT)
        props.SessionExpiryInterval = SESSION_EXPIRY_S
        self._connecting_since = self.clock()
        if not self._started:
            self._started = True
            self.client.connect(
                self.endpoint.host,
                self.endpoint.port,
                keepalive=self.config.keepalive_s,
                clean_start=False,
                properties=props,
            )
        else:
            self.client.reconnect()

    def _schedule_retry(self) -> None:
        delay = self._backoff * (0.5 + random.random() / 2)
        self._next_attempt = self.clock() + delay
        self._backoff = min(self._backoff * 2, BACKOFF_MAX_S)

    def tick(self, timeout: float = 1.0) -> None:
        """One step of the network loop; never raises."""
        now = self.clock()
        try:
            if self._connecting_since is None and not self.connected:
                if now >= self._next_attempt:
                    log.info(
                        "connecting to the broker",
                        extra={"host": self.endpoint.host, "proxy": bool(self.config.proxy)},
                    )
                    self._connect()
                else:
                    time.sleep(min(timeout, max(0.0, self._next_attempt - now)))
                    return
            rc = self.client.loop(timeout=timeout)
            if rc != paho.MQTT_ERR_SUCCESS and (
                self.connected or self._connecting_since is not None
            ):
                self._lost(f"network loop: {paho.error_string(rc)}")
                return
            if (
                self._connecting_since is not None
                and now - self._connecting_since > CONNACK_TIMEOUT_S
            ):
                self._lost("CONNACK not received")
                return
            if (
                self.config.token_renew_margin_s > 0
                and self.connected
                and now >= self.token_exp - self.config.token_renew_margin_s
            ):
                log.info("broker token renewal: reconnecting")
                self._renewing = True
                self.client.disconnect()
                self.client.loop(timeout=0.1)
                self._lost("token renewal", retry_now=True)
        except Exception as e:
            self._lost(f"{type(e).__name__}: {e}")

    def _mark_down(self, why: str, retry_now: bool = False) -> None:
        was = self.connected or self._connecting_since is not None
        self.connected = False
        self._connecting_since = None
        if not was:
            return
        if retry_now or self._renewing:
            self._next_attempt = self.clock()
        else:
            self._schedule_retry()
            log.warning(
                "MQTT link lost",
                extra={"why": why, "retry_in_s": round(self._next_attempt - self.clock(), 1)},
            )
        try:
            self.on_disconnected()
        except Exception:
            log.exception("on_disconnected")

    def _lost(self, why: str, retry_now: bool = False) -> None:
        self._mark_down(why, retry_now)
        try:
            self.client._sock_close()  # closes the socket without waiting; the MQTT session stays at the broker
        except Exception:
            pass

    # ── paho callbacks (called from tick, main thread) ─────────────────────

    def _on_connect(self, client, userdata, flags, reason_code, properties) -> None:
        if reason_code.is_failure:
            log.error("connection refused by the broker", extra={"reason": str(reason_code)})
            self._renewing = False
            self._lost(f"CONNACK {reason_code}")
            return
        self._connecting_since = None
        self.connected = True
        self._backoff = BACKOFF_MIN_S
        self._renewing = False
        granted = getattr(properties, "SessionExpiryInterval", None) if properties else None
        log.info(
            "connected to the broker",
            extra={
                "session_present": bool(flags.session_present),
                "session_expiry_s": granted or SESSION_EXPIRY_S,
            },
        )
        if granted is not None and granted < SESSION_EXPIRY_S:
            # RabbitMQ caps at 86,400 s by default (mqtt.max_session_expiry_interval_seconds):
            # beyond an outage of that length, pending commands are lost.
            log.warning(
                "broker session shorter than 7 d: commands lost beyond that",
                extra={"granted_s": granted, "requested_s": SESSION_EXPIRY_S},
            )
        # Always (re)subscribe: no effect if the session was present.
        client.subscribe(self.identity.topic_cmd, qos=1)
        try:
            self.on_connected()
        except Exception:
            log.exception("on_connected")

    def _on_subscribe(self, client, userdata, mid, reason_codes, properties) -> None:
        for rc in reason_codes:
            if rc.is_failure:
                log.error("subscription to commands refused", extra={"reason": str(rc)})

    def _on_disconnect(self, client, userdata, flags, reason_code, properties) -> None:
        self._mark_down(f"disconnected ({reason_code})")

    def _on_message(self, client, userdata, message) -> None:
        try:
            ack = self.on_command(message.topic, bytes(message.payload))
        except Exception:
            # Database unavailable, bug: no PUBACK, the broker will deliver it again on reconnection.
            log.exception("command not processed: redelivered by the broker on reconnection")
            return
        if ack:
            client.ack(message.mid, message.qos)

    def _on_publish(self, client, userdata, mid, reason_code, properties) -> None:
        if reason_code is not None and getattr(reason_code, "is_failure", False):
            log.error(
                "event refused by the broker (failed PUBACK)",
                extra={"mid": mid, "reason": str(reason_code)},
            )
        self.on_delivered(mid)

    # ── sending ───────────────────────────────────────────────────────────────

    def publish(self, data: bytes) -> int | None:
        """``mid`` if the message left for paho (QoS 1), ``None`` otherwise (not connected…)."""
        if not self.connected:
            return None
        info = self.client.publish(self.identity.topic_evt, data, qos=1, retain=False)
        if info.rc != paho.MQTT_ERR_SUCCESS:
            return None
        return info.mid

    def close(self) -> None:
        """Clean stop: DISCONNECT 0x04 "with Will" so that the platform sees the device offline."""
        if not self.connected:
            return
        try:
            self.client.disconnect(
                reasoncode=ReasonCode(PacketTypes.DISCONNECT, "Disconnect with will message")
            )
            self.client.loop(timeout=0.5)
        except Exception:
            pass
        self.connected = False
