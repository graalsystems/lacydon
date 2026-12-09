# ADR 0095 — Le coffre des secrets d'un locataire est enfichable : la base par défaut, le coffre du client au choix

**Date** : 2026-10-27 · **Statut** : **acceptée** (décision de Vincent, 2026-10-27 : « on garde un vault en base de
données. En entreprise on peut toujours utiliser un vault externe que le client choisit : Azure Key Vault ou autre ») ·
**Précise** : [ADR 0015](0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md) (le port et ses magasins),
[ADR 0039](0039-la-racine-du-coffre-des-locataires-tourne-par-enveloppe.md) (rotation de la racine) · **Remplace** : le
`VaultTenantSecretStore` de l'ADR 0015 (Vault désigné par les métadonnées `vault-endpoint` / `vault-token`)

## Contexte

L'ADR 0015 a mis les secrets d'un locataire en base, scellés (AES-256-GCM, clé par locataire dérivée de
`GRAAL_SECRETS_SALT_KEY`). Elle gardait derrière le port un `VaultTenantSecretStore` hérité du legacy : un locataire
dont les métadonnées portaient `vault-endpoint` et `vault-token` écrivait dans HashiCorp Vault, par une bibliothèque
abandonnée (`com.bettercloud:vault-java-driver`) qui **ne vérifiait pas le certificat** (`SslConfig.verify(false)`),
sans API pour le configurer, et la fabrique répondait **501 `feature_disabled / tenant-secret-store`** dès qu'une
sentinelle `secret:tenant` se lisait sans ces métadonnées. C'est ce « Vault par locataire » que la décision ferme.

Une ETI ou une administration a souvent déjà un coffre (Azure Key Vault, HashiCorp Vault, AWS Secrets Manager) et une
politique qui exige que les identifiants vers ses propres systèmes y vivent. Le site le dit déjà
(`/docs/secrets-and-libraries` : « A tenant that already has one may designate it for its secrets »).

## Décision

### 1. Le défaut ne change pas ; le coffre externe est un choix du locataire

Sans configuration, rien ne change : le coffre chiffré en base (`EncryptedMetadataTenantSecretStore`) scelle tout.
Un administrateur du locataire peut désigner **un** coffre externe, parmi trois fournisseurs :

| Fournisseur | Connexion | Authentification | Où va une valeur |
|---|---|---|---|
| `azure-key-vault` | `vault_url` (`https://<nom>.vault.azure.net`, ou les domaines souverains d'Azure ; rien d'autre) | service principal (`tenant_id`, `client_id`, `client_secret`) ou identité managée | secret `<name_prefix>-<id du secret>` |
| `hashicorp-vault` | `address` (HTTPS, garde de destination de graal-api), `mount` (KV **v2**, `secret`), `namespace` facultatif | jeton, ou AppRole (`role_id`, `secret_id`) | `<mount>/data/<path_prefix>/<locataire>/<id du secret>`, champ `value` |
| `aws-secrets-manager` | `region` | clé d'accès (`access_key_id`, `secret_access_key`) ou chaîne par défaut | secret `<name_prefix>/<locataire>/<id du secret>` |

L'**identité ambiante** (identité managée Azure, chaîne par défaut AWS) est celle du pod graal-api, commune à tous les
locataires : la permettre à un locataire, c'est lui prêter les droits de la plateforme sur tous les coffres qu'elle
voit. Elle est donc **fermée par défaut** (`graal.secrets.external.ambient-identity`, faux) : 501
`feature_disabled / secret-store/ambient-identity`. Un exploitant d'installation chez le client, seul locataire, l'ouvre.
`graal.secrets.external.providers` (les trois par défaut) liste les fournisseurs admis ; un autre répond 501
`secret-store/<fournisseur>`.

### 2. Où cela se configure : l'API d'administration du locataire (contrat additif)

