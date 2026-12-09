# ADR 0025 — Un Secret par run, possédé par son Job, est la seule exception à la règle 9 pour les runs

**Date** : 2026-09-29 · **Statut** : acceptée · **Portée** : `backend/app` (scheduler Kubernetes),
`deploy/`, `backend/CLAUDE.md` règle 9 · **Amende** : la règle 9 de `backend/CLAUDE.md`

## Contexte

La règle 9 de `backend/CLAUDE.md` dit : « `graal-run` ne reçoit aucun Secret. Un espace de travail
exécute du code d'utilisateur : tout Secret matérialisé là lui est lisible. »

Un run a pourtant besoin de deux choses secrètes avant que le code utilisateur ne démarre :

1. le **secret client de l'identité du job**, pour obtenir un jeton et rappeler graal-api
   (`pull-secrets-and-files` dépose `unseal.properties`, `low-code` télécharge le code généré) ;
2. les **identifiants S3 des bibliothèques**, pour que `prepare-s3` copie le code du job.

Jusqu'au 2026-09-28, la règle était respectée à la lettre et violée dans les faits : ces valeurs
étaient écrites **dans la spec du pod** (`args` de deux init-containers, `env` littéral de
`prepare-s3`), donc lisibles par `kubectl get pod -o yaml`, et le secret de l'identité sortait en
clair dans `kubectl logs` (`set -x`, `curl -vvv`). Constaté sur dev pour l'identité
`previsions-runner`.

R0.3 (commits `dc3955a8`, `1544a25f`) a déplacé ces valeurs dans un Secret Kubernetes par run.
C'est une infraction délibérée à la règle 9, qu'il faut trancher : la garder, ou passer à un autre
mécanisme.

## Options

| | Option | Fiabilité | Durabilité | Coût |
|---|---|---|---|---|
| A | **Secret par run** `<key>-run-credentials`, créé après le Job avec une `ownerReference`, lu par `secretKeyRef` dans les seuls init-containers | Le kubelet réessaie tant que le Secret n'existe pas ; le GC de Kubernetes le supprime avec le Job, sans verbe RBAC supplémentaire. Prouvé sur k3d et sur dev (acte 4, runs `6f7c28b5` et suivants) | Mécanisme Kubernetes standard, aucun composant à maintenir | Fait |
| B | **Jeton à usage unique** émis par graal-api à la création du run, déposé dans le Secret à la place du secret client | Un jeton court (5 min par défaut dans Keycloak) expire si le pod attend dans la file (quota, image lourde, nœud plein) : le run échoue au démarrage, de façon intermittente. Un jeton long n'apporte rien de plus qu'un secret | Demande un service d'émission, une révocation et une gestion de l'expiration dans graal-api | L |
| C | Revenir à la spec du pod | — | — | Refusé : c'est la fuite constatée |

## Décision

**Option A.** Un Secret par run, et un seul :

1. **Nom** `<key>-run-credentials`, où `key = sig40(jobId, runId)` ; **labels** du run
   (`tenant_id`, `project_id`, `job_id`, `run_id`) ; **`ownerReference`** vers l'objet qui porte les
   pods (Job, Deployment, TFJob…), posée à la création. Créé par `create` seul (le Role infra
   n'accorde pas `update`).
2. **Contenu minimal** : l'identité du job ; les identifiants S3 **seulement** si le run a une
   `FileLibrary`. Rien d'autre n'y entre sans une nouvelle fiche.
3. **Consommateurs** : les init-containers de la plateforme (`pull-secrets-and-files`, `low-code`,
   `prepare-s3`), par `secretKeyRef`. **Jamais** le conteneur utilisateur : il n'a ni référence au
   Secret, ni jeton de ServiceAccount (`automountServiceAccountToken: false`), et le SA
   `graal-runner` n'a aucun Role.
4. **Durée de vie** = celle de son propriétaire. Aucun Secret de run sans `ownerReference`.
5. La règle 9 devient : « `graal-run` ne reçoit aucun Secret, **sauf** le Secret de son run
   (ADR 0025) et le secret de pull de la plateforme (ADR 0021, D-O4). »

## Conséquences

- **Garde-fous exigés par le code**, et testés : `RunCredentialsSecretTest` (ownerReference, contenu
  minimal), `TemplateComplianceTest` (aucun secret en `args`, `env` littéral ni logs ; identité par
  `secretKeyRef`), valeurs d'`options.env` quotées et échappées (sinon un saut de ligne injecte un
  `secretKeyRef` vers le Secret d'un autre run, prévisible par son nom).
- **Ce que A ne protège pas** : un utilisateur qui obtiendrait le droit `get secrets` sur
  `graal-run` lirait les Secrets des runs en cours. Ce droit n'est donné qu'au SA `graal-api`.
- **Portée des clés S3** : inchangée par cette fiche. Elle relève de l'ADR 0021 (D-O9 : STS du RGW
  après spike). D'ici là, les clés remises sont celles du locataire, et c'est affiché.
