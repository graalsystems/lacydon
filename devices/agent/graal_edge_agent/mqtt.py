# SPDX-License-Identifier: Apache-2.0
"""Lien MQTT 5 vers la plateforme (protocole §1 et §5).

- WSS 443 (``wss://<hôte de l'API>/mqtt``), TLS vérifié par le magasin de l'hôte + CA ajoutable.
- ``client_id = graal-<device_id>``, ``clean_start = false``, *session expiry* 604800 s, QoS 1,
  *keep alive* 60 s.
- Utilisateur ``<d>``, mot de passe = jeton court signé (§5), régénéré à CHAQUE connexion et
  renouvelé avant ``exp`` par une déconnexion propre suivie d'une reconnexion (la session persiste,
  aucune commande n'est perdue, le Will n'est pas publié).
- Will = ``presence`` ``online:false`` signée, refaite à chaque connexion.
- Proxy d'entreprise : tunnel ``HTTP CONNECT`` (``HTTPS_PROXY``, ``NO_PROXY`` respecté).
- PUBACK manuel des commandes : une commande n'est acquittée au broker qu'une fois rangée en base.

La boucle réseau tourne dans le fil principal (``tick``) : les rappels de paho y sont appelés, la
base SQLite n'a qu'un seul écrivain. Aucune reconnexion automatique de paho : c'est ``tick`` qui
reconnecte, avec un jeton frais et un délai exponentiel.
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
    """Ouvre un tunnel ``CONNECT host:port`` à travers un proxy HTTP (Basic si l'URL porte un compte)."""
    p = urllib.parse.urlsplit(proxy_url if "://" in proxy_url else f"http://{proxy_url}")
    if p.scheme != "http" or not p.hostname:
        raise ProxyError(f"proxy non pris en charge : {p.scheme}:// (http:// attendu)")
    sock = socket.create_connection((p.hostname, p.port or 3128), timeout=timeout)
    try:
        lines = [f"CONNECT {host}:{port} HTTP/1.1", f"Host: {host}:{port}"]
        if p.username:
            user = urllib.parse.unquote(p.username)
            password = urllib.parse.unquote(p.password or "")
            token = base64.b64encode(f"{user}:{password}".encode()).decode("ascii")
            lines.append(f"Proxy-Authorization: Basic {token}")
        sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode("ascii"))
        # Octet par octet jusqu'à la fin des en-têtes : rien de ce qui suit (TLS) n'est consommé.
        response = bytearray()
        while not response.endswith(b"\r\n\r\n"):
            chunk = sock.recv(1)
            if not chunk:
                raise ProxyError("le proxy a fermé la connexion pendant CONNECT")
            response += chunk
            if len(response) > 16384:
                raise ProxyError("réponse du proxy trop longue")
        status_line = response.split(b"\r\n", 1)[0].decode("latin-1")
        parts = status_line.split(" ", 2)
        if len(parts) < 2 or parts[1] != "200":
            raise ProxyError(f"CONNECT refusé par le proxy : {status_line}")
        return sock
    except BaseException:
        sock.close()
        raise