| Opération | Rôle |
|---|---|
| `GET /secret-store` (`getSecretStore`) | le fournisseur, les paramètres **non secrets**, les **noms** des identifiants posés, où vont les écritures, le nombre de valeurs en base et dans le coffre externe |
| `PUT /secret-store` (`updateSecretStore`) | désigne ou modifie le coffre ; **vérifié avant d'être enregistré** (écriture puis relecture d'une valeur témoin ; Vault la supprime, Azure et AWS gardent un secret `<name_prefix>-check`, leur suppression n'étant que douce) |
| `DELETE /secret-store` (`deleteSecretStore`) | retire le coffre externe ; refusé tant qu'une valeur y vit |
| `POST /secret-store/check` (`checkSecretStore`) | rejoue la vérification, rend `ok` et le code nommé de l'échec |
| `POST /secret-store/migrate` (`migrateSecretStore`) | déplace les valeurs existantes vers le coffre externe (`to: external`) ou les ramène en base (`to: database`) |

Toutes exigent `/tenant/admin` sur le locataire, **avant** de lire le corps (`RightBeforeValidationTest`). Changer de
fournisseur ou de coffre (`vault_url`, `address`, `mount`, `namespace`, `region`) pendant que des valeurs vivent dans
l'ancien : **409 `SECRET_STORE_IN_USE`** — il faut les ramener d'abord, sinon elles deviendraient illisibles.

### 3. Les identifiants de connexion au coffre externe

- Ils vivent dans `s_system.secret_store.credentials`, **scellés par le coffre en base** (une seule valeur `enc:v2:`,
  donnée associée `secret-store:<locataire>:credentials`), donc repris par la rotation de la racine (ADR 0039,
  `TenantSecretsRotation.LOCATIONS`).
- Ils ne sont **jamais rendus** : `GET` ne donne que leurs noms (`credentials_set`). Un `PUT` qui n'en cite pas garde
  les précédents (rotation d'un seul identifiant), sauf changement de fournisseur.
- Ils ne passent jamais par le serveur MCP : un agent lit l'état et lance la vérification, il ne configure pas.

### 4. Ce qui va dans le coffre externe, ce qui reste toujours en base

**Va dans le coffre externe** : les **secrets du locataire** (`/secrets`, table `s_system.secret`) — ses identifiants
vers ses propres systèmes, les clés des buckets, les mots de passe des entrepôts, les URL Teams. La colonne `data` ne
garde qu'une **référence** `ext:v1:<fournisseur>:<nom>`. Une valeur se lit **par sa forme** : `enc:` s'ouvre en base,
`ext:` dans le coffre externe, quel que soit le réglage des écritures — une base où les deux coexistent se lit sans
migration.

**Reste toujours en base**, scellé : tout ce que la plateforme génère ou dont elle a besoin pour **servir** le
locataire, y compris quand son coffre est injoignable — les métadonnées du locataire (clés S3 de la plateforme, secrets
des clients Keycloak), le secret des identités, des fournisseurs d'identité, les kubeconfigs, les clés des fournisseurs
LLM, les secrets HMAC des webhooks, les mots de passe git SAS, **et les identifiants du coffre externe lui-même**. La
racine `GRAAL_SECRETS_SALT_KEY` reste dans le coffre de la plateforme (Infisical), jamais en base.

### 5. Le coffre externe injoignable : une erreur nommée, jamais un 500

| Cas | Code | Statut |
|---|---|---|
| réseau, délai (20 s), 5xx, limitation de débit | `SECRET_STORE_UNAVAILABLE` | **502** |
| 401/403 : identifiants refusés, droits manquants | `SECRET_STORE_DENIED` | **502** |
| la valeur référencée n'existe plus dans le coffre | `SECRET_STORE_VALUE_MISSING` | **502** |
| une référence `ext:` sans coffre configuré, ou d'un autre fournisseur | `SECRET_STORE_NOT_CONFIGURED` | **409** |
| paramètres invalides | `SECRET_STORE_INVALID` | **400** |

Un run qui lit un secret d'un coffre injoignable échoue au lancement avec ce code. La lecture d'un secret par l'API
(`GET /secrets/{id}`) n'ouvre plus la valeur (elle n'est jamais rendue) : lister et lire ses métadonnées ne dépend pas
du coffre externe. Aucun cache des valeurs claires : une rotation dans le coffre du client est vue au prochain run.