- **Reste hors de cette fiche** (secrets encore en clair dans d'autres gabarits, à traiter avant de
  réactiver ces runtimes) : SAS (`job.yaml`, `pod.yaml`), `database-migration.run.sh`,
  `workflow.yaml`, `metastore.proxy.config`, registre du build `runtime`, CronJob (hors `run()`).
- **Révision** : passer à B seulement si Keycloak permet un jeton lié au pod (projection de jeton
  de ServiceAccount fédérée à Keycloak), ce qui supprimerait tout secret du namespace.

## Mise à jour du 2026-09-29 — les identifiants S3 d'un run low-code (`fix/lowcode-definition`)

**Constat.** Un DAG low-code qui lit ou écrit S3 portait ses clés dans son connecteur
(`access_key`, `secret_key`). Elles étaient stockées en clair dans les options du job, recopiées par
`preLowCode` dans `job.metadata.definition`, collées par `low-code.yaml.ftl` dans la **commande** de
l'init-container (lisible par `kubectl get pod -o yaml` depuis `graal-run`), puis émises en littéral
dans le code généré.

**Décision** (revue de sécurité du 2026-09-30 intégrée) :

1. **La définition ne va plus dans le pod.** L'init-container `low-code` envoie à `POST /code?download`
   (opération existante, contrat inchangé) la seule référence de son run, deux champs du formulaire
   `job_id` et `run_id`. La définition est **figée dans le run au lancement** (métadonnées du run,
   champ existant du contrat : `lowcode_definition`, son empreinte SHA-256 `lowcode_definition_sha256`,
   `lowcode_identity_id`, `lowcode_mode`) ; graal-api traduit **cette version-là**, vérifie
   l'empreinte, revérifie la règle des identifiants, et ne rend le code qu'à l'identité figée. Tout
   écart (run inconnu, autre identité, autre langage, empreinte fausse) rend le **même 404**.
2. **Le DAG ne porte ni clé ni endpoint**, seulement les références aux noms fixes
   `${AWS_ACCESS_KEY_ID}`, `${AWS_SECRET_ACCESS_KEY}` (et `${AWS_SESSION_TOKEN}`) ; `endpoint` est absent
   ou `${AWS_ENDPOINT_URL}`. Toute autre valeur est refusée par le moteur (422, `extra="forbid"`) et par
   graal-api à l'écriture d'un job ou d'un graphe (métadonnées relues même rangées en chaîne JSON) et
   au lancement d'un run (400 `LOWCODE_LITERAL_CREDENTIALS`). L'endpoint vient du **bucket** ; une URL
   d'endpoint qui porte des identifiants est refusée (elle serait en clair dans la spec du pod).
3. **Le principal vérifié est l'IDENTITÉ DU JOB, jamais le lanceur du run.** Le bucket que nomme le
   DAG n'est remis que s'il porte le label `graal.systems/project` égal au projet du job, et si
   l'identité du job a, **par ses seules affectations** (`("client", identity_id)`, sans
   administrateur ni jeton interne), `/bucket/read` — et `/bucket/edit` si le DAG y écrit. Un
   administrateur ou un agent qui lance le job de quelqu'un d'autre ne lui prête donc aucun droit.
   Les deux secrets de ce bucket (coffre du locataire, ADR 0015) sont alors ouverts et vont dans le
   Secret du run : `LOWCODE_S3_ACCESS_KEY_ID`, `LOWCODE_S3_SECRET_ACCESS_KEY`. Un seul bucket par DAG ;
   tout refus → 400 `LOWCODE_S3_BUCKET`, sans dire quel critère manque.
