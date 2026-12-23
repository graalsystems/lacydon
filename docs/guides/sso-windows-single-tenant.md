# Windows SSO on a single-tenant installation: Keycloak federated to AD through Kerberos (SPNEGO)

**Date**: 2026-11-25, updated on 2026-11-26 (test bench and chart setting), 2026-11-27 (LDAP + Kerberos federation, `graal kinit`) and 2026-11-28 (LDAPS authority through the `global.graal.truststore` setting) · **Lot**: K7 of [ADR 0114](../adr/0114-kerberos-the-customer-kdc-or-one-managed-kdc-per-customer.md) (decision 7, option E-b of `design/kerberos.md` §3.3) · **Audience**: the operator of a graal installation on their own servers ([`INSTALL.md`](../../INSTALL.md)) and the administrator of their Active Directory

> **What is proven (2026-11-26)**: the end-to-end SPNEGO journey **against a Samba AD 4.20.6**, in Docker, with the Keycloak 26.7.5 image pinned by the chart, the keytab and the `krb5.conf` set at the paths and permissions of the enabled chart: an MIT workstation with a ticket gets in without a password, a workstation without a ticket receives the form. Command: `dev/smoke/sso-spnego.sh` (11 checks green in 67 s, §8). The rendering of the chart's `global.graal.kerberos` setting is checked by `deploy/check-charts.sh` (13th layer).
>
> **Since 2026-11-27**: **LDAP + Kerberos** federation ("Active Directory" provider over **LDAPS**, bind account, users **imported** with address, first name and last name, Kerberos authentication of the provider), its full and "changed" synchronizations, an account disabled in AD, and **`graal kinit` after SPNEGO sign-in** (device flow of `graal login` approved in the SPNEGO session, TGT from the managed KDC through PKINIT). Command: `dev/smoke/sso-spnego.sh --ldap --kinit` (**26 checks green**, two passes in a row, 163 s and 137 s, §8). graal-api is replaced there by the CLI's fake one (`web/apps/cli/test/support/fake-api.ts`), §9.
>
> **What is not**: a **Windows Server** Active Directory (`ktpass`, SPN, policies), Entra ID and ADFS (see the [SaaS guide](sso-windows-saas.md)), a **real browser** (Edge, Chrome, Firefox: the test bench plays `curl`), the chart enabled in a **cluster** (Kubernetes, OpenShift), **Keycloak's** TLS (the test bench is in HTTP; LDAPS to AD, on the other hand, is run), the `global.graal.truststore` setting in a cluster (rendering checked and run in Docker only, §5.2), `graal kinit` against the **real** graal-api and a deployed managed KDC (§9), sign-in with the **AD password** at the form (§5.2). Each untried point carries the mention "not verified".

## 1. When to use it

Keycloak's Kerberos federation is only allowed if **the installation's Keycloak serves a single organization** (ADR 0114, decision 7). Why not in SaaS: the keytab is designated by a path on Keycloak's disk and the `krb5.conf` is that of the JVM, a singleton shared by all realms; this would put the keytabs of several customers in one process (`design/kerberos.md` §3.3, E-b). graal's dev and prod values (the SaaS) do not enable it.

With a SaaS or an existing IdP (ADFS, Entra ID…), follow the [SaaS guide](sso-windows-saas.md) instead.

## 2. What Keycloak can do (26.7.5 documentation, and what the test bench measured of it)

