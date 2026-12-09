# ADR 0016 — La résolution des images de runtime

**Date** : 2026-09-25 · **Statut** : acceptée · **Portée** : `backend/system/extensions/kubernetes-scheduler`,
`backend/app/src/main/resources/application.yml`, `deploy/graal` (clés `api.runtimeImages`), `dev/k3d/platform`

## Contexte

Les images des jobs étaient **écrites en dur** dans le scheduler et ses gabarits, toutes sur Docker
Hub, toutes vouées à disparaître (`docs/plan-relance.md` : « les images `docker.io/graalsystems`
sont vouées à suppression ») et aucune admissible sur le paved road (Kyverno `only-harbor-images`) :

| Où | Image | Rôle |
|---|---|---|
| `KubernetesJobSchedulerAdapter#preLowCode` | `graalsystems/spark:python-3.3.1-release-2`, `graalsystems/python:3.9-release-2`, `graalsystems/flink:…`, `graalsystems/ray:…`, `graalsystems/dask:…` | conteneur principal d'un job low-code |
| `#preDatabaseMigration` | `docker.io/graalsystems/liquibase:1.0.0-release-2` | migration de base |
| `#getInitContainers` | `amazon/aws-cli:2.7.32` | téléchargement des bibliothèques |
| `pull-secrets-and-files.yaml.ftl` | `dwdraju/alpine-curl-jq:latest` | fichiers et secrets du run |
| `kubeconfig.ftl`, `reaper.yaml.ftl` | `bitnami/kubectl:1.24.3-debian-11-r9` | retirés (ils supposaient un jeton d'API que la plateforme ne donne plus) |
| `job.yaml.ftl` | `${job.options.dockerImage}` | le conteneur principal : ce que le client envoie, ou rien |

Pour un job `python` ou `bash` créé par l'API, **rien** ne fournissait d'image si le client n'en
envoyait pas : le Job était rendu avec `image:` vide. Un run réel n'avait jamais tourné, personne ne
l'avait vu (chantier 12, `docs/handoff/J3-12.md` §1).

De l'autre côté, `runtime-images/` construit cinq images non-root, épinglées par digest, avec des
tags explicites (`python:3.11`, `spark-py:3.5.9`, `toolbox:3.21`, `jupyter:2026-09-21`,
`code-server:4.138.0`), destinées au projet Harbor **public** `graal-runtime` — public parce que
`graal-run` n'a aucun Secret, donc aucun pull secret (`deploy/CLAUDE.md`, convention 4).

## Décision

1. **Une seule porte** : `RuntimeImageResolver`. Aucune image n'entre plus dans un gabarit autrement
   que par lui (`${image}`, `${toolboxImage}`, `${lowcodeImage}`).
2. **Une table configurable** `graal.runtime.images.<nom>`, une clé par nom logique, lue depuis
   `GRAAL_RUNTIME_IMAGE_<NOM>` :

   | Nom | Variable | Défaut |
   |---|---|---|
   | `python` | `GRAAL_RUNTIME_IMAGE_PYTHON` | `registry.example.com/graal-runtime/python:3.11` |
   | `spark` | `GRAAL_RUNTIME_IMAGE_SPARK` | `registry.example.com/graal-runtime/spark-py:3.5.9` |
   | `bash` | `GRAAL_RUNTIME_IMAGE_BASH` | `registry.example.com/graal-runtime/toolbox:3.21` |
   | `toolbox` (init-containers) | `GRAAL_RUNTIME_IMAGE_TOOLBOX` | `registry.example.com/graal-runtime/toolbox:3.21` |
   | `lowcode` (init-container du code exporté) | `GRAAL_RUNTIME_IMAGE_LOWCODE` | *(vide)* |
   | `flink`, `ray`, `dask`, `liquibase`, `docker`, autres | `GRAAL_RUNTIME_IMAGE_<NOM>` | *(vide)* |

   Les défauts sont ceux de `runtime-images/README.md`. Le chart les émet (`api.runtimeImages`,
   `deploy/graal/values.yaml` → `api-configmap.yaml`), et `deploy/check-env-contract.py` garantit
   que chaque clé émise a un lecteur.
3. **Un `docker_image` explicite dans le job gagne.** C'est un champ du contrat REST
   (`Options.docker_image`) ; l'admission du cluster (Harbor seulement, PSA restricted) reste le juge
   de ce qu'il désigne. Le suffixe `-gpu` du legacy est appliqué par le résolveur.
4. **Un type sans image configurée répond 501 `feature_disabled`** (`runtime-image/<nom>`), règle 2
   de `CLAUDE.md`. Jamais un pull de Docker Hub par défaut : les types hors périmètre v1
   (`tensorflow`, `pytorch`, `sas`, `knime`, `airflow`, `flink`, `ray`, `dask`, `liquibase`)
   passent par le résolveur et s'éteignent proprement tant que personne ne leur donne d'image.
5. **Sur k3d, les mêmes noms Harbor sont importés** dans containerd (`dev/k3d/platform/up.sh`,
   `k3d image import registry.example.com/graal-runtime/python:3.11 …`, `IfNotPresent`) :
   aucune surcharge locale, le rendu k3d vise exactement les images de `dev`. C'est la levée du
   défaut 14 de `dev/k3d/platform/README.md` côté poste ; côté plateforme, le projet Harbor reste
   à créer et à remplir (action de Vincent, `dev/push-images.sh --runtime`).

## Conséquences

- `KubernetesJobSchedulerAdapter` ne contient plus aucune chaîne `graalsystems/`, `amazon/`,
  `dwdraju/` ni `bitnami/` sur le chemin d'un job (`job.yaml.ftl`, `pull-secrets-and-files.yaml.ftl`,
  `low-code.yaml.ftl`). Les gabarits hors périmètre (`workflow.yaml.ftl`, `workspace.deployment.yaml.ftl`,
  `*.tfjob`, `*.pytorchjob`…) gardent leurs images : ils ne sont pas atteignables sans image de type,
  et sont listés dans `docs/handoff/J3-12.md` pour le S7/S8.
