# SSO Windows sur une installation mono-locataire : Keycloak fédéré à l'AD par Kerberos (SPNEGO)

**Date** : 2026-11-25, mis à jour le 2026-11-26 (banc et réglage du chart), le 2026-11-27 (fédération LDAP + Kerberos, `graal kinit`) et le 2026-11-28 (autorité LDAPS par le réglage `global.graal.truststore`) · **Lot** : K7 de l'[ADR 0114](../adr/0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md) (décision 7, option E-b de `design/kerberos.md` §3.3) · **Public** : l'exploitant d'une installation de graal sur ses propres serveurs ([`INSTALL.md`](../../INSTALL.md)) et l'administrateur de son Active Directory

> **Ce qui est prouvé (2026-11-26)** : le parcours SPNEGO de bout en bout **contre un Samba AD 4.20.6**, en Docker, avec l'image de Keycloak 26.7.5 épinglée par le chart, la keytab et le `krb5.conf` posés aux chemins et aux droits du chart allumé : un poste MIT avec un ticket entre sans mot de passe, un poste sans ticket reçoit le formulaire. Commande : `dev/smoke/sso-spnego.sh` (11 contrôles verts en 67 s, §8). Le rendu du réglage `global.graal.kerberos` du chart est contrôlé par `deploy/check-charts.sh` (13e couche).
>
> **Depuis le 2026-11-27** : la fédération **LDAP + Kerberos** (fournisseur « Active Directory » en **LDAPS**, compte de liaison, utilisateurs **importés** avec adresse, prénom et nom, authentification Kerberos du fournisseur), ses synchronisations complète et « changée », un compte désactivé dans l'AD, et **`graal kinit` après la connexion SPNEGO** (device flow de `graal login` approuvé dans la session SPNEGO, TGT du KDC géré par PKINIT). Commande : `dev/smoke/sso-spnego.sh --ldap --kinit` (**26 contrôles verts**, deux passages de suite, 163 s et 137 s, §8). graal-api y est remplacé par le faux de la CLI (`web/apps/cli/test/support/fake-api.ts`), §9.
>
> **Ce qui ne l'est pas** : un Active Directory **Windows Server** (`ktpass`, SPN, stratégies), Entra ID et ADFS (voir le [guide SaaS](sso-windows-saas.md)), un **vrai navigateur** (Edge, Chrome, Firefox : le banc joue `curl`), le chart allumé dans un **cluster** (Kubernetes, OpenShift), le TLS **de Keycloak** (le banc est en HTTP ; le LDAPS vers l'AD, lui, est joué), le réglage `global.graal.truststore` dans un cluster (rendu contrôlé et joué en Docker seulement, §5.2), `graal kinit` contre le **vrai** graal-api et un KDC géré déployé (§9), la connexion par **mot de passe de l'AD** au formulaire (§5.2). Chaque point non essayé porte la mention « non vérifié ».

## 1. Quand l'utiliser

La fédération Kerberos de Keycloak n'est permise que si **le Keycloak de l'installation ne sert qu'une organisation** (ADR 0114, décision 7). Pourquoi pas en SaaS : la keytab se désigne par un chemin sur le disque du Keycloak et le `krb5.conf` est celui de la JVM, un singleton partagé par tous les realms ; cela mettrait les keytabs de plusieurs clients dans un même processus (`design/kerberos.md` §3.3, E-b). Les valeurs de dev et de prod de graal (le SaaS) ne l'allument pas.

Avec un SaaS ou un IdP existant (ADFS, Entra ID…), suivez plutôt le [guide SaaS](sso-windows-saas.md).

## 2. Ce que Keycloak sait faire (documentation 26.7.5, et ce que le banc en a mesuré)

