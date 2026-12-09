# ADR 0088 — Une infrastructure Kubernetes se déclare par kubeconfig, dans le namespace choisi ; le cluster d'un locataire est « non fiable »

**Date** : 2026-10-24 · **Statut** : **acceptée** (demande de Vincent, 2026-10-24 : « il faut que les utilisateurs
(admin) puissent ajouter un kubeconfig pour utiliser un autre cluster k8s ou le même, en fonction de leurs droits sur
ce cluster, et choisir un namespace ») · **Amende** : R0.4 / SEC-2 (kubeconfig écrit par l'admin plateforme seul) ·
**Précise** : [ADR 0025](0025-un-secret-par-run-possede-par-son-job.md) (secrets vers un cluster contrôlé par le
locataire) · **Livré** : graal#278 · **Preuve** : `dev/smoke/infra-kubeconfig-demo.sh` sur dev.

## Contexte

graal lançait toutes les charges dans un namespace global (`graal.run.namespace`, `graal-run`) du cluster de la
plateforme. Une infrastructure pouvait porter un kubeconfig (scellé, jamais rendu), mais seul l'admin plateforme
l'écrivait (R0.4, revue RT-02 : escalade par le kubeconfig d'une infrastructure partagée), le `context` était ignoré,
aucun contrôle ne disait quels droits il donnait, et la console n'exposait rien.

## Décision

1. **Namespace par infrastructure.** `KubernetesTarget.namespace` (DNS-1123, ≤ 63) : vide = `graal.run.namespace`.
   Runs, YARN, Spark réparti, journaux, ménage, watcher, relevés, capacité, espaces, endpoints, flux et entrepôts
   prennent le namespace de la cible. Le `context` du kubeconfig est respecté.
2. **Les droits sont vérifiés, pas supposés.** `POST /infrastructures/{id}/check` envoie des `SelfSubjectAccessReview`
   dans le namespace effectif (droits du Role de référence `graal-scheduler`, existence du ServiceAccount des runs) et
   rend `{namespace, server, checks[], ready}`. La même vérification est rejouée à la création et au PATCH : 400
   `KUBECONFIG_INSUFFICIENT_RIGHTS` ou `KUBECONFIG_UNREACHABLE` (raisons fixes) ; `?skip_check=true` réservé à l'admin
   plateforme. graal n'agit jamais qu'avec les droits du kubeconfig.
3. **Qui écrit un kubeconfig.** L'admin plateforme, toujours. Un **admin de locataire**, sur une infrastructure
   **privée** de son locataire seulement, si l'apiserver est public (politique de destination, ADR 0070) ou dans
   `graal.infrastructures.kubeconfig.allowed-servers` (`KubeconfigServerPolicy` ; dev : `https://kubernetes.default.svc`).
   Une infrastructure partagée reste à l'admin plateforme (RT-02).
4. **Le cluster d'un locataire est NON FIABLE** (`Infrastructure.trusted`, persistant, posé par le serveur seul) dès
   qu'un non-admin-plateforme écrit kubeconfig, namespace, contexte ou mode ; il ne redevient fiable que si la
   plateforme fournit elle-même le kubeconfig (ou un mode in-cluster). Sur un cluster non fiable, comme sur un device
   (ADR 0025) : **aucun secret** n'y part — identité du job, clés RGW/S3 (y compris datalake hadoop, désormais par
   `secretKeyRef`), registre, mots de passe, adresses internes ; un job qui en a besoin est refusé
   (`INFRASTRUCTURE_NOT_TRUSTED`) ; espaces, endpoints, flux et entrepôts sont refusés
   (`INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`).
   **Amendé par l'[ADR 0114](0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md), point 4 (lot K3,
   2026-11-25)**, dans ce sens seulement : une identité Kerberos `cluster-secret` désigne un `Secret` du namespace de
   l'infrastructure (keytab, ou jetons de délégation Hadoop), que graal ne lit jamais — le kubelet le monte dans un
   conteneur de la plateforme. Rien ne PART de graal : elle passe vers une infrastructure non fiable, sur cette
   infrastructure seule. Une keytab du coffre, le mot de passe d'un compte ou la keytab du KDC géré restent refusés
   (`INFRASTRUCTURE_NOT_TRUSTED`, avant toute lecture). Sur une infrastructure non fiable, `get secrets` n'est plus requis
   par la vérification des droits (point 2) : indicatif ([guide](../guides/kerberos-keytab-chez-le-client.md)).
