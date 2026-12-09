# ADR 0044 — Flink tourne en mode local, un seul pod ; le cluster standalone viendra ensuite

**Date** : 2026-10-06 · **Statut** : proposée · **Portée** : `KubernetesJobSchedulerAdapter` (`preFlink`),
`LocalRuntimeMode`, les gabarits `flink.run.sh.ftl` et `job.yaml.ftl`, `JobManager` et `EventManager`
(instances comptées), `runtime-images/flink`, la clé `graal.runtime.images.flink`

## Contexte

Un run Flink n'a jamais tourné dans graal. Le code hérité lançait
`flink run-application --target kubernetes-application` depuis le pod du run. C'est le mode
« natif Kubernetes » de Flink, où le client crée lui-même son JobManager et ses TaskManagers en
appelant l'apiserver. Il lui faut pour cela un ServiceAccount par job (`${job.id}-sa`), un jeton,
un kubeconfig et un secret de pull (`${job.id}-s`).

Les contraintes de la plateforme interdisent ce mode :

- **règle 8** : graal ne crée ni SA ni RoleBinding ;
- **ADR 0018** : aucun pod de charge ne parle à l'apiserver ; `graal-runner` n'a aucun droit et
  son jeton n'est pas monté.

Depuis #65, les gabarits de pod Flink se rendaient bien. Mais le pod lanceur restait incapable de
créer quoi que ce soit, et aucune image Flink n'était branchée (`graal.runtime.images.flink` absent,
donc 501).

Le Role `graal-scheduler` réellement accordé à graal-api est lu dans le chart de l'exploitant
(miroir `dev/k3d/manifests/20-role-graal-scheduler.yaml`). Il donne :

| Ressource | Verbes |
|---|---|
| `jobs` | get, list, watch, create, delete |
| `deployments` | get, list, watch, create, patch, delete |
| `services`, `configmaps` | get, list, watch, create, delete |
| `secrets` | get, create, delete |
| `networkpolicies` | get, list, watch, create, delete |
| `pods` | get, list, watch, delete — **pas create** |
| `pods/log`, `events` | lecture |

## Options

**(a) Cluster applicatif standalone créé par graal-api.** C'est ce que prévoient l'ADR 0018 et la
fiche `orchestrateur-runs.md` §3.9. Le run se compose :

- d'un Job `jobmanager` (`standalone-job.sh start-foreground --job-classname …`), qui décide de la fin ;
- de TaskManagers (`taskmanager.sh start-foreground`), en Job indexé ou en Deployment ;
- d'un Service headless ;
- d'une ConfigMap `config.yaml` ;
- de la NetworkPolicy du run.

Ces objets n'utilisent que des verbes déjà accordés (`jobs`, `deployments`, `services`,
`configmaps`, `networkpolicies`). **Aucun changement d'infra n'est nécessaire.**

Il reste à écrire, en revanche :

- le cycle de vie d'un run à plusieurs objets : `ownerReferences` vers le Job du JobManager,
  et l'arrêt des TaskManagers quand celui-ci finit ;
- la découverte par le Service ;
- la facturation de N pods ;
- la NetworkPolicy intra-run sur plusieurs ports (6121–6124, 8081) ;
- un suivi d'état qui ne regarde que le JobManager.

C'est le chantier de l'orchestrateur de runs (§3.9, distribué), au même titre que Spark, Dask et
Ray en distribué.

**(b) Mode local : un mini-cluster Flink dans le pod du run.** La commande est
`flink run -t local -c <classe> <jar>` (fiche §3.9, « Local »). Le JobManager et un TaskManager
vivent dans la JVM du client, avec autant de slots que de cœurs de l'instance. Les objets du run sont
**exactement ceux d'un run Spark, dbt, Dask ou Ray en mode local** : un Job, la ConfigMap `run.sh`,
la NetworkPolicy du run et le Secret du run.

- Aucun verbe nouveau, aucun Service, aucun objet à ordonner.
- L'état du run est celui du Job : `flink run` attaché rend un code non nul quand l'application échoue.
- `runtime-images/flink` est déjà construite et éprouvée pour ce mode (`smoke.sh`, étape 2 :
  WordCount en `--read-only`, sans capacité).

