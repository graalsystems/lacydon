# ADR 0018 — graal orchestre ses runs lui-même, sans CRD ni opérateur

**Date** : 2026-09-27 · **Statut** : acceptée (décision de Vincent) · **Portée** : `backend/system/extensions/kubernetes-scheduler`,
les gabarits `templates/*.ftl`, `JobManager`, le cron et les workflows, `runtime-images/`, le Role `graal-scheduler`
(infra `platform/graal-runtime` et `dev/k3d/manifests/20-role-graal-scheduler.yaml`)

## Contexte

Le 27/09, Vincent a déclaré le périmètre v1 caduc : **tout ce qui est visible doit fonctionner**
(revue du 27/09, décision 1). Cela comprend les 25 types de job, les
espaces de travail, le serving, les streams, le bridge Hadoop et SAS.

Or le code hérité délègue le calcul distribué à des opérateurs. La revue en a compté les
créations, hors commentaires, dans le Java du scheduler :

| Chemin | Ce qu'il crée | Pourquoi c'est impossible ici |
|---|---|---|
| Workflows | CR `Workflow` Argo et un ClusterRoleBinding vers `edit` | CRD cluster-scoped, et un ClusterRoleBinding |
| Cron | CronJob `batch/v1beta1` et un SA par job | API retirée depuis k8s 1.25 ; le Role n'accorde pas les SA |
| TensorFlow, PyTorch, XGBoost, MXNet | `TFJob`, `PyTorchJob`, `XGBoostJob`, `MXJob` (Kubeflow v1) | CRD, et Kubeflow Training v1 est remplacé par Trainer v2 |
| Serving | `InferenceService` KServe | CRD ; 1 258 classes générées embarquées dans le jar |
| Spark | `spark-submit --master k8s:// --deploy-mode cluster` avec un SA `${job.id}-sa` | Le driver doit créer ses exécuteurs : il lui faut un jeton et un droit `pods create` |
| Dask, Ray, Flink | `KubeCluster`, cluster en dur, SA | Même raison |

En tout, **17 Secret, 8 ServiceAccount, 2 RoleBinding/ClusterRoleBinding, 6 Ingress et 9 CRD**, alors
que le Role posé par la plateforme n'accorde que `jobs`, `deployments`, `pods` (lecture),
`pods/log`, `services`, `configmaps` et `secrets` (infra `104f817`).

Les règles 8 et 9 de `backend/CLAUDE.md` restent intangibles :
- l'installation est namespacée ;
- aucun objet cluster-scoped ;
- aucun SA ni RoleBinding créé par graal ;
- aucun Secret dans `graal-run`.

## Décision

1. **graal-api est son propre orchestrateur.** Un run multi-pod est un ensemble d'objets
   *namespacés standards*, que graal-api crée, suit et détruit :
   - un **Job indexé** : des workers aux noms stables ;
   - un **Service headless** : la découverte entre membres du run ;
   - un **Job** pour le driver ou la tête ;
   - une **NetworkPolicy** propre au run ([ADR 0019](0019-une-networkpolicy-par-run.md)) ;
   - des **ConfigMaps**.

   Tous portent des `ownerReferences` vers l'objet racine du run, afin qu'un seul `delete` nettoie tout.
2. **Aucun pod de charge ne parle à l'API Kubernetes.** `automountServiceAccountToken: false` et SA
   `graal-runner`, comme aujourd'hui. Un framework distribué démarre donc en **mode standalone**,
   ses membres étant fournis par graal :

   | Famille | Modèle |
   |---|---|
   | Spark | `local[*]` en mono-pod ; en distribué, un master et des workers standalone, avec un driver en mode client |
   | Flink | cluster applicatif standalone : un JobManager, des TaskManagers |
   | Dask | `dask-scheduler`, puis des `dask-worker` |
   | Ray | `ray start --head`, puis des `ray start --address` |
   | TensorFlow, PyTorch, XGBoost, MXNet | N pods indexés : `TF_CONFIG`, `torchrun` avec `MASTER_ADDR`, tracker rabit, kvstore. GPU optionnel via `nvidia.com/gpu` |
   | Beam, SAS (transpilé vers Beam) | DirectRunner mono-JVM, ou FlinkRunner / SparkRunner sur un cluster du run |
   | Hive, Sqoop, MapReduce, Hadoop | client mono-pod en `local` ; distribué via l'émulateur YARN (bridge Hadoop), qui traduit un conteneur YARN en pod |
   | Serving | Deployment et Service (`mlflow models serve` ou MLServer) derrière la passerelle d'applications |
   | Streams (Kafka, Pulsar) | un broker en mode KRaft ou standalone, avec un volume persistant, géré comme un espace de travail |

