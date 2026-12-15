# corpus — pipeline de gros corpus documentaire

Extrait des documents et leurs permissions depuis Confluence Cloud et SharePoint (Microsoft Graph),
les nettoie, puis les charge dans un magasin Ecphoria par son API de documents. Il est réutilisable :
il ne connaît du magasin que cette API et ne nomme aucun consommateur de l'index.

Il tourne comme des jobs de type `dlt` (ADR 0110) : la plateforme clone ce dépôt, puis lance
`python -m graal_corpus.<étape>`. Déploiement (jobs, workflows, liaisons) : `deploy/README.md`.
Image d'exécution : `runtime-images/corpus/`.

## Étapes

Une étape travaille sur un conteneur (un espace Confluence, ou `<siteId>/<driveId>` pour SharePoint).
Une bibliothèque SharePoint peut être limitée à des dossiers (`CORPUS_SHAREPOINT_FOLDERS`) : tout est listé, seuls
les fichiers du périmètre sont téléchargés ; un fichier dont la chaîne de dossiers est incomplète est écarté
(`unscoped` du résumé). Changer le périmètre relance une passe complète, qui retire les fichiers sortis.
Cible : `target=<source>/<conteneur>` en argument, ou `CORPUS_SOURCE` + `CORPUS_CONTAINER`.

| Module | Rôle |
|---|---|
| `graal_corpus.extract` | inventaire (Confluence) ou delta (SharePoint), octets bruts, métadonnées, permissions aplaties |
| `graal_corpus.clean` | conversion en Markdown, langue, passe-partout, doublons exacts et quasi-doublons |
| `graal_corpus.load` | envoi à Ecphoria : ACL, puis expirations, puis contenu |
| `graal_corpus.acl_refresh` | relit seulement les permissions, recalcule les ACL, constate les fichiers supprimés, pousse le tout (workflow horaire) |
| `graal_corpus.verify` | compare les comptes du manifeste (documents, restreints) à `/documents/stats` ; exige la clé d'écriture |
| `graal_corpus.containers` | liste les conteneurs (`target=confluence`, ou `target=sharepoint site=<siteId>`) |