**(c) Mode natif Kubernetes conservé**, avec un SA par job ou un jeton délégué. Écarté : c'est
exactement ce que la règle 8 et l'ADR 0018 interdisent. Il faudrait un `create pods` et un SA par
job, donc un changement d'infra contraire à la décision de plateforme.

## Décision

**(b) maintenant, (a) ensuite.** C'est la même trajectoire que Spark (D1, 2026-09-29), puis dbt,
Dask et Ray (D1, v1.1, 2026-10-02) : un mode local d'abord, prouvé sur k3d, puis un mode
distribué quand l'orchestrateur de runs saura poser et suivre un run à plusieurs membres.

En mode local :

- **Dimensionnement** : le pod est dimensionné par `instanceType` (à défaut,
  `jobManagerInstanceType`). Slots, parallélisme et `-Xmx` sont calculés depuis l'instance
  (`LocalRuntimeMode`), jamais depuis les cœurs du nœud.
- **Options acceptées et ignorées** : `jobManagerInstanceType` (sauf en repli), `taskManagerInstanceType`
  et `numberTaskManagers` ne sont plus exigés, ni facturés, ni comptés au quota du run
  (`RunFootprint`). Le contrat ne change pas.
- **`conf` filtrée** : les clés `conf` qui pilotent le déploiement (`execution.target`,
  `kubernetes.*`, `jobmanager.rpc.*`, `high-availability*`, `taskmanager.numberOfTaskSlots`,
  `parallelism.default`) sont écartées et nommées dans le journal du run. Les autres passent en
  `-D`, chacune comme un seul mot inerte (`shq`, SEC-5).