3. **Cron et workflows tournent in-process.**
   - Un planificateur dans graal-api remplace les CronJob : il est persistant en base et protégé par un verrou.
   - Un runner de DAG remplace Argo : chaque étape est un run ordinaire.
4. **Une seule porte pour les images** : `RuntimeImageResolver` ([ADR 0016](0016-resolution-des-images-de-runtime.md)).
   Chaque type reçoit une image non-root dans `runtime-images/`.
5. **Le Role `graal-scheduler` devient unique et testé.** Un seul fichier de règles fait foi, livré par la
   plateforme, avec une copie k3d identique et un test Java ↔ Role.
   - Ajouts : `events` (watch), `networkpolicies`, `persistentvolumeclaims`.
   - Toujours interdits : `serviceaccounts`, `roles`, `rolebindings`, `pods/exec`, toute CRD.
   - `secrets` disparaît quand l'unseal par jeton de run remplace les Secrets de run.

## Conséquences

- On supprime `ArgoWorkflowSchedulerAdapter`, les gabarits `*.tfjob`, `*.pytorchjob`, `*.xgboostjob`,
  `*.mxjob` et `endpoint.inferenceservice`, le `java-generator-maven-plugin` de la CRD KServe et les
  CronJob `v1beta1`. Le jar s'allège d'environ 42 % de ses classes.
- Le scheduler gagne un composant `RunOrchestrator` : graphe d'objets d'un run, attente de disponibilité,
  collecte des journaux de tous les membres, arrêt propre.
- graal reprend à son compte ce que font les opérateurs, pour tous ses frameworks : redémarrage,
  tolérance aux pannes d'un worker, mise à l'échelle.
  - En v1, **un run échoue si un membre échoue**, et il est relançable.
  - L'élasticité n'est pas visée.
- `TemplateComplianceTest` couvre **tous** les gabarits (2 sur 112 aujourd'hui). Chaque type exige un
  run `complete` sur k3d en PSA restricted, avec `kubectl get sa,rolebinding,clusterrolebinding`
  identique avant et après.
- Le `LimitRange` de la plateforme (2 CPU et 4 Gi par conteneur) borne chaque membre. Le calcul
  distribué *est* la façon de dépasser ce plafond, mais le `ResourceQuota` du namespace borne le total.

## Ce qui ferait changer d'avis

- Un client qui impose un opérateur déjà exploité chez lui (KubeRay, Flink Operator) : graal pourrait
  alors déléguer, mais seulement derrière un drapeau et **en plus** du chemin standalone, jamais à sa place.
- Un besoin d'élasticité ou de reprise sur panne qu'un orchestrateur maison ne tiendrait pas à coût raisonnable.

## Précision du 2026-11-26 — un job continu n'a pas d'Ingress (décision B de Vincent)

**Contexte.** Un job docker CONTINU (`continuous: true`) est un Deployment et un Service ClusterIP
`continuous-job-<id du job>` ; le legacy y ajoutait un Ingress (`continuous.job.ingress.yaml.ftl` :
classe `nginx`, hôte `<clé>.<infrastructure>…` de `SharedPublicUrlsUtils`, TLS posé par cert-manager sous
`selfsigned-certificate-cluster-issuer`). Le Role `graal-scheduler` n'accorde **aucun** verbe sur les
Ingresses — ni `deploy/install/graal-run-rbac.yaml`, ni la copie k3d (`dev/k3d/manifests/20-role-graal-scheduler.yaml`),
ni le chart de l'exploitant (seul `networkpolicies` du groupe `networking.k8s.io`, relu le
2026-11-26). Depuis #934 (2026-11-25) la création rendait 403, journalisé, et le run continuait, joignable dans
le cluster seulement. Deux options : (A) accorder les Ingresses au Role ; (B) retirer l'Ingress du produit.
**Vincent a retenu B le 2026-11-26.** A aurait fait créer par cert-manager un Secret TLS
`<clé>-continuous-job` dans `graal-run`, ce que la règle 9 de `backend/CLAUDE.md` interdit (un Secret
matérialisé là est lisible du code des locataires), et aurait ouvert à Internet du code d'utilisateur sans
authentification ni règle de pare-feu de graal.

