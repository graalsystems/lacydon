---
title: Un corpus documentaire dans un magasin Ecphoria
description: "Guide pas à pas : charger les pages Confluence Cloud et les fichiers SharePoint d'un client dans un magasin Ecphoria géré, avec les permissions de la source, par cinq jobs et deux workflows."
---

**Objectif** : rendre interrogeables, par recherche hybride, les documents d'un client (Confluence Cloud,
SharePoint) **avec leurs permissions** : une personne ne retrouve que ce qu'elle pouvait déjà lire à la
source. Le pipeline `corpus` extrait, nettoie, charge dans un magasin Ecphoria géré, puis tient les permissions
à jour.

> **État, à lire avant de commencer.** Ce guide décrit du code livré et testé **contre des simulations**
> de Confluence, de Microsoft Graph et d'Ecphoria. **L'image du pipeline n'a jamais été construite**, le magasin
> Ecphoria n'a jamais tourné sur un cluster, et **aucun tenant réel n'a été appelé**. La section
> [Ce qui n'est pas prouvé](#ce-qui-nest-pas-prouvé) dit le reste.

## À quoi il sert

```text
Confluence ─┐                                         ┌─▶ documents + ACL ─▶ magasin Ecphoria
            ├─▶ extract ─▶ clean ─▶ load ─▶ verify ───┘                       (recherche filtrée
SharePoint ─┘        └──────▶ acl_refresh (chaque heure) ──────────────────────▶ par permissions)
```

| Étape | Rôle |
|---|---|
| `extract` | liste les documents, télécharge les octets, lit les permissions et les aplatit en personnes |
| `clean` | convertit en Markdown (OCR de repli), retire le passe-partout et les doublons, note chaque rejet |
| `load` | envoie à Ecphoria : d'abord les ACL, puis les expirations, puis les contenus |
| `acl_refresh` | relit seulement les permissions et corrige les ACL, sans réindexer |
| `verify` | compare les comptes des manifestes à ceux d'Ecphoria ; code de sortie 3 en cas d'écart |

## Prérequis

- un magasin **`ecphoria`** géré dans le projet, déployé : le moteur n'est disponible que si l'opérateur de la
  plateforme a renseigné son image (sinon, la création répond 501) ; voir
  [Magasins gérés](/docs/data-platform/data-and-sql) ;
- les **identifiants de la source**, détenus par le projet, sous forme de connexions de type `http`
  (Confluence : un en-tête d'authentification ; Microsoft Graph : l'obtention OAuth d'une connexion `http`) ;
- un **magasin d'objets** pour le travail (une connexion `s3` du projet : octets, Markdown, manifestes) ;
- l'**image du pipeline** (`runtime-images/corpus`), construite par votre CI : elle ne l'a jamais été ;
- un dépôt git contenant `pipelines/corpus` (le job `dlt` le clone), et une **infrastructure** pour planifier.

## 1. Créer le magasin Ecphoria

Créez un magasin `ecphoria` dans le projet. Pour du français et de l'anglais, le profil lexical
`multilingual` est le bon choix : il est **fixe** après la création, comme le fournisseur de vecteurs. Si vos
clients externes interrogent l'index, déclarez leurs clés **par empreinte** (`client_keys`, rôle `service`) et leurs
pods (`external_clients`) : ces deux options se modifient plus tard.

Relevez l'`id` de la connexion `ecphoria` que la plateforme crée avec le magasin : c'est lui qu'il faut lier.

## 2. Créer les connexions de la source et du stockage

- `http` Confluence : l'adresse du site (`https://<site>.atlassian.net/wiki`) et l'en-tête d'authentification ;
- `http` Microsoft Graph, si SharePoint est utilisé ;
- `s3` : le bucket du corpus.

## 3. Créer les cinq jobs

Les gabarits sont dans `pipelines/corpus/deploy/jobs/` (`extract.json`, `clean.json`, `load.json`,
`acl-refresh.json`, `verify.json`). Chacun est un job de type `dlt` :

```json
{
  "name": "corpus-load",
  "timeout_seconds": 7200,
  "max_retries": 0,
  "options": {
    "type": "dlt",
    "repository": { "type": "git", "url": "<URL>", "revision": "main", "username": "<GIT_USER>", "password": "<GIT_TOKEN>" },
    "project_dir": "pipelines/corpus",
    "python_path": "src",
    "module": "graal_corpus.load",
    "docker_image": "<IMAGE_DU_PIPELINE>",
    "env": { "CORPUS_ECPHORIA_PROJECT": "kb", "CORPUS_MAX_RUNTIME_MINUTES": "45", "CORPUS_PUBLIC_AS_UNRESTRICTED": "0" },
    "connection_bindings": [
      { "connection_id": "<ID_CONNEXION_S3_DU_CORPUS>", "role": "destination", "prefix": "STORE" },
      { "connection_id": "<ID_CONNEXION_DU_MAGASIN_ECPHORIA>", "role": "destination", "prefix": "ECPHORIA" }
    ]
  }
}
```

Remplacez les marqueurs `<…>` ; supprimez les liaisons des sources que vous n'utilisez pas. Les **rôles** des
liaisons Ecphoria sont fixés : `load` et `acl-refresh` en `destination` (clé d'écriture), `verify` aussi en `destination`
(clé d'écriture : une clé de lecture seule ne voit pas les documents restreints, donc ses comptes sont tronqués, et `verify`
refuse alors de conclure). L'identité du job a besoin de `/datastore/edit` sur le magasin, et le magasin doit être du même
projet. Le délai du job reste supérieur à `CORPUS_MAX_RUNTIME_MINUTES`.

```bash
graalctl jobs create --project <PROJET> -f pipelines/corpus/deploy/jobs/load.json
```

## 4. Créer les deux workflows

`pipelines/corpus/deploy/workflows/` contient `corpus-sync` (chaque nuit : `extract`, `clean`, `load` de chaque
conteneur, quatre en parallèle, puis `verify`) et `corpus-acl-refresh` (chaque heure : les permissions seules).
Remplacez `<ID_INFRASTRUCTURE>` (une planification cron l'exige) et les `ref` `<ID_JOB_…>` par les identifiants des jobs.
L'entrée `containers` est la liste des conteneurs à traiter, `<source>/<conteneur>` :

```json
["confluence/ENG", "sharepoint/<siteId>/<driveId>"]
```

On la dresse avec `python -m graal_corpus.containers target=confluence` ou
`python -m graal_corpus.containers target=sharepoint site=<siteId>`. Les étapes suivantes de `corpus-sync` tournent même si une
précédente a échoué (`trigger_rule: all_done`) : chaque étape est reprenable.

## 5. Premier run

Lancez `corpus-sync` sur **un seul petit conteneur**. Chaque étape imprime un résumé JSON : `complete`, `stopped`,
nombre de documents, erreurs. Un `stopped` non vide avec `complete: false` n'est pas un échec : voir
[Exploitation](#exploitation). Puis `verify` compare les comptes d'Ecphoria (`documents`, `sections`) à ceux du manifeste.

## Permissions

- La permission d'un document est **l'intersection de ses couches** : espace, puis restrictions de page et
  d'ancêtres pour Confluence ; bibliothèque, dossiers, puis fichier pour SharePoint. Une couche est l'union de ses entrées.
- Le résultat est **aplati en personnes** (`user:<courriel en minuscules>`) ; `group:<id>` n'est émis que pour une union
  pure. Un courriel masqué côté Confluence devient `atlassian:<accountId>`.
- **Échec fermé** : une couche vide ou illisible donne `[]` (personne ne voit). Jamais « tout le monde » par défaut. Une entrée
  non résolue n'ouvre rien ; elle est comptée (`acl_unresolved`).
- « Public dans l'organisation » donne `["org:all"]`, et seulement avec `CORPUS_PUBLIC_AS_UNRESTRICTED=1` « sans
  restriction ».
- Les permissions de **chaque fichier SharePoint** sont lues par défaut (`CORPUS_FILE_PERMISSIONS=always`) : un appel par
  fichier, le seul mode exact. `auto` et `never` économisent des appels **au prix d'un sur-partage possible** (un fichier à
  permissions uniques plus étroites que son dossier peut être indexé avec celles du dossier) : à choisir en connaissance
  de cause.
- Les liens de partage non nominatifs (anonyme, organisation) sont **ignorés et comptés** (`ignored_links`).

## Exploitation

**Reprise.** Un run est borné : `CORPUS_MAX_RUNTIME_MINUTES` (45 par défaut), et l'étape s'arrête avant l'expiration du
jeton OAuth de la liaison (qui n'est jamais renouvelé pendant un run). Un arrêt sur la limite est un **succès partiel** ; le
run suivant reprend là où l'étape s'est arrêtée. Rejouer ne double rien : le contenu est adressé par son SHA-256 et `load`
ne renvoie que ce qui a changé. Si deux étapes visent le même conteneur, la seconde sort en code 75 (verrou).

**Quotas et débit.** Les API des sources répondent 429 : les requêtes sont reprises (`CORPUS_HTTP_MAX_RETRIES`, 6, en
respectant `Retry-After`). `CORPUS_MAX_PAGES` plafonne l'inventaire (au-delà : incomplet). Les lots de `load` sont bornés
(200 documents, 8 Mo par lot : `CORPUS_LOAD_BATCH_DOCS`, `CORPUS_LOAD_BATCH_MB`). Le mode `always` de permissions coûte un
appel par fichier SharePoint.

**Que lire.** Le travail se range dans le magasin d'objets :

| Clé | Contenu |
|---|---|
| `manifests/<source>/<conteneur>.jsonl` | **la vérité courante** : une ligne par document (`path`, `acl`, `acl_unresolved`, `clean`, `loaded`, `load_error`, `deleted_at`…) |
| `state/<source>/<conteneur>.json` | curseur de delta, verrou, résumé des derniers runs |
| `tables/corpus/<table>/*.parquet` | reflet pour l'analyse (dlt) : `corpus_documents`, `corpus_permissions`, `corpus_rejections`, `corpus_runs` |

Les manifestes font foi ; les tables Parquet les reflètent (`CORPUS_TABLES=0` les désactive, leur échec ne fait jamais
échouer une étape). `corpus_rejections` dit pourquoi un document n'est pas chargé (`too_short`, `boilerplate_only`,
`duplicate`, `near_duplicate`, `needs_ocr`, `unsupported_type`, `too_large`, `convert_error`, `convert_timeout`) ;
`corpus_runs` garde les résumés de chaque étape. Pour les permissions, regardez `acl_empty` (documents que personne ne voit) et
`acl_unresolved_docs` dans le résumé d'`extract`.

## Ce qui n'est pas prouvé

- **Aucun tenant réel** : Confluence Cloud, Microsoft Graph et Ecphoria sont simulés d'après la documentation des API. Les
  formes réelles des permissions, des restrictions, des groupes, du delta SharePoint (`eTag`, facette `shared`) et des
  courriels masqués sont à vérifier au premier essai (liste dans `pipelines/corpus/README.md`).
- **L'image du pipeline n'a jamais été construite ni testée** (aucun démon Docker là où elle a été écrite). Hors image, le
  verrou de ses 81 paquets s'installe avec ses empreintes, `pip check` passe, les imports, la conversion HTML, un pipeline dlt
  vers Parquet et la suite du pipeline passent sur les versions du verrou, et les licences déclarées ont été relevées
  (`runtime-images/README.md`). Restent à la CI : la construction, le contrôle de l'utilisateur, de tini, du rootfs en
  lecture seule et du réseau coupé, Tesseract `fra`+`eng` et les paquets Debian.
- **Le magasin Ecphoria n'a jamais tourné sur un cluster** ; la liaison d'un job à ce magasin n'est éprouvée que par
  rendu de gabarits. Son adresse est en http clair par défaut ; le TLS optionnel est prouvé par rendu et par trois nœuds lancés hors
  cluster.
- **Les bancs d'échelle sont synthétiques** : aucun volume réel n'a été traité.
- **Périmètre** : Confluence Cloud seulement ; pièces jointes Confluence hors périmètre ; l'OCR ne connaît que `fra+eng`.
- Les suppressions SharePoint sont vues par `acl_refresh` dans tous les modes (en `auto` et `never` par le delta de la
  bibliothèque, sans avancer son curseur) ; cela n'est prouvé que sur le faux Graph.
- Le verrou de conteneur est exclusif par écriture conditionnelle (`If-None-Match`, `If-Match`) ; ce comportement n'a été
  vérifié ni sur Ceph RGW ni sur SeaweedFS. Si le stockage le refuse, le pipeline revient à un verrou au mieux et le
  journal l'avertit une fois par run.
- Les modes `auto` et `never` peuvent sur-partager (voir Permissions).

Les décisions et leurs raisons sont consignées dans les ADR 0126 (le magasin) et 0127 (le pipeline) du dépôt du produit.
