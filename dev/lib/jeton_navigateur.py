# SPDX-License-Identifier: Apache-2.0
"""Jetons d'un utilisateur par le flux du NAVIGATEUR (code d'autorisation + PKCE), pour un client public dont la
connexion directe par mot de passe est fermée — `graal-ui` du realm `admin` (dev, prod : « unauthorized_client »,
mesuré le 2026-10-26). Lit KC_URL, KC_REALM, KC_CLIENT, KC_REDIRECT, KC_USER, KC_PASSWORD (jamais affichés) ;
écrit sur stdout la réponse JSON du point de jetons (access_token, refresh_token…). Python : `python3 -I`."""
import base64, hashlib, html, http.cookiejar, json, os, re, secrets, sys, urllib.parse, urllib.request


class SansRedirection(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


jar = http.cookiejar.CookieJar()
ouvreur = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar), SansRedirection)
base = f"{os.environ['KC_URL']}/realms/{os.environ['KC_REALM']}/protocol/openid-connect"
verifier = secrets.token_urlsafe(64)
challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
redirect = os.environ["KC_REDIRECT"]
url = base + "/auth?" + urllib.parse.urlencode({"client_id": os.environ["KC_CLIENT"], "response_type": "code", "scope": "openid",
                                                "redirect_uri": redirect, "state": secrets.token_hex(8),
                                                "code_challenge": challenge, "code_challenge_method": "S256"})


def appel(req):
    try:
        r = ouvreur.open(req, timeout=30)
        return r.status, r.headers, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.headers, e.read().decode(errors="replace")


code, _, page = appel(url)
m = re.search(r'<form[^>]*id="kc-form-login"[^>]*action="([^"]+)"', page) or re.search(r'action="([^"]+login-actions/authenticate[^"]*)"', page)
if not m:
    sys.exit(f"page de connexion introuvable (HTTP {code})")
corps = urllib.parse.urlencode({"username": os.environ["KC_USER"], "password": os.environ["KC_PASSWORD"], "credentialId": ""}).encode()
code, entetes, page = appel(urllib.request.Request(html.unescape(m.group(1)), data=corps))
lieu = entetes.get("Location", "") if entetes else ""
if code not in (302, 303) or "code=" not in lieu:
    erreur = re.search(r'id="input-error[^"]*"[^>]*>\s*([^<]+)', page) or re.search(r'class="[^"]*alert[^"]*"[^>]*>.*?<span[^>]*>([^<]+)', page, re.S)
    sys.exit(f"connexion refusée (HTTP {code}) : {erreur.group(1).strip() if erreur else 'page inattendue (action requise ?)'}")
code_auth = urllib.parse.parse_qs(urllib.parse.urlparse(lieu).query)["code"][0]
corps = urllib.parse.urlencode({"grant_type": "authorization_code", "client_id": os.environ["KC_CLIENT"], "code": code_auth,
                                "redirect_uri": redirect, "code_verifier": verifier}).encode()
code, _, texte = appel(urllib.request.Request(base + "/token", data=corps))
reponse = json.loads(texte) if code == 200 else {}
if not reponse.get("access_token"):
    sys.exit(f"échange du code refusé (HTTP {code})")
print(json.dumps(reponse))