According to the administration guide of the version pinned by the chart (derived Keycloak image 26.7.5, `deploy/keycloak/values.yaml`), consulted on 2026-11-25 (https://www.keycloak.org/docs/26.7.5/server_admin/index.html, Kerberos section), and the test bench of 2026-11-26:

- The **Kerberos** step of the browser flow is **disabled by default**; it is set to *alternative* or *required*. **Measured**: creating a Kerberos provider in a new realm switches it to *alternative* on its own (the test bench reads `ALTERNATIVE` right after creation).
- Without a ticket, Keycloak answers **401** with `WWW-Authenticate: Negotiate` and a small "Kerberos Unsupported" page that submits itself (JavaScript) and leads to the sign-in **form**. **Measured** on the test bench (the page is submitted as the browser would: 200 and the `kc-form-login` form).
- Two routes: a **Kerberos** provider (User Federation → Add provider → Kerberos), which only imports the simple information of the principal; or an **LDAP** provider with the **Allow Kerberos authentication** option, which also gives the directory attributes. For an AD, the second is the most useful. **Both are run on the test bench** (Kerberos only on 2026-11-26, LDAP + Kerberos on 2026-11-27, §5.2). **Measured** with the Kerberos provider alone: the token carries an address built from the principal (`alice@ad.sso.test`, the realm in lowercase), neither first name nor last name; with LDAP, `email`, `given_name` and `family_name` are those of AD (`mail`, `givenName`, `sn`).
- With the Kerberos provider alone, Keycloak 26 creates the user at their first sign-in (name = part of the principal before `@`, **lowercased**: `Bob.Martin@AD.SSO.TEST` gives `bob.martin`, measured), attribute `KERBEROS_PRINCIPAL` = the principal, **no credential** (password) in the database. The *Verify Profile* required action of Keycloak 26's user profile would ask at this first sign-in for an address and a name that this provider does not supply: the test bench switches it off in its test realm. **With LDAP, it stays on and does not get in the way** (measured on 2026-11-27: 302 with a code right at SPNEGO sign-in, 0 required actions on imported users): the attributes come from the directory.
- The service principal has the form `HTTP/<Keycloak host>@<REALM>`, exported into a keytab readable by the Keycloak process.
- On Linux, the JVM reads `/etc/krb5.conf` (realm and `[domain_realm]`). That is where the chart mounts it.
- Troubleshooting: the provider's *Debug* flag, TRACE log of `org.keycloak`, properties `-Dsun.security.krb5.debug=true` and `-Dsun.security.spnego.debug=true`.
- The documentation also describes credential delegation (`gss delegation credential`). It flags it as having heavy security consequences and to be reserved to HTTPS; **do not enable it**. The Kerberos design file considers it deprecated (source of 2026-11-07, Keycloak 26.8); the 26.7.5 page consulted does not say "deprecated": to be reconfirmed.

The Keycloak documentation does not cover `ktpass` (Windows): see Microsoft's.

## 3. On the Active Directory side (domain administrator)

**Not verified on a Windows AD**; run against Samba AD 4.20.6 (`samba-tool`, test bench §8). To be done with the Microsoft documentation.

1. A dedicated service account for Keycloak, without an expiring password (on the test bench: `kc-http`).
2. The SPN `HTTP/<identity host>` (the exact name of the chart's `hostname`, for example `identity.graal.example.com`) registered **on this account only**. Two accounts carrying the same SPN make authentication fail. On the test bench, the account also carries the UPN `HTTP/<host>@REALM` (without which the keytab exported by `samba-tool` does not carry that principal).
3. A keytab of this principal, with **AES** encryption types (AD has only issued AES by default for service tickets since 2026-04-14, CVE-2026-20833: `design/kerberos.md` §9 no. 7). Samba: `samba-tool domain exportkeytab <file> --principal=HTTP/<host>@<REALM>` (run: AES256 + AES128, without RC4); Windows: `ktpass`, for which you follow the Microsoft documentation (not verified).
4. Keep the keytab out of git and out of emails: it is worth the password of the service account for this service. It is handed to the operator through the channel you reserve for secrets.

## 4. On the operator side: enabling `global.graal.kerberos` in the `deploy/keycloak` chart

Since 2026-11-26, the chart has a **dedicated setting**, off by default. When on, it **adds** two mounts to those of the chart (the `admin` realm and the theme remain: no more need to copy `extraVolumes` / `extraVolumeMounts`). When off, the rendering is byte-for-byte identical to before (measured on 2026-11-26 on the dev, prod, vanilla, OpenShift and default values: empty `diff`).

### 4.1 The Secret you create (never in git)

Rule 4 of the repository forbids `deploy/` from creating a Secret: the keytab is **your** Secret, in Keycloak's namespace.

```sh
kubectl -n graal create secret generic graal-keycloak-kerberos \
  --from-file=http.keytab=./http.keytab
```

### 4.2 The values

Complete example, to stack on top of your profile: [`deploy/keycloak/values-kerberos.example.yaml`](../../deploy/keycloak/values-kerberos.example.yaml).

```sh
helm upgrade --install graal-keycloak deploy/keycloak --namespace graal \
  -f deploy/keycloak/values-vanilla.example.yaml -f values-kerberos.yaml   # your copy of the example
```

| Key (`global.graal.kerberos.`) | Default | Role |
|---|---|---|
| `enabled` | `false` | turns the setting on |
| `keytabSecretName` | `""` | the Secret of §4.1; **required** when on (RFC 1123 name), otherwise rendering fails saying so |
| `keytabKey` | `http.keytab` | the Secret's key; it becomes the file name |
| `krb5Conf` | `""` | the content of `krb5.conf`: the chart renders the ConfigMap `graal-keycloak-krb5` (no secret in it) |
| `krb5ConfigMapName`, `krb5ConfigMapKey` | `""`, `krb5.conf` | OR your ConfigMap; exactly one of the two sources, otherwise rendering fails |

What the chart then sets:

| Object | Where | Permissions |
|---|---|---|
| keytab (your Secret, the single key `keytabKey`) | `/opt/keycloak/kerberos/<keytabKey>` | `defaultMode: 0440`, read-only; readable by GID 0 (the primary GID of the image's uid 1000, the chart sets no `fsGroup`) or, on OpenShift, by the namespace's `fsGroup` |
| `krb5.conf` | `/etc/krb5.conf` (`subPath`) | read-only |

The path to enter in the Keycloak provider (§5) is therefore `/opt/keycloak/kerberos/http.keytab`.

Minimal `krb5.conf` (that of the example; on the test bench, the same form with `AD.SSO.TEST`, run):

```ini
[libdefaults]
  default_realm = CORP.EXAMPLE.COM
  dns_lookup_kdc = false
  dns_canonicalize_hostname = false
  rdns = false
  permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96
[realms]
  CORP.EXAMPLE.COM = {
    kdc = dc1.corp.example.com
    kdc = dc2.corp.example.com
  }
[domain_realm]
  .corp.example.com = CORP.EXAMPLE.COM
  corp.example.com = CORP.EXAMPLE.COM
```

(`permitted_enctypes`, `dns_canonicalize_hostname` and `[domain_realm]`: MIT krb5 `krb5.conf`, `design/kerberos.md` §9 no. 7.)

If you replace `keycloakx.extraVolumes`, `extraVolumeMounts` or `extraEnv` yourself in an overlay, you replace the whole string, Kerberos mounts and `global.graal.truststore` authorities (§5.2) included: copy the version from the chart you deploy. For the LDAPS authority, this has no longer been necessary since 2026-11-28.

### 4.3 What was checked, and what was not

| Point | State |
|---|---|
| Rendering when off: dev, prod, vanilla, OpenShift, default | **byte-for-byte identical** before and after the setting (2026-11-26, `diff` of `helm template`) |
| Rendering when on: `deploy/check-charts.sh`, 13th layer (vanilla + example; `krb5.conf` rendered then supplied) | **green on 2026-11-26**: kubeconform, admission rules, keytab and `krb5.conf` mounted IN ADDITION to the realm and the theme, no Secret rendered; guards (Secret missing, `krb5.conf` missing, two sources, invalid name) that refuse rendering |
| Reading of the keytab by the process, uid 1000 / GID 0, file 0440 `root:root` (the Docker equivalent of the Secret mounted without `fsGroup`) | **measured on the test bench** (Docker, 2026-11-26); in a Kubernetes cluster or under OpenShift (`restricted-v2`, namespace `fsGroup`): **not verified** |
| Reload after a keytab or `krb5.conf` change | Keycloak rereads neither one (and the `subPath` does not follow the ConfigMap): restart the StatefulSet. **Not verified** |
| High availability (2 replicas, `INSTALL.md` §9) | both replicas mount the same Secret, and the same SPN serves behind the ingress. **Not verified** |

## 5. Configure Keycloak (realm administration console)

On a single-tenant installation, the operator accesses `/admin` (the chart exposes it: `ingress.paths`, `values.yaml`). In the realm that serves the users, User Federation → Add provider → **Kerberos** (§5.1) or **LDAP** with *Allow Kerberos authentication* (§5.2, recommended for an AD).

### 5.1 Kerberos provider alone

The fields, as the test bench sets them through the administration API (`kcadm.sh create components`, Keycloak 26.7.5; configuration names read in the image's `KerberosConstants`):

| Console field | Configuration key | Value |
|---|---|---|
| Kerberos realm | `kerberosRealm` | `CORP.EXAMPLE.COM` |
| Server principal | `serverPrincipal` | `HTTP/<hostname du chart>@CORP.EXAMPLE.COM` |
| KeyTab | `keyTab` | `/opt/keycloak/kerberos/http.keytab` |
| Allow password authentication | `allowPasswordAuthentication` | `false` (otherwise the form also checks the Kerberos password against AD) |
| Update first login | `updateProfileFirstLogin` | `false` |

Then check that the Kerberos step of the browser flow is *alternative* (Authentication → browser): creating the provider switched it there on the test bench. The exact label of the console fields: **not verified** (the test bench goes through the API, not the screen).

### 5.2 "Active Directory" LDAP provider with Kerberos authentication (run on 2026-11-27)

User Federation → Add provider → **LDAP**, *Vendor* **Active Directory**. The values the test bench sets through the administration API (Keycloak 26.7.5, keys of `LDAPConstants` and `KerberosConstants`, `dev/smoke/sso-spnego.sh --ldap`); the label of the console fields: **not verified**.

| Configuration key | Value on the test bench | Why |
|---|---|---|
| `vendor` | `ad` | creates the AD mappers, including "MSAD account controls" (disabled account, below) |
| `connectionUrl` | `ldaps://dc.corp.example.com:636` | **LDAPS**: AD refuses plaintext simple bind (measured on Samba 4.20.6: `BindSimple: Transport encryption required`, default setting `ldap server require strong auth`); a hardened Windows AD (LDAP signing, channel binding) does the same: not verified |
| `useTruststoreSpi` | `always` | the AD certificate is verified by Keycloak's truststore: the AD's authority must be in it (below) |
| `authType`, `bindDn`, `bindCredential` | `simple`, `CN=<bind account>,CN=Users,DC=corp,…`, its password | a **dedicated** account, read-only, without expiry; the password is entered in the console (or through the API: the administration API then returns it masked, `**********`, measured) and stored in Keycloak's database |
| `usersDn`, `searchScope` | `CN=Users,DC=corp,…`, `1` (one level) or `2` (subtree) | where your accounts are |
| `usernameLDAPAttribute` | `sAMAccountName` | the Windows logon name; Keycloak **lowercases** it (`Bob.Martin` → `bob.martin`, measured) |
| `rdnLDAPAttribute`, `uuidLDAPAttribute`, `userObjectClasses` | `cn`, `objectGUID`, `person, organizationalPerson, user` | AD values |
| `customUserSearchFilter` | `(memberOf=CN=graal-users,CN=Users,DC=corp,…)` | limits the import to a group: on the test bench, neither `Administrator`, nor the `HTTP/` service account, nor the bind account are imported (measured: 2 users in the database, those of the group) |
| `editMode`, `importEnabled`, `syncRegistrations`, `trustEmail` | `READ_ONLY`, `true`, `false`, `true` | read-only; imported users; AD's address considered verified |
| `fullSyncPeriod`, `changedSyncPeriod` | `-1`, `-1` on the test bench | periodic synchronizations **off** on the test bench (launched by hand); in operation, a period (for example 86400 and 900 s): not verified |
| `allowKerberosAuthentication`, `kerberosRealm`, `serverPrincipal`, `keyTab` | `true`, `CORP.EXAMPLE.COM`, `HTTP/<hostname du chart>@CORP.EXAMPLE.COM`, `/opt/keycloak/kerberos/http.keytab` | SPNEGO authentication, with the chart's keytab (§4) |
| `useKerberosForPasswordAuthentication` | `false` | any password from the form is checked by an LDAP bind, not by an AS-REQ |
| `krbPrincipalAttribute` | `userPrincipalName` | link between the ticket's principal and the AD entry; measured: `alice@AD.SSO.TEST` (ticket) finds `alice@ad.sso.test` (UPN, lowercase suffix) |

Measured on the test bench (Samba AD 4.20.6, 2026-11-27):

- **The first name**: with `sAMAccountName` as the username, Keycloak creates, when the provider is created, a "full name" mapper (`cn` → first **and** last name) instead of the first name. With a `cn` equal to the account name (`alice`), the first name would be wrong. The test bench **deletes** it and adds a `user-attribute-ldap-mapper` mapper `givenName` → `firstName` (read-only, *Always read value from LDAP*). The `sn` → `lastName` and `mail` → `email` mappers are created automatically.
- **Import**: a full synchronization imports the accounts of the filter **before any sign-in** (attributes, `KERBEROS_PRINCIPAL` = the UPN, 0 required actions). An account created in AD afterwards appears after a "changed" synchronization (`Sync changed users`), including an accented name (`Éloïse.Roux`, UTF-8 principal: SPNEGO sign-in green). Beware: a user **search** in the console (or `GET /users`) also imports along the way the AD accounts that match it; only `GET /users/count` does not query the directory.
- **Account disabled in AD**: AD refuses any new TGT (`Client's credentials have been revoked`), and Keycloak refuses **without waiting for a synchronization** a ticket obtained BEFORE the deactivation (form, no code): the "MSAD account controls" mapper reads `userAccountControl` at each sign-in (*Always read enabled value from LDAP*, default). After a synchronization, the user is `enabled=false` in Keycloak.
- **Credentials**: no credential is stored by Keycloak; each imported user carries a **federated** `password` credential: a password entered in the form is checked by a bind to AD. A workstation without a ticket therefore falls back to a form that accepts the Windows password; this journey is **not run** (the test bench's passwords are drawn in the DC and never known): not verified.

**The LDAPS certificate authority in Keycloak: the `global.graal.truststore` setting (since 2026-11-28)**. With `useTruststoreSpi: always`, Keycloak verifies the AD certificate through its truststore: the AD's (public) authority must be in it. The `deploy/keycloak` chart has a dedicated setting, off by default, that puts it there without touching `extraEnv`, `extraVolumes` or `extraVolumeMounts` (the realm, the theme and Kerberos stay mounted). Example: [`deploy/keycloak/values-truststore.example.yaml`](../../deploy/keycloak/values-truststore.example.yaml).

```sh
# the authority exported from AD (public), in PEM
helm upgrade --install graal-keycloak deploy/keycloak --namespace graal \
  -f deploy/keycloak/values-vanilla.example.yaml -f values-kerberos.yaml \
  --set global.graal.truststore.enabled=true \
  --set-file 'global.graal.truststore.certificates.ad-ca\.pem=./ad-ca.pem'
```

| Key (`global.graal.truststore.`) | Default | Role |
|---|---|---|
| `enabled` | `false` | turns the setting on |
| `certificates` | `{}` | file name → PEM certificate(s): the chart renders the ConfigMap `graal-keycloak-truststore` (public certificates; a private key is refused at rendering) |
| `configMapName` | `""` | OR your ConfigMap (corporate bundle, trust-manager…), with `keys` |
| `secretName` | `""` | OR your Secret (e.g. the `ca.crt` of a TLS Secret), with `keys`; only the cited keys are mounted, a `*.key` key is refused; never rendered by the chart |
| `keys` | `[]` | the keys of `configMapName` / `secretName`; each becomes `/opt/keycloak/truststores/<key>` |
| `additionalPaths` | `[]` | absolute paths added at the end of `KC_TRUSTSTORE_PATHS` (a store mounted elsewhere by you) |

Exactly one source when `enabled`, otherwise rendering fails saying so (likewise for a non-RFC 1123 object name, a missing, invalid or duplicate key, a PEM that is not one, a relative path). What the chart then sets: the `graal-truststore` volume (0444, only the cited keys) mounted **read-only** on `/opt/keycloak/truststores`, and **one** variable `KC_TRUSTSTORE_PATHS` that cites each of these files (then `additionalPaths`). A file without a `.p12` / `.pfx` / `.pkcs12` extension is read as PEM and can carry a chain. Keycloak 26.7.5 **adds** on its own to this list the JVM's store, the ServiceAccount CA if it is mounted (`truststore-kubernetes-enabled`; the chart does not mount it) and `conf/truststores` if it is not empty: nothing it did is replaced (read in `KeycloakRecorder.configureTruststore` and `TruststoreBuilder` of the chart's image, 2026-11-28). Keycloak only rereads its store at startup: restart the StatefulSet after an authority change.

| Point | State |
|---|---|
| Rendering when off: dev, prod, vanilla, OpenShift, k3d, Kerberos on, defaults | **byte-for-byte identical** before and after the setting (2026-11-28, `cmp` of `helm template`) |
| Rendering when on: `deploy/check-charts.sh`, 14th layer (certificates rendered with Kerberos; ConfigMap supplied; Secret supplied under OpenShift) | **green on 2026-11-28**: kubeconform, admission rules, read-only mount IN ADDITION to the realm, theme and Kerberos, exact `KC_TRUSTSTORE_PATHS`, no Secret rendered; thirteen explicit refusals |
| LDAPS to AD with the authority set BY THE CHART'S RENDERING | **measured on the test bench** (Docker, 2026-11-28): `sso-spnego.sh --ldap` renders the chart enabled with the DC's authority, puts the content of the rendered ConfigMap under the rendered mount (0444 `root:root`) and the rendered value of `KC_TRUSTSTORE_PATHS`; LDAPS "Test authentication" green. In a Kubernetes or OpenShift cluster: **not verified** |

This gesture does **not** go through graal's `POST /identity-providers`: the API knows `ldap` and `active-directory` (read-only federation, users imported at first sign-in), but **not** the Kerberos option nor the browser flow. The `kerberos` IdP type planned by the design file (§7, K7) does not exist. Keep this in mind: for the `admin` realm, the value of the chart's realm file is applied to the live realm every two minutes (comment in `values.yaml`, ADR 0034), and the browser flow of a tenant realm is set by graal when the MFA policy is used (`KeycloakMfaPolicyAdapter`). A Kerberos setting made by hand in one of these realms can therefore be overwritten: **not verified** (the test bench uses a test realm that graal does not manage); check it after a chart update or an MFA policy change.

## 6. Browsers

The browser only sends a ticket to sites it deems "trusted" for SPNEGO, and the host name must be the SPN's name (not an IP address). The test bench plays `curl` (MIT 1.20 GSS-API): `--anyauth` replays a browser's sequence (bare request, 401 `Negotiate`, then the ticket), `--negotiate` sends the ticket from the first request; **no real browser was played**.

| Browser | Setting | Source |
|---|---|---|
| Firefox | `network.negotiate-auth.trusted-uris` = the identity host | Keycloak 26.7.5 documentation, consulted on 2026-11-25; **not verified** here |
| Edge, Chrome | `AuthServerAllowlist` list (group policy) or Windows intranet zone | the Keycloak page consulted does not say so (it only says that Edge and Internet Explorer work without change in a Windows domain); **not verified** here, see the browser vendor's documentation |

Workstation outside the domain, or unconfigured browser: Keycloak displays its normal form (§2, measured with `curl`).

## 7. Risks

| Risk | What it changes | Mitigation |
|---|---|---|
| **Keycloak's keytab** | Whoever reads it can impersonate the `HTTP/<host>` service with AD, and decrypt the tickets presented to this service. | Secret with strict permissions, `get` access limited by RBAC, never in git nor in values (`gitleaks` blocks; the chart only takes a Secret NAME), service account without logon right, rotation at every departure of an administrator. A customer who already has a vault keeps the reference copy there. |
| **TLS** | SPNEGO does not protect the channel: the session token and the rest of the journey go through the ingress's HTTPS. Without valid TLS, a browser may refuse, and tokens travel in clear. The test bench is in HTTP: not verified in HTTPS. | `ingress.tls.enabled: true`; host name identical to that of the SPN and of the certificate. Do not enable credential delegation (§2). |
| **Clock** | Kerberos refuses a ticket if the clock skew exceeds the domain's tolerance (5 minutes by default in MIT krb5 and in AD, not rechecked today). | NTP on the nodes that carry Keycloak; monitor the skew with the domain controllers. |
| **JVM singleton** | The `krb5.conf` is global to Keycloak's JVM (`design/kerberos.md` §9 no. 8). | A single domain per installation: that is the reason for single-tenant. |
| **Encryption** | RC4 is no longer issued by default (§3). | Keytab in AES (the test bench refuses a keytab that carries RC4). |
| **Name case** | Keycloak lowercases the name (`Bob.Martin` → `bob.martin`, measured); a `run/` or `graal kinit` principal of a managed KDC derives from that name (§9), not from the AD UPN. | Know it before reconciling AD and graal audit logs. |
| **LDAP bind account** | Its password opens reading of the directory (accounts, groups, attributes); it is stored in Keycloak's database. | Dedicated, read-only account, limited to the necessary units, long password changed at every departure of an administrator; LDAPS only (§5.2). |
| **Windows password at the form** | With LDAP, the fallback form checks the AD password (federated credential, §5.2): it travels to Keycloak. | Ingress TLS mandatory; AD lockout policy. Not run on the test bench. |
| **AD outage** | Fallback to the form (§2); if the LDAP provider fails, these accounts do not get in. | Several domain controllers in `krb5.conf`. Not verified. |

## 8. Verify

**On the test bench, without a cluster (Docker only, 2026-11-26)**: `dev/smoke/sso-spnego.sh` — a disposable Samba AD 4.20.6 DC, Keycloak 26.7.5 at the chart's image (`registry.example.com/graal-runtime/keycloak@sha256:a3d6d851…`), a MIT 1.20 + curl workstation. **11 green in 67 s**, two runs in a row: the enabled chart re-read; `HTTP/keycloak.ad.sso.test@AD.SSO.TEST` keytab exported (AES256 + AES128, no RC4, temporary 0600 file, never displayed); read by Keycloak under uid 1000 / GID 0 at 0440 `root:root`; `kinit alice` then `curl --anyauth` on `…/protocol/openid-connect/auth` → 401 `Negotiate` then 302 with a code, session opened, `HTTP/` ticket on the workstation, code exchanged (PKCE) → `preferred_username` = `alice`; `curl --negotiate` → 302 without a 401; alice linked to the federation, 0 credentials in the database; **control without a ticket** → 401, "Kerberos Unsupported" page, then form, no code; `Bob.Martin` → `bob.martin`; `KerberosUserSso.normalise` returns `alice` and `bob.martin` (§9). Everything is removed on exit (`trap`).

**LDAP + Kerberos federation and `graal kinit`, on the test bench (Docker only, 2026-11-27)**: `dev/smoke/sso-spnego.sh --ldap --kinit` — **26 green**, two runs in a row (**163 s then 137 s**): same DC, same Keycloak 26.7.5 at the chart's image; bind account `kc-ldap` (password drawn by the test bench, 0600 file, passed to the DC and to Keycloak through stdin, never displayed), group `graal-users`, `mail` / `givenName` / `sn`; the DC's LDAPS authority in `KC_TRUSTSTORE_PATHS`; "Active Directory" LDAP provider over `ldaps://`, password masked by the API; "Test authentication": LDAPS accepted, **plain LDAP refused by the AD**; "full name" mapper replaced by `givenName`; full synchronization → 2 imported (alice Alice Durand, bob.martin Bob Martin), 0 credentials in the database; `kinit alice` + `curl --anyauth` → 401 then 302 with a code, **Verify Profile enabled with no effect**, token: `preferred_username` `alice`, `email` `alice@ad.sso.test`, `given_name` `Alice`, `family_name` `Durand`; `curl --negotiate`; control without a ticket → form; `Bob.Martin` → `bob.martin`, Bob, Martin; **`Éloïse.Roux` created in the AD afterwards**: absent (2 in the database), "changed" synchronization → imported (3 in the database), SPNEGO sign-in → `éloïse.roux`, `Éloïse`; **`Bob.Martin` disabled in the AD**: new TGT refused by the AD, old ticket refused by Keycloak without synchronization, `enabled=false` after it; `KerberosUserSso.normalise`: `éloïse.roux` → `eloise.roux`; then `graal kinit` for alice and Éloïse (§9). `--ldap` alone: the same checks without `graal kinit`, **15 green in 112 s**; `--kinit` alone (Kerberos federation): **22 green in 93 s** (alice and bob.martin). Without options: **11 green in 70 s** on 2026-11-27 (unchanged). **On 2026-11-28**, the LDAPS authority set from the rendering of the `global.graal.truststore` setting (one more check): `--ldap` **16 green in 112 s**, `--ldap --kinit` **27 green in 138 s**. Everything is removed on exit (`trap`), verified: no container or directory left.

**On your installation (not run)**, in order: (1) `curl -I https://<identity host>/realms/<realm>/` answers 200; (2) from a domain workstation: `kinit <you>` (or the Windows session), then `curl --negotiate -u : -s -o /dev/null -D - "https://<identity host>/realms/<realm>/protocol/openid-connect/auth?client_id=<client>&response_type=code&scope=openid&redirect_uri=<declared uri>"` must return a **302** to the URI with a `code=` (with `--anyauth`: first a 401 `Negotiate`); (3) in the workstation's browser: graal console opened without a form; (4) from a workstation outside the domain: form; (5) on failure, enable the logs of §2 and read the Keycloak log.

## 9. And `graal kinit`?

The `preferred_username` that Keycloak issues is the one `graal kinit` reads to name a user's principal on a KDC **managed** by graal (lot KG2, `KerberosUserSso#normalise` rule, detailed in the [SaaS guide](sso-windows-saas.md) §5). Measured on the test bench (the real class, compiled from `backend/`): `alice` → `alice`, `bob.martin` → `bob.martin`, hence `alice@<managed KDC REALM>` and `bob.martin@<managed KDC REALM>`; a `preferred_username` that was the full principal (`alice@AD.SSO.TEST`) would give `alice-ad.sso.test`. **Run on 2026-11-27 behind this Keycloak** (`dev/smoke/sso-spnego.sh --ldap --kinit`): a Node 24 + MIT 1.20 + `krb5-pkinit` workstation (`dev/smoke/sso-spnego/poste-cli.Dockerfile`, uid 1000, read-only rootfs) opens the AD user's session (`kinit` by keytab), runs `graal login` (client `graal-cli` set up like `CliClient`, device flow), and **approves the device in its SPNEGO session**: `curl --negotiate` on Keycloak's verification page, **no password form**, `graal-cli` consent screen accepted, "Device Login Successful". The `graal-cli` token carries `preferred_username`, `email`, `given_name`, `family_name` from the AD. `graal kinit` then obtains from the managed KDC (real `runtime-images/kdc` image, PKINIT) the TGT `alice@MANAGED.GRAAL.TEST` and, for `Éloïse.Roux`, **`eloise.roux@MANAGED.GRAAL.TEST`** (= `KerberosUserSso.normalise("éloïse.roux")`, the Java class compiled from `backend/`; the KDC knows only this name), then `kvno` of a service of the managed realm = 1; the AD cache stays separate; `graal kdestroy` and `graal logout` clean up. **What is not the product**: graal-api is replaced by `web/apps/cli/test/support/fake-api.ts` (token verified by the `userinfo` of the real Keycloak, principal derived from `preferred_username` by a port of `normalise`, certificate signed like `KdcPkinit`) and the `sso` principal is declared in advance in the KDC; `graal kinit` against the real graal-api, a deployed managed KDC and this federated Keycloak: **not verified**.

## 10. Sources

| Fact | Source | Consulted |
|---|---|---|
| Kerberos bridge, SPNEGO flow disabled by default, Kerberos / LDAP provider, `HTTP/…` principal, `/etc/krb5.conf`, Firefox `trusted-uris`, delegation, troubleshooting | https://www.keycloak.org/docs/26.7.5/server_admin/index.html (Configuring authentication → Kerberos) | 2026-11-25 |
| Same feature, Keycloak 26.8, delegation deprecated, keytab by disk path | https://raw.githubusercontent.com/keycloak/keycloak/main/docs/documentation/server_admin/topics/authentication/kerberos.adoc (via `design/kerberos.md` §9 no. 1) | 2026-11-07 |
| Provider configuration keys (`kerberosRealm`, `serverPrincipal`, `keyTab`, `allowPasswordAuthentication`, `updateProfileFirstLogin`) | `org.keycloak.common.constants.KerberosConstants`, jar `keycloak-common-26.7.5` from the chart's image | 2026-11-26 |
| Kerberos step switched to *alternative* when the provider is created; "Kerberos Unsupported" page; lowercase name; 0 credentials | test bench `dev/smoke/sso-spnego.sh` | 2026-11-26 |
| AES only by default, CVE-2026-20833 | `design/kerberos.md` §9 no. 7 (Microsoft page) | 2026-11-07 |
| `sun.security.krb5.Config` singleton | `design/kerberos.md` §9 no. 8 | 2026-11-07 |
| Chart values (`global.graal.kerberos`, `fsGroup: null`, `ingress.paths`) | `deploy/keycloak/values.yaml`, `templates/kerberos.yaml` | 2026-11-26 |
| IdP types accepted by graal | `IdentityProviderTypes` | 2026-11-25 |
| LDAP + Kerberos federation: keys `vendor`, `connectionUrl`, `useTruststoreSpi`, `krbPrincipalAttribute`…; mappers created automatically ("full name", "MSAD account controls"); federated `password` credential; `users/count` without directory; disabled account refused without synchronization; plain LDAP refused by Samba | test bench `dev/smoke/sso-spnego.sh --ldap` against the chart's image (Keycloak 26.7.5) and Samba AD 4.20.6 | 2026-11-27 |
| `KC_TRUSTSTORE_PATHS` (Keycloak's additional authorities) | `kc.sh start --help` from the chart's image ("List of pkcs12 (p12, pfx, or pkcs12 file extensions), PEM files, or directories containing those files that will be used as a system truststore"), and measured on the test bench (LDAPS green with the DC's authority) | 2026-11-27 |
| `graal kinit` after SPNEGO | test bench `dev/smoke/sso-spnego.sh --kinit` (`sso-spnego/kinit-poste.sh`) | 2026-11-27 |
| `KC_TRUSTSTORE_PATHS` completed by Keycloak (JVM store, ServiceAccount CA, `conf/truststores`); file read as PKCS#12 depending on the extension, PEM otherwise | `javap -c` of `org.keycloak.quarkus.runtime.KeycloakRecorder#configureTruststore` (jar `keycloak-quarkus-server-26.7.5`) and `org.keycloak.truststore.TruststoreBuilder` (jar `keycloak-services-26.7.5`) from the chart's image | 2026-11-28 |
| `global.graal.truststore` setting | `deploy/keycloak/values.yaml`, `templates/truststore.yaml`, `values-truststore.example.yaml`; test bench `sso-spnego.sh --ldap` | 2026-11-28 |
