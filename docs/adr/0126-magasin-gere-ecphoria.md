# ADR 0126 — Ecphoria, cinquième magasin géré : clés clientes déclarées par empreinte, liaison à un job, TLS sur réglage de l'opérateur

**Date** : 2026-12-12 · **Statut** : proposée (chantier « connaissance à grande échelle » : un index documentaire géré par la
plateforme, alimenté par le pipeline de l'[ADR 0127](0127-pipeline-corpus-documentaire.md) ; à accepter par Vincent) ·
**Portée** : `backend/` (moteur `EcphoriaEngine`, options, liaison de job, PATCH des clés), `deploy/graal` (chart), console,
serveur MCP, contrat (additif) · **Complète** : [ADR 0120](0120-magasins-geres-graphe-vecteurs-recherche-et-replication.md)
(magasins gérés non SQL : un moteur de plus, même SPI) et [ADR 0109](0109-les-jobs-lient-leurs-connexions.md) (liaisons de
job : un type de connexion de plus) · **S'appuie sur** : [ADR 0108](0108-connexion-de-chaque-ressource-geree.md) (une
connexion par ressource gérée)

## Contexte

Les quatre moteurs de l'ADR 0120 (Neo4j, Qdrant, OpenSearch, Milvus) répondent à des besoins de graphe, de vecteurs et de
recherche plein texte. Il manque un magasin pour une **mémoire documentaire à recherche hybride** (lexicale et vectorielle),
filtrée par les permissions de chaque document, qu'un client externe interroge pour le compte de ses utilisateurs. Ecphoria
est un moteur de ce genre, en un seul binaire (DuckDB, index vectoriel, SQLite embarqués), qui parle HTTP et Raft. Ses
clients (agents, assistants) vivent hors de la plateforme : **un client externe**, que la plateforme ne connaît pas et dont
elle ne doit pas détenir les secrets.

## Décision

**Ecphoria devient le cinquième moteur de magasin géré** (`engine: ecphoria`), de la famille **`search`** (avec OpenSearch).
Il se crée, se décrit, s'arrête, redémarre et se supprime par la ressource `/datastores` de l'ADR 0120, avec la même
politique de réplication. Sa connexion de projet est de type `ecphoria` et **`MANAGED_ONLY`** : on ne la déclare pas à la
main, seule la plateforme la crée avec le magasin (ADR 0108).

### 1. Ce que la plateforme rend

