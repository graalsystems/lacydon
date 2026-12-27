---
title: Concepts et vocabulaire
description: Locataire, projet, identité, job, run, workflow, bibliothèque, type d'instance, couche, rôle — ce que chaque mot désigne exactement dans la Data Platform.
---

Ces mots sont ceux de **graal Data Platform**, et tout le reste de cette documentation les suppose.
Ils ne sont pas interchangeables : un projet n'est pas un espace de travail, une identité n'est pas
un utilisateur, une bibliothèque n'est pas une dépendance Python.

## Les deux niveaux d'isolation

| Terme                    | Ce que c'est                                                                                                                                                                                                                                                                                         |
| ------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Locataire** (_tenant_) | La frontière la plus large. Chaque locataire a **son propre domaine d'authentification** : ses utilisateurs, ses groupes, ses fournisseurs d'identité. Deux locataires ne partagent rien. Dans l'API, le locataire est choisi par l'en-tête `X-Tenant` — jamais par un champ du corps de la requête. |
| **Projet**               | L'unité de travail **et** l'unité de gouvernance : les droits, les quotas et les coûts se lisent et se règlent par projet. Un job, un bucket, un graphe, une expérience appartiennent à un projet.                                                                                                   |

Si vous ne deviez retenir qu'une phrase : **le locataire isole, le projet gouverne.**

## Supprimer un locataire

Un administrateur de la plateforme supprime un locataire avec `DELETE /tenants/{id}`. L'opération est définitive, et
**son identifiant n'est donné qu'une fois** : `POST /tenants` le refuse ensuite (409 `TENANT_ID_ALREADY_USED`), car ce qui
est conservé (ci-dessous) et un bucket resté en place serviraient au nouveau locataire. De même pour les clés de
modèles, devices et jetons d'un locataire supprimé par la version 0.2.2 ou une plus ancienne, qui les laissait en
place. Une installation de développement qui recrée le même locataire met `GRAAL_TENANTS_REUSE_DELETED_IDS=true`.

- **Ce qui tourne ou vit hors de la base est retiré d'abord** : les buckets propres au locataire et leurs comptes
  de stockage, puis, comme si chaque objet était supprimé à la main, déclencheurs, workflows, jobs, endpoints, flux,
  espaces de travail, devices, bases et entrepôts managés **avec leurs volumes**, modèles et expériences, buckets
  managés, connexions, projets (verrouillés compris), Kerberos, secrets et infrastructures privées.
- **Le lac du locataire part aussi**, une fois que plus rien n'y écrit : dans le catalogue, les principaux du
  locataire, ses tables, vues et espaces de noms, et ses rôles ; dans le stockage objet, tous les fichiers sous
  `t_<locataire>/`, y compris ceux qu'aucune table ne désigne. Un locataire sans lac n'a rien à retirer.
- **Ensuite, toutes les lignes du locataire** sont effacées de la base de la plateforme, et son domaine
  d'authentification est supprimé.
- **Ce qui est conservé** : le journal d'audit, en ajout seul ; la comptabilité (consommation, factures,
  abonnements, paiements et leurs mandats, consommation de la passerelle de modèles) ; et la file des fichiers qui
  restent à effacer.

**Les fichiers du lac sont effacés en tâche de fond**, après la disparition du locataire, à un débit plafonné
(`graal.iceberg.purge.objects-per-second`, 500 par défaut) : un grand lac demande des heures. Seuls les fichiers
écrits avant la suppression sont effacés : là où les identifiants resservent, le nouveau locataire ne perd rien. C'est terminé
quand le journal du serveur dit `Iceberg purge: the files of deleted tenant <locataire> under s3://... are erased`,
avec le nombre d'objets effacés et laissés ; la même chose est gardée dans la table
`s_system.iceberg_table_purge` de la base de la plateforme (la ligne dont `table_name` vaut `*` : `status` `done`,
`deleted_objects`, `skipped_objects`).

Ce qui reste à faire à la main :

- les buckets du locataire que le stockage objet refuse de supprimer parce qu'ils ne sont pas vides ;
- ce que le journal du serveur signale comme non retiré (_not removed_), par exemple sur un cluster injoignable.
  Sa ligne est effacée avec les autres : relevez-le dans le journal, les objets Kubernetes portent l'identifiant du
  locataire dans leurs labels ;
- les tables que les modules complémentaires gardent dans leurs propres schémas, sauf si le module les efface ;
- les fichiers du lac, si la ligne est `failed` (le journal dit `ABANDONED` et pourquoi) ou reste `pending` faute de
  compte de stockage : effacez tout ce qui est sous le `table_location` de la ligne, ou remettez la ligne à
  `pending` avec `next_attempt_at = now()` une fois la cause corrigée ;
- ce que le journal signale comme non retiré du catalogue du lac, quand le catalogue n'a pas répondu : les principaux
  `<locataire>~*`, l'espace de noms `t_<locataire>` et les rôles `t_<locataire>__read`, `__edit`, `__delete`,
  `__engine-*` ;
- les anciennes versions des fichiers, si le bucket garde les versions, et les envois jamais terminés : une règle de
  cycle de vie du bucket s'occupe des deux.

La suppression continue si l'appelant se déconnecte. Si elle a été interrompue (redémarrage du serveur),
relancez-la tant que le locataire existe.

## Ce qui exécute