- Le résolveur est injecté **par champ** dans l'adaptateur (`@Autowired @Setter`, défaut Harbor) :
  les tests du module construisent l'adaptateur avec ses 15 arguments positionnels, et un 16e les
  ferait tous échouer à la compilation. Dans l'application, c'est le bean Spring — donc le chart —
  qui fait foi.
- Changer une image = changer une valeur du chart, relue au redémarrage du pod. Changer de registre
  = changer les cinq valeurs, sans toucher au code.
- `GRAAL_RUNTIME_IMAGE_LOWCODE` est lue et non émise (défaut vide) : c'est la sortie attendue de
  `check-env-contract.py` tant que l'image low-code de `runtime-images/` n'existe pas.

## Ce que cette décision ne règle pas

- La **provenance** des images sur la plateforme (Harbor `graal-runtime`, PR infra #704) ;
- les images des **espaces de travail** (`jupyter`, `code-server`) et des **workflows** Argo :
  mêmes principes, à câbler quand leurs adaptateurs seront repris (S7/S8) ;
- la vérification d'existence d'une image avant le run (`ImageCheckingRunEnricher` ne regarde que
  `DockerOptions`) : sur k3d, une image absente se voit en `ErrImagePull` sur le pod, pas à l'API.

## Mise à jour du 2026-09-28 — variantes GPU

Le point 3 (« le suffixe `-gpu` du legacy est appliqué par le résolveur ») ne tient plus. Il n'existe
pas d'image `python-ml-gpu` : TensorFlow et torch GPU ne cohabitent pas dans un même processus
(charger triton, que tire `torch._dynamo`, après TensorFlow fait une erreur de segmentation, mesuré sur
l'image). Les variantes GPU sont deux images distinctes, `pytorch-gpu` (types `pytorch`, `xgboost`) et
`tensorflow-gpu` (type `tensorflow`) (`runtime-images/README.md`). Le résolveur doit donc lire une clé
`graal.runtime.images.<nom>-gpu` (`GRAAL_RUNTIME_IMAGE_<NOM>_GPU`) au lieu de suffixer une référence,
et répondre 501 `feature_disabled` (`runtime-image/<nom>-gpu`) quand elle est vide. Changement de code à
faire dans `RuntimeImageResolver` (hors de cette mise à jour, fusion C8 en cours) ; les deux images ne
sont pas publiées tant que la redistribution NVIDIA n'est pas validée.

## Mise à jour du 2026-10-02 — dbt, dask, ray (D1, vague v1.1)

Trois clés de plus ont un défaut, et les trois types tournent en mode local (un pod) :
`graal.runtime.images.dbt` / `.dask` / `.ray` (`GRAAL_RUNTIME_IMAGE_DBT` / `_DASK` / `_RAY`) =
`registry.example.com/graal-runtime/<nom>:9ff29ca0b892a1f0330944ea21222d04a1743661`, le SHA publié
par la CI (contenu de `runtime-images/<nom>/` inchangé depuis). `RuntimeImageResolver.typeOf` nomme
désormais `DbtOptions` (`dbt`) au lieu de le déduire du nom de classe. Le chart les émet
(`api.runtimeImages`). Sans clé, le type reste en 501 `runtime-image/<nom>`.

## Mise à jour du 2026-10-24 — `pytorch-gpu` et `tensorflow-gpu` publiées (privées)

La réserve du 2026-09-28 (« pas publiées tant que la redistribution NVIDIA n'est pas validée ») est levée
pour l'usage interne : Vincent a accepté la licence NVIDIA le 2026-10-23. Les deux images sont construites par
la CI (#261) et publiées dans le projet Harbor **privé** `graal-runtime-gpu`, jamais dans le projet
public `graal-runtime` ; aucune redistribution publique. Clés de la table d'images :

| Clé | Variable | Valeur (dev, #264/#265) | Types servis |
|---|---|---|---|
| `graal.runtime.images.pytorch-gpu` | `GRAAL_RUNTIME_IMAGE_PYTORCH_GPU` | `graal-runtime-gpu/pytorch-gpu:93e69f4b…@sha256:5080bcf9…` | `pytorch` (`gpu: true`) |
| `graal.runtime.images.tensorflow-gpu` | `GRAAL_RUNTIME_IMAGE_TENSORFLOW_GPU` | `graal-runtime-gpu/tensorflow-gpu:93e69f4b…@sha256:2b0d74aa…` | `tensorflow` (`gpu: true`) |
| `graal.runtime.images.xgboost-gpu` | `GRAAL_RUNTIME_IMAGE_XGBOOST_GPU` | **vide sur dev** : un job `xgboost` GPU y répond 501 `runtime-image/xgboost-gpu` (le résolveur ne se replie pas ; l'image `pytorch-gpu` sait servir XGBoost, `device=cuda` — y poser la même référence le jour où c'est voulu) | `xgboost` (`gpu: true`) |

Vides par défaut (`application.yml`), donc 501 `runtime-image/<type>-gpu` sur une installation qui ne les pose
pas ; prod ne les pose pas. Le refus de lancement passe AVANT la résolution d'image : sur une cible sans
`metadata.gpu`, un job GPU rend 400 `GPU_UNAVAILABLE` sans Job ni pod (mesuré sur dev le 2026-10-24, aucun pull).
**Reste** : `graal-run` n'a pas de secret de pull permanent pour un projet privé (SECURITY.md §7.5) ; un run GPU
réel exigera soit un identifiant par run (mécanisme du lot L1 de l'ADR 0083), soit une décision de Vincent.

