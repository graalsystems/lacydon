# SPDX-License-Identifier: Apache-2.0
"""Tokens of a user through the BROWSER flow (authorization code + PKCE), for a public client whose
direct password login is closed — `graal-ui` of the `admin` realm (dev, prod: "unauthorized_client",
measured on 2026-10-26). Reads KC_URL, KC_REALM, KC_CLIENT, KC_REDIRECT, KC_USER, KC_PASSWORD (never printed);
writes the JSON response of the token endpoint (access_token, refresh_token…) to stdout. Python: `python3 -I`."""
import base64, hashlib, html, http.cookiejar, json, os, re, secrets, sys, urllib.parse, urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


jar = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar), NoRedirect)
base = f"{os.environ['KC_URL']}/realms/{os.environ['KC_REALM']}/protocol/openid-connect"
verifier = secrets.token_urlsafe(64)
challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
redirect = os.environ["KC_REDIRECT"]
url = base + "/auth?" + urllib.parse.urlencode({"client_id": os.environ["KC_CLIENT"], "response_type": "code", "scope": "openid",
                                                "redirect_uri": redirect, "state": secrets.token_hex(8),
                                                "code_challenge": challenge, "code_challenge_method": "S256",
                                                # ADR 0128: empty hint = the realm form, even when an IdP redirects automatically
                                                "kc_idp_hint": ""})


def call(req):
    try:
        r = opener.open(req, timeout=30)
        return r.status, r.headers, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.headers, e.read().decode(errors="replace")


code, _, page = call(url)
m = re.search(r'<form[^>]*id="kc-form-login"[^>]*action="([^"]+)"', page) or re.search(r'action="([^"]+login-actions/authenticate[^"]*)"', page)
if not m:
    sys.exit(f"sign-in page not found (HTTP {code})")
body = urllib.parse.urlencode({"username": os.environ["KC_USER"], "password": os.environ["KC_PASSWORD"], "credentialId": ""}).encode()
code, headers, page = call(urllib.request.Request(html.unescape(m.group(1)), data=body))
location_url = headers.get("Location", "") if headers else ""
if code not in (302, 303) or "code=" not in location_url:
    error_text = re.search(r'id="input-error[^"]*"[^>]*>\s*([^<]+)', page) or re.search(r'class="[^"]*alert[^"]*"[^>]*>.*?<span[^>]*>([^<]+)', page, re.S)
    sys.exit(f"login refused (HTTP {code}): {error_text.group(1).strip() if error_text else 'unexpected page (required action?)'}")
code_auth = urllib.parse.parse_qs(urllib.parse.urlparse(location_url).query)["code"][0]
body = urllib.parse.urlencode({"grant_type": "authorization_code", "client_id": os.environ["KC_CLIENT"], "code": code_auth,
                                "redirect_uri": redirect, "code_verifier": verifier}).encode()
code, _, text_value = call(urllib.request.Request(base + "/token", data=body))
response = json.loads(text_value) if code == 200 else {}
if not response.get("access_token"):
    sys.exit(f"code exchange refused (HTTP {code})")
print(json.dumps(response))
