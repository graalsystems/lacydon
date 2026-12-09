# ADR 0097 — Un locataire construit ses images de runtime sans root : une base de la plateforme plus une couche de paquets pip, assemblée par crane

**Date** : 2026-10-27 · **Statut** : **acceptée** (décision de Vincent, 2026-10-27 : « ouvrir la construction d'images de
runtime par le locataire » ; contraintes posées : PSA `restricted`, aucun objet cluster-scoped, aucun Secret ni Role
créé par le chart, images Harbor par digest, signature si la chaîne le permet) · **Rouvre** : la dette 53 de
`backend/CLAUDE.md` (soldée le 2026-10-03 en coupant le chemin kaniko) · **Précise** : [ADR 0016](0016-resolution-des-images-de-runtime.md),
[ADR 0019](0019-une-networkpolicy-par-run.md), [ADR 0025](0025-un-secret-par-run-possede-par-son-job.md),
[ADR 0083](0083-exploiter-un-pipeline-client-dans-graal-run.md) · **Portée** : `backend/app` (domaine des runtimes,
ordonnanceur, gabarits `runtime-build*.ftl`), `runtime-images/image-builder`, `deploy/graal`, `web/apps/console`
(aire Runtimes), infra (projet Harbor `graal-builds`)

## Contexte

Le contrat porte depuis le legacy les routes d'un runtime « à soi » : `POST /runtimes`, ses versions et leurs
dépendances, `PATCH /runtimes/{id}/builds` (lancer une construction), le statut et le journal d'une construction.
Le legacy les servait par **kaniko** (`gcr.io/kaniko-project/executor:debug`) et un init `ubuntu:xenial`, le
Dockerfile du locataire en entrée, les identifiants du registre en ligne de commande — et ne créait même pas le Job
qu'il rendait. La dette 53 l'a coupé en 501 le 2026-10-03 ; la console affichait la mention RT-22 (« aucun Job de
construction créé, kaniko root »).

Les clients ont pourtant besoin d'ajouter leurs bibliothèques aux images de la plateforme (un `pip install` au début
de chaque run coûte du temps et ouvre l'egress de chaque run vers un index). La contrainte est celle de `graal-run` :
**namespace partagé par tous les clients, PSA `restricted`, aucun Secret hors celui du run**, aucun objet
cluster-scoped, pas de user namespaces exigés des clusters.

## Les options

