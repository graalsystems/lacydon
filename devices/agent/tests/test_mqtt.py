# SPDX-License-Identifier: Apache-2.0
"""Lien MQTT sans broker : options de connexion (§1), jeton (§5), Will, renouvellement, PUBACK manuel,
tunnel HTTP CONNECT contre un faux proxy local."""

from __future__ import annotations

import base64
import socket
import threading
from types import SimpleNamespace

import paho.mqtt as paho_pkg
import paho.mqtt.client as paho
import pytest
from conftest import DEVICE, TENANT

from graal_edge_agent import keys
from graal_edge_agent.mqtt import (
    SESSION_EXPIRY_S,
    Endpoint,
    GraalMqttClient,
    MqttLink,
    ProxyError,
    http_connect_tunnel,
)


def test_garde_de_version_paho():
    """``GraalMqttClient`` remplace ``_create_socket_connection`` : à revoir à chaque montée de paho."""
    assert paho_pkg.__version__ == "2.1.0"
    assert callable(paho.Client._create_socket_connection)
    assert "_create_socket_connection" in GraalMqttClient.__dict__


def test_endpoint():
    assert Endpoint.parse("wss://api.example/mqtt") == Endpoint("api.example", 443, "/mqtt", True)
    assert Endpoint.parse("wss://api.example:8443/x") == Endpoint("api.example", 8443, "/x", True)
    with pytest.raises(ValueError):
        Endpoint.parse("mqtt://api.example")


class FakePaho:
    def __init__(self, *args, **kwargs):
        self.kwargs = kwargs
        self.calls: list[tuple] = []
        self.username = self.password = None
        self.will = None
        self.loop_rc = paho.MQTT_ERR_SUCCESS
        self.connect_timeout = 5.0
        self.acks: list[int] = []
        self.published: list[bytes] = []

    def ws_set_options(self, path="/mqtt", headers=None):
        self.calls.append(("ws", path))

    def tls_set_context(self, ctx):
        self.calls.append(("tls",))

    def max_inflight_messages_set(self, n):
        self.calls.append(("inflight", n))

    def username_pw_set(self, u, p):
        self.username, self.password = u, p

    def will_set(self, topic, payload, qos, retain):
        self.will = (topic, payload, qos, retain)

    def connect(self, host, port, keepalive, clean_start, properties):
        self.calls.append(
            ("connect", host, port, keepalive, clean_start, properties.SessionExpiryInterval)
        )

    def reconnect(self):
        self.calls.append(("reconnect",))

    def loop(self, timeout):
        return self.loop_rc

    def subscribe(self, topic, qos):
        self.calls.append(("subscribe", topic, qos))

    def publish(self, topic, data, qos, retain):
        self.published.append(data)
        return SimpleNamespace(rc=paho.MQTT_ERR_SUCCESS, mid=len(self.published))

    def ack(self, mid, qos):
        self.acks.append(mid)

    def disconnect(self, reasoncode=None):
        self.calls.append(("disconnect", reasoncode))
        self.on_disconnect(self, None, None, SimpleNamespace(is_failure=False), None)

    def _sock_close(self):
        pass


@pytest.fixture
def make_link(config, identity, device_key, clock):
    def _make(**handlers):
        defaults = dict(
            on_command=lambda t, r: True,
            on_delivered=lambda mid: None,
            on_connected=lambda: None,
            will_payload=lambda: b"WILL",
        )
        defaults.update(handlers)
        return MqttLink(
            config, identity, device_key, clock=clock, client_factory=FakePaho, **defaults
        )

    return _make


def connack(link, failure=False, session_present=False):
    link.client.on_connect(
        link.client,
        None,
        SimpleNamespace(session_present=session_present),
        SimpleNamespace(is_failure=failure),
        None,
    )