class GraalMqttClient(paho.Client):
    """paho 2.1.0 ne sait passer un proxy qu'avec PySocks et la variable ``mqtt_proxy`` : on remplace
    sa fabrique de socket TCP (méthode interne, d'où l'épinglage exact de paho et son test de garde)."""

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
            raise ValueError(f"url MQTT invalide : {url}")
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

    # ── connexion ─────────────────────────────────────────────────────────────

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
        """Un pas de la boucle réseau ; ne lève jamais."""
        now = self.clock()
        try:
            if self._connecting_since is None and not self.connected:
                if now >= self._next_attempt:
                    log.info(
                        "connexion au broker",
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
                self._lost(f"boucle réseau : {paho.error_string(rc)}")
                return
            if (
                self._connecting_since is not None
                and now - self._connecting_since > CONNACK_TIMEOUT_S
            ):
                self._lost("CONNACK non reçu")
                return
            if (
                self.config.token_renew_margin_s > 0
                and self.connected
                and now >= self.token_exp - self.config.token_renew_margin_s
            ):
                log.info("renouvellement du jeton broker : reconnexion")
                self._renewing = True
                self.client.disconnect()
                self.client.loop(timeout=0.1)
                self._lost("renouvellement du jeton", retry_now=True)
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
                "lien MQTT perdu",
                extra={"why": why, "retry_in_s": round(self._next_attempt - self.clock(), 1)},
            )
        try:
            self.on_disconnected()
        except Exception:
            log.exception("on_disconnected")

    def _lost(self, why: str, retry_now: bool = False) -> None:
        self._mark_down(why, retry_now)
        try:
            self.client._sock_close()  # ferme la socket sans attendre ; la session MQTT reste au broker
        except Exception:
            pass

    # ── rappels paho (appelés depuis tick, fil principal) ─────────────────────

    def _on_connect(self, client, userdata, flags, reason_code, properties) -> None:
        if reason_code.is_failure:
            log.error("connexion refusée par le broker", extra={"reason": str(reason_code)})
            self._renewing = False
            self._lost(f"CONNACK {reason_code}")
            return
        self._connecting_since = None
        self.connected = True
        self._backoff = BACKOFF_MIN_S
        self._renewing = False
        granted = getattr(properties, "SessionExpiryInterval", None) if properties else None
        log.info(
            "connecté au broker",
            extra={
                "session_present": bool(flags.session_present),
                "session_expiry_s": granted or SESSION_EXPIRY_S,
            },
        )
        if granted is not None and granted < SESSION_EXPIRY_S:
            # RabbitMQ plafonne à 86 400 s par défaut (mqtt.max_session_expiry_interval_seconds) :
            # au-delà d'une coupure de cette durée, les commandes en attente sont perdues.
            log.warning(
                "session broker plus courte que 7 j : commandes perdues au-delà",
                extra={"granted_s": granted, "requested_s": SESSION_EXPIRY_S},
            )
        # Toujours (re)souscrire : sans effet si la session était présente.
        client.subscribe(self.identity.topic_cmd, qos=1)
        try:
            self.on_connected()
        except Exception:
            log.exception("on_connected")

    def _on_subscribe(self, client, userdata, mid, reason_codes, properties) -> None:
        for rc in reason_codes:
            if rc.is_failure:
                log.error("abonnement aux commandes refusé", extra={"reason": str(rc)})

    def _on_disconnect(self, client, userdata, flags, reason_code, properties) -> None:
        self._mark_down(f"déconnecté ({reason_code})")

    def _on_message(self, client, userdata, message) -> None:
        try:
            ack = self.on_command(message.topic, bytes(message.payload))
        except Exception:
            # Base indisponible, bogue : pas de PUBACK, le broker la redonnera à la reconnexion.
            log.exception("commande non traitée : redonnée par le broker à la reconnexion")
            return
        if ack:
            client.ack(message.mid, message.qos)

    def _on_publish(self, client, userdata, mid, reason_code, properties) -> None:
        if reason_code is not None and getattr(reason_code, "is_failure", False):
            log.error(
                "événement refusé par le broker (PUBACK en échec)",
                extra={"mid": mid, "reason": str(reason_code)},
            )
        self.on_delivered(mid)

    # ── émission ──────────────────────────────────────────────────────────────

    def publish(self, data: bytes) -> int | None:
        """``mid`` si le message est parti vers paho (QoS 1), ``None`` sinon (non connecté…)."""
        if not self.connected:
            return None
        info = self.client.publish(self.identity.topic_evt, data, qos=1, retain=False)
        if info.rc != paho.MQTT_ERR_SUCCESS:
            return None
        return info.mid

    def close(self) -> None:
        """Arrêt propre : DISCONNECT 0x04 « avec Will » pour que la plateforme voie le device hors ligne."""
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