| Méthode | Ce qu'elle exige | Verdict |
|---|---|---|
| **kaniko** (le legacy) | root dans le conteneur (il dépaquette l'image de base sur `/` et y exécute le `RUN`) ; le projet est archivé par Google (2025) | **refusé** : PSA `restricted` interdit `runAsUser: 0`, et le Dockerfile du client s'exécute en root |
| **BuildKit rootless** (`moby/buildkit:rootless`) | user namespaces + `seccompProfile: Unconfined` et `appArmorProfile: Unconfined` (montages dans le conteneur) — ou `--oci-worker-no-process-sandbox`, qui retire l'isolation des `RUN` | **refusé** : PSA `restricted` exige `RuntimeDefault`/`Localhost` ; « pas de user namespaces exigés » |
| **Buildah / Podman** rootless | `/dev/fuse` ou `SETUID`/`SETGID` (newuidmap), user namespaces | **refusé** : capacités et périphérique hors `restricted` |
| **Jib-core** (Java, dans graal-api) | graal-api assemble et pousse lui-même ; la couche doit lui parvenir (bucket ou flux) | **écarté pour la v1** : graal-api tiendrait l'identifiant de poussée ET le transit de l'archive ; un transfert de plus |
| **Base de la plateforme + couche de paquets, assemblée par `crane`** | aucun démon, aucun montage, aucun privilège : go-containerregistry lit et écrit le registre en HTTP | **retenu** |

## Décision

1. **Pas de Dockerfile.** Un runtime du locataire = une **base** (un NOM logique de la table des images,
   `graal.runtime.build.bases`, `python` par défaut — jamais une référence d'image libre) + des **versions**, chacune
   une liste de **paquets pip épinglés** (`nom==version`, version exacte, 1 à 200, sans option ni URL ni doublon :
   `RuntimeBuilds.validate`). Une autre liste est une autre version. `apt` n'existe pas (il exigerait root) ; conda et
   R : plus tard, même modèle.
2. **Le Job de construction** (`runtime-build.yaml.ftl`), PSA `restricted` de bout en bout (`runAsNonRoot`,
   `drop: [ALL]`, `seccompProfile: RuntimeDefault`, `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem`,
   SA `graal-runner` sans jeton monté), deux conteneurs dont **la séparation est la sécurité** :
   - `install` (init) tourne dans **l'image de base elle-même** (même interpréteur, même ABI que les jobs) :
     `pip install --user --only-binary=:all:` avec `PYTHONUSERBASE=/layer/root<site utilisateur de l'image>`, puis
     `pip check`. Roues seulement : **aucun `setup.py` n'est exécuté** à l'installation. Ni Secret, ni jeton ;
   - `<clé>-driver` est l'outil de la plateforme, `runtime-images/image-builder` (la toolbox + le binaire `crane`
     de son image officielle épinglée par digest). Il **recalcule** le chemin à archiver depuis la configuration de
     la base (`PYTHONUSERBASE`, sinon `$HOME/.local`) — jamais depuis ce que l'installation a écrit —, en fait UNE
     couche tar, `crane append` sur la base, `crane mutate` pour les labels de provenance
     (`org.opencontainers.image.base.{name,digest}`, `systems.graal.{tenant,runtime,runtime-version,build}`), pousse,
     et publie le digest par la ligne `GRAAL_RUN_RESULTS` de son journal (mécanisme de `RunResults`).
3. **La construction est un run** du job de construction du runtime (un job `runtime` par runtime, dans le projet
   choisi à la création, `max_retries` 0, `graal.runtime.build.timeout-seconds`) : quotas, NetworkPolicy du run, Job
   suspendu jusqu'à ses Secrets, suivi des événements, journal (y compris l'archive), ménage — tout le chemin d'un
   run, rien de parallèle. Ce job ne se crée ni ne se lance par `POST /jobs` ou `POST /jobs/{id}/runs` (400
   `JOB_INVALID`) : seul `RuntimeManager` le fait, sous un marqueur du contexte Reactor qu'aucun client HTTP ne peut
   poser. La spécification (base résolue, dépôt cible, exigences) est figée dans `run.metadata.runtime_build`
   (et protégée d'un `PATCH` du run, comme la définition low-code) ; l'ordonnanceur la **recoupe** avant tout rendu.
4. **L'identifiant de poussée n'est pas un nouveau Secret.** C'est un secret scellé **du locataire** (ADR 0015),
   désigné par la métadonnée `runtime-build-secret-id` que seul l'administrateur de la plateforme écrit, au format
   du secret de tirage de l'ADR 0083 (`{"server","username","password"}`, `server` = registre de la cible). graal-api
   le pose dans **le Secret du run** (`<clé>-run-credentials`, ADR 0025 : possédé par le Job, supprimé avec lui)
   sous la clé `GRAAL_REGISTRY_AUTH`, monté en `config.json` (mode 0440, groupe du pod) dans le **seul** conteneur
   de poussée. Le conteneur d'installation ne le monte pas (`TemplateComplianceTest`). Jamais vers une
   infrastructure non fiable ni un device (400 `INFRASTRUCTURE_NOT_TRUSTED`).
5. **La destination ne vient jamais de l'appelant** : `<runtime-build-repository>/runtime-<id du runtime>:<id du
   run>`, `runtime-build-repository` étant une métadonnée du locataire posée par l'administrateur de la plateforme
   (chez l'exploitant, `registry.example.com/graal-builds/<locataire>`). À la fin, la plateforme recalcule le
   dépôt depuis le locataire et n'accepte du journal que le digest (`sha256:` + 64 hexadécimaux) : la version reçoit
   `image = <dépôt>@sha256:…` et `build_id`. Un job s'en sert par `options.docker_image` ; il la tire par le
   mécanisme existant (`<clé>-pull` depuis `registry-secret-id`, allowlist `runtime-allowed-registries`).
6. **L'egress du run de construction** : le registre (base et cible) et l'index, rien d'autre — par la
   CiliumNetworkPolicy du run (`toFQDNs` exact, 443) sur un cluster Cilium, par des `/32` résolus au lancement
   ailleurs. L'index est **celui de la plateforme** (`graal.runtime.build.pip-index-url` ; chez l'exploitant, un cache
   Artifact Keeper), jamais PyPI direct : vide = 501.
7. **Droits** : un runtime du locataire (`scope: tenant`, `tenant_id` en base) n'est vu que de lui ; il s'écrit, se
   versionne et se construit par son administrateur (`/tenant/admin`). Le catalogue (`scope: platform`) reste écrit
   par l'administrateur de la plateforme et construit par la CI (`runtime-images/`) : `PATCH …/builds` y répond 400.
8. **Fonction éteinte = 501 `feature_disabled`** : `runtime-build` sans dépôt ni identifiant pour ce locataire, ou
   sans index ; `runtime-image/image-builder` sans outil configuré (`GRAAL_RUNTIME_IMAGE_IMAGE_BUILDER`, vide par
   défaut) ; `runtime-image/<base>` sans image de base.
9. **Contrat, additif** : `Runtime.{project_id, base, scope}`, `RuntimeVersion.{dependencies, image, build_id}`,
   paramètres de requête `version_id` et `infrastructure_id` de `PATCH /runtimes/{id}/builds`. Aucune opération
   nouvelle.

## Conséquences

- La dette 53 est rouverte et livrée pour pip ; le chemin kaniko reste retiré (`RuntimeBuildRemovedTest`).
- `graal-run` ne reçoit aucun Secret nouveau : la clé `GRAAL_REGISTRY_AUTH` vit dans le Secret du run existant.
  L'exception à la règle 9 de `backend/CLAUDE.md` s'allonge d'une ligne : le conteneur de poussée d'une
  construction lit l'identifiant de poussée du locataire.
- **Risque résiduel, écrit** : un seul projet Harbor `graal-builds` et un seul robot `graal-builder` pour tous les
  locataires (Harbor ne restreint pas un robot à un sous-chemin) : l'isolement entre locataires tient à
  ce que graal-api calcule la destination et que l'identifiant ne soit monté que dans un conteneur qui n'exécute
  aucun code du locataire. Le conteneur de poussée LIT des fichiers produits par le code du locataire (archive tar
  par BusyBox, puis crane) : une faille de ces lecteurs serait le chemin d'attaque. Des projets Harbor par
  locataire fermeraient ce risque au prix d'une PR infra par client.
- Une `.pth` d'un paquet installé s'exécute au démarrage de Python : dans `install` (`pip check`), c'est le code du
  locataire dans un conteneur sans secret ; dans les jobs, c'est l'image qu'il a demandée.
- Les images poussées restent dans le registre après la suppression du runtime (rétention `runtime-builds` de
  Harbor : 3 dernières par dépôt + tout ce qui a été tiré depuis 30 jours ; quota 50 Gio).

## Ce qui reste (et n'est PAS fait par cette décision)

- **Signature** : les images produites ne sont **pas** signées. La clé cosign de la CI ne peut pas entrer dans
  `graal-run` (code du locataire) ; la signer depuis graal-api exigerait une clé de signature de la plateforme dans
  Infisical et l'écriture de la signature au registre avec l'identifiant de poussée — à décider (Vincent). Les
  labels de provenance et le digest épinglé sont posés.
- conda et R (même modèle : base de la plateforme + couche) ; une base `jupyter` ou `python-ml`.
- Le robot `graal-builder` doit pouvoir LIRE la base publique `graal-runtime` avec son identifiant (crane n'en
  présente qu'un par hôte) — à vérifier sur Harbor.
- Prod : non ouverte (index, image-builder et métadonnées des locataires posés sur dev seulement).

## Ce qui ferait changer d'avis

- Un cluster cible qui accorde les user namespaces aux pods (`hostUsers: false` généralisé) rendrait BuildKit
  rootless admissible, et avec lui les Dockerfile ; la question redeviendrait « veut-on exécuter le Dockerfile d'un
  client », pas « peut-on ».
- Des clients qui exigent des paquets système (apt) : il faudrait alors des bases plus riches côté plateforme, pas
  root côté client.
- Un incident d'isolement entre locataires dans `graal-builds` : passer à un projet Harbor par locataire.
