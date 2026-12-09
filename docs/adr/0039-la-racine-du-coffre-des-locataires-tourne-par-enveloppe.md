# ADR 0039 — La racine du coffre des locataires tourne, par chiffrement d'enveloppe

**Date** : 2026-10-10 · **Statut** : proposée (lot L09 du programme « graal complet », tranchée sans
question à Vincent par consigne du brief ; à relire à la revue de la PR) · **Portée** :
`backend/app` (`core/secrets`, `vault`, `app/secrets`), contrat (`/secrets-rotation`) · **Remplace en
partie** : [ADR 0015](0015-les-secrets-d-un-locataire-sont-chiffres-en-base.md), sur un seul point —
« le sel n'est pas rotatable »

## Contexte

L'ADR 0015 scelle les secrets d'un locataire en base (AES-256-GCM, clé du locataire dérivée de
`GRAAL_SECRETS_SALT_KEY` par HKDF, format `enc:v1:`) et assume que la racine ne change jamais :
la changer rend tout illisible. Une racine qui ne tourne pas est un défaut de sécurité (registre des
écarts, `etat.md` ligne 19) : une fuite de la racine compromet tous les secrets de tous les
locataires pour toujours, et aucune politique de rotation périodique n'est tenable.

Six emplacements portent des valeurs scellées : `s_tenant.tenant.metadata` (identifiants S3, secrets
des clients `proxy` et agent…), `s_iam.identity_provider.client_secret`, `s_iam.identity.secret`,
`s_system.secret.data`, et le champ `kubeconfig` de `s_system.infrastructure.target` et de
`s_system.device.target`.

## Décision

1. **Format `enc:v2:<kid>:<enveloppe>:<chiffre>`** (`EncryptedMetadataTenantSecretStore`) :
   - une **clé de données par valeur** (DEK, AES-256 tirée au hasard) chiffre le clair (AES-GCM, la
     clé de métadonnée en donnée associée, comme en v1) ;
   - la DEK est **enveloppée** par la clé du locataire (KEK = HKDF-SHA256(racine, sel
     `graal/tenant-secrets/v2`, info `tenant:<id>`), le locataire en donnée associée) ;
   - `kid` = 8 hexadécimaux de HMAC-SHA256(racine, `graal/tenant-secrets/kid`) — identifie la
     racine sans la révéler.
2. **Plusieurs racines connues** : la courante (`GRAAL_SECRETS_SALT_KEY`) scelle tout ce qui s'écrit ;
   les précédentes (`GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, virgules) ouvrent ce qu'elles ont scellé.
   Une valeur `enc:v1:` reste lisible (racine courante puis précédentes).
3. **Rotation = re-enveloppement** (`TenantSecretsRotation`) : chaque valeur `v2` d'une racine
   précédente reçoit une nouvelle enveloppe sous la courante, **sans toucher au chiffre de la
   donnée** ; chaque valeur `v1` est ouverte puis rescellée en `v2`. Écritures conditionnelles
   (`where <colonne> = :ancienne`), rejouables. Jouée au démarrage par la réplique leader
   (`graal.secrets.rotation.on-startup`, vrai par défaut — c'est aussi ce qui fait passer une base
   existante de `v1` à `v2`), et à la demande : `POST /secrets-rotation` ; `GET /secrets-rotation`
   rend le nombre de valeurs par `kid` et `complete`. Administrateur de la plateforme seul.

## Procédure (opérateur)

1. Générer une racine : `openssl rand -hex 16`. Dans Infisical (projet graal, dossier `/app`) :
   la nouvelle dans `GRAAL_SECRETS_SALT_KEY`, l'ancienne dans `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`.
2. Redémarrer graal-api (rollout). Le leader reprend les valeurs au démarrage.
3. `GET /api/v1/secrets-rotation` (jeton d'administrateur de la plateforme) jusqu'à
   `"complete": true` (`values_by_key_id` ne porte plus que le `kid` courant ; `failed` à 0).
4. Retirer l'ancienne racine de `GRAAL_SECRETS_PREVIOUS_SALT_KEYS`, redémarrer.

## Conséquences

- Une racine se retire sans perte ; sa fuite n'expose plus que ce qui n'a pas encore été repris.
- Le chiffre des données ne change pas à la rotation : une rotation coûte une enveloppe par valeur.
- Une nouvelle colonne scellée doit entrer dans `TenantSecretsRotation.LOCATIONS` (le test de
  contexte parcourt les six emplacements).
- Le chart doit pouvoir transmettre `GRAAL_SECRETS_PREVIOUS_SALT_KEYS` (clé facultative du Secret
  d'application, `backend/ENV.md`).
- Non fait : une KEK par locataire stockée et révocable séparément (la KEK reste dérivée) ; un
  fournisseur de clés externe (KMS/HSM). La rotation de la racine couvre le besoin de la ligne 19.

## Ce qui ferait changer d'avis

- Un client qui exige ses clés dans un KMS/HSM à lui : la KEK deviendrait une clé du KMS (même format,
  `kid` = l'identifiant de la clé KMS), la DEK y serait enveloppée par appel.
- Un volume de secrets tel qu'un passage au démarrage gênerait le service : la rotation passerait en
  tâche bornée par lots, toujours conditionnelle.

Preuves : `EncryptedMetadataTenantSecretStoreTest` (format, re-enveloppement à chiffre identique,
v1 → v2, `kid` manquant nommé), `TenantSecretsRotationContextTest` (vraie base : six emplacements
repris, ouverts par la seule nouvelle racine, rejouable, valeur illisible comptée, routes réservées).