| Terme               | Ce que c'est                                                                                                                                                                                                                                                                      |
| ------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Job**             | Une définition : un type (`python`, `spark`, `sql`, `dbt`, `lowcode`, `bash`, entre autres), un fichier à exécuter, un type d'instance, des variables d'environnement, une identité. Un job ne tourne pas par lui-même.                                                           |
| **Run**             | Une exécution d'un job. Il porte un statut, une durée, des logs, des événements, des métriques et des fichiers produits. C'est le run qu'on regarde, pas le job.                                                                                                                  |
| **Workflow**        | Un graphe d'étapes (job, script, sous-workflow, appel HTTP, validation…), les dépendances sont des arêtes. Planifiable en cron.                                                                                                                                                   |
| **Identité**        | **Le compte sous lequel un run s'exécute** — un client du domaine d'authentification du locataire, pas une personne. Elle n'est exigée que si le job déclare des secrets ; sans elle, ni bibliothèques ni secrets ne sont livrés au run. Le planificateur la résout à chaque run. |
| **Type d'instance** | Le gabarit de ressources d'un run (processeur, mémoire). C'est l'unité de dimensionnement présentée au client et la base du calcul de coût.                                                                                                                                       |
| **Infrastructure**  | L'endroit où le run est placé. **Obligatoire au lancement d'un run** (ou un `device_id` pour un device edge) : sans elle, l'API répond qu'il faut au moins une infrastructure.                                                                                                    |

## Ce qui entre dans un run

| Terme                        | Ce que c'est                                                                                                                                                                                                                                                                                 |
| ---------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Bibliothèque** (_library_) | **Le moyen par lequel un fichier arrive dans le conteneur du run.** Vous envoyez un fichier, l'API rend une clé, et le job référence cette clé. Le planificateur la copie dans `/workspace` avant le démarrage. C'est ainsi que le **code** d'un job arrive — pas seulement ses dépendances. |
| **Secret de projet**         | Une valeur confidentielle (mot de passe de base, jeton d'API) scellée en base. Elle est livrée au run par un conteneur d'initialisation, pas par son environnement. Voir [secrets et bibliothèques](/docs/data-platform/secrets-and-libraries).                                              |
| **Bucket**                   | Un conteneur de fichiers sur **votre** stockage objet. C'est là qu'un job lit ses entrées et écrit ses sorties.                                                                                                                                                                              |

## Ce qui décrit les données

| Terme                    | Ce que c'est                                                                                                                   |
| ------------------------ | ------------------------------------------------------------------------------------------------------------------------------ |
| **Couche** (_layer_)     | L'étage de raffinage, selon votre convention (brut, nettoyé, exposé). Le premier niveau du catalogue.                          |
| **Base / table / champ** | Les trois niveaux suivants. Une table est adossée à des fichiers du bucket ; les champs portent les types et les descriptions. |
| **Entrepôt**             | Le moteur qui rend ces tables interrogeables en SQL (Trino), sur des tables Apache Iceberg posées sur votre S3.                |

## Ce qui gouverne

| Terme                          | Ce que c'est                                                                                                                          |
| ------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------- |
| **Permission**                 | Le droit élémentaire, de la forme `<ressource>/<action>` : `project/read`, `bucket/edit`, `run/create`, `catalog/read`…               |
| **Rôle**                       | Un ensemble de permissions, portant un nom : `Tenant Administrator`, `Project Owner`, `Project Reader`, `Bucket Reader`…              |
| **Affectation** (_assignment_) | Le lien entre un rôle, un porteur (utilisateur, groupe ou identité) et une ressource. C'est l'affectation qu'on révoque, pas le rôle. |
| **Application**                | Un porteur de droits **non humain** : jeton d'API, jeton d'agent. C'est le support du [serveur MCP](/docs/data-platform/mcp).         |

## Ce qui parle à l'utilisateur

| Terme                 | Ce que c'est                                                                                                                                                   |
| --------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Notification**      | Un événement adressé à une personne. Toute écriture d'un agent IA en pousse une : c'est ce qui allume le badge « Agent » dans la console.                      |
| **Espace de travail** | Un Jupyter, VS Code, RStudio, Zeppelin, Superset, Metabase ou Grafana lancé à la demande, dans le namespace d'exécution, sous les mêmes contraintes qu'un job. |

La console indique quand chaque notification a été écrite, et celle qui parle d’un run de job ou de workflow ouvre ce run. Chacune
s’ouvre dans l’organisation où elle a été écrite. Les 100 dernières sont gardées pour chaque personne. Celles qu’une personne ou une
application envoie disent qui les a envoyées ; elles sont comptées à part, donc elles ne chassent jamais ce que la plateforme a
écrit, et un même expéditeur garde ses 10 dernières. « Tout marquer comme lu » porte sur tout ce qui a été écrit jusqu’à la plus
récente affichée, dans toutes les organisations, dans le navigateur où vous cliquez.

## Le mot qui revient le plus : `501`

Une fonction désactivée sur votre installation répond **`501 feature_disabled`**, jamais `404`.
Ce n'est pas une panne : c'est un réglage, et le corps de la réponse nomme la fonction. Un `404`
veut donc toujours dire « cette ressource n'existe pas ». Voir l'[API REST](/docs/data-platform/api).

## Pour aller plus loin

- [Démarrage rapide](/docs/data-platform/quickstart) — ces concepts, dans l'ordre, en commandes
- [Rôles et permissions](/docs/data-platform/roles-and-permissions)
- [Vue d'ensemble des capacités](/docs/data-platform/scope)
- [Les deux produits](/docs/products) — la Data Platform et l'Agentic Platform
