# SPDX-License-Identifier: Apache-2.0
"""Émetteur OIDC de la sonde des alternatives : il imite IcebergOidcIssuer de graal-api (ES256, sujet
`<locataire>~<id>`), comme ../lakekeeper/sonde/issuer.py, avec deux libertés de TEST : l'audience et les
rôles du jeton se choisissent dans l'URL.

    GET /mint/<sub>?aud=polaris&roles=PRINCIPAL_ROLE:pr_a,PRINCIPAL_ROLE:pr_b

C'est un OUTIL DE TEST (il signe n'importe quel sujet), jamais un service. La clé naît au démarrage et
ne quitte pas le processus.
"""
import base64, json, sys, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

import jwt
from cryptography.hazmat.primitives.asymmetric import ec

ISS, HOST, PORT = sys.argv[1], sys.argv[2], int(sys.argv[3])
key = ec.generate_private_key(ec.SECP256R1())
nums = key.public_key().public_numbers()
b64 = lambda i: base64.urlsafe_b64encode(i.to_bytes(32, "big")).rstrip(b"=").decode()  # noqa: E731
KID = "sonde-alt-1"
JWKS = {"keys": [{"kty": "EC", "crv": "P-256", "x": b64(nums.x), "y": b64(nums.y), "kid": KID, "use": "sig", "alg": "ES256"}]}


def mint(sub, aud, roles):
    now = int(time.time())
    claims = {"iss": ISS, "sub": sub, "aud": aud, "iat": now, "nbf": now - 30, "exp": now + 600,
              "jti": str(uuid.uuid4()), "azp": "graal-api", "name": sub}
    if roles:
        claims["roles"] = roles
    return jwt.encode(claims, key, algorithm="ES256", headers={"kid": KID, "typ": "JWT"})


class H(BaseHTTPRequestHandler):
    def _send(self, code, obj):
        b = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        u = urlparse(self.path)
        if u.path.endswith("/.well-known/openid-configuration"):
            self._send(200, {"issuer": ISS, "jwks_uri": ISS + "/jwks", "token_endpoint": ISS + "/token",
                             "response_types_supported": ["token"], "subject_types_supported": ["public"],
                             "id_token_signing_alg_values_supported": ["ES256"]})
        elif u.path.endswith("/jwks"):
            self._send(200, JWKS)
        elif u.path.startswith("/mint/"):
            q = parse_qs(u.query)
            roles = [r for r in q.get("roles", [""])[0].split(",") if r]
            self._send(200, {"access_token": mint(u.path[len("/mint/"):], q.get("aud", ["polaris"])[0], roles)})
        else:
            self._send(404, {})

    def log_message(self, *a):
        pass


ThreadingHTTPServer((HOST, PORT), H).serve_forever()