D'après le guide d'administration de la version épinglée par le chart (image dérivée Keycloak 26.7.5, `deploy/keycloak/values.yaml`), consulté le 2026-11-25 (https://www.keycloak.org/docs/26.7.5/server_admin/index.html, section Kerberos), et le banc du 2026-11-26 :

- L'étape **Kerberos** du flux de navigateur est **désactivée par défaut** ; elle se règle en *alternative* ou *required*. **Mesuré** : la création d'un fournisseur Kerberos dans un realm neuf la passe d'elle-même en *alternative* (le banc lit `ALTERNATIVE` juste après la création).
- Sans ticket, Keycloak répond **401** avec `WWW-Authenticate: Negotiate` et une petite page « Kerberos Unsupported » qui se soumet seule (JavaScript) et mène au **formulaire** de connexion. **Mesuré** au banc (la page est soumise comme le ferait le navigateur : 200 et le formulaire `kc-form-login`).
- Deux voies : un fournisseur **Kerberos** (User Federation → Add provider → Kerberos), qui n'importe que les informations simples du principal ; ou un fournisseur **LDAP** avec l'option **Allow Kerberos authentication**, qui donne en plus les attributs de l'annuaire. Pour un AD, la seconde est la plus utile. **Les deux sont jouées au banc** (Kerberos seul le 2026-11-26, LDAP + Kerberos le 2026-11-27, §5.2). **Mesuré** avec le fournisseur Kerberos seul : le jeton porte une adresse fabriquée depuis le principal (`alice@ad.sso.test`, le realm en minuscules), ni prénom ni nom ; avec LDAP, `email`, `given_name` et `family_name` sont ceux de l'AD (`mail`, `givenName`, `sn`).
- Avec le fournisseur Kerberos seul, Keycloak 26 crée l'utilisateur à sa première connexion (nom = partie du principal avant `@`, **en minuscules** : `Bob.Martin@AD.SSO.TEST` donne `bob.martin`, mesuré), attribut `KERBEROS_PRINCIPAL` = le principal, **aucun identifiant** (mot de passe) en base. L'action requise *Verify Profile* du profil d'utilisateur de Keycloak 26 demanderait à cette première connexion une adresse et un nom que ce fournisseur ne fournit pas : le banc la coupe dans son realm de test. **Avec LDAP, elle reste allumée et ne s'interpose pas** (mesuré le 2026-11-27 : 302 avec un code dès la connexion SPNEGO, 0 action requise sur les utilisateurs importés) : les attributs viennent de l'annuaire.
- Le principal de service est de la forme `HTTP/<hôte du Keycloak>@<REALM>`, exporté dans une keytab lisible par le processus Keycloak.
- Sous Linux, la JVM lit `/etc/krb5.conf` (realm et `[domain_realm]`). C'est là que le chart le monte.
- Dépannage : indicateur *Debug* du fournisseur, journal TRACE de `org.keycloak`, propriétés `-Dsun.security.krb5.debug=true` et `-Dsun.security.spnego.debug=true`.
- La documentation décrit aussi une délégation d'identifiants (`gss delegation credential`). Elle la signale lourde de conséquences de sécurité et à réserver au HTTPS ; **ne l'activez pas**. Le dossier Kerberos la tient pour dépréciée (source du 2026-11-07, Keycloak 26.8) ; la page 26.7.5 consultée ne dit pas « dépréciée » : à reconfirmer.

La documentation de Keycloak ne couvre pas `ktpass` (Windows) : voir celle de Microsoft.

## 3. Côté Active Directory (administrateur du domaine)

**Non vérifié sur un AD Windows** ; joué contre Samba AD 4.20.6 (`samba-tool`, banc §8). À faire avec la documentation Microsoft.

1. Un compte de service dédié pour le Keycloak, sans mot de passe qui expire (au banc : `kc-http`).
2. Le SPN `HTTP/<hôte d'identité>` (le nom exact de `hostname` du chart, par exemple `identity.graal.example.com`) enregistré **sur ce seul compte**. Deux comptes portant le même SPN font échouer l'authentification. Au banc, le compte porte aussi l'UPN `HTTP/<hôte>@REALM` (sans quoi la keytab exportée par `samba-tool` ne porte pas ce principal).
3. Une keytab de ce principal, avec des types de chiffrement **AES** (l'AD n'émet plus que de l'AES par défaut pour les tickets de service depuis le 2026-04-14, CVE-2026-20833 : `design/kerberos.md` §9 n° 7). Samba : `samba-tool domain exportkeytab <fichier> --principal=HTTP/<hôte>@<REALM>` (joué : AES256 + AES128, sans RC4) ; Windows : `ktpass`, pour lequel on suit la documentation de Microsoft (non vérifié).
4. Gardez la keytab hors de git et hors des courriels : elle vaut le mot de passe du compte de service pour ce service. Elle est remise à l'exploitant par le canal que vous réservez aux secrets.

## 4. Côté exploitant : allumer `global.graal.kerberos` dans le chart `deploy/keycloak`

Depuis le 2026-11-26, le chart a un **réglage dédié**, éteint par défaut. Allumé, il **ajoute** deux montages à ceux du chart (le realm `admin` et le thème restent : plus besoin de recopier `extraVolumes` / `extraVolumeMounts`). Éteint, le rendu est identique à l'octet près à celui d'avant (mesuré le 2026-11-26 sur les valeurs de dev, de prod, vanilla, OpenShift et par défaut : `diff` vide).

### 4.1 Le Secret que vous créez (jamais dans git)

La règle 4 du dépôt interdit à `deploy/` de créer un Secret : la keytab est **votre** Secret, dans le namespace de Keycloak.

```sh
kubectl -n graal create secret generic graal-keycloak-kerberos \
  --from-file=http.keytab=./http.keytab
```

### 4.2 Les valeurs

Exemple complet, à empiler sur votre profil : [`deploy/keycloak/values-kerberos.example.yaml`](../../deploy/keycloak/values-kerberos.example.yaml).

```sh
helm upgrade --install graal-keycloak deploy/keycloak --namespace graal \
  -f deploy/keycloak/values-vanilla.example.yaml -f values-kerberos.yaml   # votre copie de l'exemple
```

| Clé (`global.graal.kerberos.`) | Défaut | Rôle |
|---|---|---|
| `enabled` | `false` | allume le réglage |
| `keytabSecretName` | `""` | le Secret du §4.1 ; **requis** allumé (nom RFC 1123), sinon le rendu échoue en le disant |
| `keytabKey` | `http.keytab` | la clé du Secret ; elle devient le nom du fichier |
| `krb5Conf` | `""` | le contenu du `krb5.conf` : le chart rend la ConfigMap `graal-keycloak-krb5` (aucun secret dedans) |
| `krb5ConfigMapName`, `krb5ConfigMapKey` | `""`, `krb5.conf` | OU votre ConfigMap ; exactement l'une des deux sources, sinon le rendu échoue |

Ce que le chart pose, alors :

| Objet | Où | Droits |
|---|---|---|
| keytab (votre Secret, la seule clé `keytabKey`) | `/opt/keycloak/kerberos/<keytabKey>` | `defaultMode: 0440`, lecture seule ; lisible par le GID 0 (le GID primaire de l'uid 1000 de l'image, le chart ne pose pas de `fsGroup`) ou, sur OpenShift, par le `fsGroup` du namespace |
| `krb5.conf` | `/etc/krb5.conf` (`subPath`) | lecture seule |

Le chemin à saisir dans le fournisseur de Keycloak (§5) est donc `/opt/keycloak/kerberos/http.keytab`.

`krb5.conf` minimal (celui de l'exemple ; au banc, la même forme avec `AD.SSO.TEST`, joué) :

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

(`permitted_enctypes`, `dns_canonicalize_hostname` et `[domain_realm]` : MIT krb5 `krb5.conf`, `design/kerberos.md` §9 n° 7.)

Si vous remplacez vous-même `keycloakx.extraVolumes`, `extraVolumeMounts` ou `extraEnv` dans une surcouche, vous remplacez la chaîne entière, montages Kerberos et autorités de `global.graal.truststore` (§5.2) compris : recopiez la version du chart que vous déployez. Pour l'autorité LDAPS, ce n'est plus nécessaire depuis le 2026-11-28.

### 4.3 Ce qui a été contrôlé, et ce qui ne l'a pas été

| Point | État |
|---|---|
| Rendu éteint : dev, prod, vanilla, OpenShift, défaut | **identique à l'octet près** avant et après le réglage (2026-11-26, `diff` de `helm template`) |
| Rendu allumé : `deploy/check-charts.sh`, 13e couche (vanilla + exemple ; `krb5.conf` rendu puis fourni) | **vert le 2026-11-26** : kubeconform, règles d'admission, keytab et `krb5.conf` montés EN PLUS du realm et du thème, aucun Secret rendu ; gardes (Secret absent, `krb5.conf` absent, deux sources, nom invalide) qui refusent le rendu |
| Lecture de la keytab par le processus, uid 1000 / GID 0, fichier 0440 `root:root` (l'équivalent Docker du Secret monté sans `fsGroup`) | **mesuré au banc** (Docker, 2026-11-26) ; dans un cluster Kubernetes ou sous OpenShift (`restricted-v2`, `fsGroup` du namespace) : **non vérifié** |
| Rechargement après changement de keytab ou de `krb5.conf` | Keycloak ne relit ni l'une ni l'autre (et le `subPath` ne suit pas la ConfigMap) : redémarrez le StatefulSet. **Non vérifié** |
| Haute disponibilité (2 répliques, `INSTALL.md` §9) | les deux répliques montent le même Secret, et le même SPN sert derrière l'ingress. **Non vérifié** |

## 5. Configurer Keycloak (console d'administration du realm)

Sur une installation mono-locataire, l'exploitant accède à `/admin` (le chart l'expose : `ingress.paths`, `values.yaml`). Dans le realm qui sert les utilisateurs, User Federation → Add provider → **Kerberos** (§5.1) ou **LDAP** avec *Allow Kerberos authentication* (§5.2, recommandé pour un AD).

### 5.1 Fournisseur Kerberos seul

Les champs, tels que le banc les pose par l'API d'administration (`kcadm.sh create components`, Keycloak 26.7.5 ; noms de configuration lus dans `KerberosConstants` de l'image) :

| Champ de la console | Clé de configuration | Valeur |
|---|---|---|
| Kerberos realm | `kerberosRealm` | `CORP.EXAMPLE.COM` |
| Server principal | `serverPrincipal` | `HTTP/<hostname du chart>@CORP.EXAMPLE.COM` |
| KeyTab | `keyTab` | `/opt/keycloak/kerberos/http.keytab` |
| Allow password authentication | `allowPasswordAuthentication` | `false` (sinon le formulaire vérifie aussi le mot de passe Kerberos contre l'AD) |
| Update first login | `updateProfileFirstLogin` | `false` |

Puis vérifier que l'étape Kerberos du flux de navigateur est en *alternative* (Authentication → browser) : la création du fournisseur l'y a passée au banc. Le libellé exact des champs de la console : **non vérifié** (le banc passe par l'API, pas par l'écran).

### 5.2 Fournisseur LDAP « Active Directory » avec authentification Kerberos (joué le 2026-11-27)

User Federation → Add provider → **LDAP**, *Vendor* **Active Directory**. Les valeurs que le banc pose par l'API d'administration (Keycloak 26.7.5, clés de `LDAPConstants` et `KerberosConstants`, `dev/smoke/sso-spnego.sh --ldap`) ; le libellé des champs de la console : **non vérifié**.

| Clé de configuration | Valeur au banc | Pourquoi |
|---|---|---|
| `vendor` | `ad` | crée les mappeurs de l'AD, dont « MSAD account controls » (compte désactivé, ci-dessous) |
| `connectionUrl` | `ldaps://dc.corp.example.com:636` | **LDAPS** : l'AD refuse la liaison simple en clair (mesuré sur Samba 4.20.6 : `BindSimple: Transport encryption required`, réglage par défaut `ldap server require strong auth`) ; un AD Windows durci (signature LDAP, liaison de canal) fait de même : non vérifié |
| `useTruststoreSpi` | `always` | le certificat de l'AD est vérifié par le magasin de confiance de Keycloak : l'autorité de l'AD doit y être (ci-dessous) |
| `authType`, `bindDn`, `bindCredential` | `simple`, `CN=<compte de liaison>,CN=Users,DC=corp,…`, son mot de passe | un compte **dédié**, en lecture, sans expiration ; le mot de passe est saisi dans la console (ou par l'API : l'API d'administration le rend ensuite masqué, `**********`, mesuré) et stocké dans la base de Keycloak |
| `usersDn`, `searchScope` | `CN=Users,DC=corp,…`, `1` (un niveau) ou `2` (sous-arbre) | là où sont vos comptes |
| `usernameLDAPAttribute` | `sAMAccountName` | le nom d'ouverture de session Windows ; Keycloak le met en **minuscules** (`Bob.Martin` → `bob.martin`, mesuré) |
| `rdnLDAPAttribute`, `uuidLDAPAttribute`, `userObjectClasses` | `cn`, `objectGUID`, `person, organizationalPerson, user` | valeurs de l'AD |
| `customUserSearchFilter` | `(memberOf=CN=graal-utilisateurs,CN=Users,DC=corp,…)` | borne l'import à un groupe : au banc, ni `Administrator`, ni le compte de service `HTTP/`, ni le compte de liaison ne sont importés (mesuré : 2 utilisateurs en base, ceux du groupe) |
| `editMode`, `importEnabled`, `syncRegistrations`, `trustEmail` | `READ_ONLY`, `true`, `false`, `true` | lecture seule ; utilisateurs importés ; l'adresse de l'AD tenue pour vérifiée |
| `fullSyncPeriod`, `changedSyncPeriod` | `-1`, `-1` au banc | synchronisations périodiques **coupées** au banc (lancées à la main) ; en exploitation, une période (par exemple 86400 et 900 s) : non vérifié |
| `allowKerberosAuthentication`, `kerberosRealm`, `serverPrincipal`, `keyTab` | `true`, `CORP.EXAMPLE.COM`, `HTTP/<hostname du chart>@CORP.EXAMPLE.COM`, `/opt/keycloak/kerberos/http.keytab` | l'authentification SPNEGO, avec la keytab du chart (§4) |
| `useKerberosForPasswordAuthentication` | `false` | le mot de passe éventuel du formulaire est vérifié par une liaison LDAP, pas par un AS-REQ |
| `krbPrincipalAttribute` | `userPrincipalName` | lien entre le principal du ticket et l'entrée de l'AD ; mesuré : `alice@AD.SSO.TEST` (ticket) retrouve `alice@ad.sso.test` (UPN, suffixe en minuscules) |

Mesuré au banc (Samba AD 4.20.6, 2026-11-27) :

- **Le prénom** : avec `sAMAccountName` pour nom d'utilisateur, Keycloak crée à la création du fournisseur un mappeur « full name » (`cn` → prénom **et** nom) au lieu du prénom. Avec un `cn` égal au nom de compte (`alice`), le prénom serait faux. Le banc le **supprime** et ajoute un mappeur `user-attribute-ldap-mapper` `givenName` → `firstName` (lecture seule, *Always read value from LDAP*). Les mappeurs `sn` → `lastName` et `mail` → `email` sont créés d'office.
- **Import** : une synchronisation complète importe les comptes du filtre **avant toute connexion** (attributs, `KERBEROS_PRINCIPAL` = l'UPN, 0 action requise). Un compte créé dans l'AD après coup apparaît après une synchronisation « changée » (`Sync changed users`), y compris un nom accentué (`Éloïse.Roux`, principal UTF-8 : connexion SPNEGO verte). Attention : une **recherche** d'utilisateurs dans la console (ou `GET /users`) importe aussi au passage les comptes de l'AD qui y répondent ; seul `GET /users/count` ne consulte pas l'annuaire.
- **Compte désactivé dans l'AD** : l'AD refuse tout nouveau TGT (`Client's credentials have been revoked`), et Keycloak refuse **sans attendre de synchronisation** un ticket obtenu AVANT la désactivation (formulaire, aucun code) : le mappeur « MSAD account controls » lit `userAccountControl` à chaque connexion (*Always read enabled value from LDAP*, défaut). Après une synchronisation, l'utilisateur est `enabled=false` dans Keycloak.
- **Identifiants** : aucun identifiant n'est stocké par Keycloak ; chaque utilisateur importé porte un identifiant `password` **fédéré** : un mot de passe saisi dans le formulaire est vérifié par une liaison à l'AD. Le poste sans ticket retombe donc sur un formulaire qui accepte le mot de passe Windows ; ce parcours n'est **pas joué** (les mots de passe du banc sont tirés dans le DC et jamais connus) : non vérifié.

**L'autorité du certificat LDAPS dans Keycloak : le réglage `global.graal.truststore` (depuis le 2026-11-28)**. Avec `useTruststoreSpi: always`, Keycloak vérifie le certificat de l'AD par son magasin de confiance : l'autorité de l'AD (publique) doit y être. Le chart `deploy/keycloak` a un réglage dédié, éteint par défaut, qui l'y met sans toucher à `extraEnv`, `extraVolumes` ni `extraVolumeMounts` (le realm, le thème et Kerberos restent montés). Exemple : [`deploy/keycloak/values-truststore.example.yaml`](../../deploy/keycloak/values-truststore.example.yaml).

```sh
# l'autorité exportée de l'AD (publique), en PEM
helm upgrade --install graal-keycloak deploy/keycloak --namespace graal \
  -f deploy/keycloak/values-vanilla.example.yaml -f values-kerberos.yaml \
  --set global.graal.truststore.enabled=true \
  --set-file 'global.graal.truststore.certificates.ad-ca\.pem=./ad-ca.pem'
```

| Clé (`global.graal.truststore.`) | Défaut | Rôle |
|---|---|---|
| `enabled` | `false` | allume le réglage |
| `certificates` | `{}` | nom de fichier → certificat(s) PEM : le chart rend la ConfigMap `graal-keycloak-truststore` (des certificats publics ; une clé privée y est refusée au rendu) |
| `configMapName` | `""` | OU votre ConfigMap (bundle d'entreprise, trust-manager…), avec `keys` |
| `secretName` | `""` | OU votre Secret (ex. le `ca.crt` d'un Secret TLS), avec `keys` ; seules les clés citées sont montées, une clé `*.key` est refusée ; jamais rendu par le chart |
| `keys` | `[]` | les clés de `configMapName` / `secretName` ; chacune devient `/opt/keycloak/truststores/<clé>` |
| `additionalPaths` | `[]` | chemins absolus ajoutés à la fin de `KC_TRUSTSTORE_PATHS` (un magasin monté ailleurs par vos soins) |

Exactement une source quand `enabled`, sinon le rendu échoue en le disant (de même pour un nom d'objet non RFC 1123, une clé absente, invalide ou en double, un PEM qui n'en est pas un, un chemin relatif). Ce que le chart pose alors : le volume `graal-truststore` (0444, les seules clés citées) monté en **lecture seule** sur `/opt/keycloak/truststores`, et **une** variable `KC_TRUSTSTORE_PATHS` qui cite chacun de ces fichiers (puis `additionalPaths`). Un fichier sans extension `.p12` / `.pfx` / `.pkcs12` est lu comme PEM et peut porter une chaîne. Keycloak 26.7.5 **ajoute** de lui-même à cette liste le magasin de la JVM, le CA du ServiceAccount s'il est monté (`truststore-kubernetes-enabled` ; le chart ne le monte pas) et `conf/truststores` s'il n'est pas vide : rien de ce qu'il faisait n'est remplacé (lu dans `KeycloakRecorder.configureTruststore` et `TruststoreBuilder` de l'image du chart, 2026-11-28). Keycloak ne relit son magasin qu'au démarrage : redémarrez le StatefulSet après un changement d'autorité.

| Point | État |
|---|---|
| Rendu éteint : dev, prod, vanilla, OpenShift, k3d, Kerberos allumé, défauts | **identique à l'octet près** avant et après le réglage (2026-11-28, `cmp` de `helm template`) |
| Rendu allumé : `deploy/check-charts.sh`, 14e couche (certificats rendus avec Kerberos ; ConfigMap fournie ; Secret fourni sous OpenShift) | **vert le 2026-11-28** : kubeconform, règles d'admission, montage en lecture seule EN PLUS du realm, du thème et de Kerberos, `KC_TRUSTSTORE_PATHS` exact, aucun Secret rendu ; treize refus nommés |
| LDAPS vers l'AD avec l'autorité posée PAR LE RENDU du chart | **mesuré au banc** (Docker, 2026-11-28) : `sso-spnego.sh --ldap` rend le chart allumé avec l'autorité du DC, pose le contenu de la ConfigMap rendue sous le montage rendu (0444 `root:root`) et la valeur rendue de `KC_TRUSTSTORE_PATHS` ; « Test authentication » LDAPS vert. Dans un cluster Kubernetes ou OpenShift : **non vérifié** |

Ce geste ne passe **pas** par le `POST /identity-providers` de graal : l'API connaît `ldap` et `active-directory` (fédération en lecture seule, utilisateurs importés à la première connexion), mais **pas** l'option Kerberos ni le flux de navigateur. Le type d'IdP `kerberos` prévu par le dossier (§7, K7) n'existe pas. Gardez cela en tête : pour le realm `admin`, la valeur du fichier de realm du chart s'applique au realm vivant toutes les deux minutes (commentaire de `values.yaml`, ADR 0034), et le flux de navigateur d'un realm de locataire est posé par graal quand la politique MFA est utilisée (`KeycloakMfaPolicyAdapter`). Un réglage Kerberos fait à la main dans l'un de ces realms peut donc être écrasé : **non vérifié** (le banc utilise un realm de test que graal ne gère pas) ; contrôlez-le après une mise à jour du chart ou un changement de politique MFA.

## 6. Les navigateurs

Le navigateur n'envoie un ticket que vers les sites qu'il juge « de confiance » pour SPNEGO, et le nom d'hôte doit être le nom du SPN (pas une adresse IP). Le banc joue `curl` (GSS-API de MIT 1.20) : `--anyauth` refait la séquence d'un navigateur (requête nue, 401 `Negotiate`, puis le ticket), `--negotiate` envoie le ticket dès la première requête ; **aucun navigateur réel n'a été joué**.

| Navigateur | Réglage | Source |
|---|---|---|
| Firefox | `network.negotiate-auth.trusted-uris` = l'hôte d'identité | documentation Keycloak 26.7.5, consultée le 2026-11-25 ; **non vérifié** ici |
| Edge, Chrome | liste `AuthServerAllowlist` (stratégie de groupe) ou zone intranet de Windows | la page de Keycloak consultée ne le dit pas (elle dit seulement qu'Edge et Internet Explorer fonctionnent sans changement dans un domaine Windows) ; **non vérifié** ici, voir la documentation de l'éditeur du navigateur |

Poste hors domaine, ou navigateur non configuré : Keycloak affiche son formulaire normal (§2, mesuré avec `curl`).

## 7. Les risques

| Risque | Ce que cela change | Mesure |
|---|---|---|
| **La keytab de Keycloak** | Qui la lit peut se faire passer pour le service `HTTP/<hôte>` auprès de l'AD, et déchiffrer les tickets présentés à ce service. | Secret à droits stricts, accès `get` limité par RBAC, jamais dans git ni dans les valeurs (`gitleaks` bloque ; le chart ne prend qu'un NOM de Secret), compte de service sans droit d'ouverture de session, rotation à chaque départ d'un administrateur. Un client qui a déjà un coffre en garde la copie de référence. |
| **TLS** | SPNEGO ne protège pas le canal : le jeton de session et le reste du parcours passent par le HTTPS de l'ingress. Sans TLS valide, un navigateur peut refuser, et des jetons circulent en clair. Le banc est en HTTP : non vérifié en HTTPS. | `ingress.tls.enabled: true` ; nom d'hôte identique à celui du SPN et du certificat. Ne pas activer la délégation d'identifiants (§2). |
| **Horloge** | Kerberos refuse un ticket si l'écart entre les horloges dépasse la tolérance du domaine (5 minutes par défaut dans MIT krb5 et dans l'AD, non revérifié aujourd'hui). | NTP sur les nœuds qui portent Keycloak ; surveiller l'écart avec les contrôleurs de domaine. |
| **Singleton JVM** | Le `krb5.conf` est global à la JVM de Keycloak (`design/kerberos.md` §9 n° 8). | Un seul domaine par installation : c'est la raison du mono-locataire. |
| **Chiffrement** | RC4 n'est plus émis par défaut (§3). | Keytab en AES (le banc refuse une keytab qui porte RC4). |
| **Casse des noms** | Keycloak met le nom en minuscules (`Bob.Martin` → `bob.martin`, mesuré) ; un principal `run/` ou `graal kinit` d'un KDC géré dérive de ce nom (§9), pas de l'UPN de l'AD. | Le savoir avant de rapprocher des journaux d'audit de l'AD et de graal. |
| **Compte de liaison LDAP** | Son mot de passe ouvre la lecture de l'annuaire (comptes, groupes, attributs) ; il est stocké dans la base de Keycloak. | Compte dédié, en lecture, borné aux unités nécessaires, mot de passe long changé à chaque départ d'un administrateur ; LDAPS seulement (§5.2). |
| **Mot de passe Windows au formulaire** | Avec LDAP, le formulaire de repli vérifie le mot de passe de l'AD (identifiant fédéré, §5.2) : il circule jusqu'à Keycloak. | TLS de l'ingress obligatoire ; politique de verrouillage de l'AD. Non joué au banc. |
| **Panne de l'AD** | Retombée sur le formulaire (§2) ; si le fournisseur LDAP est en échec, ces comptes n'entrent pas. | Plusieurs contrôleurs de domaine dans `krb5.conf`. Non vérifié. |

## 8. Vérifier

**Au banc, sans cluster (Docker seul, 2026-11-26)** : `dev/smoke/sso-spnego.sh` — DC Samba AD 4.20.6 jetable, Keycloak 26.7.5 à l'image du chart (`registry.example.com/graal-runtime/keycloak@sha256:a3d6d851…`), poste MIT 1.20 + curl. **11 verts en 67 s**, deux passages de suite : chart allumé relu ; keytab `HTTP/keycloak.ad.sso.test@AD.SSO.TEST` exportée (AES256 + AES128, sans RC4, fichier temporaire 0600, jamais affichée) ; lue par Keycloak sous uid 1000 / GID 0 en 0440 `root:root` ; `kinit alice` puis `curl --anyauth` sur `…/protocol/openid-connect/auth` → 401 `Negotiate` puis 302 avec un code, session ouverte, ticket `HTTP/` au poste, code échangé (PKCE) → `preferred_username` = `alice` ; `curl --negotiate` → 302 sans 401 ; alice liée à la fédération, 0 identifiant en base ; **témoin sans ticket** → 401, page « Kerberos Unsupported », puis formulaire, aucun code ; `Bob.Martin` → `bob.martin` ; `KerberosUserSso.normalise` rend `alice` et `bob.martin` (§9). Tout est supprimé en sortie (`trap`).

**Fédération LDAP + Kerberos et `graal kinit`, au banc (Docker seul, 2026-11-27)** : `dev/smoke/sso-spnego.sh --ldap --kinit` — **26 verts**, deux passages de suite (**163 s puis 137 s**) : même DC, même Keycloak 26.7.5 à l'image du chart ; compte de liaison `kc-ldap` (mot de passe tiré par le banc, fichier 0600, passé au DC et à Keycloak par stdin, jamais affiché), groupe `graal-utilisateurs`, `mail` / `givenName` / `sn` ; autorité LDAPS du DC dans `KC_TRUSTSTORE_PATHS` ; fournisseur LDAP « Active Directory » en `ldaps://`, mot de passe masqué par l'API ; « Test authentication » : LDAPS accepté, **LDAP clair refusé par l'AD** ; mappeur « full name » remplacé par `givenName` ; synchronisation complète → 2 importés (alice Alice Durand, bob.martin Bob Martin), 0 identifiant en base ; `kinit alice` + `curl --anyauth` → 401 puis 302 avec un code, **Verify Profile allumée sans effet**, jeton : `preferred_username` `alice`, `email` `alice@ad.sso.test`, `given_name` `Alice`, `family_name` `Durand` ; `curl --negotiate` ; témoin sans ticket → formulaire ; `Bob.Martin` → `bob.martin`, Bob, Martin ; **`Éloïse.Roux` créée dans l'AD après coup** : absente (2 en base), synchronisation « changée » → importée (3 en base), connexion SPNEGO → `éloïse.roux`, `Éloïse` ; **`Bob.Martin` désactivé dans l'AD** : nouveau TGT refusé par l'AD, ancien ticket refusé par Keycloak sans synchronisation, `enabled=false` après elle ; `KerberosUserSso.normalise` : `éloïse.roux` → `eloise.roux` ; puis `graal kinit` pour alice et Éloïse (§9). `--ldap` seul : les mêmes contrôles sans `graal kinit`, **15 verts en 112 s** ; `--kinit` seul (fédération Kerberos) : **22 verts en 93 s** (alice et bob.martin). Sans option : **11 verts en 70 s** le 2026-11-27 (inchangé). **Le 2026-11-28**, l'autorité LDAPS posée depuis le rendu du réglage `global.graal.truststore` (un contrôle de plus) : `--ldap` **16 verts en 112 s**, `--ldap --kinit` **27 verts en 138 s**. Tout est supprimé en sortie (`trap`), vérifié : aucun conteneur ni répertoire restant.

**Sur votre installation (non joué)**, dans l'ordre : (1) `curl -I https://<hôte d'identité>/realms/<realm>/` répond 200 ; (2) depuis un poste du domaine : `kinit <vous>` (ou la session Windows), puis `curl --negotiate -u : -s -o /dev/null -D - "https://<hôte d'identité>/realms/<realm>/protocol/openid-connect/auth?client_id=<client>&response_type=code&scope=openid&redirect_uri=<uri déclarée>"` doit rendre un **302** vers l'URI avec un `code=` (avec `--anyauth` : d'abord un 401 `Negotiate`) ; (3) dans le navigateur du poste : console de graal ouverte sans formulaire ; (4) depuis un poste hors domaine : formulaire ; (5) en cas d'échec, activer les journaux du §2 et lire le journal de Keycloak.

## 9. Et `graal kinit` ?

Le `preferred_username` que Keycloak émet est celui que lit `graal kinit` pour nommer le principal d'un utilisateur sur un KDC **géré** par graal (lot KG2, règle `KerberosUserSso#normalise`, détaillée dans le [guide SaaS](sso-windows-saas.md) §5). Mesuré au banc (la vraie classe, compilée depuis `backend/`) : `alice` → `alice`, `bob.martin` → `bob.martin`, donc `alice@<REALM du KDC géré>` et `bob.martin@<REALM du KDC géré>` ; un `preferred_username` qui serait le principal complet (`alice@AD.SSO.TEST`) donnerait `alice-ad.sso.test`. **Joué le 2026-11-27 derrière ce Keycloak** (`dev/smoke/sso-spnego.sh --ldap --kinit`) : un poste Node 24 + MIT 1.20 + `krb5-pkinit` (`dev/smoke/sso-spnego/poste-cli.Dockerfile`, uid 1000, rootfs en lecture seule) ouvre la session de l'utilisateur de l'AD (`kinit` par keytab), lance `graal login` (client `graal-cli` posé comme `CliClient`, device flow), et **approuve l'appareil dans sa session SPNEGO** : `curl --negotiate` sur la page de vérification de Keycloak, **aucun formulaire de mot de passe**, écran de consentement de `graal-cli` accepté, « Device Login Successful ». Le jeton de `graal-cli` porte `preferred_username`, `email`, `given_name`, `family_name` de l'AD. `graal kinit` obtient alors du KDC géré (vraie image `runtime-images/kdc`, PKINIT) le TGT `alice@GERE.GRAAL.TEST` et, pour `Éloïse.Roux`, **`eloise.roux@GERE.GRAAL.TEST`** (= `KerberosUserSso.normalise("éloïse.roux")`, la classe Java compilée depuis `backend/` ; le KDC ne connaît que ce nom), puis `kvno` d'un service du realm géré = 1 ; le cache de l'AD reste à part ; `graal kdestroy` et `graal logout` nettoient. **Ce qui n'est pas le produit** : graal-api est remplacé par `web/apps/cli/test/support/fake-api.ts` (jeton vérifié par le `userinfo` du vrai Keycloak, principal dérivé du `preferred_username` par un port de `normalise`, certificat signé comme `KdcPkinit`) et le principal `sso` est déclaré d'avance au KDC ; `graal kinit` contre le vrai graal-api, un KDC géré déployé et ce Keycloak fédéré : **non vérifié**.

## 10. Sources

| Fait | Source | Consultée |
|---|---|---|
| Kerberos bridge, flux SPNEGO désactivé par défaut, fournisseur Kerberos / LDAP, principal `HTTP/…`, `/etc/krb5.conf`, Firefox `trusted-uris`, délégation, dépannage | https://www.keycloak.org/docs/26.7.5/server_admin/index.html (Configuring authentication → Kerberos) | 2026-11-25 |
| Même fonction, Keycloak 26.8, délégation dépréciée, keytab par chemin disque | https://raw.githubusercontent.com/keycloak/keycloak/main/docs/documentation/server_admin/topics/authentication/kerberos.adoc (via `design/kerberos.md` §9 n° 1) | 2026-11-07 |
| Clés de configuration du fournisseur (`kerberosRealm`, `serverPrincipal`, `keyTab`, `allowPasswordAuthentication`, `updateProfileFirstLogin`) | `org.keycloak.common.constants.KerberosConstants`, jar `keycloak-common-26.7.5` de l'image du chart | 2026-11-26 |
| Étape Kerberos passée en *alternative* à la création du fournisseur ; page « Kerberos Unsupported » ; nom en minuscules ; 0 identifiant | banc `dev/smoke/sso-spnego.sh` | 2026-11-26 |
| AES seul par défaut, CVE-2026-20833 | `design/kerberos.md` §9 n° 7 (page Microsoft) | 2026-11-07 |
| Singleton `sun.security.krb5.Config` | `design/kerberos.md` §9 n° 8 | 2026-11-07 |
| Valeurs du chart (`global.graal.kerberos`, `fsGroup: null`, `ingress.paths`) | `deploy/keycloak/values.yaml`, `templates/kerberos.yaml` | 2026-11-26 |
| Types d'IdP acceptés par graal | `IdentityProviderTypes` | 2026-11-25 |
| Fédération LDAP + Kerberos : clés `vendor`, `connectionUrl`, `useTruststoreSpi`, `krbPrincipalAttribute`… ; mappeurs créés d'office (« full name », « MSAD account controls ») ; identifiant `password` fédéré ; `users/count` sans annuaire ; compte désactivé refusé sans synchronisation ; LDAP clair refusé par Samba | banc `dev/smoke/sso-spnego.sh --ldap` contre l'image du chart (Keycloak 26.7.5) et Samba AD 4.20.6 | 2026-11-27 |
| `KC_TRUSTSTORE_PATHS` (autorités supplémentaires de Keycloak) | `kc.sh start --help` de l'image du chart (« List of pkcs12 (p12, pfx, or pkcs12 file extensions), PEM files, or directories containing those files that will be used as a system truststore »), et mesure au banc (LDAPS vert avec l'autorité du DC) | 2026-11-27 |
| `graal kinit` après SPNEGO | banc `dev/smoke/sso-spnego.sh --kinit` (`sso-spnego/kinit-poste.sh`) | 2026-11-27 |
| `KC_TRUSTSTORE_PATHS` complété par Keycloak (magasin de la JVM, CA du ServiceAccount, `conf/truststores`) ; fichier lu comme PKCS#12 selon l'extension, PEM sinon | `javap -c` de `org.keycloak.quarkus.runtime.KeycloakRecorder#configureTruststore` (jar `keycloak-quarkus-server-26.7.5`) et `org.keycloak.truststore.TruststoreBuilder` (jar `keycloak-services-26.7.5`) de l'image du chart | 2026-11-28 |
| Réglage `global.graal.truststore` | `deploy/keycloak/values.yaml`, `templates/truststore.yaml`, `values-truststore.example.yaml` ; banc `sso-spnego.sh --ldap` | 2026-11-28 |
