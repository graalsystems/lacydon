# ADR 0127 — Un pipeline de jobs « corpus documentaire » : de Confluence et SharePoint vers un magasin Ecphoria, permissions comprises

**Date** : 2026-12-12 · **Statut** : proposée (chantier « connaissance à grande échelle » ; à accepter par Vincent) ·
**Portée** : `pipelines/corpus/` (code, tests, gabarits de jobs et de workflows), `runtime-images/corpus/` (image),
documentation publique · **S'appuie sur** : [ADR 0110](0110-type-de-job-dlt-tire-de-git.md) (type de job `dlt` tiré de git),
[ADR 0109](0109-les-jobs-lient-leurs-connexions.md) (liaisons de job), [ADR 0112](0112-jeton-oauth-d-une-connexion-http-obtenu-par-le-run.md)
(jeton OAuth obtenu par le run), [ADR 0126](0126-magasin-gere-ecphoria.md) (le magasin `ecphoria`)

## Contexte

Un client veut qu'un client externe (assistants, agents) réponde à partir de **ses** documents : des centaines de milliers de
pages Confluence et de fichiers SharePoint, avec **les permissions de la source**. Une personne ne doit retrouver, par la
recherche, que ce qu'elle pouvait déjà lire à la source. Le magasin cible est un Ecphoria géré par la plateforme (ADR 0126),
qui filtre chaque lecture par les permissions portées par le document.

Il faut donc, pour chaque source : lister, télécharger, convertir en texte, nettoyer, calculer qui a le droit de lire, charger,
et garder les permissions à jour sans tout recharger.

## Décision

### 1. Un pipeline de jobs, pas un connecteur dans l'index

Le pipeline est **un ensemble de jobs `dlt`** (ADR 0110) tirés de ce dépôt, que des workflows enchaînent. Il ne vit pas dans
l'index, pour quatre raisons :

- l'index ne connaît du monde que son API de documents : il n'a ni identifiants de source, ni raison d'en détenir. Ici, les
  identifiants appartiennent **au projet** et arrivent par des liaisons de connexion (ADR 0109, 0112) ;
- la plateforme fournit déjà ce qu'un traitement de gros volume exige : exécution bornée, reprises, planification, journal,
  quotas, métriques de run, droits par identité de job ;
- calculer les permissions demande les API propres à chaque source ; ce savoir ne doit pas entrer dans l'index, qui reste
  réutilisable et ne nomme aucun consommateur ;
- le pipeline reste utilisable contre un Ecphoria hors plateforme (une liaison `http` portant `ECPHORIA_BASE_URL` et
  `ECPHORIA_API_KEY`).

### 2. Cinq étapes

| Étape (`python -m graal_corpus.<étape>`) | Rôle |
|---|---|
| `extract` | inventaire (Confluence) ou delta (SharePoint), octets bruts, métadonnées, permissions aplaties |
| `clean` | conversion en Markdown, OCR de repli, passe-partout, doublons exacts et quasi-doublons, langue, motif de chaque rejet |
| `load` | envoi à Ecphoria, par lots : ACL, puis expirations, puis contenu |
| `acl_refresh` | relit les permissions seules et pousse les ACL, sans réindexer (workflow horaire) |
| `verify` | compare les comptes des manifestes à `GET /documents/stats` |

Une étape travaille sur **un conteneur** (un espace Confluence, ou `<siteId>/<driveId>`). Le travail se range dans le magasin
d'objets du projet (liaison `s3`) : `raw/<sha256>` (octets d'origine), `clean/`, `manifests/…jsonl` (la vérité courante, une
ligne par document) et `state/` (curseur, verrou). Les tables Parquet publiées par dlt en sont un reflet pour l'analyse.
Deux workflows : `corpus-sync` (chaque nuit : extract, clean, load de chaque conteneur, puis verify) et `corpus-acl-refresh`
(chaque heure).

### 3. Le modèle de permissions

- **Intersection de couches, union dans une couche.** Un document est lisible par ceux que **chacune** de ses couches admet
  (Confluence : espace, puis restrictions de page et des ancêtres ; SharePoint : bibliothèque, dossiers, fichier). Une couche
  est l'union de ses entrées.
- **Aplatissement en personnes.** Le résultat est une liste de `user:<courriel en minuscules>`. `group:<id>` n'est émis que
  pour une union pure (une seule couche restrictive). Les groupes de la source sont développés en membres.
- **Échec fermé.** `[]` (visible par personne) dès qu'une couche est vide ou illisible ; jamais `null` par défaut. `null`
  (sans restriction) seulement si la source dit « public dans l'organisation » **et** `CORPUS_PUBLIC_AS_UNRESTRICTED=1` ;
  sinon `["org:all"]`. Une entrée non résolue n'est jamais émise : elle est comptée (`acl_unresolved`) et n'ouvre rien.
- **Vocabulaire des principaux** (opaques pour Ecphoria, comparés exactement, en minuscules à l'émission) : `user:<courriel>`,
  `group:<id d'objet de l'annuaire>`, `atlassian:<accountId>` (un courriel masqué côté Confluence), `org:all`.
- **Lecture exacte par fichier, par défaut.** Les permissions de **chaque** fichier SharePoint sont lues
  (`CORPUS_FILE_PERMISSIONS=always`), un appel par fichier : c'est le seul mode exact. `auto` (permissions du dossier, plus
  celles des fichiers partagés ou échantillonnés) et `never` (dossiers seuls) économisent des appels **au prix d'un
  sur-partage possible** : un fichier à permissions uniques plus étroites que son dossier, non partagé et hors de
  l'échantillon, est indexé avec celles du dossier. Le choix de l'échantillonnage appartient à l'opérateur, en connaissance
  de cause.
