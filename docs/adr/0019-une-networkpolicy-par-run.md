# ADR 0019 — Une NetworkPolicy par run, et des quotas appliqués par l'application

**Date** : 2026-09-27 · **Statut** : acceptée (décision de Vincent) · **Portée** : scheduler (`RunOrchestrator`,
`QuotaEnforcerJobEnricher`), Role `graal-scheduler`, la politique réseau de la plateforme hôte (valeurs de `graal-run`)
et `platform/kyverno-policies`

## Contexte

Tous les locataires de graal exécutent leur code dans **un seul namespace**, `graal-run`. La revue du
27/09 (§1, sécurité multi-locataire) relève trois faits :

1. La NetworkPolicy la NetworkPolicy de base de la plateforme hôte, générée par Kyverno, est un default-deny qui **autorise
   l'ingress intra-namespace**. Le pod d'un locataire A joint donc librement le Jupyter ou le driver
   Spark d'un locataire B.
2. Le code des NetworkPolicies du legacy est commenté, et `QuotaEnforcerJobEnricher` est neutralisé :
   9 lignes actives sur 63, et ses 4 tests sont commentés.
3. Le `ResourceQuota` du namespace est commun à tous les locataires. Un seul locataire peut donc
   l'épuiser et bloquer les autres.

Un namespace par locataire aurait été l'isolation la plus forte. Mais il fait de chaque nouveau
locataire un geste de plateforme, puisqu'un `Namespace` est cluster-scoped. Vincent a retenu une
isolation **par run**, dans le namespace partagé.

## Décision

1. **Chaque run porte sa NetworkPolicy**, créée par graal-api avant ses pods et détruite avec eux
   (`ownerReferences`). Elle sélectionne les pods du run par le label `graal.systems/run-id` et :
   - **en ingress**, n'autorise que les pods **du même run**, plus la passerelle d'applications
     (namespace `graal`) pour un espace de travail ou un endpoint ;
   - **en egress**, n'autorise que les pods du même run, le DNS, graal-api (unseal, rapport d'état,
     MLflow), l'object storage et Trino. Le reste de l'egress suit la politique FQDN de la plateforme.
2. **La baseline de `graal-run` ne doit plus autoriser l'intra-namespace.** C'est une modification
   **plateforme**, portée par une PR infra séparée, qui passe les gates. Une NetworkPolicy ne sait
   qu'*ajouter* des autorisations : tant que la baseline ouvre l'intra-namespace, une policy par run
   n'isole rien.
3. **Les quotas deviennent une règle de l'application.** `QuotaEnforcerJobEnricher` est réactivé et
   testé. Il refuse un run qui dépasserait le quota du locataire en CPU, mémoire, nombre de runs
   simultanés ou GPU. Le refus est **lisible** : une réponse de l'API, pas un pod en `Pending`. Le
   `ResourceQuota` du namespace reste le plafond global de la plateforme.
4. Le Role `graal-scheduler` gagne `networkpolicies` avec les verbes `get`, `list`, `watch`, `create` et `delete`, sans `update`.

## Conséquences

- On ajoute un test d'isolation sur k3d :
  - un curl du pod d'un run A vers le pod d'un run B est refusé ;
  - un curl entre deux pods du même run est accepté.
- Deux PR infra, dans l'ordre de la règle « gate d'abord » :
  - d'abord le Role (`networkpolicies`, `events`) ;
  - ensuite l'exception de baseline pour `graal-run`.
  Sans la seconde, la décision n'a aucun effet : il faut le dire dans tout contenu public jusqu'à son merge.
- Un run sans NetworkPolicy ne démarre pas : l'orchestrateur la crée d'abord et échoue proprement si elle est refusée.
- Le coût : un objet de plus par run, et une policy à maintenir quand un service joignable est ajouté (Trino, MLflow…).

## Ce qui ferait changer d'avis

- Un client qui exige une isolation par namespace, avec un ResourceQuota natif par locataire. graal
  accepterait alors une **liste de namespaces d'exécution** fournie par la plateforme, un par
  locataire, avec la même policy par run à l'intérieur.
- Un CNI sans support des NetworkPolicy chez un client. graal devrait alors refuser de démarrer des
  runs multi-locataires plutôt que de les lancer sans isolation.

## Précision du 2026-11-26 — le job continu n'ouvre plus le namespace de l'ingress

Jusqu'ici, la policy d'un job docker CONTINU admettait en entrée, en plus du run, tout le namespace de
l'ingress (`ingress.namespace`, `GRAAL_INGRESS_NAMESPACE`), pour l'Ingress qui devait le servir. Cet Ingress
n'a jamais pu être créé (le Role `graal-scheduler` n'accorde pas les Ingresses) et il est retiré du produit
(décision B de Vincent, [ADR 0018, précision du 2026-11-26](0018-graal-orchestre-ses-runs-sans-crd.md)) :
l'ouverture l'est aussi. La policy d'un run continu admet en entrée les pods du **même run** seuls, comme
tout run de job ; son Service `continuous-job-<id du job>` (8080) n'est joignable que par eux. Les espaces
de travail, endpoints et flux gérés gardent leur entrée depuis graal-api (namespace de la plateforme borné
par les labels de ses pods). Preuves : `TemplateComplianceTest#aContinuousJobHasNoIngress`, golden
`network-policies-run.yaml/docker-continu`.
