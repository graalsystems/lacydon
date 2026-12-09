# ADR 0101 — Les runs reçoivent des identifiants S3 temporaires (STS AssumeRole) bornés à ce qu'ils lisent, sous un plafond de charge du RGW

**Date** : 2026-11-01 · **Statut** : **acceptée** (armée sur dev le 2026-11-02, #508 : `issued` puis `cached`, objet hors portée en 403 ; armée en prod le même jour) — décision de principe de Vincent (2026-11-01 : remplacer les clés
PERMANENTES du locataire dans les pods par des identifiants temporaires par run), avec une contrainte dure : « il faut
faire attention que ça n'impacte pas Ceph, je ne veux pas planter le service à cause d'un gros nombre de clés
temporaires ». Code livré **désarmé** (`graal.storage.sts.enabled=false`) ; l'armement attend les gestes du §6 ·
**Amende** : [ADR 0025](0025-un-secret-par-run-possede-par-son-job.md) (contenu du Secret de run),
[ADR 0088](0088-infrastructure-par-kubeconfig-et-namespace.md) (refus des porteurs de clés sur une infrastructure non
fiable) · **Voisine** : [ADR 0029](0029-facade-rest-iceberg-dans-graal-api.md) (STS pour la façade Iceberg, déjà en service sur le
RGW de `data`)

## Contexte

1. **Ce que reçoit un pod aujourd'hui.** Le Secret de run (ADR 0025) porte les clés PERMANENTES du locataire
   (`libraries-blob-storage-access-*`) pour l'init-container `prepare-s3` (bibliothèques fichier), et, pour un job
   `hadoop`, les clés du lac (`datalake-blob-storage-*`) lues par l'init-container `fetch-job-xml`. Ces clés ouvrent
   TOUS les buckets du locataire, en écriture, sans fin de validité. Une fuite (journal, image, run malveillant
   sur une infrastructure non fiable) vaut accès permanent jusqu'à rotation manuelle.
