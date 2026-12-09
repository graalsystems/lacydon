# SPDX-License-Identifier: Apache-2.0
"""``KubeBackend`` contre un faux client ``kubernetes`` : create, 409 → replace, Job immuable, suppression."""

from __future__ import annotations

from types import SimpleNamespace

import pytest
from kubernetes import client
from kubernetes.client.rest import ApiException

from graal_edge_agent.k8s import KubeBackend


class FakeApi:
    """Un seul faux pour CoreV1Api, BatchV1Api, AppsV1Api, NetworkingV1Api."""

    def __init__(self):
        self.store: dict[tuple[str, str], dict] = {}
        self.calls: list[tuple] = []

    def __getattr__(self, name):
        verb, _, rest = name.partition("_namespaced_")
        if not rest:
            raise AttributeError(name)
        kind = rest

        def op(*args, **kwargs):
            self.calls.append(
                (verb, kind, args, {k: v for k, v in kwargs.items() if k != "_request_timeout"})
            )
            if verb == "create":
                ns, body = args
                key = (kind, body["metadata"]["name"])
                if key in self.store:
                    raise ApiException(status=409)
                self.store[key] = {
                    **body,
                    "metadata": {**body["metadata"], "resourceVersion": "1"},
                    "spec": {**body.get("spec", {}), "clusterIP": "10.43.0.9"},
                }
                return None
            if verb == "read":
                name_, ns = args
                if (kind, name_) not in self.store:
                    raise ApiException(status=404)
                return self.store[(kind, name_)]
            if verb == "replace":
                name_, ns, body = args
                self.store[(kind, name_)] = body
                return None
            if verb == "list":
                items = [
                    SimpleNamespace(metadata=SimpleNamespace(name=n))
                    for (k, n) in self.store
                    if k == kind
                ]
                return SimpleNamespace(items=items)
            if verb == "delete":
                name_, ns = args
                self.store.pop((kind, name_), None)
                return None
            raise AttributeError(name)

        return op


@pytest.fixture
def kb():
    b = object.__new__(KubeBackend)
    b.namespace = "graal-run"
    b.api = client.ApiClient()
    fake = FakeApi()
    b.core = b.batch = b.apps = b.net = fake
    b.ApiException = ApiException
    b.fake = fake
    return b


def obj(kind, name, **spec):
    return {"kind": kind, "metadata": {"name": name, "labels": {}}, "spec": spec}


def test_creation(kb):
    kb.apply([obj("ConfigMap", "a"), obj("Job", "a")])
    assert ("config_map", "a") in kb.fake.store and ("job", "a") in kb.fake.store


def test_existant_remplace_avec_resource_version(kb):
    kb.apply([obj("Deployment", "a", replicas=1)])
    kb.apply([obj("Deployment", "a", replicas=2)])
    current = kb.fake.store[("deployment", "a")]
    assert current["spec"]["replicas"] == 2 and current["metadata"]["resourceVersion"] == "1"


def test_service_garde_son_cluster_ip(kb):
    kb.apply([obj("Service", "a")])
    kb.apply([obj("Service", "a", ports=[])])
    assert kb.fake.store[("service", "a")]["spec"]["clusterIP"] == "10.43.0.9"


def test_job_immuable_jamais_remplace(kb):
    kb.apply([obj("Job", "a", backoffLimit=0)])
    kb.apply([obj("Job", "a", backoffLimit=5)])
    assert not [c for c in kb.fake.calls if c[0] == "replace"]


def test_erreur_autre_que_409_remonte(kb):
    def refuse(*a, **k):
        raise ApiException(status=403)

    kb.fake.__dict__["create_namespaced_config_map"] = refuse
    with pytest.raises(ApiException):
        kb.apply([obj("ConfigMap", "a")])


def test_suppression_par_label_en_arriere_plan(kb):
    kb.apply([obj("Job", "graal-run-x"), obj("ConfigMap", "graal-run-x-files")])
    kb.delete_run("X")
    lists = [c for c in kb.fake.calls if c[0] == "list"]
    assert all(c[3]["label_selector"] == "graal.systems/run-id=x" for c in lists)
    deletes = [c for c in kb.fake.calls if c[0] == "delete"]
    assert deletes and all(c[3]["propagation_policy"] == "Background" for c in deletes)


def test_ensure_ne_modifie_jamais(kb):
    kb.ensure({"kind": "ServiceAccount", "metadata": {"name": "sa"}})
    kb.ensure({"kind": "ServiceAccount", "metadata": {"name": "sa"}, "x": 1})
    assert [c[0] for c in kb.fake.calls] == ["read", "create", "read"]


def test_read_log_contre_une_vraie_reponse_http(tmp_path):
    """Preuve e2e du 2026-10-19 : avec kubernetes 36, ``read_namespaced_pod_log`` rendait la
    représentation d'octets (``"b'2026-…'"``) — aucun log ni résultat ne remontait. Un vrai serveur
    HTTP, un vrai ``ApiClient`` : le texte revient tel quel, UTF-8 compris."""
    import threading
    from http.server import BaseHTTPRequestHandler, HTTPServer

    body = "2026-10-19T10:00:00.000000000Z bonjour é\n2026-10-19T10:00:01.000000000Z fin\n".encode()
    seen: list[str] = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802
            seen.append(self.path)
            self.send_response(200)
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        kubeconfig = tmp_path / "kubeconfig"
        kubeconfig.write_text(
            "apiVersion: v1\nkind: Config\ncurrent-context: t\n"
            f"clusters: [{{name: t, cluster: {{server: 'http://127.0.0.1:{server.server_port}'}}}}]\n"
            "users: [{name: t, user: {token: x}}]\n"
            "contexts: [{name: t, context: {cluster: t, user: t}}]\n"
        )
        backend = KubeBackend("graal-run", kubeconfig=str(kubeconfig))
        text = backend.read_log("pod-1", tail_lines=10)
    finally:
        server.shutdown()
    assert text == body.decode()
    assert seen and seen[0].startswith("/api/v1/namespaces/graal-run/pods/pod-1/log?")
