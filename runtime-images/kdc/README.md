# kdc — KDC Kerberos géré par locataire

Image du KDC MIT d'un locataire ([ADR 0114](../../docs/adr/0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md),
lots KG1, KG2a et KG3). graal-api la déploie dans le namespace de l'infrastructure fiable et privée du locataire
(`GRAAL_KERBEROS_KDC_IMAGE`, chart `api.kerberosKdc.image`).

| Point | Valeur |
|---|---|
| Base | Alpine 3.21, MIT krb5 1.21.3, non-root, rootfs en lecture seule |
| État | aucun : la base est reconstruite en mémoire à chaque démarrage depuis la clé racine (`/etc/graal-kdc/root`) et la liste `GRAAL_KDC_PRINCIPALS` |
| Dérivation | `HMAC-SHA256(root, "graal-kdc/v1|" + info)` en hexadécimal ; la même que `KdcKeys` côté graal-api |
| Chiffrement | AES256 et AES128 seulement |
| Port | 8888 (TCP et UDP), 88 par le Service |
| Administration | ni `kadmind` ni `kpasswd` : la base ne change que par un nouveau gabarit de pod |
| Principaux | `GRAAL_KDC_PRINCIPALS` = `nom:kvno` (mot de passe dérivé) ou `nom:kvno:sso` (utilisateur : **sans clé**, `-nokey`, pré-authentification requise, 8 h au plus, jamais renouvelable ; refusé sans PKINIT) ; tout autre troisième champ est refusé au démarrage |
| Confiances (lot KG3) | `GRAAL_KDC_TRUSTS` = `PARTENAIRE:in:kvno` ou `PARTENAIRE:in:kvno:kvno-1` (5 au plus) : le KDC crée `krbtgt/REALM@PARTENAIRE` (les principaux de l'AD du client obtiennent des tickets des services de ce realm), mot de passe **dérivé** `secret("trust\|REALM\|PARTENAIRE\|kvno")`, sel MIT par défaut, AES seul ; avec `:kvno-1`, la clé précédente reste (rotation sans coupure, `cpw -keepold`). `[capaths]` du KDC : `PARTENAIRE = { REALM = . }` (un client du partenaire vient en direct ; un client d'un autre realm — domaine enfant d'une forêt — retombe sur le chemin hiérarchique et peut transiter par le partenaire : les services voient alors `x@<son realm>`, leur `auth_to_local` doit ancrer exactement `@PARTENAIRE`). Partenaire : labels DNS en majuscules, ≤ 63 caractères, jamais `GRAAL`/`*.GRAAL` ni le realm. `out`/`both`, un précédent ≠ kvno − 1, une sixième confiance : refusés au démarrage (code 2). Jamais de `krbtgt` sortant ; `GRAAL_KDC_PRINCIPALS` refuse toujours `krbtgt*`. Le KDC ne parle jamais au partenaire |
| PKINIT (lot KG2a) | `GRAAL_KDC_PKINIT=1` ; plugin `krb5-pkinit=1.21.3-r0` (`/usr/lib/krb5/plugins/preauth/pkinit.so`). Autorité et clé du KDC **dérivées de la clé racine dans le pod** (`scalaire = secret("pkinit-ca\|REALM")` / `secret("pkinit-kdc\|REALM")` mod n de P-256, clé construite par `openssl asn1parse`, certificats par `openssl ca`, du 2026-01-01 au 9999-12-31) : le Secret ne porte toujours QUE la clé racine. `pkinit_identity`, `pkinit_anchors`, `pkinit_indicator = graal-sso`, sans CRL, EKU `id-pkinit-KPClientAuth` exigée, pas d'UPN ; la clé de l'autorité est effacée dès le certificat du KDC signé ; un principal non `sso` refuse tout certificat (`pkinit_cert_match` impossible). graal-api calcule la même autorité (`KdcPkinit`) et signe les certificats d'utilisateur de 5 minutes |
| Durée des tickets d'utilisateur (revue de DK1, 2026-12-06) | `GRAAL_KDC_USER_MAXLIFE` = `<n>m` ou `<n>h`, de 5 min à 10 h (`max_life` du realm) ; absent : `8h` (le défaut d'avant). Porte `-maxlife` des seuls principaux `sso` (jamais renouvelables) ; les principaux de run et de service gardent la durée du realm. Une autre valeur arrête le démarrage (code 2). graal-api la pose (`graal.kerberos.kdc.user-max-life`) seulement si elle diffère de 8 h. Un TGT émis avant une révocation sert jusqu'à sa fin : c'est le délai réel d'une révocation (1 h recommandée). `smoke.sh` : défaut 8 h, `1h` appliquée à `alice` et pas à `run/p1`, `11h`/`4m`/`90s`/`0h`/`abc` refusées |

Preuves : `smoke.sh` (PSA restricted, 16/16 le 2026-11-08 dont 8 pour PKINIT et le format `sso` ; **30/30 le 2026-11-09**
avec les 14 contrôles des confiances, contre un partenaire MIT — un second KDC de la même image où le banc pose
`krbtgt/TRUST@BETA` par `kadmin.local` : ticket de service en AES256 aux kvno 1 puis 2, kvno 3 refusé, `out`/`both`/partenaire =
realm/`*.GRAAL`/label vide/précédent faux/6 confiances refusés), `KdcKeysTest#trustKeysOfTheRealKdc` (clés de `krbtgt/REALM@PARTENAIRE` exportées
de la vraie image = string2key du mot de passe de `KdcKeys.trustPassword`, kvno 1 et 2), `dev/smoke/kerberos-k0/confiance-docker.sh`
(Samba AD 4.20.6 : sens `in` en AES256, renvoi RC4 de l'AD refusé par ce KDC, sens `out` refusé par Samba), `KdcKeysTest`,
`KdcPkinitTest` (`kinit -X X509_user_identity` avec un certificat de `KdcPkinit` contre la vraie image : TGT de 8 h non
renouvelable ; refus d'un certificat expiré — par le client MIT, avant l'envoi —, d'une autre autorité — par le KDC —,
d'un SAN d'un autre principal, d'un certificat pour un principal de run, de tout mot de passe sur un principal `sso` ;
`reduce256` du script = `BigInteger.mod(n)` sur 46 valeurs), `ManagedKdcK3dLiveTest`, et
`dev/smoke/kdc-gere-bout-en-bout.sh` (24/24 par l'API publique sur k3d, 2026-11-08 ; avant PKINIT).
