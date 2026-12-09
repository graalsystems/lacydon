# ADR 0013 — Le chart s'aligne sur l'application, pas l'inverse

**Date** : 2026-09-25 · **Statut** : acceptée · **Portée** : `deploy/`, `backend/ENV.md`

## Le constat

En montant la plateforme pour de vrai sur k3d, on a mesuré que **le chart et l'application ne
parlaient pas le même dictionnaire** :

| Surface | Clés émises | Clés réellement lues |
|---|---|---|
| ConfigMap `graal-api-config` | 22 | **4** |
| Garde `preflight` (Secret) | 7 | **1** |
| `env:` du conteneur | 2 | **0** |

Conséquence concrète : le pod se connectait à PostgreSQL **avec un mot de passe vide**, visait
`localhost:5432`, et démarrait quand même. `/actuator/health` répondait.

## Pourquoi rien ne l'a vu

Ni `helm lint`, ni `kubeconform`, ni le contrôle d'admission ne pouvaient le voir : les objets
étaient **parfaitement bien formés et parfaitement admissibles**. Et côté application, les
**43 variables lues ont toutes un défaut** — un `${VAR:defaut}` dont la variable manque prend son
défaut en silence. Il n'y avait donc, nulle part, ni erreur ni avertissement.

La cause : `backend/ENV.md` n'a pas suivi la migration Boot 4 du S1/S2. Le chart le suivait
fidèlement ; c'est le contrat qui avait dérivé, pas son lecteur.

## La décision

**Le chart s'aligne sur ce que l'application lit réellement.**

Un fichier contre beaucoup, et l'application venait de démarrer pour la première fois : rouvrir sa
configuration pour la faire correspondre à une documentation périmée aurait été le mauvais sens.

Trois conséquences de méthode :

1. **`envFrom: secretRef` est banni du conteneur applicatif.** Il injecte les clés **sous leur nom
   de coffre** et ne sait pas renommer — c'est précisément ce qui faisait qu'une seule des sept
   clés surveillées arrivait au bon endroit. Le chart liste désormais explicitement les secrets
   qu'il injecte, en `secretKeyRef` nommés. Plus verbeux, mais le contrat devient visible, et on
   cesse de déverser une trentaine de secrets dans un processus qui en lit six.
2. **`backend/ENV.md` reste le contrat *Infisical***, c'est-à-dire le nom des clés **dans le
   coffre**. Il ne décrit plus les noms lus par l'application. Le chart fait le pont entre les deux.
3. **Une valeur vide n'est pas « pas de valeur ».** Spring ne retombe sur `${VAR:defaut}` que si la
   variable est **absente** ; un `KEY: ""` **éteint** la fonction au lieu de la laisser à son
   défaut. Le chart pose donc ses clés sous condition plutôt que de les émettre vides.

## Ce que ça coûte

Le chart est plus verbeux, et il porte une connaissance des internes de l'application (les noms de
ses propriétés). C'est assumé : cette connaissance existait déjà, elle était simplement **fausse et
invisible**.

## Ce qui l'empêche de dériver à nouveau

`deploy/check-env-contract.py`, quatrième couche de `deploy/check-charts.sh`, confronte le **rendu**
à la **source** de l'application. Il refuse : une clé émise que personne ne lit ; une clé lue sans
défaut et non émise ; une clé de coffre hors contrat ; et le retour d'un `envFrom: secretRef`.
Ses détections sont éprouvées par injection de faute, pas seulement écrites.

C'est ce contrôle, plus que la correction elle-même, qui est le livrable.

## Ce qu'il faudrait pour en changer

Que l'application se mette à lire sa configuration autrement (profils, `ConfigMap` monté en
fichier, opérateur dédié). Le pont disparaîtrait alors, mais le contrôle de dérive, lui, resterait
utile sous une autre forme : le problème qu'il résout n'est pas le nommage, c'est **l'absence de
signal quand une configuration ne configure rien**.
