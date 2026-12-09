# ADR 0015 — Les secrets d'un locataire sont chiffrés en base, dans ses métadonnées

**Date** : 2026-09-25 · **Statut** : acceptée (décision de Vincent, brief du chantier 11) ·
**Portée** : `backend/shared/core`, `backend/shared/vault-adapter`, `backend/tenant/**`,
`backend/iam/**`, `backend/app` ; conséquences pour `deploy/graal` et `dev/`

## Contexte

`POST /api/v1/tenants` s'arrêtait en `501 feature_disabled / tenant-secret-store`
(`docs/handoff/J2.md` §4bis) : les deux adaptateurs de plateforme (`MinioTenantPlatformAdapter`,
`CephTenantPlatformAdapter`) écrivaient les identifiants S3 du locataire dans **HashiCorp Vault**,
retiré avec l'ancienne plateforme, et la base ne gardait qu'une sentinelle `secret:tenant`.
Aucun locataire ne pouvait être créé — donc ni `energie-demo`, ni `claire`, ni l'acte 2 de la démo.

Trois pistes étaient ouvertes : Infisical (déjà sur le paved road, mais il faudrait donner à
`graal-api` un droit d'**écriture** dans le coffre qu'il n'a pas), des Secrets Kubernetes dans
`graal-run` (exclu : le paved road les interdit au locataire, et un espace de travail exécute du
code utilisateur), ou la base, chiffrée. `backend/ENV.md` déclarait déjà `GRAAL_SECRETS_SALT_KEY`
« sel de chiffrement des secrets applicatifs, NON ROTATABLE, posé à la création du tenant » —
**sans aucun lecteur dans tout le backend**. C'était le dessein d'origine, jamais câblé.

## Décision

**Les secrets d'un locataire vivent dans ses métadonnées (`s_tenant.tenant.metadata`), sous une
forme scellée, avec une clé dérivée de `GRAAL_SECRETS_SALT_KEY`.** Infisical est écarté pour v1.

### Le port et ses deux magasins

| Pièce | Où | Rôle |
|---|---|---|
| `TenantSecretStore` | `shared/core`, à côté de `VaultRepositoryAdapter` | `seal(tenant, clé, clair) → valeur stockée`, `open(tenant, clé, stockée) → clair`, `isSealed`, `forget`, et `sealInto` qui range ET marque la clé secrète |
| `EncryptedMetadataTenantSecretStore` | `shared/core` (Java pur, sans Spring) | **Le défaut.** AES-256-GCM ; clé dérivée du sel par **HKDF-SHA256** (RFC 5869, vecteur de test de la RFC dans les tests) avec `tenant:<id>` en contexte ; IV de 12 octets aléatoire par valeur ; nom de la clé de métadonnée en donnée authentifiée (AAD) ; encodage `enc:v1:<base64(IV ‖ chiffré ‖ étiquette)>` |
| `VaultTenantSecretStore` | `shared/vault-adapter` | L'existant, gardé derrière le port : Vault + sentinelles `secret:tenant` / `secret:platform`. Choisi **par locataire**, si ses métadonnées portent `vault-endpoint` et `vault-token` — donc jamais sur la plateforme cible |
| `RoutingTenantSecretStore` | `shared/vault-adapter` | Le bean injecté. À l'écriture : Vault si le locataire le désigne, chiffré sinon. À la lecture : par la **forme** de la valeur (`enc:v1:` → chiffré, `secret:…` → Vault, le reste → métadonnée ordinaire). Une base où les deux formes coexistent se lit sans migration |

Pourquoi HKDF et pas PBKDF2 : le registre ouvre les secrets à **chaque lecture de locataire**,
c'est-à-dire à chaque requête authentifiée (la chaîne de sécurité résout le locataire). PBKDF2
est fait pour étirer un mot de passe humain (des dizaines de millisecondes) ; le sel est déjà un
secret de haute entropie généré par la plateforme (`openssl rand -hex 16`). HKDF = deux HMAC.

Pourquoi une clé **par locataire** et l'AAD : deux locataires ne partagent aucun texte chiffré
(même clair, même sel), et une valeur copiée d'un locataire à l'autre, ou d'une clé de métadonnée
à une autre (`-access-secret` → `-access-id`), ne s'ouvre pas. Tests :
`EncryptedMetadataTenantSecretStoreTest` (12), `RoutingTenantSecretStoreTest` (4).

### Ce qui est scellé, ce qui ne l'est pas

| Scellé (`enc:v1:`) | Écrit par | En clair, à dessein |
|---|---|---|
| `libraries-blob-storage-access-id`, `-access-secret`, `projects-…` | Minio / Ceph | `*-blob-storage-bucket` : dérivé de l'id du locataire, pas un secret (le legacy le mettait dans Vault avec le reste) |
| `proxy-client-secret`, `agent-client-secret` | `KeycloakTenantIdentityAdapter` (**étaient en clair** dans la métadonnée avant) | `agent-client-id`, endpoints, région, `path-style-access`, `ssl`, `type` |
| `s_iam.identity.secret` (clé `identity:<id>`) | `IdentityManager` (**était en clair** en base) | — |

Une métadonnée fournie **par l'appelant** (`POST /tenants` avec un corps `metadata`) est stockée
telle quelle : le magasin ne scelle que ce que graal écrit. Limite connue, à lever le jour où un
locataire apporte ses propres identifiants S3.

### Les trois frontières

1. **Lecture** (`R2dbcTenantRegistryAdapterImpl#processMetadata` → `TenantMetadataSecrets#open`) :
   chaque valeur scellée est ouverte et sa clé **marquée** (`Metadata#markSecret`, transitoire,
   jamais sérialisé). Le domaine — scheduler, stockage — reçoit du clair, comme avant.
2. **Écriture** (`updateTenant` → `TenantMetadataSecrets#forStorage`) : une copie scellée part en
   base. « Secrète » = marquée sur l'objet **ou scellée dans la ligne courante**, relue d'abord :
   le marquage ne survit pas à l'aller-retour JSON d'un `PATCH`, la base, si. Sans ce second
   critère, `PATCH /tenants/{id}` réécrivait **en clair** ce que la lecture avait ouvert — c'était
   déjà vrai du legacy avec Vault.
3. **API** (`TenantResponses#redacted`) : `Views.Internal` ne filtre rien dans une `Metadata`
   (carte libre, sans vue par clé). Les clés marquées sortent en `***`, sur une **copie** — l'objet
   du domaine est en cache dans `TenantManager`. Pour une Identity, `secret` est en
   `@JsonView(Views.Internal)` : rendu à la création (révélation unique, quel que soit l'appelant)
   et aux administrateurs — dont les appels internes du scheduler, qui en a besoin — jamais à un
   lecteur ordinaire.

### Le sel est obligatoire et n'est pas rotatable

Le constructeur du magasin chiffré refuse un sel absent, plus court que 16 caractères, ou égal à
la sentinelle `<no value>` d'Infisical (ADR 0005), et le contexte ne démarre pas — **en nommant la
variable**. Mesuré sur l'image le 2026-09-25 :

```
Caused by: java.lang.IllegalStateException: GRAAL_SECRETS_SALT_KEY est absent : graal-api refuse de
demarrer. C'est la cle racine du coffre des locataires (docs/adr/0015) ; la poser dans Infisical,
projet graal, dossier /app (backend/ENV.md §1), et ne plus jamais la changer : elle n'est pas rotatable.
```

Il n'y a pas de re-chiffrement : changer la valeur rend illisible tout ce qui a été scellé, avec
un message qui le dit (« … ne se dechiffre pas : GRAAL_SECRETS_SALT_KEY a change, ou la valeur a
ete copiee … »). Un outil de rotation (déchiffrer avec l'ancien sel, resceller avec le nouveau)
est possible plus tard ; il n'est pas dans v1.

## Conséquences

- **Chart** (`deploy/graal`, hors périmètre du chantier 11) : `GRAAL_SECRETS_SALT_KEY` revient
  dans `api.requiredSecretKeys` **dans la même PR** que celle qui déploie ce backend (dette 6 de
  `deploy/CLAUDE.md`, et le commentaire de `values.yaml` le demandait : « le jour où le backend la
  câble, elle revient ici »). Vincent la pose dans Infisical `graal` / `/app`, une fois, et ne la
  touche plus. Le chart doit aussi émettre `GRAAL_S3_ENDPOINT_INTERNAL` (et `GRAAL_S3_ENDPOINT`) :
  sans eux, la création s'arrête sur `TENANT_CONFIGURATION_ERROR` — nommé, pas anonyme.
- **`dev/api-image.sh`** doit passer `GRAAL_SECRETS_SALT_KEY` depuis `dev/.env` (où
  `bootstrap.sh` le génère déjà) ; sinon l'image ne démarre plus — c'est voulu.
- **`dev/k3d/platform/up.sh`** le pose déjà dans le Secret `graal-app-secrets`.
- **Vault** reste disponible derrière le port, sans aucun pod pour le servir : une sentinelle
  rencontrée sans `vault-endpoint` répond `501 feature_disabled / tenant-secret-store`, comme avant.
- **`system/domain/SecretManager`** (secrets utilisateur, `POST /secrets`) utilise encore
  `VaultRepositoryAdapterFactory` directement : `backend/system/**` appartient au chantier 12.
  La fonction répond `501 tenant-secret-store` jusqu'à ce qu'il passe par le port (voir
  `docs/handoff/J3-11.md`, « à faire par le chantier 12 » : `seal` dans `createSecret`, `open`
  dans `findSecretById` / `findSecretsByIds`, `forget` dans `deleteSecretById`, la valeur scellée
  dans la colonne `data`).
- **SeaweedFS** (boucle locale) n'a pas l'API d'administration MinIO, et **ne la refuse pas** :
  il prend `PUT /minio/admin/v3/add-canned-policy` pour un `PutObject` dans un bucket `minio` créé à
  la volée (mesuré : trois objets, aucune erreur, un utilisateur qui n'existe nulle part, `403` à
  sa première requête). `MinioTenantPlatformAdapter` sonde donc (`listUsers()`, un GET) puis
  **vérifie** les identifiants créés avec une requête signée ; à défaut, le locataire reçoit les
  identifiants d'administration de la plateforme, en WARN. Acceptable sur un poste, jamais sur une
  plateforme cible — qui est sur Ceph.
