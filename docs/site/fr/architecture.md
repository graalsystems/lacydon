---
title: Architecture
description: Architecture de graal Data Platform — installation namespacée, composants, images, réseau.
---

Cette page décrit l'architecture de **graal Data Platform**.

## Installation namespacée

La Data Platform s'installe dans **deux namespaces** de votre Kubernetes :

- un namespace applicatif (console, API, services de plateforme) ;
- un namespace d'exécution des workloads (`graal-run` dans le déploiement de référence), où
  tournent les jobs et les espaces de travail des utilisateurs.

L'installation ne crée **aucune CRD**, ne demande **aucun droit d'administrateur du cluster**, et
ne crée ni namespace, ni `Role`, ni `RoleBinding` : votre équipe plateforme les fournit, avec le
`ServiceAccount` d'exécution. Les seuls comptes que le chart crée sont ceux de ses propres pods, dans
le namespace applicatif.

## Pods

Tous les pods — y compris les workloads utilisateurs — respectent le profil **PSA restricted** :

- `runAsNonRoot: true` ;
- toutes les capacités Linux retirées (`drop: ["ALL"]`) ;
- profil seccomp `RuntimeDefault`.

Les images (Python, Spark, Jupyter, VS Code…) viennent d'un registre que vous contrôlez ; aucune
image arbitraire fournie par un utilisateur n'est lancée.

## Composants

| Composant       | Rôle                                                                       |
| --------------- | -------------------------------------------------------------------------- |
| Keycloak        | Un realm par tenant, fédération d'annuaire possible                        |
| PostgreSQL      | Base applicative dédiée, et le catalogue Iceberg (un schéma par locataire) |
| Stockage S3     | Buckets, fichiers et tables Apache Iceberg                                 |
| Trino           | Moteur SQL sur les tables Iceberg et vos bases existantes                  |
| MLflow (façade) | Suivi d'expériences et registre de modèles                                 |

## Secrets

Les secrets de projet (identifiants vers vos systèmes) sont chiffrés au repos (AES-256-GCM) en
base, avec une clé dérivée par locataire d'une clé racine que vous générez à l'installation (voir
[installation](/docs/data-platform/installation)).

Voir aussi : [Sécurité et gouvernance](/docs/data-platform/security) · [page Architecture](/architecture) du
site · [Les deux produits](/docs/products).
