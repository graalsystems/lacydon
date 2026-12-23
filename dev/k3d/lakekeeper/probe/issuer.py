# SPDX-License-Identifier: Apache-2.0
"""OIDC issuer of the PROBE (dev/k3d/lakekeeper/probe.sh): it imitates graal-api's IcebergOidcIssuer:
ES256, iss = the discovery URI, aud and scope `lakekeeper`, sub `<tenant>~<id>`, to put
Lakekeeper, OpenFGA, the OPA bridge and Trino to the test WITHOUT graal-api (components alone). The key is drawn
at startup and does not leave the container. The two technical clients (`trino-catalog`, `opa-bridge`)
authenticate with the secret probe.sh draws and passes in the environment.

`/mint/<sub>` returns a token for any subject: it is a TEST TOOL, never a service.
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
KID = "probe-1"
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
        # client_credentials: trino-catalog and opa-bridge, secrets from the environment
        n = int(self.headers.get("Content-Length", 0)); body = self.rfile.read(n).decode()
        from urllib.parse import parse_qs
        f = {k: v[0] for k, v in parse_qs(body).items()}
        cid = f.get("client_id")
        if self.headers.get("Authorization", "").startswith("Basic "):
            cid, _ = base64.b64decode(self.headers["Authorization"][6:]).decode().split(":", 1)
        secret = f.get("client_secret")
        if self.headers.get("Authorization", "").startswith("Basic "):
            secret = base64.b64decode(self.headers["Authorization"][6:]).decode().split(":", 1)[1]
        expected_value = {"trino-catalog": os.environ.get("PROBE_TRINO_SECRET"), "opa-bridge": os.environ.get("PROBE_OPA_SECRET")}.get(cid)
        if expected_value and secret == expected_value:
            self._send(200, {"access_token": mint(cid), "token_type": "bearer", "expires_in": 600})
        else: self._send(401, {"error": "invalid_client"})
    def log_message(self, *a): pass

ThreadingHTTPServer((HOST, PORT), H).serve_forever()