**Décision.**

1. graal ne crée, ne cherche et ne supprime **aucun Ingress** pour un job continu : le gabarit
   `continuous.job.ingress.yaml.ftl` et son golden sont retirés, `KubernetesJobSchedulerAdapter#deployContinuousCompanions`
   ne crée que le Service (possédé par le Deployment ; un Service refusé retire le Deployment), `run()` ne pose
   plus `publicHost` ni `ingressNamespace` dans le modèle. Le ménage (`KubernetesUtils#deleteResourcesWithLabels`)
   ne visait déjà plus les Ingresses (le Role les refuse) : rien à retirer de ce côté.
2. **La NetworkPolicy du run continu n'ouvre plus le namespace de l'ingress** ([ADR 0019](0019-une-networkpolicy-par-run.md)) :
   en entrée, les pods du MÊME run seuls, comme tout run de job. Le namespace de l'ingress reste exclu des
   sorties ouvertes par les connexions (`RunConnections.namespaceRules`).
3. **Comment atteindre le service** : `continuous-job-<id du job>.<namespace d'exécution>.svc.cluster.local:8080`
   (ClusterIP, port 8080 → `options.port` du conteneur). Seuls les pods du même run y sont admis par la
   NetworkPolicy ; un opérateur du cluster peut passer par
   `kubectl -n <namespace> port-forward svc/continuous-job-<id du job> 8080:8080` (non rejoué dans ce lot).
   graal ne donne **aucune URL publique** à un job continu : un besoin d'exposition passe par un endpoint de
   serving ([ADR 0063](0063-serving-par-deployment-et-relais-graal-api.md)) ou un espace de travail
   ([ADR 0028](0028-espaces-de-travail-servis-par-graal-api.md)), relayés et authentifiés par graal-api.
4. Contrat : aucun champ n'annonçait d'URL publique ni d'hôte pour un job continu (relu dans `merged.yaml` le
   2026-11-26) ; rien n'est déprécié. Descriptions ajoutées, exactes : `Job.continuous` et `DockerOptions.port`.
   La console renomme « Port exposé » en « Port du conteneur », avec l'aide « servi DANS le cluster par le
   Service continuous-job-<id du job>, port 8080 ; aucune URL publique ». Le serveur MCP n'en disait rien.

**Conséquences.**

- Plus aucun 403 au journal d'un lancement continu ; plus d'avertissement « Ingress refusé ».
- Un cluster dont l'administrateur aurait élargi le Role aux Ingresses peut garder un Ingress
  `<clé>-continuous-job` créé avant ce lot (sans propriétaire avant #934) : graal ne le supprime pas.
  L'administrateur le retire par label : `kubectl -n <namespace> delete ingress -l type=continuous-job`.
  Sur `deploy/install`, k3d et le paved road, aucun n'a pu être créé (le Role ne l'a jamais permis).
- Preuves : `ContinuousJobDeploymentTest` (le Service seul, aucun appel aux Ingresses),
  `TemplateComplianceTest#aContinuousJobHasNoIngress` (gabarit absent, source de l'ordonnanceur et du ménage
  sans appel aux Ingresses, NetworkPolicy du run continu sans pair de namespace), golden
  `network-policies-run.yaml/docker-continu` régénéré. **Non rejoué** : un run continu réel sur k3d ou dev
  avec ce code (`dev/smoke/docker-continu-dev.sh` le couvre au prochain déploiement de dev).

**Ce qui ferait changer d'avis** : un besoin d'exposer un service continu hors du cluster. Il passerait par
le relais de graal-api (authentification, pare-feu, journal d'audit), jamais par un Ingress créé dans
`graal-run` ni par un Secret TLS dans ce namespace.