def test_options_de_connexion(make_link, device_key, clock):
    link = make_link()
    kw = link.client.kwargs
    assert kw["client_id"] == f"graal-{DEVICE}"
    assert kw["protocol"] == paho.MQTTv5 and kw["transport"] == "websockets"
    assert kw["manual_ack"] is True and kw["reconnect_on_failure"] is False
    link.tick()
    assert ("ws", "/mqtt") in link.client.calls and ("tls",) in link.client.calls
    connect = [c for c in link.client.calls if c[0] == "connect"][0]
    assert connect == ("connect", "api.example", 443, 60, False, SESSION_EXPIRY_S)
    # utilisateur = device, mot de passe = jeton signé valable ≤ 300 s
    assert link.client.username == DEVICE
    claims = keys.verify_broker_token(device_key.public_key(), link.client.password, int(clock()))
    assert claims == {
        "tenant": TENANT,
        "device": DEVICE,
        "exp": str(int(clock()) + 300),
        "nonce": claims["nonce"],
    }
    assert link.client.will == (f"graal/v1/{TENANT}/{DEVICE}/evt", b"WILL", 1, False)


def test_abonnement_qos1_a_la_connexion(make_link):
    connected = []
    link = make_link(on_connected=lambda: connected.append(1))
    link.tick()
    connack(link)
    assert link.connected and connected == [1]
    assert ("subscribe", f"graal/v1/{TENANT}/{DEVICE}/cmd", 1) in link.client.calls


def test_pas_de_reconnexion_a_l_echeance_par_defaut(make_link, clock):
    # Le broker ne vérifie le jeton qu'au CONNECT (banc E0, contrôle 7a) : un jeton échu ne coupe
    # rien, et l'agent n'a pas à se reconnecter toutes les 5 min.
    link = make_link()
    link.tick()
    connack(link)
    clock.advance(3 * 300)
    link.tick()
    assert link.connected
    assert ("disconnect", None) not in link.client.calls


def test_renouvellement_volontaire_du_jeton_avant_exp(make_link, config, clock):
    config.token_renew_margin_s = 60
    link = make_link()
    link.tick()
    connack(link)
    first = link.client.password
    clock.advance(300 - 60 - 1)
    link.tick()
    assert link.connected
    clock.advance(2)
    link.tick()  # marge atteinte : déconnexion propre…
    assert not link.connected
    assert ("disconnect", None) in link.client.calls
    link.tick()  # … et reconnexion tout de suite, jeton neuf, même session
    assert link.client.calls[-1] == ("reconnect",)
    assert link.client.password != first


def test_connexion_refusee_attend_avant_de_reessayer(make_link, clock):
    link = make_link()
    link.tick()
    connack(link, failure=True)
    assert not link.connected
    n = len([c for c in link.client.calls if c[0] in ("connect", "reconnect")])
    link.tick(timeout=0)
    assert len([c for c in link.client.calls if c[0] in ("connect", "reconnect")]) == n
    clock.advance(130)
    link.tick(timeout=0)
    assert link.client.calls[-1] == ("reconnect",)


def test_lien_perdu_puis_reconnexion_avec_delai(make_link, clock):
    link = make_link()
    link.tick()
    connack(link)
    link.client.loop_rc = paho.MQTT_ERR_CONN_LOST
    link.tick()
    assert not link.connected
    link.client.loop_rc = paho.MQTT_ERR_SUCCESS
    clock.advance(130)
    link.tick()
    assert link.client.calls[-1] == ("reconnect",)


def test_puback_manuel_apres_traitement(make_link):
    link = make_link(on_command=lambda t, r: True)
    link.client.on_message(
        link.client, None, SimpleNamespace(topic="t", payload=b"x", mid=7, qos=1)
    )
    assert link.client.acks == [7]


def test_pas_de_puback_si_le_traitement_leve(make_link):
    def boom(t, r):
        raise RuntimeError("base en panne")

    link = make_link(on_command=boom)
    link.client.on_message(
        link.client, None, SimpleNamespace(topic="t", payload=b"x", mid=7, qos=1)
    )
    assert link.client.acks == []


def test_publication_seulement_connecte(make_link):
    delivered = []
    link = make_link(on_delivered=delivered.append)
    assert link.publish(b"x") is None
    link.tick()
    connack(link)
    mid = link.publish(b"x")
    link.client.on_publish(link.client, None, mid, SimpleNamespace(is_failure=False), None)
    assert delivered == [mid]