- **Ce qui disparaît** : `run-application`, le SA, le kubeconfig, le secret de pull et la ConfigMap
  des gabarits de pod. `getFlinkPodTemplates` et `FlinkPodTemplatesTest` (#65) sont retirés.
  `metrics.yaml.ftl` reste servi par `pod.yaml.ftl`.
- **Conteneur principal** : `readOnlyRootFilesystem: true`. Le client écrit sous `/tmp` :
  configuration copiée, journaux, `io.tmp.dirs`.
- **Journaux** : `log4j-console.properties` remplace `log4j-cli.properties`, pour que
  l'exécution soit lisible par `kubectl logs` et par le suivi des runs.
- **Image** : `graal.runtime.images.flink` (`GRAAL_RUNTIME_IMAGE_FLINK`). Défaut (mise à jour du
  2026-10-10) : l'image publiée par la CI au SHA 9ff29ca0, `runtime-images/flink` n'ayant pas changé
  depuis — dans `application.yml` et `deploy/graal/values.yaml`. Publiée avant que la signature ne
  soit obligatoire (ADR 0030) : non signée ; la prochaine modification du dossier la republie signée.

## Conséquences

- Un run Flink est borné à **un pod** : son parallélisme, c'est le nombre de cœurs de l'instance.
  Un flux continu (streaming sans fin) tient le pod tant qu'il tourne, comme un job bash qui ne se
  termine pas.
- Le passage au mode (a) ne touche ni le contrat ni le Role. Il ajoute des objets que graal-api
  sait déjà créer, et il réactivera `jobManagerInstanceType`, `taskManagerInstanceType` et
  `numberTaskManagers`.
- **Image** : l'image publiée au SHA 9ff29ca0 est le défaut (voir plus haut). Sa republication
  signée (supply-chain, ADR 0030) suivra la prochaine modification de `runtime-images/flink`.
- **Écart de contrat fermé le 2026-10-10** : `FlinkOptions.conf`, déjà lu par le domaine, entre au
  schéma `FlinkOptions` de `merged.yaml` (addition).

## Preuve (2026-10-06)

Run réel `complete` en 35 s sur `k3d-graal-rt`, sur la pile A (base, Keycloak et S3 du compose),
par un graal-api construit depuis cette branche (`dev/smoke/runtimes-v1-1.sh`, type `flink`) :
run `6484c710`, image `runtime-images/flink` construite localement, namespace `graal-run` en PSA
`restricted` (enforce), SA `graal-runner` sans jeton monté, conteneur principal en
`readOnlyRootFilesystem`. La sonde (`dev/smoke/runtimes-v1-1/flink/GraalSonde.java`) a reçu
littéralement `$(touch /tmp/graal-pwned)`, `; touch /tmp/graal-pwned #` et une valeur de conf
hostile ; le fichier témoin est absent avant et après. `execution.target` et `kubernetes.namespace`
sont écartés et nommés dans le journal. SA, RoleBinding et ClusterRoleBinding identiques avant et
après. Le premier essai a révélé un défaut corrigé ici : `RunFootprint` comptait encore JobManager et
TaskManagers au quota (400 `QUOTA_EXCEEDED`).

## Ce qui ferait changer d'avis

- Un besoin client d'un parallélisme Flink au-delà d'un nœud, avant que l'orchestrateur de runs ne
  sache poser un run à plusieurs membres : le mode (a) passerait alors devant, sans changer le Role.
- Une plateforme qui accorderait `create pods` et des SA par job : non, la règle 8 tient, même dans
  ce cas.

## Mise à jour du 2026-10-10 — l'option (a) est faite : le cluster standalone du run

Lot L04 du programme « graal complet ». Le mode local reste le défaut ; le cluster standalone s'y
ajoute, sans changement d'infra, de Role ni de contrat (sinon additif).

- **Quand** (`FlinkClusterSpec`) : un job `flink` avec `number_task_managers` ≥ 1 (absent ou 0 : local),
  et un job `beam` avec `runner = flink`. Au plus 16 TaskManagers ; JobManager et TaskManager d'au moins
  1 Gio (400 sinon). Types d'instance : `job_manager_instance_type` et `task_manager_instance_type`, à
  défaut `instance_type`. Le même calcul sert l'ordonnanceur, les quotas (`RunFootprint`) et la
  facturation (`EventManager.getInstanceTypes`) : client + JobManager + TaskManagers.
- **Objets** (`RunFlinkCluster`) : avant le Job, la ConfigMap `<clé>-flink-configmap` (scripts du
  JobManager et des TaskManagers) ; après lui, le Service `fjm-<clé>` (rpc 6123, blob 6124, REST 8081 ;
  une lettre d'abord, DNS-1035) et les Deployments `fjm-<clé>` (JobManager) et `ftm-<clé>`
  (TaskManagers), **possédés par le Job** (`ownerReference`) : le ramasse-miettes les supprime avec lui.
  Un refus de l'apiserver supprime le Job et remonte l'erreur. Différence avec l'option (a) d'origine :
  le JobManager est un Deployment en mode SESSION et le pod du run (le Job) est le **client**
  (`flink run -m fjm-<clé>:8081`, attaché) — c'est lui qui décide de la fin et du code de sortie, et le
  pilote Beam (`--runner=FlinkRunner --flinkMaster=…`) se branche sur le même cluster sans rien d'autre.
- **Fin du run** : `RunEventWatcher`, au `Completed`/`Failed` du Job, supprime par nom les Deployments et
  Services portant `job_id` et `run_id` (sans attendre le TTL d'une heure du Job). Un run tué passe par
  `cleanForRun`, qui les balayait déjà.
- **Isolation** : les pods du cluster portent `graal.systems/run-id` : la NetworkPolicy du run (ADR 0019)
  les englobe ; rien d'autre ne les joint. PSA restricted, SA `graal-runner` sans jeton, rootfs en lecture
  seule ; ni labels, ni environnement, ni affinité de l'utilisateur.
- **Taille** : `*.memory.process.size` = 90 % de la mémoire de l'instance ; slots d'un TaskManager = ses
  cœurs ; parallélisme = slots × TaskManagers. La `conf` de l'utilisateur va aux deux, moins les clés que
  le cluster fixe (ports, adresses, mémoires, `io.tmp.dirs`) et celles du déploiement (plus haut).
- **Limite** : en standalone, un seul jar (le principal, envoyé au JobManager par le client) ; une
  bibliothèque `.jar` en plus est refusée (400), elle ne serait pas sur les TaskManagers.
- **Preuve** : `dev/smoke/types-jvm-flux.sh`, types `flink-standalone` et `beam-flink` (voir le registre
  des écarts, F3.6, et le rapport du lot L04).
