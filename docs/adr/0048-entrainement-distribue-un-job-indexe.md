# ADR 0048 — L'entraînement distribué est UN Job indexé et un Service headless

**Date** : 2026-10-10 · **Statut** : proposée (lot L05 du programme « graal complet », tranchée par l'agent
sur délégation du brief du 10/10) · **Portée** : `backend/app/…/system/DistributedTraining.java`,
`scheduler/k8s/{DistributedTrainingMode,KubernetesJobSchedulerAdapter,RunEventWatcher}.java`, gabarits
`job.yaml.ftl`, `distributed.{prelude.sh,service.yaml}.ftl`, `{tensorflow,pytorch,xgboost,mxnet}.run.sh.ftl` ;
amende la fiche §3.10 à §3.13 de `docs/design/orchestrateur-runs.md`

## Contexte

[ADR 0018](0018-graal-orchestre-ses-runs-sans-crd.md) retire les opérateurs Kubeflow : TensorFlow,
PyTorch, XGBoost et MXNet doivent tourner en « N pods indexés avec rendez-vous », sans CRD, sans SA ni
RoleBinding, en PSA restricted. Jusqu'au 10/10, le code créait encore des `TFJob`, `PyTorchJob`,
`XGBoostJob` et `MXJob` (classes `graal.systems.k8s.crd`, gabarits `*.tfjob`, `*.pytorchjob`,
`*.xgjob`) : refusés par tout cluster sans ces CRD, et MXNet rendait un gabarit qui n'existait pas.

La fiche de conception proposait, pour PyTorch et XGBoost, un Job `master` à part plus un Job indexé de
workers. Or `RunEventWatcher` termine un run sur le `Completed` de **n'importe quel** Job qui porte ses
labels : le maître terminé, le run passerait `complete` pendant que des workers tournent encore, ou
échouent.

## Décision

1. **Un seul Job, `completionMode: Indexed`**, de `pods` pods, et un **Service headless** `r-<clé>`
   (`clusterIP: None`, `publishNotReadyAddresses: true`, sélecteur `graal.systems/run-id`). Chaque pod a
   le nom DNS `<clé>-job-<index>.r-<clé>.<ns>.svc` (`subdomain` du gabarit). L'index 0 coordonne.
2. **Topologie par framework** (N = `number_replicas`, défaut 2 du contrat, borné à [min, 32]) :

   | Framework | Pods | Index 0 | Rendez-vous |
   |---|---|---|---|
   | `tensorflow` | N (N ≥ 1) | worker 0, chef | `TF_CONFIG` construit dans le pod depuis les noms du run, port 2222 |
   | `pytorch` | N + 1 (N ≥ 0) | maître, rang 0 | `torchrun` statique, `--master-addr` = nom de l'index 0, port 29500, `gloo` sur CPU |
   | `xgboost` | N + 1 (N ≥ 0) | tracker Rabit (`sortby="task"`) + rang 0 | `DMLC_TRACKER_URI/_PORT`, `DMLC_TASK_ID` = index, port 9091 |
   | `mxnet` | N + 2 (N ≥ 1) | scheduler ps-lite (lié à l'IP du pod) ; index 1 = serveur | `DMLC_PS_ROOT_URI` = IP résolue de l'index 0, port 9092 |

3. **Fin et échec** : le Job est `Complete` quand TOUS les index le sont, `Failed` au premier pod en
   échec (`backoffLimit: 0`). `max_retries` ne recrée pas un membre (le rendez-vous serait rompu) : le run
   est relançable, comme le dit l'ADR 0018. Les résultats (`GRAAL_RUN_RESULTS`) sont lus sur les pods par
   index croissant, le premier qui en publie l'emporte (MXNet : le worker 0 est l'index 2).
4. **Une seule taille de pod.** Un Job n'a qu'un gabarit de pod : tous les membres ont le type
   d'instance des **workers** (`replica_instance_type`, `worker_instance_type`), à défaut celui du maître,
   du serveur ou du scheduler, à défaut `instance_type`. Les types d'instance des rôles deviennent
   **facultatifs** (un type nommé doit exister). Facturation (`EventManager`) et quotas (`RunFootprint`)
   comptent `pods` pods de ce type — ce qui tourne, plus de maître compté en double.
5. **Ordre de création** : ConfigMap `run.sh`, NetworkPolicy du run (ADR 0019, inchangée : elle ouvre
   déjà l'intra-run sur tous les ports), Job, puis Service avec une `ownerReference` vers le Job (le
   ramasse-miettes le détruit avec lui ; `services create` est déjà au Role). Service refusé : le Job est
   supprimé par son nom et le lancement échoue. Les pods attendent leurs noms (`graal_wait_dns`, 600 s) et
   le port du coordinateur (`graal_wait_tcp`) : aucun appel à l'apiserver.
6. Rootfs en lecture seule, `/dev/shm` en mémoire borné à un quart de la mémoire, `OMP_NUM_THREADS` = cœurs
   de l'instance. Images : `python-ml` (tensorflow, pytorch, xgboost), `mxnet` (figée, D-O5).

## Conséquences

- Les classes `graal.systems.k8s.crd.*` (15), les gabarits `tensorflow.tfjob`, `pytorch.pytorchjob`,
  `xgboost.xgjob` et le `registerCrds` sont supprimés ; `findServicesByInfrastructure` ne sonde plus le
  namespace `kubeflow-operator`.
- Différence avec la fiche : pas de taille distincte pour le maître de PyTorch/XGBoost ni pour le scheduler
  et le serveur de MXNet. Le jour où elle compte, un second Job (non étiqueté `run_id`, possédé par le Job
  indexé) portera le maître, sans changer la règle de fin.
- GPU : traité à part (ADR suivante du lot, ordonnancement F4.3).

## Ce qui ferait changer d'avis

- Un besoin d'élasticité ou de reprise d'un membre (torchrun élastique, `backoffLimitPerIndex`) : il
  faudrait alors un rendez-vous dynamique (`c10d`) et un critère de fin par index.
- Un client qui exploite déjà Kubeflow Trainer : délégation derrière un drapeau, en plus de ce chemin.