4. **Nouvelle exception, bornée à `LOWCODE_S3_*`.** Le point 3 de la décision (« jamais le conteneur
   utilisateur ») est amendé : le conteneur principal d'un run low-code lit **ces deux clés, et elles
   seules**, par `secretKeyRef` (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`). Il n'a aucune référence
   à l'identité du job. Justification : le code qui s'y exécute est généré par la plateforme depuis le
   DAG (règle 9 de `lowcode/`) et a besoin de ces clés pour lire et écrire le bucket ; auparavant elles
   y arrivaient en clair, dans le code lui-même.

**Limites, écrites** :
- les clés remises sont celles du bucket, en **lecture-écriture**, sur tout le bucket : le code du run
  (donc un DAG malveillant accepté par l'identité du job) peut tout y faire — portée à réduire par STS
  (ADR 0021, D-O9) ;
- une fois dans le conteneur, les clés sont lisibles par tout ce qui s'y exécute, et par quiconque a
  `get secrets` sur `graal-run` (le seul SA `graal-api`) ;
- le rattachement au projet est un **label** (pas de colonne projet, contrat gelé) : il vaut ce que
  vaut le droit de modifier le bucket ;
- les exécuteurs Spark en mode cluster (pod templates) ne reçoivent pas ces variables ;
- `password` (SQL) et `sas_token` (Azure) du DAG restent des littéraux (dette 34 de
  `backend/CLAUDE.md`).

## Mise à jour du 2026-10-01 — cluster externe (device, ADR 0027)

Le Secret du run est créé sur le cluster **cible** du run (même client que son Job). Quand cette
cible est un **device**, ce cluster est contrôlé par un membre du locataire, pas par la plateforme :
tout ce que porte le Secret lui est lisible (revue sécurité du 2026-10-01, point 3). Donc :

1. **Les clés RGW du locataire ne partent JAMAIS vers un device**, fiable ou non : un run avec une
   bibliothèque fichier ou une source S3 low-code est refusé (400 `DEVICE_S3_UNSUPPORTED`,
   `JobManager.deviceRunViolation`), et l'ordonnanceur retire de toute façon ces clés du Secret d'un
   run sur device (`RunOnDeviceTest`) ;
2. **l'identité du job** (son secret client) ne part que vers un device marqué **`trusted`** —
   drapeau que seul l'administrateur de la plateforme pose (colonne `s_system.device.trusted`,
   fausse par défaut ; ni le device par sa signature, ni un membre du locataire ne peuvent le
   changer) ; sinon 400 `DEVICE_NOT_TRUSTED`. Même règle (revue de contrôle du 2026-10-01) pour le
   **mot de passe de l'entrepôt** d'un job de migration de base (rendu dans les ConfigMaps du run) et
   les **identifiants de registre** d'un job Docker (Secret `kubernetes.io/dockerconfigjson`) ;
3. un run sans identité ni bibliothèque fichier (le cas du smoke) ne crée aucun Secret, et peut
   viser tout device enrôlé dont l'apiserver est permis (ADR 0027, M11).


## Mise à jour du 2026-10-02 — la migration de base (`database-migration`)

**Constat.** Un job `database-migration` (Liquibase vers un entrepôt) écrivait EN CLAIR dans les
ConfigMaps de son run : le mot de passe de la base cible (`liquibase.properties`, déchiffré du
coffre), le secret de l'identité et le mot de passe du dépôt git (`run.sh`). Ces ConfigMaps restent
dans `graal-run` après le run (pas d'`ownerReference`, dette 21) : chaque run laissait derrière lui
des identifiants lisibles par quiconque lit les ConfigMaps du namespace. Le script appelait aussi
`curl -vvv -k` : le jeton dans le journal du pod, et TLS non vérifié.

**Décision.** Ces trois valeurs passent par le Secret du run (`GRAAL_DATABASE_PASSWORD`,
`GRAAL_IDENTITY_ID`/`GRAAL_IDENTITY_SECRET`, `GRAAL_GIT_PASSWORD` s'il y en a un), lues par
`secretKeyRef` dans le **conteneur principal** du run de migration — seconde exception bornée
après `LOWCODE_S3_*`, pour la même raison : c'est ce conteneur qui ouvre la connexion à la base et
publie le changelog. Liquibase lit son mot de passe dans `LIQUIBASE_COMMAND_PASSWORD`. Sans
identité (donc sans Secret du run), le run est refusé (400 `MISSING_PARAMETER identity_id`) au lieu
d'un rendu cassé. Plus de `-vvv` ni de `-k`. Preuves : `TemplateComplianceTest
#databaseMigrationKeepsItsSecretsOutOfConfigMaps`, golden régénérés.

**Reste.** Le mot de passe git vit dans les options du job, en clair en base (même famille que la
dette 34) ; le changelog Liquibase de l'utilisateur s'exécute dans le conteneur qui voit ces
variables (`executeCommand` permet d'y lire l'environnement) — ce sont ses propres identifiants.

## Mise à jour du 2026-10-02 (2) — les secrets d'un DAG low-code (dette 34)

**Constat.** Le `password` d'un connecteur SQL et le `sas_token` d'un connecteur Azure étaient des
littéraux du DAG : en base (options du job, métadonnées d'un graphe), dans le code généré, dans
l'archive et dans le pod — le défaut que `fix/lowcode-definition` avait fermé pour S3.

**Décision.** Ces deux champs n'acceptent qu'une référence `${secret:<id>}` à un secret de la
plateforme (ADR 0015) : 400 `LOWCODE_LITERAL_CREDENTIALS` à l'écriture et au lancement côté
graal-api, 422 côté moteur, sans recopier la valeur. Au lancement, `LowCodeSecrets` lit la
définition **figée** du run et remet chaque secret référencé si — et seulement si — l'**identité du
job** porte `/secret/read` sur lui par ses propres affectations (le lanceur n'entre pas dans la
décision, comme pour S3) ; jamais un secret de bucket (label `bucket`), jamais vers un device, au
plus 16. Tout refus : 400 `LOWCODE_SECRET`, sans dire quel critère manque. La valeur entre dans le
Secret du run sous `LOWCODE_SECRET_<ID>`, lue par `secretKeyRef` dans le **conteneur principal** —
troisième exception bornée, après `LOWCODE_S3_*` et la migration de base : c'est ce conteneur qui
ouvre la connexion. Preuves : `LowCodeSecretsTest`, `LowCodeCredentialsTest`, golden low-code
régénérés, `lowcode/tests/unit/dag/test_secret_references.py`.

**Mesuré.** Sur dev le 2026-10-02 : 0 job et 0 graphe (sur 4 et 1) portent `password` ou
`sas_token` — rien à purger. Prod non comptée (lecture réservée).

**Revue de sécurité du même jour (security-reviewer, « non mergeable » puis corrigé).**
- *Identité* : `identity_id` d'un job exige `/identity/use` sur elle (rôle « Identity User ») ; un
  run garde son identité figée (`fix/secrets-identite`, sur main).
- *Projet* : un secret n'est remis que s'il porte `graal.systems/project` = le projet du job — le
  droit de l'identité seul ne suffit pas (l'héritage d'un rôle de locataire ouvrirait tout). Choix
  écrit : ce label est EXIGÉ ; l'alternative « affectation directe sur le secret » n'est pas retenue.
- *Destination* : le secret porte `lowcode-host` (`hôte:port`, ou `compte.blob.core.windows.net`),
  posé à la création, **immuable** (`SecretManager`, comme `bucket` et le projet), comparé à la
  définition figée avant toute remise ; un secret référencé par deux destinations est refusé. Le DAG
  ne peut plus détourner l'hôte : `url`, `db`, `storage_name`, `container` ont une forme fermée,
  vérifiée des deux côtés (400 / 422).
- *URL SQLAlchemy* : `URL.create`, le mot de passe hors de la chaîne.

**Non vérifié.** Aucun run réel Azure ; la console ne construit pas encore ces connecteurs.

**Joignable (2026-10-02, `fix/lowcode-sql-joignable`).** La NetworkPolicy du run ouvre un egress vers
les SEULES destinations des secrets remis (`lowcode-host` résolu au lancement : une entrée `/32` ou
`/128` par adresse, sur son port) ; rien sans secret remis ; boucle locale, lien local et
multidiffusion refusés. Limite écrite : un changement de DNS PENDANT le run n'est pas suivi (la
connexion échoue, elle ne joint jamais autre chose). Mesuré sur k3d : la base liée est jointe (run
`complete`, trois lignes relues, `12.5`/`7.25`/`3.0`), un hôte arbitraire est refusé au lancement, et
l'unique egress ajouté est `<ip>/32:5432`.