6. **Charges servies dans le namespace d'une infrastructure fiable** (2026-10-26). Espace, noyau, endpoint et flux
   sont créés ET joints dans le namespace de l'infrastructure (`<service>.<namespace>.svc`, `RelayNamespaces`) ; le
   namespace d'un espace est inscrit par graal-api dans son ticket puis sa session signés (HMAC, format inchangé sans
   namespace propre). Gardes : jamais une infrastructure non fiable, ni le namespace de la plateforme (`graal`), ni
   `kube-*` (refus à la création, repli sur `graal.run.namespace` au relais). Le cluster de la cible doit être celui
   de graal-api, et c'est VÉRIFIÉ (2026-10-26, `PlatformCluster`) : le kubeconfig porte l'autorité de certification du
   ServiceAccount du pod de graal-api (in-cluster : oui ; graal-api hors d'un pod : rien à comparer, comme avant). Sur un
   autre cluster, espace, noyau et endpoint sont refusés (400 `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`, « not graal-api's »)
   au lieu d'un 502 muet ; un flux, qui ne sert que les runs de son cluster, y reste permis. Les joindre sur un autre
   cluster (proxy de l'apiserver de la cible, ou entrée exposée) est un autre chantier. L'entrepôt n'est pas concerné :
   un entrepôt géré est un schéma du Trino de la plateforme, sans infrastructure ni déploiement (Starburst, seul
   déploiement, est coupé en 501). Sur le paved road, le réseau doit ouvrir
   `graal` → ce namespace.
5. **Durcissement** (trois revues sécurité) : IP de l'apiserver d'une cible non fiable résolue, vérifiée et épinglée à
   chaque client (rebinding DNS) ; le watcher n'accepte que les runs lancés sur l'infrastructure suivie ; le kubeconfig
   de la plateforme est retiré au passage en non fiable et hors du mode kubeconfig ; le JSON Patch ne lit jamais le
   kubeconfig (`KUBECONFIG_PATCH_REFUSED`) ; changer seul le namespace ou le contexte d'identifiants de la plateforme
   exige `KUBECONFIG_REQUIRED` ; 409 `INFRASTRUCTURE_TARGET_IN_USE` si des charges servies y tournent.

## Conséquences

- Un admin de locataire branche son propre cluster (ou un namespace du cluster de la plateforme que la plateforme lui
  ouvre, comme `graal-demo` sur dev) et y lance des jobs **sans secret** (bash, python, Docker public…) ; les jobs qui
  lisent les données du locataire restent sur une infrastructure fiable.
- Une infrastructure fiable dans un autre namespace (posée par l'admin plateforme) reçoit les secrets, et ses espaces,
  endpoints et flux y tournent (point 6). Prouvé sur dev le 2026-10-26 (graal-api 13f1d63d) sur
  « dev · graal-demo (fiable) », namespace `graal-demo`, par `dev/smoke/relais-namespace.sh preuve` : session (6×7 → 42,
  noyau joint par graal-api), espace Jupyter ouvert par le proxy (303 + cookie, 302 → /lab), flux Kafka
  `…graal-demo.svc:9092`, endpoint MLflow `running` en 70 s (`proxy/infer` [5.0, 8.0, 32.0], `proxy/metadata` 200), pods
  vérifiés dans `graal-demo`, ménage complet. La même preuve sur `graal-run` (ce-cluster) est verte.
- **Prod, 2026-10-26** (graal-api 13f1d63d, infrastructure `prod-in-cluster`, `graal-run`) : la même preuve, verte —
  session 6×7 → 42, espace Jupyter ouvert par le proxy sur `*.ws.graal.systems` (303, 302 → /lab), flux Kafka, endpoint
  MLflow `running` en 89 s (`proxy/infer` [5.0, 8.0, 32.0], `proxy/metadata` 200) ; projet, identité et compte admin
  temporaires supprimés, `graal-run` vide après.
- Prouvé sur dev le 2026-10-24 : l'admin du locataire `energie-demo` enregistre le cluster dev par le kubeconfig du
  ServiceAccount `graal-demo-runner` (namespace `graal-demo`) ; tous les droits requis ✓ ; un job sans identité tourne
  dans `graal-demo` (pod `Succeeded`, run `complete`) ; un job avec identité est refusé (400 `INFRASTRUCTURE_NOT_TRUSTED`).

## Limites (dites telles quelles)

- Les devices gardent leur comportement (omission plutôt que refus ; pas d'épinglage, leur apiserver est une IP littérale).
- Le même défaut de JSON Patch (lecture d'un champ secret par `copy`) existait ailleurs : audité le 2026-10-25. Le
  `secret` DESCELLÉ d'une identité, la cible d'un appareil et le mot de passe du contact d'un ticket se copiaient vers
  `/description`. Corrigé pour les 40 appelants de `JsonUtils.applyPatch` : chaque valeur absente de la vue publique
  est remplacée par une sentinelle avant le patch ; une sentinelle déplacée ou dupliquée est un refus (400
  `INVALID_PATCH`), un `test` ne compare qu'à elle. La revue a montré qu'un contrôle des pointeurs seul se contournait
  (`/items/+1`, index décalé par un `add`). Même audit : la réponse de `PATCH /identities/{id}` était rendue sans vue,
  secret en clair (vue des lectures posée), et `remoteIdentityId` se réécrivait (la rotation visait alors le client
  Keycloak d'une autre identité) : il désigne désormais la ressource. Les champs en écriture seule (`password`,
  `client_secret`, `data`) n'étaient pas exposés ; les secrets des webhooks ne sont pas dans le JSON du job.
- Même audit : `GET /history` rendait l'entité lue au dépôt, sans droit ni vue, pour tout identifiant posé par
  `POST /history` (IDOR dans le locataire). Il suit maintenant la règle de la recherche globale (ADR 0043) : résumé,
  relu sous le droit de lecture de son type, retiré sinon ; `POST` refuse un type que l'historique ne rend pas, la
  lecture est bornée à 50 entrées.
- Run réel sur un AUTRE cluster que celui de graal : prouvé le 2026-10-25 sur un cluster k3d « tiers »
  (`dev/smoke/infra-kubeconfig-k3d.sh all`) — kubeconfig d'un compte du namespace `equipe-data`, liste blanche
  réduite à cet apiserver, droits vérifiés (prêt), job bash sans identité `complete` (pod `Succeeded`, aucun secret
  monté), job avec identité refusé (400 `INFRASTRUCTURE_NOT_TRUSTED`). Pas encore sur un cluster externe joint par
  le réseau (hors poste).

## Ce qui ferait changer d'avis

- Un besoin de données sur le cluster d'un locataire : identifiants temporaires bornés au projet (STS) plutôt que les
  clés du locataire, qui resteraient retenues.