- Les liens de partage dont la portée n'est pas « utilisateurs précis » (lien anonyme, lien d'organisation) sont **ignorés et
  comptés** (`ignored_links`), jamais traduits en droit.
- **Doublons** : deux documents ne sont doublons que si leurs ACL sont identiques : on ne cache jamais un document visible
  derrière un document restreint.

### 4. Des runs bornés en durée et reprenables, pas un jeton renouvelé

Le jeton OAuth d'une liaison n'est **pas renouvelé pendant un run** (environ une heure pour Entra). Plutôt que de donner au run
le moyen de s'en procurer un nouveau, chaque étape **s'arrête d'elle-même** : à `CORPUS_MAX_RUNTIME_MINUTES` (45 par défaut) ou
avant l'expiration annoncée du jeton, et le run suivant reprend là où l'étape s'est arrêtée. Un arrêt sur la limite de temps
est un **succès partiel**, pas un échec. Le délai du job (`timeout_seconds`) reste supérieur à la limite. Un verrou de
conteneur évite deux étapes simultanées (code de sortie 75 pour la seconde).

### 5. Idempotence par empreinte

Rejouer ne double rien : le contenu est adressé par son SHA-256 ; `load` ne renvoie que ce qui a changé, selon les empreintes
du contenu, de l'ACL et des facettes consignées dans le manifeste ; un second run identique n'écrit rien. Les documents
supprimés ou rejetés sont expirés. Les révocations passent **avant** les contenus (ACL, expirations, puis contenu).

## Limites assumées

1. **Confluence Cloud seulement** (API v2).
2. **Pièces jointes Confluence hors périmètre.**
3. **Suppressions SharePoint** : vues par `extract` (le delta), **pas** par `acl_refresh` : un fichier supprimé n'est expiré
   qu'au passage suivant d'`extract`.
4. **Liens de partage non nominatifs ignorés et comptés** (§3), jamais convertis en droit.
5. **OCR `fra+eng` seulement** (`CORPUS_OCR_LANGUAGES`).
6. **Licences des 81 paquets du verrou relevées, pas auditées** (2026-12-12, `runtime-images/corpus/licences.py`, d'après
   ce que chaque paquet déclare) : 78 permissives, 2 en copyleft faible (`certifi`, `orjson`, MPL-2.0), 1 à la
   déclaration ambiguë (`python-dateutil`) ; table dans `runtime-images/README.md`. Un relevé n'est pas une revue juridique.
7. **Aucun tenant réel appelé.** Confluence, Microsoft Graph et Ecphoria sont **simulés**, d'après la documentation des API
   (`httpx.MockTransport`) ; les formes réelles des permissions, des restrictions, des groupes et du delta sont à vérifier au
   premier essai réel (liste dans `pipelines/corpus/README.md`).
8. **Image `runtime-images/corpus`** : construite et signée par la CI le 2026-12-13, sans vulnérabilité critique, `smoke.sh`
   vert (OCR réel compris). tesseract y est compilé sans libarchive, qui tirait une version vulnérable de libxml2.
9. **Un seul run sur un cluster** (2026-12-13) : les étapes ont tourné dans **un** job `dlt` (`tests/live_job.py`), avec le
   clone git, l'image de la CI et un magasin Ecphoria de trois nœuds lié en `destination`, mais sur des sources simulées et
   un stockage local au pod. Ni les cinq jobs séparés, ni les deux workflows, ni la liaison `s3` n'y ont tourné. Ce run a
   trouvé deux défauts des gabarits, corrigés : `python_path` (lu depuis la racine du dépôt) et la connexion vers l'hôte git.
10. **Les bancs d'échelle sont synthétiques** : aucun volume réel n'a été traité.
11. Le verrou de conteneur est un objet d'état (durée de vie 3 h), exclusif par écriture conditionnelle : vérifié sur de vrais
    Ceph RGW (19.2.0, 20.2.4) et SeaweedFS (4.47), pas sur AWS S3. Ce contrôle a trouvé un défaut, corrigé : Ceph 19.2.0
    refuse l'ETag entre guillemets dans `If-Match`, donc un verrou expiré n'y était jamais repris.

## Options écartées

- **Un connecteur dans l'index** : voir §1.
- **Renouveler le jeton pendant le run** : donne au run un pouvoir de plus (un secret de renouvellement) pour un gain nul, la
  reprise étant déjà exigée.
- **Lire les permissions par dossier seulement** : moins d'appels, mais un sur-partage silencieux ; gardé comme option
  explicite, pas comme défaut.
- **Traduire un lien de partage large en `org:all`** : ouvrirait plus que ce que la source garantit.

## Conséquences

- Le pipeline s'installe par des gabarits (`pipelines/corpus/deploy/`) : cinq jobs et deux workflows à instancier, validés
  contre le contrat OpenAPI par `tests/test_deploy_payloads.py`. Guide public : « Un corpus documentaire dans un magasin
  Ecphoria ».
- Prérequis du projet : un magasin `ecphoria` (ADR 0126) **dont l'image est épinglée par l'opérateur**, les identifiants de
  la source détenus par le projet (liaisons `http`), un magasin d'objets (liaison `s3`), une connexion `http` vers l'hôte du dépôt git et l'image du pipeline.

## Non vérifié

Tout appel réel à Confluence ou à Graph, la liaison `s3` et les workflows sur un cluster, la tenue sous volume réel.