### 6. Migration aller et retour

1. `PUT /secret-store` (vérifié) — les **nouvelles** valeurs vont dans le coffre externe (`writes: external`).
2. `POST /secret-store/migrate {"to":"external"}` — chaque valeur `enc:` est ouverte, écrite dans le coffre externe,
   puis la ligne passe à la référence par une écriture **conditionnelle** (`where data = :ancienne`) : une écriture
   concurrente gagne, la valeur est comptée `skipped` et reprise au passage suivant. Séquentiel, rejouable.
3. Retour : `PUT … {"writes":"database"}`, puis `POST /secret-store/migrate {"to":"database"}` (la valeur est relue,
   rescellée en base, la ligne mise à jour, puis supprimée du coffre externe), puis `DELETE /secret-store`.

### 7. Le Vault hérité est retiré

`VaultTenantSecretStore`, `VaultRepositoryAdapterFactory(Impl)`, `HashiCorpVaultRepositoryAdapter` et la dépendance
`vault-java-driver` sont supprimés ; les métadonnées `vault-endpoint` / `vault-token` ne désignent plus rien. Une
sentinelle `secret:tenant` / `secret:platform` (aucune sur la plateforme cible : Vault n'y a jamais tourné) reste
reconnue pour ne pas être prise pour une valeur claire, et répond `501 feature_disabled / legacy-vault-sentinel` :
la valeur est à ressaisir.

## Conséquences

- **Réseau** : graal-api doit pouvoir joindre le coffre du client. Chez l'exploitant, l'egress de graal-api
  est fermé par défaut : une sortie par coffre (`*.vault.azure.net:443`, `login.microsoftonline.com:443` pour un service
  principal), posée côté infrastructure de l'exploitant, en dev puis en prod. Chez le client, c'est son réseau.
- **Preuve réelle Azure** (2026-10-27) : `AzureKeyVaultSecretStoreLiveTest` vert contre le coffre de preuve
  `graal-preuve-kv-a27e` (francecentral, RBAC, purge protection désactivée), service principal limité au rôle « Key
  Vault Secrets Officer » sur ce seul coffre. Elle a trouvé un défaut, corrigé : le refus de l'annuaire (faux secret)
  arrive brut (`MsalServiceException`) et sortait en `SECRET_STORE_UNAVAILABLE` au lieu de `SECRET_STORE_DENIED`.
- **Adresse privée** (Vault sur site) : refusée par la garde de destination comme une connexion de données ; ouverte
  par l'exploitant avec `graal.connections.allowed-cidrs`, jamais la boucle locale.
- **Suppression** : Azure garde un secret supprimé le temps de sa rétention (soft delete), AWS sept jours au moins
  (fenêtre de récupération), Vault KV v2 efface toutes ses versions (`DELETE …/metadata/…`).
- **Console** : écran « Coffre des secrets » dans l'administration du locataire. **MCP** : `get_secret_store` et
  `check_secret_store` (lecture et vérification, aucun identifiant).
- **Registre des écarts** : ligne F8.11b.

## Ce qui ferait changer d'avis

- Un client qui exige que **tous** ses secrets, y compris ceux que la plateforme génère pour lui (clés S3, secrets
  Keycloak), vivent dans son coffre : il faudrait alors un cache local et accepter qu'un coffre injoignable empêche le
  locataire de se connecter — une décision de disponibilité, pas seulement de stockage.
- Un quatrième fournisseur demandé (GCP Secret Manager, CyberArk, Thales CipherTrust) : le port
  `ExternalSecretStoreAdapter` le reçoit sans toucher au reste.
- Une latence mesurée trop forte au lancement des runs (une lecture par secret et par run) : un cache borné, invalidé à
  l'écriture, avec sa propre décision sur la durée de vie d'une valeur claire en mémoire.
