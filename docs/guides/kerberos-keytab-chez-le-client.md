# Garder la keytab dans son cluster : identité Kerberos `cluster-secret`

**Date** : 2026-11-25 · **Pour** : l'exploitant d'un cluster Kubernetes du client et l'administrateur du locataire ·
**Décision** : [ADR 0114](../adr/0114-kerberos-le-kdc-du-client-ou-un-kdc-gere-par-client.md), point 4 et précision
« lot K3 » (amende l'[ADR 0088](../adr/0088-infrastructure-par-kubeconfig-et-namespace.md) §4).

Un client qui refuse de confier une keytab à graal la garde dans un `Secret` d'un namespace de SON cluster. graal ne lit
jamais ce Secret, ni par son coffre ni par l'API Kubernetes : c'est le kubelet du nœud qui le monte dans le conteneur
`kinit` de la plateforme, au démarrage de chaque pod du run. La même voie sert pour des **jetons de délégation Hadoop**
obtenus par le client (`hdfs fetchdt`), pour une connexion `hdfs` seulement.

Ce guide décrit ce qui a été joué au banc k3d le 2026-11-26 (`dev/smoke/kerberos-k0.sh --etapes secret-client,jetons`,
contre Samba AD 4.20.6). **Non vérifié** : un Active Directory Windows, un cluster OpenShift, un cluster hors du poste
(réseau réel entre graal-api et l'apiserver du client).

## 1. Côté cluster du client (exploitant)

Un namespace propre, sous PSA `restricted`, que **seule** cette infrastructure utilise (graal refuse un namespace
nommé par une autre infrastructure **du même cluster** — cluster reconnu à l'empreinte de l'URL de son apiserver
depuis le 2026-11-26 —, ou le namespace des runs de la plateforme). Le compte des pods des runs `graal-runner`, sans
jeton monté, et un compte pour le kubeconfig que l'administrateur du locataire enregistrera.

**N'y mettre QUE les keytabs et jetons destinés à graal, un namespace par frontière de confiance.** Le Role ci-dessous
ne LIT aucun Secret, mais il ne PROTÈGE pas les Secrets du namespace : qui peut y créer un Job ou un Deployment (c'est le
cas du compte du kubeconfig, donc de graal-api, et de quiconque obtient ce kubeconfig) peut écrire un pod qui monte
n'importe quel Secret du namespace. Le refus de `get`/`list`/`watch` empêche une lecture par l'API, pas un montage. Une
keytab d'une autre équipe, un jeton de compte de service, un mot de passe : dans un AUTRE namespace.

Le Role ci-dessous est celui de la plateforme (`deploy/install/graal-run-rbac.yaml`) **sans `get`, `list` ni `watch`
sur les Secrets** : graal n'a pas à lire de Secret dans ce namespace. `create` et `delete` restent (un run Spark réparti
y crée son Secret d'authentification, le ménage le supprime). ⚠️ `delete` sur `secrets` n'a pas de `resourceNames` (les
noms des Secrets d'un run ne se connaissent pas d'avance) : ce compte peut SUPPRIMER tout Secret du namespace, keytab du
client comprise — encore une raison de n'y rien mettre d'autre, et de garder une copie de la keytab hors du cluster.
Exemple, à adapter et à appliquer par l'exploitant du cluster — il n'existe dans aucun chart de graal (règle 4 du
dépôt : pas de Role dans `deploy/`) :

```yaml
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: graal-client
  namespace: equipe-client
rules:
  - { apiGroups: ["batch"], resources: ["jobs"], verbs: ["get", "list", "watch", "create", "patch", "delete"] }
  - { apiGroups: ["apps"], resources: ["deployments"], verbs: ["get", "list", "watch", "create", "patch", "delete"] }
  - { apiGroups: [""], resources: ["pods"], verbs: ["get", "list", "watch", "delete"] }
  - { apiGroups: [""], resources: ["pods/log"], verbs: ["get"] }
  - { apiGroups: [""], resources: ["serviceaccounts"], resourceNames: ["graal-runner"], verbs: ["get"] }
  - { apiGroups: [""], resources: ["events"], verbs: ["get", "list", "watch"] }
  - { apiGroups: [""], resources: ["services"], verbs: ["get", "list", "watch", "create", "delete"] }
  - { apiGroups: [""], resources: ["configmaps"], verbs: ["get", "list", "watch", "create", "delete"] }
  - { apiGroups: [""], resources: ["secrets"], verbs: ["create", "delete"] }   # ni get, ni list, ni watch
  - { apiGroups: ["networking.k8s.io"], resources: ["networkpolicies"], verbs: ["get", "list", "watch", "create", "delete"] }
  # Cluster sous Cilium ET installation de graal qui arme `api.runNetworkPolicyCilium` (vrai sur dev et prod de
  # graal.systems, avec `runNetworkPolicyDnsRestricted` : alors CHAQUE run reçoit sa CiliumNetworkPolicy, qui porte seule
  # son DNS) : sans cette règle, la politique de sortie du run n'est pas posée et le run échoue.
  - { apiGroups: ["cilium.io"], resources: ["ciliumnetworkpolicies"], verbs: ["get", "list", "watch", "create", "delete"] }
```

Contrôle : `kubectl auth can-i get secrets -n equipe-client --as=system:serviceaccount:equipe-client:<compte>` → `no`.

**Cilium** (relu le 2026-11-26 dans `RunNetworkPolicies` et `deploy/graal/values-{dev,prod}.yaml`) : le réglage
`graal.run.network-policy.cilium` est GLOBAL à l'installation de graal, pas propre à une infrastructure. Quand il est
armé, graal pose aussi une `CiliumNetworkPolicy` dans le namespace du client (pour un run qui cite une connexion `http`,
et pour TOUT run si `dns-restricted` l'est aussi, cas de dev et prod) : le cluster du client doit alors avoir Cilium (le
CRD `ciliumnetworkpolicies.cilium.io`) et le Role la règle `ciliumnetworkpolicies` ci-dessus. Sur une installation où
ces réglages sont faux (défaut, banc k3d du 2026-11-26), la règle est inutile mais sans effet. **Non vérifié** : un run
`cluster-secret` sur un cluster client sous Cilium avec ces réglages armés ; un cluster client SANS Cilium face à une
installation qui les arme (échec attendu à la pose de la politique).

La keytab est posée par le client lui-même, sans passer par graal :

```bash
kubectl -n equipe-client create secret generic svc-graal-keytab --from-file=svc-graal.keytab=./svc-graal.keytab
```

Le volume est monté en `0440`, propriétaire `root`, groupe `fsGroup` (10001) : le conteneur `kinit` (UID 10002) le lit
par ce groupe — mesuré au banc (`stat` : `440 0 10001`). Le nom du Secret ne peut pas être un nom que graal crée
(Secret d'un run, secret de pull, entrepôt, KDC ou magasin géré) : refusé à la création de l'identité.

## 2. Côté graal (administrateur du locataire)

1. **L'infrastructure** : `POST /infrastructures` (type `private`) avec le kubeconfig du compte et le namespace. Écrite
   par l'administrateur du locataire, elle est **non fiable** (ADR 0088 §4) : aucun secret de la plateforme n'y part.
   `POST /infrastructures/{id}/check` la dit prête ; `get secrets` y apparaît refusé mais **indicatif**.
2. **Le realm** de l'AD : `POST /kerberos/realms` (lot K2), KDC joignables par les runs de ce namespace.
3. **L'identité** : `POST /projects/{id}/kerberos-identities` avec `source: cluster-secret`, `principal`, `realm_id`,
   `infrastructure_id`, `secret_name`, `secret_key`, `content` (`keytab` par défaut, ou `delegation-token`) et, si l'on
   veut l'afficher, le `kvno` (DÉCLARÉ : graal ne lit pas la keytab). Exige `/project/edit` ET `/infrastructure/edit`
   sur l'infrastructure.
4. **La connexion** désigne l'identité (`kerberos_identity_id`). Un job qui la cite ne tourne **que** sur cette
   infrastructure (ailleurs : 400 `RUN_CONNECTION_INVALID`), sans identité de job (une identité de job est un secret
   que graal n'envoie pas vers un cluster non fiable).

Ce que le run reçoit : volume `krb5-keytab-source` (le Secret, une clé, `optional`) monté **dans `kinit` seul**, recopié
0400 dans un volume en mémoire d'où le sidecar `krb5-renew` renouvelle le ticket ; le conteneur du run ne voit que le
cache et le `krb5.conf`. Aucune clé dans le Secret du run (`<key>-run-credentials` n'est même pas créé pour un job sans
autre secret). Secret ou clé absents : le run échoue aussitôt, raison `KERBEROS_KEYTAB_SECRET_NOT_FOUND`.

## 3. Jetons de délégation (`content: delegation-token`)

Le client obtient les jetons avec SON ticket (`hdfs fetchdt <fichier>`) et les pose dans un Secret du namespace. Pas de
`kinit`, pas de sidecar, aucune sortie vers un KDC (un `krb5.conf` de `[libdefaults]` seul : le realm par défaut que
le client Hadoop exige, aucun KDC) : l'init-container `hadoop-tokens` vérifie que la
clé est un fichier de jetons de Hadoop (en-tête `HDTS`) et la pose en lecture seule dans chaque pod qui parle à HDFS
(`HADOOP_TOKEN_FILE_LOCATION`). **graal ne renouvelle pas les jetons** : ils vivent jusqu'au renew-interval du namenode
(24 h par défaut) ou leur annulation (`hdfs fetchdt --cancel`), après quoi le run échoue avec l'erreur de Hadoop
(`token … can't be found in cache`). Connexions `hdfs` seulement (une autre : 400). Clé absente :
`KERBEROS_DELEGATION_TOKEN_NOT_FOUND` ; autre chose que des jetons : `KERBEROS_DELEGATION_TOKEN_INVALID`.

**Le principal d'une identité à jetons est DÉCLARÉ, jamais vérifié** : graal ne lit pas les jetons, le namenode les
attribue à celui qui les a obtenus (`hdfs fetchdt`), quel que soit le `principal` écrit dans l'identité. Le journal de
l'init-container le dit (« principal DÉCLARÉ …, non vérifié ») et la console l'affiche « déclaré, non vérifié »,
comme le kvno d'une keytab du cluster (revue sécurité de #954, mineur 4, 2026-11-26).

## Limites, dites telles quelles

- Qui a `/infrastructure/edit` sur l'infrastructure désigne n'importe quel Secret de son namespace (hors noms de graal) ;
  le contenu n'est lu que par un conteneur de la plateforme (keytab) ou après vérification de l'en-tête (jetons).
- La règle « namespace à cette seule infrastructure » compare le couple (cluster, namespace) depuis le 2026-11-26 : le
  cluster est reconnu à l'empreinte (`sha256`) de l'URL de l'apiserver du kubeconfig, posée à chaque écriture d'une
  infrastructure. Une infrastructure écrite AVANT et jamais réécrite n'a pas d'empreinte et compte comme du même
  cluster (prudence : un faux positif est un refus nommé) ; une écriture de l'infrastructure (PATCH) la pose.
  Quand l'autre infrastructure est d'un autre locataire, le refus ne dit ni combien ni laquelle.
- Le Role ne protège pas les Secrets du namespace contre un MONTAGE (voir §1) : un namespace par frontière de confiance.
- Jetons de délégation dans Flink, Beam et Spark réparti : rendus par les gabarits, non joués au banc.