2. **Le RGW est partagé.** Dev et prod servent le même RGW (`<passerelle-rgw>`, cluster `data`, **Ceph Tentacle 20.2.4** —
   la documentation de l'exploitant, mesurée le 2026-10-02 par `ceph versions`). STS y est **déjà actif**
   pour Iceberg (`rgw_sts_key`, `rgw_s3_auth_use_sts=true`, rôles `graal-iceberg-tenant[-prod]`,
   `docs/handoff/gestes-vincent-iceberg.md` §A). Un défaut côté graal-api qui inonde ce RGW touche les deux
   environnements et les autres locataires de la plateforme.

## 1. Ce que RGW fait d'un AssumeRole — sources (tag `v20.2.4` de `ceph/ceph`)

| Question | Réponse | Source |
|---|---|---|
| Que lit AssumeRole ? | le rôle, par son nom (`role->load_by_name`), puis la politique de confiance | `src/rgw/rgw_sts.cc` l. 281-297 (`getRoleInfo`), l. 389-409 (`STSService::assumeRole`) ; `rgw_rest_sts.cc` l. 830 (`RGWREST_STS::verify_permission`) |
| Qu'écrit-il ? | **rien dans RADOS** : clés aléatoires + `SessionToken` (clés, expiration, politique de session, rôle, appelant) chiffré par `rgw_sts_key` (`encrypt_ext`) et rendu en base64 | `rgw_sts.cc` l. 46-137 (`Credentials::generateCredentials`) |
| Que coûte ensuite chaque requête S3 signée ? | déchiffrement du jeton, contrôle d'expiration et de signature, `role->load_by_id` (lecture, en cache) | `rgw_rest_s3.cc` l. 7009-7036 (`get_session_token`), l. 7054-7148 (`STSEngine::authenticate`) |
| Bornes | politique de session ≤ **2048** octets (`MAX_POLICY_SIZE`), nom de session ≤ 64, durée par défaut 3600 s | `rgw_sts.h` l. 15-20 |
| Durée | ∈ [`rgw_sts_min_session_duration` = 900 s, `max_session_duration` du rôle] ; plafond global `rgw_sts_max_session_duration` 43200 s ; un rôle naît à 3600 s | `rgw_sts.cc` l. 193-278 (`validate_input`) ; `src/common/options/rgw.yaml.in` l. 3589, 3601 ; `doc/radosgw/role.rst` l. 55, 319-338 |
| Droits effectifs | politique de session ∩ politique du rôle (une session n'élargit jamais le rôle) | `rgw_common.cc` l. 1183-1208 (`evaluate_iam_policies`) |
| Désactivé par défaut | `rgw_s3_auth_use_sts` vaut `false` ; `rgw_sts_key` sans défaut | `rgw.yaml.in` l. 3568, 3581 |

**Conséquence** : un identifiant temporaire n'est pas un objet du RGW. Il n'y a rien à purger, rien qui grossit avec
le nombre de runs ; le coût est du CPU (chiffrement, un `load_by_name` par appel), payé à l'émission.

## 2. Mesures (RGW 20.2.4 JETABLE, conteneur local — jamais le Ceph partagé)

Banc : `quay.io/ceph/ceph:v20.2.4`, démon unique, scripts dans le scratchpad de la session (`sts-bench/`). Rôle de
plateforme `graal-run`, appelant `graal-sts`, deux locataires `t1`/`t2`.

| Mesure | Résultat |
|---|---|
| 5000 AssumeRole, concurrence 8 | **18,1 s (277/s)** ; **0 objet RADOS créé** dans aucun pool ; lectures du pool `meta` +0 (rôle en cache) ; compteur d'écriture du pool `log` +38 pendant le tir, −122 au repos sur la même durée : bruit de fond, pas une écriture par appel |
| Isolation (session = un objet de `t1-libraries`) | GET de l'objet 200 ; autre clé 403 ; PUT 403 ; bucket de `t2` 403 ; LIST 403 ; AssumeRole avec la clé permanente de `t1` 403 ; durée 43201 s 400 |
| Taille du jeton de session | 536 caractères |
| Politique de 30 ressources courtes (1841 o) | acceptée |
| Politique de 45 ressources (2711 o) | 400 `PackedPolicyTooLarge`, RGW vivant |
| **UNE ressource de ≥ 1024 caractères** (768 passe) | **radosgw MEURT** : connexion coupée, processus terminé, aucun crash dump |
| **Politique de BUCKET** (`PutBucketPolicy`, clé PERMANENTE du propriétaire, sans STS) à ressource de 1100 caractères (512 passe) | **radosgw MEURT** de même |

**Le dernier point n'est pas propre à STS.** Cause probable : `ARN::parse` évalue chaque ressource par `std::regex`
(`rgw_arn.cc` l. 165-178), dont la récursion déborde la pile de la coroutine sur une longue chaîne. **Non prouvé par
une trace** (pas de dump). Tout porteur d'une clé qui a le droit de poser une politique — le propriétaire d'un bucket,
donc tout locataire et tout bucket géré — peut arrêter le RGW partagé d'une requête. C'est une faille du RGW à
remonter en amont (§6), indépendante de cet ADR ; ce chantier la rend moins atteignable (les pods ne détiennent plus
de clé permanente) et ne l'emprunte jamais lui-même (§3.4).

## Décision

### 3.1 Un rôle de plateforme, pas un rôle ni un utilisateur par run

- **Un** utilisateur RGW `graal-sts` (l'appelant, détenu par graal-api seul) et **un** rôle `graal-run` dont la
  politique de confiance ne nomme que lui. La politique du rôle borne au pire cas : objets des buckets
  `*-libraries` et `*-datalake`, en lecture (v1). Créés **une fois**, par Vincent, jamais par graal-api.
- La politique de SESSION, calculée par graal-api pour chaque run, ne nomme que ce que le run lit : chaque objet de
  bibliothèque fichier (`s3:GetObject`), et pour un job hadoop le préfixe de staging
  `tmp/hadoop-yarn/staging/<utilisateur>/.staging/<job>/` du lac (`GetObject` + `ListBucket` conditionné par
  `s3:prefix`). Droits = session ∩ rôle (§1). Un autre bucket, une autre clé, une écriture : 403 (§2).
- MinIO (k3d, vanilla) : pas de rôle ; l'appelant est un utilisateur MinIO dont la politique tient lieu de rôle,
  `GRAAL_STORAGE_STS_ROLE_ARN` vide.
- **Rejeté : un utilisateur RGW par run.** Il écrit dans RADOS (utilisateur, clés, index) à chaque run, exige un
  nettoyage qui peut échouer (orphelins à vie, comme les realms du C3), et transforme une rafale de runs en rafale
  d'écritures d'administration sur le RGW partagé — exactement la charge interdite. Il n'existe pas, même derrière
  un drapeau : rien ne le réclame tant que le RGW sert STS.

### 3.2 Le courtier `RunStorageCredentials` — la charge du RGW est bornée dans tous les cas

| Borne | Mécanisme | Réglage (défaut) |
|---|---|---|
| Au plus un appel par run | appelé une fois dans `submit`, AVANT tout objet Kubernetes | — |
| Réutilisation | cache par (locataire, **audience**, portée normalisée) — audience = `trusted`, ou `untrusted:<infrastructure>` : des identifiants remis à un cluster non fiable ne servent jamais ailleurs ; réutilisé tant que son expiration couvre le run + marge | `cache-max-entries` 1000, `reuse-margin` PT5M |
| Pas de doublon concurrent | *single-flight* : les runs identiques simultanés attendent le même appel | — |
| Concurrence | sémaphore | `max-concurrent` **4** |
| Débit | réservation de créneaux (jeton par 1/débit) | `rate-per-second` **10** |
| Attente bornée | au-delà, refus SANS appel (`THROTTLED`) | `acquire-timeout` PT5S |
| Reprises | seulement sur erreur transitoire (5xx, réseau, `SlowDown`), attente exponentielle + gigue ; JAMAIS sur un refus | `retries` 2, `backoff` PT0.2S |
| Disjoncteur | après N échecs transitoires de suite, refus SANS appel pendant la fenêtre | `circuit-failures` 5, `circuit-open` PT30S |
| Durée | `clamp(timeout du run + 2 × marge, 900 s, max-duration)` | `max-duration` PT1H (≤ `max_session_duration` du rôle) |
| Taille | politique ≤ 2048 octets ; au-delà, objets d'un même bucket regroupés par leur préfixe commun **seulement si ce préfixe fait ≥ 16 octets** (les clés de bibliothèque sont des UUID à la racine du bucket : leur préfixe commun est vide, et un regroupement ouvrirait le bucket entier), sinon refus ; **aucune ressource ni valeur de condition > 512 octets UTF-8 n'est jamais envoyée** (§2) | constantes `SessionPolicy.MAX_BYTES`, `MAX_ARN_BYTES`, `MIN_COLLAPSED_PREFIX_BYTES` |
| Forme des valeurs | clé accordée en ASCII `[A-Za-z0-9._/-]` seulement (≤ 400 octets, ni segment `.`/`..` ni segment vide ; un préfixe finit par `/`, jamais vide) ; clé de bibliothèque = celle que le STOCKAGE a confirmée à la résolution (métadonnées lues dans le bucket des bibliothèques du locataire), pas la chaîne du job ; utilisateur de staging hadoop = celui que GRAAL calcule pour CE job (`graal-` + 26 hexadécimaux de SHA-256(locataire:job), forme `^[a-z_][a-z0-9_-]{0,31}$`) : un `hadoop-user` déclaré par l'auteur doit lui être égal (absent ou vide : accepté), jamais un autre — revue 3b du 2026-11-01, un auteur du même locataire ne peut plus nommer le staging d'un autre job ; identifiant de job (celui du client Hadoop, que graal n'émet pas) `^job_[0-9]{1,20}_[0-9]{1,10}$`, il n'ouvre que SOUS le répertoire de ce job ; sinon 400 `RUN_STORAGE_CREDENTIALS_REFUSED` (`INVALID_SCOPE`), sans appel | `RunStorageScope.Grant`, `RunStorageScopes` |
| SDK | `AwsRetryStrategy.doNotRetry()` (les reprises sont celles du courtier, comptées), délais 3 s / 10 s / 15 s | — |

Pire cas, quel que soit le nombre de runs lancés : **10 AssumeRole/s, 4 en vol, par réplique** de graal-api (deux en
prod : 20/s), soit < 10 % du débit mesuré sur un démon seul (§2), sans écriture RADOS. Les clés sont détenues en
mémoire (jamais en base, jamais journalisées : `toString` caviardé).

**Ce plafond ne couvre PAS tous les AssumeRole de graal-api.** La façade Iceberg (`TenantS3Isolation`, ADR 0029)
appelle AssumeRole de son côté, HORS de ce courtier : sans limiteur ni *single-flight*, avec son propre cache par
préfixe de locataire (session 1 h, renouvelée 5 min avant l'échéance). Sa charge est bornée en régime par le nombre
de locataires qui signent (≈ un appel par locataire et par heure et par réplique) ; des requêtes simultanées d'un
même locataire au renouvellement peuvent faire chacune leur appel. Non mesuré ; la ramener sous ce courtier est une
suite possible, pas faite ici.

### 3.3 Échec nommé, sans tempête

Le run échoue AVANT tout objet Kubernetes, sans reprise automatique par graal-api :
- transitoire (`THROTTLED`, `UNAVAILABLE`, `CIRCUIT_OPEN`) → **503 `RUN_STORAGE_CREDENTIALS_UNAVAILABLE`** + `Retry-After` ;
- définitif (`DENIED`, `SCOPE_TOO_LARGE`, `NOT_ON_PLATFORM_STORE`) → **400 `RUN_STORAGE_CREDENTIALS_REFUSED`**.

Un déclencheur planifié qui rejoue un run refusé repasse par les mêmes bornes : il ne peut pas dépasser le débit.
Métrique `graal.storage.sts.calls{outcome}` (`issued`, `cached`, `joined`, `refused`, `unavailable`, `throttled`,
`circuit_open`, `invalid_scope`) : une alerte sur `throttled`/`circuit_open` dit que le plafond sert.

### 3.4 Secret de run et consommateurs

- STS armé, le Secret de run porte `AWS_ACCESS_KEY_ID` / `AWS_SECRET_ACCESS_KEY` TEMPORAIRES + `AWS_SESSION_TOKEN`,
  et pour hadoop `GRAAL_DATALAKE_*` temporaires + `GRAAL_DATALAKE_SESSION_TOKEN` ; aucune clé permanente.
- Consommateurs relus : `prepare-s3` et `fetch-job-xml` (aws-cli, lit `AWS_SESSION_TOKEN`) ; `prepare-s3` ne fait plus
  `aws s3 ls` (la session n'a pas `ListBucket` sur le bucket entier). Gabarits `job.yaml.ftl`, `pod.yaml.ftl`.
- **Hors périmètre v1** : les clés de BUCKET `LOWCODE_S3_*` (DAG low-code, `s3a://` de hadoop par `HadoopS3Access`,
  sortie SAS, conteneurs YARN) — ce sont des clés par bucket, pas celles du locataire ; elles restent permanentes.
  S3A (`EnvironmentVariableCredentialsProvider`, SDK v2) et boto3/s3fs lisent `AWS_SESSION_TOKEN` : la suite est
  possible sans changer d'outil.

### 3.5 Infrastructure non fiable : un choix, plus une règle dure

`graal.storage.sts.allow-untrusted` (**faux** par défaut, décision de Vincent) : vrai, un run sur une infrastructure
non fiable reçoit ses bibliothèques et son lac sous identifiants temporaires bornés, au lieu d'être refusé
(`INFRASTRUCTURE_NOT_TRUSTED`). Les porteurs de clés de bucket (low-code, SAS avec sortie S3) restent refusés.

## Conséquences

- Pods sans clé permanente du locataire (bibliothèques, lac) dès l'armement ; fuite = lecture de quelques objets
  pendant ≤ 1 h.
- Une dépendance de lancement nouvelle : RGW STS indisponible ⇒ runs à bibliothèques en 503 (après le disjoncteur,
  sans appel). STS désarmé : comportement d'avant, octet pour octet (tests `RunCredentialsSecretTest`,
  `TemplateComplianceTest` inchangés).
- Contrat REST : **aucun changement** (deux codes d'erreur nommés, sur des réponses 400/503 déjà déclarées).
- Chart : `api.s3.sts.*` (rien n'est émis désarmé), deux clés Infisical `/app` facultatives
  `STORAGE_STS_ACCESS_KEY_ID` / `STORAGE_STS_SECRET_ACCESS_KEY` (`backend/ENV.md`).
- Preuves : `SessionPolicyTest`, `RunStorageCredentialsTest` (*single-flight*, plafond, débit, disjoncteur, reprises,
  cache), `RunStorageCredentialsMinioTest` (vrai MinIO : isolation 200/403, **16 runs sur 4 portées → 4 appels**,
  plafond 2 tenu), `RunStorageSessionTest`, `RunStorageCredentialsRgwLiveTest` (sauté sans
  `GRAAL_TEST_RGW_STS_ENDPOINT` ; vert contre le RGW 20.2.4 jetable : session du rôle de plateforme qui lit un bucket
  d'un autre utilisateur, ARN longue refusée AVANT le RGW, qui reste vivant).
- **Non vérifié** : le RGW partagé de `data` (aucun rôle créé, aucune écriture — consigne), un run réel sur k3d,
  la façade Iceberg (`TenantS3Isolation`) dont la politique de session ne borne pas explicitement la longueur de son
  préfixe (identifiant de locataire) — à vérifier.
- **Mesuré sur dev le 2026-11-03 (chantier 7c, #504)** — `docs/handoff/preuve-hadoop-staging-sts.md`,
  `dev/smoke/hadoop-staging-sts-dev.sh` :
  - **Revue 3b prouvée** : un job `hadoop` dont le `hadoop-user` déclaré diffère de l'utilisateur calculé est refusé
    (400 `RUN_STORAGE_CREDENTIALS_REFUSED`, `INVALID_SCOPE`, qui nomme l'utilisateur attendu, égal au calcul local
    `graal-` + 26 hex de SHA-256(locataire:job)), sans objet Kubernetes et sans appel STS (compteur inchangé sur les
    deux répliques).
  - **Le pont YARN n'est PAS couvert, et c'est conforme au §3.4** : ses runs sont des jobs `bash`
    (`YarnApplications.createJob`), qui reçoivent les clés du BUCKET du pont, permanentes. Un client Hadoop stock qui
    soumet au pont ne produit donc jamais d'identifiants STS. Les y amener exigerait l'écriture dans le rôle `graal-run`
    (l'ApplicationMaster écrit sortie et historique en `s3a`) : non décidé.
  - **Le type `hadoop` brut ne tourne pas sur dev** : Kyverno (`tenant-guardrails`, `only-harbor-images`) refuse le
    Job, car l'init-container `fetch-job-xml` tire `amazon/aws-cli:2.7.21`. L'appel STS a lieu AVANT ce refus (identifiants
    émis pour rien) ; sans `command` ni label `graal.systems/x-hadoop-job-id`, le lancement rend 500 après l'appel STS.
    Aucun job de ce type n'existe sur dev. **Décision de Vincent (2026-11-03) : le couper.** Création, mise à jour,
    lancement et exécution répondent 501 `feature_disabled` (`job-type/hadoop`, `HadoopOptions.FEATURE`), avant tout
    identifiant : la portée de staging (§3b) n'a plus de chemin vivant, son code reste couvert par ses tests unitaires.

## 6. Gestes de Vincent (sur le nœud de stockage, dans cet ordre)

```bash
# 0. STS est déjà actif (Iceberg) — vérifier, sans rien changer :
ceph config get client.rgw rgw_s3_auth_use_sts          # attendu : true
ceph config get client.rgw rgw_sts_max_session_duration # ≥ 3600
ceph config get client.rgw rgw_enable_ops_log; ceph config get client.rgw rgw_enable_usage_log  # vrai = une écriture par requête : à connaître avant d'armer
# 1. L'appelant (un seul, pour dev et prod ou un par env.) ; ses clés vont dans Infisical /app
#    STORAGE_STS_ACCESS_KEY_ID / STORAGE_STS_SECRET_ACCESS_KEY, jamais ailleurs :
radosgw-admin user create --uid=graal-sts --display-name="graal-api STS"
# 2. Le rôle :
radosgw-admin role create --role-name=graal-run --max-session-duration=3600 \
  --assume-role-policy-doc='{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":["arn:aws:iam:::user/graal-sts"]},"Action":["sts:AssumeRole"]}]}'
radosgw-admin role-policy put --role-name=graal-run --policy-name=tenant-read \
  --policy-doc='{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket"],"Resource":["arn:aws:s3:::*-libraries","arn:aws:s3:::*-libraries/*","arn:aws:s3:::*-datalake","arn:aws:s3:::*-datalake/*"]}]}'
# 3. Vérifier : radosgw-admin role get --role-name=graal-run
```

Puis `values-dev.yaml` : `api.s3.sts.enabled: true`, `roleArn: arn:aws:iam:::role/graal-run` ; un run à bibliothèque
sur dev ; lire `graal_storage_sts_calls_total`. Décider `allowUntrusted`. **Remonter en amont** le crash du §2
(tracker Ceph, catégorie sécurité) et, en attendant, savoir qu'un locataire peut arrêter le RGW partagé par
`PutBucketPolicy`.

## Ce qui ferait changer d'avis

- Un AssumeRole qui écrirait dans RADOS dans une version future (relire `generateCredentials` à chaque montée de
  Ceph) → resserrer débit et cache.
- Des runs dont la portée dépasse 2048 o même regroupée → une portée au préfixe du bucket, ou un second rôle.
- Le besoin d'écrire (sorties de job) → étendre le rôle et `Grant.writePrefix`, déjà prévu, après une mesure.

## Addendum du 2026-11-06 — un second rôle, `graal-bridge`, pour le client d'un pont YARN

**Contexte.** Le client Hadoop d'un poste qui soumet au pont YARN (ADR 0054, ADR 0105 lot H11) lit et écrit
n'importe où dans le bucket du pont : entrées, staging, sortie. Le rôle `graal-run` ne lit que `*-libraries` et
`*-datalake`, et `SessionPolicy` refuse par construction un bucket entier : il ne convient pas. La voie
`GetSessionToken` signée par les clés du bucket est refusée par le RGW (AccessDenied, mesuré le 2026-11-06 sur
`graal-app-dev` puis sur un utilisateur dédié) : RGW exige une politique IAM `sts:GetSessionToken` sur l'utilisateur,
que Ceph 20.2.4 ne pose pas en ligne de commande (seulement des politiques gérées).

**Décision.** Un second rôle, distinct de `graal-run` : `arn:aws:iam:::role/graal-bridge`, assumé par le SEUL
`graal-sts` (le même appelant), session de 12 h au plus (`rgw_sts_max_session_duration` = 43200). Permission du rôle :
objets (`GetObject`, `PutObject`, `DeleteObject`, envois en plusieurs parties) sur `arn:aws:s3:::*/*`, et
`ListBucket`, `ListBucketMultipartUploads`, `GetBucketLocation` sur `arn:aws:s3:::*`. La politique de SESSION, écrite
par graal-api (`YarnS3SessionTokens#bucketPolicy`), borne à un seul bucket : celui du pont, nommé par ses métadonnées
et accordé à l'identité du pont (`/bucket/read` + `/bucket/edit`, `LowCodeS3Credentials`). Rien ne s'élargit au-delà
d'un bucket ; pas de joker dans la politique de session ; nom de bucket au motif S3 ou refus.

**Ce que ça coûte, et pourquoi c'est accepté.** Le rôle porte, avant la politique de session, l'accès aux objets de
TOUS les buckets du RGW partagé : seul `graal-sts` l'assume, et graal-api détient déjà des clés d'administration RGW
(`graal-app-{dev,prod}`, caps `users=*`, `buckets=*`) qui donnent davantage. Une compromission de graal-api n'y gagne
rien ; un client du pont, lui, ne reçoit plus que des clés temporaires bornées au bucket.

**Mesure (Ceph partagé, 2026-11-06).** `radosgw-admin role create --role-name=graal-bridge --max-session-duration=43200`
(confiance : `arn:aws:iam:::user/graal-sts`) puis `role-policy put --policy-name=bridge-bucket`. AssumeRole de
`graal-sts` avec la politique de session de `energie-demo` : accepté (12 h) ; `put`/`get`/`delete` et liste dans
`energie-demo` par la VIP `<rgw>:7480` ; `graal-iceberg` et `graal-admin-libraries` refusés (AccessDenied).

**Réglage.** `yarnBridge.s3Sts.endpoint` (le STS, même hôte que les buckets) + `yarnBridge.s3Sts.roleArn` →
`GRAAL_YARN_S3_ROLE_ARN`. Rôle ou clés de l'appelant absents : le mode d'avant. Fermé sur échec.
