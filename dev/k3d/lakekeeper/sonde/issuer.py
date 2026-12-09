# SPDX-License-Identifier: Apache-2.0
"""Émetteur OIDC de la SONDE (dev/k3d/lakekeeper/sonde.sh) : il imite IcebergOidcIssuer de graal-api —
ES256, iss = l'URI de découverte, aud et scope `lakekeeper`, sub `<locataire>~<id>` — pour éprouver
Lakekeeper, OpenFGA, le pont OPA et Trino SANS graal-api (composants seuls). La clé est tirée au
démarrage et ne quitte pas le conteneur. Les deux clients techniques (`trino-catalog`, `opa-bridge`)
s'authentifient par le secret que sonde.sh tire et passe en environnement.

`/mint/<sub>` rend un jeton pour n'importe quel sujet : c'est un OUTIL DE TEST, jamais un service.
"""
import json, os, sys, time, uuid, base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from cryptography.hazmat.primitives.asymmetric import ec
import jwt

ISS = sys.argv[1]
HOST, PORT = sys.argv[2], int(sys.argv[3])
key = ec.generate_private_key(ec.SECP256R1())
nums = key.public_key().public_numbers()
b64 = lambda i: base64.urlsafe_b64encode(i.to_bytes(32, "big")).rstrip(b"=").decode()
KID = "sonde-1"
JWKS = {"keys": [{"kty": "EC", "crv": "P-256", "x": b64(nums.x), "y": b64(nums.y), "kid": KID, "use": "sig", "alg": "ES256"}]}

def mint(sub, extra=None):
    now = int(time.time())
    c = {"iss": ISS, "sub": sub, "aud": "lakekeeper", "iat": now, "nbf": now - 30, "exp": now + 600,
         "jti": str(uuid.uuid4()), "scope": "lakekeeper", "azp": "graal-api", "name": sub}
    c.update(extra or {})
    return jwt.encode(c, key, algorithm="ES256", headers={"kid": KID, "typ": "JWT"})

class H(BaseHTTPRequestHandler):
    def _send(self, code, obj):
        b = json.dumps(obj).encode(); self.send_response(code); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        if self.path.endswith("/.well-known/openid-configuration"):
            self._send(200, {"issuer": ISS, "jwks_uri": ISS + "/jwks", "token_endpoint": ISS + "/token",
                             "response_types_supported": ["token"], "subject_types_supported": ["public"],
                             "id_token_signing_alg_values_supported": ["ES256"]})
        elif self.path.endswith("/jwks"): self._send(200, JWKS)
        elif self.path.startswith("/mint/"): self._send(200, {"access_token": mint(self.path[len("/mint/"):])})
        else: self._send(404, {})
    def do_POST(self):
        # client_credentials : trino-catalog et opa-bridge, secrets de l'environnement
        n = int(self.headers.get("Content-Length", 0)); body = self.rfile.read(n).decode()
        from urllib.parse import parse_qs
        f = {k: v[0] for k, v in parse_qs(body).items()}
        cid = f.get("client_id")
        if self.headers.get("Authorization", "").startswith("Basic "):
            cid, _ = base64.b64decode(self.headers["Authorization"][6:]).decode().split(":", 1)
        secret = f.get("client_secret")
        if self.headers.get("Authorization", "").startswith("Basic "):
            secret = base64.b64decode(self.headers["Authorization"][6:]).decode().split(":", 1)[1]
        attendu = {"trino-catalog": os.environ.get("SONDE_TRINO_SECRET"), "opa-bridge": os.environ.get("SONDE_OPA_SECRET")}.get(cid)
        if attendu and secret == attendu:
            self._send(200, {"access_token": mint(cid), "token_type": "bearer", "expires_in": 600})
        else: self._send(401, {"error": "invalid_client"})
    def log_message(self, *a): pass

ThreadingHTTPServer((HOST, PORT), H).serve_forever()