Codes de sortie : 0 réussi (un arrêt sur la limite de temps est un succès partiel : la reprise continue
là où l'étape s'est arrêtée), 1 erreur (échec d'authentification, requêtes en échec), 2 configuration,
3 écart constaté par `verify`, 75 conteneur déjà verrouillé par une autre exécution. Chaque étape
imprime un résumé JSON sur la sortie standard.

L'extraction est limitée dans le temps (`CORPUS_MAX_RUNTIME_MINUTES`, 45 par défaut) : le jeton OAuth
d'une liaison n'est jamais renouvelé pendant un run (environ une heure pour Entra). L'étape s'arrête
aussi avant l'expiration annoncée du jeton (`_TOKEN_EXPIRES_AT`).

## Stockage

Un magasin d'objets (`s3://` en production via la liaison `STORE`, `file://` en test) :

| Clé | Contenu |
|---|---|
| `raw/<sha256>` | octets d'origine, adressés par leur contenu |
| `converted/<sha256>.md` | cache de conversion (par octets d'origine) |
| `clean/<chemin>.md` | Markdown nettoyé |
| `manifests/<source>/<conteneur>.jsonl` | la vérité courante : une ligne par document (champs ci-dessous) |
| `state/<source>/<conteneur>.json` et `.lock` | curseur de delta, verrou (création exclusive, voir « Verrou de conteneur ») |
| `tables/corpus/<table>/*.parquet` | tables d'observation publiées par dlt (documents, permissions, rejets, runs) |

Les manifestes font foi ; les tables Parquet sont un reflet pour l'analyse (`CORPUS_TABLES=0` les
désactive, leur échec n'échoue jamais une étape). Champs d'une ligne de manifeste : `path`, `source`,
`container`, `title`, `url`, `author`, `labels`, `mime`, `modified_at`, `version`, `raw_sha256`,
`raw_size`, `meta`, `acl`, `acl_unresolved`, `acl_checked_at`, `clean`, `loaded`, `load_error`,
`deleted_at` (détail dans `src/graal_corpus/manifest.py`).

Chemins de documents (stables, jamais le titre) : `confluence/<hôte du site>/<clé d'espace>/<id de page>`
et `sharepoint/<siteId>/<driveId>/<itemId>`.

## Permissions

Modèle : la permission d'un document est l'intersection de ses couches (espace puis restrictions de
page et d'ancêtres pour Confluence ; bibliothèque puis dossiers puis fichier pour SharePoint) ; une
couche est l'union de ses entrées. Le résultat est aplati en utilisateurs (`user:<courriel en
minuscules>`) ; `group:<id>` n'est émis que pour une union pure (une seule couche restrictive).
Principaux : `user:`, `group:`, `org:all`, ou `null`.

Échec fermé : `[]` (personne ne voit) dès qu'une couche est vide ou illisible ; jamais `null` par
défaut. `null` (sans restriction) seulement si la source dit « public dans l'organisation » ET
`CORPUS_PUBLIC_AS_UNRESTRICTED=1` ; sinon `["org:all"]`. Un courriel masqué côté Confluence devient
`atlassian:<accountId>`. Les entrées non résolues sont comptées (`acl_unresolved`) sans être émises.

Permissions SharePoint : par défaut (`CORPUS_FILE_PERMISSIONS=always`) les permissions de chaque
fichier sont lues, un appel par fichier : c'est le seul mode exact. `auto` économise des appels au prix
d'un risque de sur-partage, à ne choisir qu'en connaissance de cause : les permissions du dossier parent
sont lues une fois par run, et celles d'un fichier seulement s'il porte la facette `shared` ou s'il fait
partie des `CORPUS_PERMISSION_PROBE` premiers fichiers de son dossier (une divergence marque le dossier
comme divergent, et tous ses fichiers sont alors lus). Avec `never`, seuls les dossiers comptent. Les liens de partage dont la portée n'est pas « utilisateurs précis » sont
ignorés et comptés (`ignored_links`).

Fichier de correspondances facultatif (`CORPUS_PRINCIPAL_OVERRIDES`, JSON) : `principals` (clé de
principal source vers liste de principaux C1) et `m365_groups` (groupe de site SharePoint vers groupe
Microsoft 365), pour ce que l'API ne résout pas seule.

Fichiers supprimés à la source : `acl_refresh` les voit dans tous les modes. En `always`, la relecture des
permissions de chaque fichier rend un 404. En `auto` et `never`, où les permissions d'un fichier sont déduites de
son dossier, l'existence est établie sans appel par fichier : `acl_refresh` lit le delta de la bibliothèque
depuis le `delta_link` enregistré par `extract` (une requête par page de changements) et en retire les éléments
`deleted`, un dossier supprimé emportant ses fichiers. Le curseur n'est jamais avancé ni écrit : `extract` en
reste seul propriétaire. Sans `delta_link` (premier run, balayage interrompu) ou si le delta est expiré
(404, 410), repli sur un `GET /drives/{d}/items/{id}?$select=id` par fichier, un 404 valant suppression.
Le fichier est alors marqué supprimé puis expiré par le chargement, sans renvoyer aucun document.

## Nettoyage

- Conversion dans des processus enfants (`fork`) avec délai et arrêt forcé (`CORPUS_CONVERT_TIMEOUT_S`,
  `CORPUS_CONVERT_MEMORY_MB`, `CORPUS_CLEAN_WORKERS`) : un fichier piégé ne fige pas l'étape.
- Formats : html, docx, pptx, xlsx, pdf (MarkItDown), texte brut, images. Un PDF sans texte, ou une
  image, passe par l'OCR (pypdfium2 + tesseract, `CORPUS_OCR_LANGUAGES`, `CORPUS_OCR_MAX_PAGES`) ; si
  tesseract est absent le document est rejeté `needs_ocr`, et réessayé quand il apparaît.
- Raisons de rejet : `too_large` (`CORPUS_MAX_RAW_MB`), `unsupported_type`, `convert_error`,
  `convert_timeout` (ces quatre sont définitives), `needs_ocr`, `too_short` (`CORPUS_MIN_CHARS`),
  `boilerplate_only`, `duplicate`, `near_duplicate`. `CORPUS_CLEAN_FORCE=1` rejoue tout.
- Passe-partout : une ligne présente dans plus de `CORPUS_BOILERPLATE_THRESHOLD` des documents du
  conteneur (au moins `CORPUS_BOILERPLATE_MIN_DOCS` documents) est retirée ; les blocs de code sont
  intacts.
- Doublons : identité exacte du Markdown, puis simhash 64 bits sur des tri-mots, distance de Hamming
  au plus `CORPUS_SIMHASH_DISTANCE` (3), index par bandes (exact par le principe des tiroirs),
  seulement pour les textes d'au moins `CORPUS_NEAR_DUP_MIN_CHARS` caractères. Deux documents ne sont
  doublons que si leurs ACL sont identiques : on ne cache jamais un document visible derrière un
  document restreint. Le plus récent est gardé (égalité : le plus petit chemin).
- Langue : heuristique de mots courants (fr, en, de, es, it, pt, nl, sinon `und`), sans dépendance.

## Chargement

`load` envoie par lots (au plus 200 documents et 8 Mo, `CORPUS_LOAD_BATCH_DOCS`,
`CORPUS_LOAD_BATCH_MB`), dans cet ordre : ACL (`CORPUS_ACL_BATCH`), expirations
(`CORPUS_EXPIRE_BATCH`), contenu ; les révocations passent donc avant tout. Il ne renvoie que ce qui a
changé (empreintes du contenu, de l'ACL et des facettes dans `loaded`). Erreurs par document :
`load_error`, réessayées au run suivant. Projet cible : `CORPUS_ECPHORIA_PROJECT` (`kb`), taille visée
des sections : `CORPUS_TARGET_CHARS`. `verify` tolère `CORPUS_VERIFY_TOLERANCE` documents d'écart.

## Vérification

`verify` compare, au niveau du projet, `documents`, `by_source`, `by_container` et `restricted` de
`GET /documents/stats` aux manifestes. `restricted` compte des documents distincts dont l'ACL n'est pas nulle,
une ACL vide `[]` comprise (personne ne voit : c'est la plus restreinte) ; côté manifeste, on compte l'ACL
**chargée** (`loaded.acl_sha256`), car l'ACL du manifeste peut être en avance tant que `load` n'a pas tourné. Un
écart de `restricted` est une dérive comme les autres (code 3). Avec une cible `source/conteneur`, seul
`by_container` est comparé : les statistiques n'ont pas de `restricted` par conteneur.

**`verify` exige la clé d'écriture** (rôle `destination` de la liaison `ECPHORIA`, aussi valable avec une clé de
service ou d'administration). Une clé de lecture seule ne voit que les documents non restreints, donc ses comptes
sont tronqués. Quand les comptes reçus sont exactement ceux d'une vue de lecteur (`restricted = 0` alors que des
documents restreints sont attendus, et `documents` inférieur à l'attendu de ce même nombre), `verify` échoue avec
un message clair en configuration (code 2) au lieu de signaler une dérive. La détection est heuristique : une
clé de lecture seule dans un projet sans aucun document restreint ne se reconnaît pas, mais alors ses comptes
sont exacts.

## Verrou de conteneur

Chaque étape prend `state/<source>/<conteneur>.lock` (durée de vie 3 h, mêmes champs `run_id`, `stage`,
`expires_at` qu'avant : un run d'une version précédente reste compatible). La prise est exclusive quand le
stockage sait écrire sous condition : création avec `If-None-Match: *` sur S3 (`pipe_file(..., mode="create")` de
s3fs), `os.link` d'un fichier complet en local. Un verrou expiré ou illisible est repris par un remplacement
conditionnel (`If-Match` sur l'ETag lu en S3 ; relecture puis renommage atomique en local, avec une fenêtre de
quelques microsecondes), jamais par un PUT aveugle ; si un autre run l'a repris avant, on relit. Si le stockage
refuse les écritures conditionnelles (`NotImplemented`, paramètre inconnu), l'étape revient au contrôle puis
écriture d'avant et le journal porte, une fois par run, un avertissement `lock_not_exclusive` qui nomme le risque.
Le verrou n'est libéré que s'il est encore celui du run (un verrou repris après expiration n'est pas supprimé).

## Variables

Liaisons de connexions (ADR 0109, 0112), préfixes par défaut : `CONFLUENCE_*` et `GRAPH_*` (liaison
`http`, rôle source), `STORE_*` (liaison `s3`, rôle destination), `ECPHORIA_BASE_URL`,
`ECPHORIA_API_KEY`, `ECPHORIA_TENANT`, `ECPHORIA_SSLROOTCERT` (magasin Ecphoria). Les préfixes se
changent par `CORPUS_PREFIX_CONFLUENCE`, `CORPUS_PREFIX_GRAPH`, `CORPUS_PREFIX_ECPHORIA`,
`CORPUS_PREFIX_STORE`.

L'adresse d'une connexion `http` n'a pas de chemin (la plateforme le refuse) : `https://graph.microsoft.com` (le pipeline
ajoute `/v1.0`) et `https://<site>.atlassian.net`. Obtenir les accès chez Atlassian et Microsoft : guide public
`docs/site/fr/guides/document-corpus.md`, « Obtenir les accès à la source ».

Ordre de priorité des réglages : environnement, puis `GRAAL_WORKFLOW_PARAMETERS` (JSON), puis les
arguments `clé=valeur` (le dernier gagne).

| Variable | Défaut | Rôle |
|---|---|---|
| `CORPUS_STORAGE_URL` | liaison `STORE` | racine du magasin d'objets (`file:///tmp/corpus` pour un essai local) |
| `CORPUS_SOURCE` | | `confluence` ou `sharepoint` |
| `CORPUS_CONTAINER` | | clé d'espace, ou `<siteId>/<driveId>` |
| `CORPUS_SITE` | | site SharePoint, pour `graal_corpus.containers` |
| `CORPUS_ECPHORIA_PROJECT` | `kb` | projet du magasin |
| `CORPUS_TARGET_CHARS` | 1500 | taille visée des sections |
| `CORPUS_LOAD_BATCH_DOCS` | 200 | documents par lot (plafonné à 200) |
| `CORPUS_LOAD_BATCH_MB` | 8 | taille d'un lot (plafonné à 8) |
| `CORPUS_ACL_BATCH` | 500 | mises à jour d'ACL par appel |
| `CORPUS_EXPIRE_BATCH` | 200 | chemins expirés par appel |
| `CORPUS_MAX_RUNTIME_MINUTES` | 45 | durée maximale d'une étape |
| `CORPUS_MAX_PAGES` | 100000 | plafond de pages d'inventaire (au-delà : incomplet) |
| `CORPUS_HTTP_MAX_RETRIES` | 6 | reprises sur 429, 5xx, erreurs réseau (`Retry-After` respecté) |
| `CORPUS_HTTP_TIMEOUT` | 60 | délai d'une requête, en secondes |
| `CORPUS_EXTENSIONS` | docx,pptx,xlsx,pdf,html,htm,md,markdown,txt,csv,rst,png,jpg,jpeg,tif,tiff | extensions SharePoint retenues |
| `CORPUS_MAX_RAW_MB` | 50 | taille maximale d'un fichier |
| `CORPUS_SHAREPOINT_FOLDERS` | | dossiers à garder, séparés par `\|` (`Procédures\|Formation/2026`), casse ignorée ; vide = toute la bibliothèque |
| `CORPUS_SHAREPOINT_EXCLUDE_FOLDERS` | | dossiers à écarter, même forme ; l'emporte sur la liste précédente |
| `CORPUS_CONFLUENCE_SITE_HOST` | hôte de la liaison | hôte du site dans les chemins ; obligatoire avec `CORPUS_CONFLUENCE_CLOUD_ID` |
| `CORPUS_CONFLUENCE_CLOUD_ID` | | cloudId du site : les appels passent par `<liaison>/ex/confluence/<cloudId>` (jeton à portées, compte de service Atlassian ; liaison vers `https://api.atlassian.com`) |
| `CORPUS_CONFLUENCE_ORG_GROUPS` | | ids de groupes Confluence équivalents à toute l'organisation |
| `CORPUS_FILE_PERMISSIONS` | `always` | `always` (exact), `auto` ou `never` (moins d'appels, sur-partage possible) |
| `CORPUS_PERMISSION_PROBE` | 2 | fichiers sondés par dossier, en mode `auto` |
| `CORPUS_MAX_GROUP_MEMBERS` | 50000 | au-delà, le groupe est non résolu |
| `CORPUS_PRINCIPAL_OVERRIDES` | | chemin du fichier de correspondances |
| `CORPUS_PUBLIC_AS_UNRESTRICTED` | 0 | `1` : « public » devient `null` au lieu de `org:all` |
| `CORPUS_MIN_CHARS` | 100 | en dessous : `too_short` |
| `CORPUS_MAX_MARKDOWN_CHARS` | 2000000 | au-delà, le document est rejeté `too_large` |
| `CORPUS_CONVERT_TIMEOUT_S` | 120 | délai d'une conversion |
| `CORPUS_CONVERT_MEMORY_MB` | 0 | limite mémoire d'un enfant (0 : aucune) |
| `CORPUS_CLEAN_WORKERS` | 2 | conversions en parallèle |
| `CORPUS_BOILERPLATE_THRESHOLD` | 0.5 | fréquence au-delà de laquelle une ligne est du passe-partout |
| `CORPUS_BOILERPLATE_MIN_DOCS` | 8 | documents minimum pour juger le passe-partout |
| `CORPUS_SIMHASH_DISTANCE` | 3 | distance de Hamming des quasi-doublons |
| `CORPUS_NEAR_DUP_MIN_CHARS` | 300 | longueur minimale pour la recherche de quasi-doublons |
| `CORPUS_OCR_LANGUAGES` | `fra+eng` | langues tesseract |
| `CORPUS_OCR_MAX_PAGES` | 30 | pages OCR par PDF |
| `CORPUS_CLEAN_FORCE` | 0 | rejoue le nettoyage de tout le conteneur |
| `CORPUS_TABLES` | 1 | publier les tables Parquet |
| `CORPUS_VERIFY_TOLERANCE` | 0 | écart toléré par `verify` |

## Lancer à la main (stockage local)

```sh
cd pipelines/corpus
export UV_PROJECT_ENVIRONMENT=/opt/venvs/lacydon-corpus   # hors du dépôt
uv sync
export CORPUS_STORAGE_URL=file:///tmp/corpus CORPUS_SOURCE=confluence CORPUS_CONTAINER=ENG
export CONFLUENCE_BASE_URL=https://<site>.atlassian.net CONFLUENCE_AUTH_HEADER='Basic …'
export ECPHORIA_BASE_URL=http://<hôte>:8432 ECPHORIA_API_KEY=<clé>
for etape in extract clean load verify; do PYTHONPATH=src uv run python -m graal_corpus.$etape; done
# ou, avec la cible en argument : python -m graal_corpus.extract target=confluence/ENG
# SharePoint : CORPUS_SOURCE=sharepoint CORPUS_CONTAINER=<siteId>/<driveId> et GRAPH_AUTH_HEADER='Bearer …'
```

## Tests

```sh
cd pipelines/corpus && UV_PROJECT_ENVIRONMENT=/opt/venvs/lacydon-corpus uv run pytest -q
```

Les sources (Confluence, Graph) et Ecphoria sont simulés (`src/graal_corpus/fakes/`, sur
`httpx.MockTransport`). Le test de bout en bout rejoue extract, clean, load et verify contre le faux
Ecphoria. Le même scénario peut tourner contre un vrai Ecphoria (ignoré sinon) :

```sh
CORPUS_LIVE_ECPHORIA_URL=http://<hôte>:8432 CORPUS_LIVE_ECPHORIA_KEY=<clé rédacteur> \
  [CORPUS_LIVE_ECPHORIA_SERVICE_KEY=<clé service>  CORPUS_LIVE_ECPHORIA_TENANT=<locataire> \
   CORPUS_LIVE_ECPHORIA_SSLROOTCERT=<ca.pem>] \
  UV_PROJECT_ENVIRONMENT=/opt/venvs/lacydon-corpus uv run pytest -q tests/test_live.py -s
```

Le projet est unique par exécution (`corpus-live-<hex>`) et les documents créés sont expirés à la fin.
Sans clé `service`, les assertions de recherche sont sautées.

Le stockage S3 a son test, ignoré par défaut lui aussi (le bucket existe déjà, tout est écrit sous un préfixe
unique puis effacé) :

```sh
CORPUS_LIVE_S3_ENDPOINT=http://<hôte> CORPUS_LIVE_S3_BUCKET=<bucket> CORPUS_LIVE_S3_KEY=<clé> \
  CORPUS_LIVE_S3_SECRET=<secret> uv run pytest -q tests/test_live_s3.py
```

Sur la plateforme, le même scénario se lance comme un job `dlt` : `file` `tests/live_job.py`, magasin d'essai lié
en `destination` avec le préfixe `ECPHORIA`, clé de service d'essai dans `env`.

## Ce qui n'est pas prouvé

Les sources sont simulées, d'après la documentation des API : aucun Confluence ni aucun tenant Microsoft 365
réel n'a été appelé. Ecphoria, lui, est réel dans `tests/test_live.py` et `tests/live_job.py`. À vérifier au
premier essai réel :

- Confluence, vu le 2026-12-14 en lecture anonyme sur un site public : `GET /spaces`, `/spaces/{id}/pages`,
  `/spaces/{id}/permissions` (v2) et `/content?expand=restrictions…` (v1) répondent 200 avec les champs que le code lit. Ce
  dernier appel n'est plus dans la référence v1 d'Atlassian : il peut disparaître.
- Confluence : forme de `GET /spaces/{id}/permissions` (v2, opération `read`) ; forme et troncature des
  `expand=restrictions.read.restrictions.user,group` du `/content` v1 en masse ; `include-labels=true`
  sur la page v2 ; identifiant de groupe dans les restrictions ; ancêtres de type dossier
  (`/folders/{id}`) ; visibilité des courriels (`/user?accountId=`) ; groupes « toute l'organisation »
  déclarés à la main par id ; pièces jointes hors périmètre ; un appel de corps par page modifiée.
- Graph : `eTag` du delta comme version, facette `shared`, `grantedToV2` / `grantedToIdentitiesV2`,
  formats des claims de site, découverte du groupe M365 d'un site par `mailNickname`, correspondance
  propriétaires/membres, `Visitors` non résolu, UPN `#EXT#`, redirection de téléchargement sans en-tête
  `Authorization`.
- Modes `auto` et `never` de `CORPUS_FILE_PERMISSIONS` : un fichier à permissions uniques plus étroites
  que son dossier, non partagé et hors de l'échantillon sondé, est indexé avec les permissions du
  dossier (sur-partage). Le défaut `always` n'a pas ce risque, au prix d'un appel par fichier.
- Détection des suppressions par `acl_refresh` en modes `auto` et `never` : seulement simulée. À vérifier au
  premier essai réel que le delta Graph, relu depuis le `delta_link` de `extract`, rapporte bien `deleted` pour
  un fichier supprimé, et ce qu'il rapporte pour les fichiers sous un dossier supprimé (le code ne suppose que
  le dossier cité ; les fichiers plus profonds sont repris par le 404 de leur dossier parent). Un fichier
  supprimé puis restauré avant le run n'est pas vu comme supprimé.
- Le passe-partout est recalculé à chaque nettoyage ; un document déjà nettoyé ne change que s'il est
  reconverti.
- Le verrou de conteneur est exclusif par écriture conditionnelle (voir « Verrou de conteneur »). Vérifié par
  `tests/test_live_s3.py` sur des serveurs réels (Ceph RGW 19.2.0 et 20.2.4, SeaweedFS 4.47) : douze écrivains
  simultanés, un seul gagnant, à la création comme à la reprise. Pas vérifié sur AWS S3. Un serveur qui ignorerait
  l'en-tête sans le refuser donnerait un verrou non exclusif sans que le repli le signale : lancer ce test sur tout
  autre serveur. Le remplacement d'un verrou expiré n'est exact qu'en S3 ; en local il laisse une fenêtre de quelques microsecondes. Le `fork` des conversions a lieu avec des fils natifs déjà présents (pyarrow, pandas) :
  l'avertissement correspondant est ignoré dans les tests.
- `verify` compare `restricted` (voir « Vérification »), d'après un comportement établi du serveur réel (documents
  distincts, `[]` compté, comptes entiers seulement pour les clés d'écriture, de service et d'administration)
  et observé avec la clé d'écriture d'un magasin réel (2026-12-13). La détection d'une clé de lecture seule est une
  heuristique.
- La remise des paramètres de tâche par `GRAAL_WORKFLOW_PARAMETERS` ou par arguments est supposée
  (les deux sont lus).
- Les cinq jobs séparés, les deux workflows et la liaison `s3` n'ont pas tourné sur un cluster. Le scénario complet
  y a tourné le 2026-12-13 dans un seul job `dlt` (`tests/live_job.py`), magasin `ecphoria` lié en `destination`,
  sources simulées et stockage local au pod. Une liaison `http` portant `ECPHORIA_BASE_URL` et
  `ECPHORIA_API_KEY` reste possible pour un Ecphoria hors plateforme.