def test_client_reel_configure(config, identity, device_key, clock):
    """Avec le vrai client paho (sans réseau) : websockets, MQTT 5, chemin, proxy."""
    config.proxy = "http://proxy.local:3128"
    link = MqttLink(
        config,
        identity,
        device_key,
        clock=clock,
        on_command=lambda t, r: True,
        on_delivered=lambda m: None,
        on_connected=lambda: None,
        will_payload=lambda: b"W",
    )
    c = link.client
    assert isinstance(c, GraalMqttClient) and c.graal_proxy == "http://proxy.local:3128"
    assert (
        c._transport == "websockets" and c._protocol == paho.MQTTv5 and c._websocket_path == "/mqtt"
    )
    assert c._client_id == f"graal-{DEVICE}".encode()
    link._credentials()
    assert c._username == DEVICE.encode() and c._password.startswith(b"GRAAL-EDGE-V1.")


# ── proxy HTTP CONNECT ───────────────────────────────────────────────────────


class FakeProxy:
    """Un proxy d'entreprise minimal : CONNECT, puis relaie vers un écho local."""

    def __init__(self, status=200):
        self.status = status
        self.requests: list[bytes] = []
        self.sock = socket.socket()
        self.sock.bind(("127.0.0.1", 0))
        self.sock.listen(1)
        self.port = self.sock.getsockname()[1]
        threading.Thread(target=self._serve, daemon=True).start()

    def _serve(self):
        conn, _ = self.sock.accept()
        data = b""
        while b"\r\n\r\n" not in data:
            data += conn.recv(1024)
        self.requests.append(data)
        if self.status != 200:
            conn.sendall(f"HTTP/1.1 {self.status} Proxy Authentication Required\r\n\r\n".encode())
            conn.close()
            return
        conn.sendall(b"HTTP/1.1 200 Connection established\r\n\r\n")
        while chunk := conn.recv(1024):
            conn.sendall(chunk.upper())  # « serveur » de l'autre côté
        conn.close()


def test_tunnel_connect_avec_authentification():
    proxy = FakeProxy()
    sock = http_connect_tunnel(
        f"http://alice:s%40cret@127.0.0.1:{proxy.port}", "api.example", 443, 5
    )
    sock.sendall(b"hello")
    assert sock.recv(5) == b"HELLO"  # rien de la réponse CONNECT n'a été avalé ni laissé
    sock.close()
    request = proxy.requests[0].decode()
    assert request.startswith("CONNECT api.example:443 HTTP/1.1\r\n")
    assert f"Proxy-Authorization: Basic {base64.b64encode(b'alice:s@cret').decode()}" in request


def test_tunnel_refuse_par_le_proxy():
    proxy = FakeProxy(status=407)
    with pytest.raises(ProxyError, match="407"):
        http_connect_tunnel(f"http://127.0.0.1:{proxy.port}", "api.example", 443, 5)


def test_proxy_https_non_pris_en_charge():
    with pytest.raises(ProxyError):
        http_connect_tunnel("https://proxy:443", "api.example", 443, 1)


def test_no_proxy_respecte(monkeypatch):
    monkeypatch.setenv("NO_PROXY", "api.example")
    client = GraalMqttClient(paho.CallbackAPIVersion.VERSION2, transport="websockets")
    client.graal_proxy = "http://127.0.0.1:1"
    client._host, client._port = "api.example", 443
    opened = []
    monkeypatch.setattr(
        "graal_edge_agent.mqtt.http_connect_tunnel", lambda *a: opened.append("proxy")
    )
    monkeypatch.setattr("socket.create_connection", lambda *a, **k: opened.append("direct"))
    client._create_socket_connection()
    assert opened == ["direct"]
    monkeypatch.setenv("NO_PROXY", "autre.example")
    client._create_socket_connection()
    assert opened == ["direct", "proxy"]


def test_session_plafonnee_par_le_broker_signalee(make_link, caplog):
    link = make_link()
    link.tick()
    caplog.set_level("WARNING")
    link.client.on_connect(
        link.client,
        None,
        SimpleNamespace(session_present=False),
        SimpleNamespace(is_failure=False),
        SimpleNamespace(SessionExpiryInterval=86400),
    )
    assert link.connected
    assert any("plus courte que 7 j" in r.getMessage() for r in caplog.records)