| Objet | Contenu |
|---|---|
| StatefulSet | un binaire `ecphoria-server`, uid 1000, PSA `restricted`, racine en lecture seule (écritures sous `/data`, le volume, et `/tmp`), un volume `data` par nœud en politique `Retain`. REST et MCP sur 8432 ; groupe Raft (9433) **seulement** au-delà d'une réplique (1, 3, 4 ou 5 répliques ; 2 refusé : pas de quorum) ; aucune copie à choisir, chaque réplique porte tout le journal |
| Secret du magasin | cinq clés : `admin-api-key`, `write-api-key`, `read-only-api-key` (les trois clés **générées**, que la plateforme tient), `gateway-api-keys` (ce que lit le pod) et `cluster-secret` (secret partagé des RPC Raft, dérivé de la clé d'administration) |
| `gateway-api-keys` | **des empreintes seulement** : `sha256:<hex>@default:<rôle>`, une par clé générée (`admin`, `writer`, `reader`) et une par clé cliente déclarée. Le pod ne reçoit jamais un secret en clair |
| NetworkPolicy | entrée sur le port client depuis graal-api, les runs du locataire et les pods qui portent l'étiquette du magasin ; **plus un `from` par client externe déclaré** (espace de noms ET étiquettes de pods) ; entre membres, 8432 (un suiveur relaie une écriture au chef) et 9433. Sortie : le DNS, les membres, et, si un fournisseur de vecteurs réseau est déclaré, son port |
| Certificat | le certificat auto-signé du magasin est posé pour tous les moteurs (Secret `<magasin>-tls`) ; il ne sert à Ecphoria que si le TLS est activé (§5) |

Les clés générées servent à la plateforme et aux liaisons de job (§3). La clé d'administration n'est jamais remise à un job.

### 2. Clés clientes déclarées par empreinte

Un client externe reçoit sa propre clé. La plateforme **ne la génère pas et ne la voit jamais** : le client la tire
lui-même, en calcule l'empreinte (`printf %s "$CLE" | sha256sum`) et la déclare dans `options.client_keys`
(`{"name", "role", "sha256"}`). La plateforme range l'empreinte telle quelle dans `gateway-api-keys`. Pourquoi :

- **la plateforme ne détient jamais le secret d'un client externe.** Un secret qu'elle ne possède pas ne fuit pas d'elle, ne
  se retrouve pas dans son coffre, ses journaux ni ses sauvegardes, et sa rotation n'est pas son affaire ;
- l'empreinte seule ne permet pas de s'authentifier ; sa fuite dit seulement qu'une clé existe.

Rôles acceptés à la déclaration : `reader`, `writer`, `service`, `admin`. Ecphoria connaît aussi `agent`, que la plateforme
ne propose pas. Un nom de rôle inconnu d'Ecphoria **arrête le serveur au démarrage** : la validation de la plateforme le
refuse donc en 400 avant tout déploiement (une faute de frappe dans un rôle ne devient plus une clé d'écriture, elle
empêche le démarrage). Seul le rôle `service` (ou `admin`) peut affirmer pour qui il lit ; les autres rôles, et tout accès
SQL, ne voient que les documents sans restriction.

Un client externe est joint par `options.external_clients` (`{"namespace", "pod_labels"}`) : une entrée de NetworkPolicy
nommant l'espace de noms et les étiquettes de pods. Les étiquettes sont **obligatoires** : un sélecteur de pods vide ouvrirait
tout l'espace de noms, la validation le refuse et le gabarit n'en rend jamais un.

### 3. Liaison à un job

Une connexion de type `ecphoria` qui désigne (`data_store_id`) un magasin du **même projet** se lie à un job (ADR 0109
étendue). Le **rôle de la liaison est le mode d'accès** :

| Rôle | Clé remise | Droit exigé de l'identité du job |
|---|---|---|
| `source` | `read-only-api-key` | `/datastore/read` sur le magasin |
| `destination` | `write-api-key` | `/datastore/edit` sur le magasin |

Le run reçoit `<P>_TYPE`, `<P>_ROLE`, `<P>_BASE_URL`, `<P>_TENANT` (toujours `default`) en clair, `<P>_API_KEY` par le Secret
du run (jamais en clair dans le Job) et `<P>_SSLROOTCERT` (un fichier monté) **seulement quand l'adresse est en https**.
Le magasin d'un autre projet ne se lie pas ; les autres moteurs de magasins restent refusés par une liaison.

### 4. Ce qui se modifie après la création, et ce qui ne se modifie pas

| Modifiable (PATCH) | Immuable (400 `DATASTORE_OPTIONS_IMMUTABLE`) |
|---|---|
| `client_keys`, `external_clients` | `embedding` (fournisseur, modèle, dimension, adresse), `lexical_profile` |

Le fournisseur de vecteurs et le profil lexical déterminent ce qui est écrit dans l'index : les changer rendrait vecteurs et
termes déjà écrits incohérents avec les requêtes, donc l'index invalide. Pour en changer, on crée un autre magasin et on
réimporte les documents. Un PATCH de clés ou de clients rend de nouveau le Secret `gateway-api-keys` et la NetworkPolicy ;
les pods **redémarrent une fois**, par l'annotation `graal.systems/keys-checksum` du gabarit de pod, **seulement si les clés
changent**. Un PATCH identique ne touche à rien. Le profil lexical se règle à la création par
`ECPHORIA_MEMORY__LEXICAL__PROFILE` (`default` ou `multilingual`).

### 5. TLS : HTTP clair par défaut, TLS sur réglage explicite de l'opérateur

Au relevé du 2026-12-12, Ecphoria sert son REST en **HTTP clair**. Par défaut, l'adresse du magasin est donc `http://` et la
frontière est la NetworkPolicy plus les clés d'API ; le jeton porteur circule en clair **dans** le cluster.

Le lot Ecphoria suivant ajoute le TLS de la passerelle (`ECPHORIA_GATEWAY__TLS__CERT_PATH`, `ECPHORIA_GATEWAY__TLS__KEY_PATH`).
La plateforme le câble **derrière un réglage d'opérateur, faux par défaut** : propriété `graal.datastore.ecphoria.tls`
(`GRAAL_DATASTORE_ECPHORIA_TLS`), valeur de chart `api.datastoreEcphoria.tls`. Désactivé, rien ne change. Activé, pour les
magasins créés **ensuite** : le StatefulSet monte le certificat auto-signé du magasin (celui que la plateforme pose déjà
pour tous les moteurs et que graal-api épingle), pose les deux variables, les sondes passent en `https`, l'adresse enregistrée
du magasin devient `https://`, l'inspection épingle ce certificat et une liaison de job reçoit `<P>_SSLROOTCERT`. C'est le
même patron que Qdrant, OpenSearch, Neo4j et Milvus. Un magasin déjà créé garde son adresse (le StatefulSet n'est pas rendu
de nouveau) ; en cluster, l'adresse REST des pairs passe en https. Le trafic Raft entre pairs (port 9433) reste en clair,
dans le périmètre de la NetworkPolicy.

Le certificat couvre les pairs : ses noms DNS portent `*.<service sans tête>.<espace de noms>.svc` (et la forme
`.svc.cluster.local`), et les pairs se désignent par `<magasin>-<n>.<service sans tête>.<espace de noms>.svc`
(`KubernetesDataStoreSchedulerAdapter.dnsNames`, `EcphoriaEngine.START_SCRIPT`). Ecphoria fait confiance au certificat qu'il
sert lui-même quand aucune autorité n'est donnée pour ses pairs : un suiveur vérifie donc le chef sur ce certificat
auto-signé, sans réglage de plus.

**La position activée est prouvée par rendu de gabarit, par l'inspection contre un faux serveur https au certificat épinglé,
et, le 2026-12-12, par trois processus du moteur lancés hors cluster** avec l'environnement et le script de démarrage du
gabarit, sur un certificat produit par la classe `SelfSignedCertificate` de la plateforme : les trois nœuds prêts en https
et vérifiés par leur nom de pod ; le http clair refusé ; une écriture par un suiveur transmise au chef en https ; sur chaque
nœud, la lecture sous principaux (un document restreint lu par son groupe, pas par un autre, un document à l'audience vide
lu par personne) ; l'arrêt du chef, un nouveau chef en 5 s, l'écriture et le changement de permission à deux nœuds puis le
rattrapage du nœud relancé ; l'arrêt et le redémarrage des trois avec leurs index relus (36 contrôles sur 36). Écarts de cet
essai avec un vrai déploiement : pas de Kubernetes (ni sondes, ni NetworkPolicy, ni volumes), une adresse d'écoute par
nœud sur la boucle locale, les noms de pods résolus par un fichier d'hôtes, le binaire d'Ecphoria construit depuis ses
sources et non l'image épinglée.

## Limites assumées

1. **Pas d'image par défaut.** `api.datastoreImages.ecphoria` (`GRAAL_DATASTORE_ECPHORIA_IMAGE`) est vide dans le chart : la
   création répond 501 `datastore.ecphoria` et `GET /datastore-engines` dit `available: false` tant que l'opérateur n'a pas
   épinglé une image par digest. Il faut Ecphoria **0.3.1 ou plus** : la 0.3.0 porte l'API documentaire, mais refuse la
   recherche à une clé de lecture, donc à un job lié en `source`. La variante `memory` (ni agents ni proxy de modèles)
   suffit. Le libellé serveur `graal.datastore.<moteur>.image …` est reconnu par la console : le changer exige de changer
   la console.
2. **Pas de montée en charge après création** (501) : la composition du groupe Raft est posée au premier démarrage du pod 0.
   La descente d'échelle et le drainage ne sont pas pris en charge non plus.
3. **Un seul locataire Ecphoria, `default`.** Toutes les clés (générées et déclarées) sont liées à ce locataire ; l'isolation
   entre équipes passe par le projet de la plateforme, un magasin par frontière à tenir, pas par plusieurs locataires Ecphoria.
4. **Sortie réseau vers le fournisseur de vecteurs ouverte par port, sans restriction de destination** (revue du lot L1) : une
   NetworkPolicy ne sait pas désigner un Service par son nom. Un magasin dont `embedding.url` est réseau peut donc joindre
   n'importe quelle destination sur ce port.
5. **HTTP clair par défaut** (§5) ; le TLS activé est prouvé par rendu et par trois processus hors cluster, pas sur un
   cluster ni avec l'image épinglée.
6. **Le fournisseur de vecteurs `local` n'existe pas dans les images publiées d'Ecphoria** (option de compilation) : le
   magasin démarre, le signale dans son journal et ne cherche que par les mots. Choisir `ollama` ou `openai_compatible`.

Limite de plus : un magasin créé avant l'annotation `keys-checksum` ne la porte pas ; son premier PATCH qui ne change pas les
clés ne l'ajoute pas.

## Options écartées

- **Générer et détenir les clés de chaque client** : la plateforme tiendrait des secrets qui ne sont pas les siens.
- **Un sidecar de terminaison TLS** : une image de plus à admettre et à épingler, alors que le moteur ajoute son propre TLS.
- **Un locataire Ecphoria par projet** : à reprendre quand le moteur le permet ; en attendant, un magasin par frontière.

## Conséquences

- Console : le moteur est grisé tant que l'image n'est pas épinglée, et dit pourquoi ; l'assistant d'options saisit la clé
  par son empreinte (une clé collée en clair est refusée avant l'envoi).
- Serveur MCP : `create_datastore` accepte le moteur et ses options ; `get_datastore` rend les clés par nom et rôle, jamais
  l'empreinte. Aucun nouvel outil.
- Chart : une clé de plus dans `api.datastoreImages`, un réglage `api.datastoreEcphoria.tls` ; variables dans
  `backend/ENV.md`.

## Essai sur un cluster (2026-12-13)

Sur un Kubernetes de développement, avec l'image publiée, un magasin d'une réplique puis de trois (trois nœuds distincts) :
prêt en 16 à 36 s ; écriture par un job lié en `destination` ; lecture par un job lié en `source` (documents sans
restriction seulement, écriture refusée en 403) ; un client externe à clé de service déclarée par empreinte, où chaque
personne ne voit que ses documents ; port client fermé à un pod étranger ; clé retirée par PATCH, donc redémarrage et 401 ;
documents toujours là ensuite ; pod fondateur du groupe tué, lecture servie par un survivant en 1 s, écriture acceptée à deux
nœuds puis relue sur le pod revenu ; suppression avec purge. Le pipeline de l'ADR 0127 y a tourné en job `dlt`, sources simulées.

Un premier passage a trouvé un défaut d'Ecphoria 0.3.0, corrigé en 0.3.1 : la recherche répondait 403 à une clé de lecture.
Rejoué avec la 0.3.1 : tous les contrôles passent, 12 sur 12 à une réplique et 14 sur 14 à trois.

## Non vérifié

Le TLS activé sur un cluster (§5 dit ce qui a tourné hors cluster) ; l'ouverture effective du port à un client externe
déclaré par `external_clients` (seul le refus d'un pod étranger est prouvé) ; l'arrêt d'un serveur
entier (c'est un pod qui a été tué).
