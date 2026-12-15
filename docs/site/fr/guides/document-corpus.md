---
title: Un corpus documentaire dans un magasin Ecphoria
description: "Guide pas à pas : charger les pages Confluence Cloud et les fichiers SharePoint d'un client dans un magasin Ecphoria géré, avec les permissions de la source, par cinq jobs et deux workflows."
---

**Objectif** : rendre interrogeables, par recherche hybride, les documents d'un client (Confluence Cloud,
SharePoint) **avec leurs permissions** : une personne ne retrouve que ce qu'elle pouvait déjà lire à la
source. Le pipeline `corpus` extrait, nettoie, charge dans un magasin Ecphoria géré, puis tient les permissions
à jour.

> **État, à lire avant de commencer.** Le scénario complet a tourné sur un cluster, contre un vrai magasin Ecphoria, avec
> des sources **simulées**. **Aucun tenant Confluence ou Microsoft 365 réel n'a encore été lu** : commencez par un espace et un
> site de test. La section [Ce qui n'est pas prouvé](#ce-qui-nest-pas-prouvé) dit le reste.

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
- les **accès à la source** : voir [Obtenir les accès à la source](#obtenir-les-accès-à-la-source) ;
- un **magasin d'objets** pour le travail (une connexion `s3` du projet : octets, Markdown, manifestes) ;
- l'**image du pipeline**, construite depuis `runtime-images/corpus` ;
- un dépôt git contenant `pipelines/corpus` (le job `dlt` le clone), et une **infrastructure** pour planifier.

## Obtenir les accès à la source

À faire une fois, par un administrateur de chaque outil. Pour un premier essai, limitez-vous à **un espace** Confluence et **un
site** SharePoint, avec deux personnes aux droits différents pour vérifier le filtrage.

### Confluence Cloud

1. **Créez un compte Atlassian dédié** (par exemple `corpus-lecture@votre-domaine`) et donnez-lui l'accès à Confluence. Il
   consomme une licence. N'utilisez pas le compte d'une personne.
2. **Donnez-lui la lecture de l'espace de test** : *Paramètres de l'espace* → *Utilisateurs* → *Ajouter des personnes*, rôle de
   **lecteur** (*Viewer*). Vérifiez qu'aucun groupe ne lui donne plus.
3. **Pages restreintes** : une restriction de consultation écarte aussi ce compte. Une page qu'il ne voit pas n'est pas
   indexée. Ajoutez-le à la restriction des pages à inclure.
4. **Créez son jeton** : connecté avec ce compte, ouvrez
   <https://id.atlassian.com/manage-profile/security/api-tokens> → *Create API token* (le jeton **sans** portées), et choisissez une
   échéance. Le jeton n'est affiché qu'une fois.
5. **Courriels visibles** : les droits sont rapprochés par courriel. Si le profil d'une personne cache le sien, elle est connue
   comme `atlassian:<accountId>` et ne retrouve rien avec son seul courriel. Pour l'essai, vérifiez que les deux personnes le
   montrent à l'organisation.

Contrôle, depuis un poste (`curl` demande le jeton) :

```bash
curl -s -u 'corpus-lecture@votre-domaine' 'https://<site>.atlassian.net/wiki/api/v2/spaces?limit=5'
```

La réponse doit citer l'espace de test, et seulement les espaces que ce compte peut lire.

**Variante : compte de service Atlassian** (*Atlassian Administration* → *Directory* → *Service accounts*). Ses jetons ont
toujours des portées et passent par une autre adresse : connexion vers `https://api.atlassian.com`, et dans `env` des jobs
`extract` et `acl-refresh`, `CORPUS_CONFLUENCE_SITE_HOST=<site>.atlassian.net` et `CORPUS_CONFLUENCE_CLOUD_ID=<cloudId>` (lu
sur `https://<site>.atlassian.net/_edge/tenant_info`). Portées : `read:space:confluence`, `read:page:confluence`,
`read:folder:confluence`, `read:content-details:confluence`, `read:group:confluence`, `read:user:confluence`. Cette variante n'a
été essayée que sur des simulations : commencez par le compte dédié.

### SharePoint (Microsoft 365)

1. **Enregistrez une application** : <https://entra.microsoft.com> → *App registrations* → *New registration*, locataire
   unique, sans URI de redirection. Notez l'*Application (client) ID* et le *Directory (tenant) ID*.
2. **Ajoutez les permissions** : *API permissions* → *Add a permission* → *Microsoft Graph* → **Application permissions**, puis
   donnez le consentement administrateur.

   | Permission | Pourquoi | Portée |
   |---|---|---|
   | `Sites.Selected` | lire les fichiers et leurs droits | aucun site, tant que l'étape 4 n'est pas faite |
   | `GroupMember.Read.All` | savoir qui est dans un groupe | **tout l'annuaire**, en lecture |
   | `User.Read.All` | connaître le courriel d'une personne | **tout l'annuaire**, en lecture |

   Les deux dernières ne se limitent pas à un site. Sans elles, les droits donnés par groupe ne se résolvent pas et les
   documents concernés ne sont visibles de personne.
3. **Créez un secret** : *Certificates & secrets* → *New client secret*. Copiez sa **valeur** : elle n'est affichée qu'une fois.
4. **Ouvrez le seul site de test** à l'application. En PowerShell, avec un compte administrateur SharePoint membre du site :

   ```powershell
   Connect-MgGraph -Scopes "Sites.FullControl.All"
   $site = Get-MgSite -SiteId "<tenant>.sharepoint.com:/sites/<nom-du-site>"
   New-MgSitePermission -SiteId $site.Id -BodyParameter @{
     roles = @("read")
     grantedToIdentities = @(@{ application = @{ id = "<CLIENT_ID>"; displayName = "corpus-lecture" } })
   }
   $site.Id   # le <siteId> des conteneurs
   ```

5. **Contrôlez les droits lus.** Comparez, pour un fichier partagé avec plusieurs personnes, la réponse de
   `GET /drives/{driveId}/items/{itemId}/permissions` aux droits affichés dans SharePoint. Microsoft précise qu'un appelant qui
   n'est pas propriétaire ne reçoit que les droits qui le concernent : le rôle `read` peut donc ne pas suffire, et ce n'est pas
   encore vérifié. Une liste incomplète **cache** des documents, elle n'en ouvre jamais. Dans ce cas, refaites l'étape 4 avec le
   rôle `fullcontrol` sur ce seul site : l'application pourrait alors aussi y écrire, même si le pipeline ne fait que lire.

## 1. Créer le magasin Ecphoria

Créez un magasin `ecphoria` dans le projet. Pour du français et de l'anglais, le profil lexical
`multilingual` est le bon choix : il est **fixe** après la création, comme le fournisseur de vecteurs. Si vos
clients externes interrogent l'index, déclarez leurs clés **par empreinte** (`client_keys`, rôle `service`) et leurs
pods (`external_clients`) : ces deux options se modifient plus tard.

Relevez l'`id` de la connexion `ecphoria` que la plateforme crée avec le magasin : c'est lui qu'il faut lier.

## 2. Créer les connexions de la source et du stockage

L'URL de base d'une connexion `http` n'a **pas de chemin** : ni `/wiki`, ni `/v1.0`. Les jetons et secrets se saisissent dans
le champ « Valeur du secret » : la plateforme les scelle et ne les réaffiche jamais.

| Connexion | URL de base | Authentification | Autres champs |
|---|---|---|---|
| `http` Confluence | `https://<site>.atlassian.net` | Basique | utilisateur : le courriel du compte ; secret : son jeton d'API |
| `http` Microsoft Graph | `https://graph.microsoft.com` | OAuth 2.0, identifiants client | URL de jeton `https://login.microsoftonline.com/<ID_TENANT>/oauth2/v2.0/token` ; `client_id` ; périmètre `https://graph.microsoft.com/.default` ; secret : le secret client |
| `http` site SharePoint | `https://<tenant>.sharepoint.com` | Aucune | ouvre le téléchargement des fichiers ; à citer dans `connections` du job `extract` |
| `s3` | | | le bucket du corpus |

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
    "python_path": "pipelines/corpus/src",
    "module": "graal_corpus.load",
    "docker_image": "<IMAGE_DU_PIPELINE>",
    "env": { "CORPUS_ECPHORIA_PROJECT": "kb", "CORPUS_MAX_RUNTIME_MINUTES": "45", "CORPUS_PUBLIC_AS_UNRESTRICTED": "0" },
    "connections": ["<ID_CONNEXION_HTTP_DU_DEPOT_GIT>"],
    "connection_bindings": [
      { "connection_id": "<ID_CONNEXION_S3_DU_CORPUS>", "role": "destination", "prefix": "STORE" },
      { "connection_id": "<ID_CONNEXION_DU_MAGASIN_ECPHORIA>", "role": "destination", "prefix": "ECPHORIA" }
    ]
  }
}
```

Remplacez les marqueurs `<…>` ; supprimez les liaisons des sources que vous n'utilisez pas. Pour une bibliothèque SharePoint, `CORPUS_SHAREPOINT_FOLDERS` (dossiers séparés par `|`) limite l'extraction à
certains dossiers, et `CORPUS_SHAREPOINT_EXCLUDE_FOLDERS` en écarte : à poser **avant** le premier run quand une
bibliothèque mêle documents à indexer et documents sensibles. `connections` ouvre la sortie
réseau vers les hôtes qui ne sont pas des liaisons : le dépôt git et, pour `extract` avec SharePoint, le site SharePoint. Les **rôles** des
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

- **Aucun tenant réel** : Confluence Cloud et Microsoft Graph sont simulés d'après la documentation des API. Les
  formes réelles des permissions, des restrictions, des groupes, du delta SharePoint (`eTag`, facette `shared`) et des
  courriels masqués sont à vérifier au premier essai (liste dans `pipelines/corpus/README.md`).
- **Les cinq jobs séparés, les deux workflows et la liaison `s3`** n'ont pas tourné sur un cluster : le scénario y a tourné
  dans un seul job `dlt`, avec un stockage local.
- Le TLS optionnel du magasin Ecphoria n'est prouvé que hors cluster ; son adresse est en http clair par défaut.
- **Les bancs d'échelle sont synthétiques** : aucun volume réel n'a été traité.
- **Périmètre** : Confluence Cloud seulement ; pièces jointes Confluence hors périmètre ; l'OCR ne connaît que `fra+eng`.
- Les suppressions SharePoint sont vues par `acl_refresh` dans tous les modes (en `auto` et `never` par le delta de la
  bibliothèque, sans avancer son curseur) ; cela n'est prouvé que sur le faux Graph.
- Le verrou de conteneur est exclusif par écriture conditionnelle (`If-None-Match`, `If-Match`), vérifié sur Ceph RGW et
  SeaweedFS, pas sur AWS S3. Si le stockage le refuse, le pipeline revient à un verrou au mieux et le journal l'avertit.
- Les modes `auto` et `never` peuvent sur-partager (voir Permissions).

Les décisions et leurs raisons sont consignées dans les ADR 0126 (le magasin) et 0127 (le pipeline) du dépôt du produit.
