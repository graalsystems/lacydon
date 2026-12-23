# kdc — managed Kerberos KDC per tenant

Image of a tenant's MIT KDC ([ADR 0114](../../docs/adr/0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md),
lots KG1, KG2a and KG3). graal-api deploys it in the namespace of the tenant's trusted private infrastructure
(`GRAAL_KERBEROS_KDC_IMAGE`, chart `api.kerberosKdc.image`).

| Point | Value |
|---|---|
| Base | Alpine 3.21, MIT krb5 1.21.3, non-root, read-only rootfs |
| State | none: the database is rebuilt in memory at each startup from the root key (`/etc/graal-kdc/root`) and the `GRAAL_KDC_PRINCIPALS` list |
| Derivation | `HMAC-SHA256(root, "graal-kdc/v1|" + info)` in hexadecimal; the same as `KdcKeys` on the graal-api side |
| Encryption | AES256 and AES128 only |
| Port | 8888 (TCP and UDP), 88 through the Service |
| Administration | neither `kadmind` nor `kpasswd`: the database only changes through a new pod template |
| Principals | `GRAAL_KDC_PRINCIPALS` = `nom:kvno` (derived password) or `nom:kvno:sso` (user: **no key**, `-nokey`, pre-authentication required, 8 h at most, never renewable; refused without PKINIT); any other third field is refused at startup |
| Trusts (lot KG3) | `GRAAL_KDC_TRUSTS` = `PARTNER:in:kvno` or `PARTNER:in:kvno:kvno-1` (5 at most): the KDC creates `krbtgt/REALM@PARTNER` (the principals of the customer's AD obtain tickets for this realm's services), password **derived** `secret("trust\|REALM\|PARTNER\|kvno")`, default MIT salt, AES only; with `:kvno-1`, the previous key stays (rotation without interruption, `cpw -keepold`). The KDC's `[capaths]`: `PARTNER = { REALM = . }` (a partner client comes directly; a client from another realm — child domain of a forest — falls back to the hierarchical path and can transit through the partner: services then see `x@<son realm>`, their `auth_to_local` must anchor exactly `@PARTNER`). Partner: uppercase DNS labels, ≤ 63 characters, never `GRAAL`/`*.GRAAL` or the realm. `out`/`both`, a previous one ≠ kvno − 1, a sixth trust: refused at startup (code 2). Never an outgoing `krbtgt`; `GRAAL_KDC_PRINCIPALS` still refuses `krbtgt*`. The KDC never talks to the partner |
| PKINIT (lot KG2a) | `GRAAL_KDC_PKINIT=1`; plugin `krb5-pkinit=1.21.3-r0` (`/usr/lib/krb5/plugins/preauth/pkinit.so`). KDC authority and key **derived from the root key in the pod** (`scalar = secret("pkinit-ca\|REALM")` / `secret("pkinit-kdc\|REALM")` mod n of P-256, key built with `openssl asn1parse`, certificates with `openssl ca`, from 2026-01-01 to 9999-12-31): the Secret still carries ONLY the root key. `pkinit_identity`, `pkinit_anchors`, `pkinit_indicator = graal-sso`, without CRL, EKU `id-pkinit-KPClientAuth` required, no UPN; the authority's key is erased as soon as the KDC certificate is signed; a non-`sso` principal refuses any certificate (`pkinit_cert_match` impossible). graal-api computes the same authority (`KdcPkinit`) and signs the 5-minute user certificates |
| User ticket lifetime (DK1 review, 2026-12-06) | `GRAAL_KDC_USER_MAXLIFE` = `<n>m` or `<n>h`, from 5 min to 10 h (the realm's `max_life`); absent: `8h` (the previous default). Carries `-maxlife` of `sso` principals only (never renewable); run and service principals keep the realm's lifetime. Any other value stops the startup (code 2). graal-api sets it (`graal.kerberos.kdc.user-max-life`) only if it differs from 8 h. A TGT issued before a revocation serves until its end: that is the real delay of a revocation (1 h recommended). `smoke.sh`: default 8 h, `1h` applied to `alice` and not to `run/p1`, `11h`/`4m`/`90s`/`0h`/`abc` refused |

Proofs: `smoke.sh` (PSA restricted, 16/16 on 2026-11-08 including 8 for PKINIT and the `sso` format; **30/30 on 2026-11-09**
with the 14 trust checks, against an MIT partner — a second KDC of the same image where the bench creates
`krbtgt/TRUST@BETA` with `kadmin.local`: AES256 service ticket at kvno 1 then 2, kvno 3 refused, `out`/`both`/partner =
realm/`*.GRAAL`/empty label/wrong previous/6 trusts refused), `KdcKeysTest#trustKeysOfTheRealKdc` (keys of `krbtgt/REALM@PARTNER` exported
from the real image = string2key of the password from `KdcKeys.trustPassword`, kvno 1 and 2), `dev/smoke/kerberos-k0/confiance-docker.sh`
(Samba AD 4.20.6: `in` direction in AES256, the AD's RC4 referral refused by this KDC, `out` direction refused by Samba), `KdcKeysTest`,
`KdcPkinitTest` (`kinit -X X509_user_identity` with a certificate from `KdcPkinit` against the real image: 8 h non-renewable
TGT; refusal of an expired certificate — by the MIT client, before sending —, of another authority — by the KDC —,
of a SAN of another principal, of a certificate for a run principal, of any password on an `sso` principal;
the script's `reduce256` = `BigInteger.mod(n)` on 46 values), `ManagedKdcK3dLiveTest`, and
`dev/smoke/kdc-gere-bout-en-bout.sh` (24/24 through the public API on k3d, 2026-11-08; before PKINIT).
