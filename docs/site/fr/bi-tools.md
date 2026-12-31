---
title: Connecter un outil de BI
description: 'Interroger les tables du lac depuis un outil qui parle le protocole Trino, avec un jeton personnel et vos propres droits.'
---

Les outils de BI, les clients SQL et les programmes Python peuvent interroger les tables du lac. Ils parlent le
protocole client de Trino à une adresse dédiée. Vous vous connectez avec un **jeton personnel**, et vous lisez ce que
vous pouvez lire dans la console, rien de plus.

## Avant de commencer

- Votre administrateur a activé le point d'accès SQL. S'il est désactivé, le bouton **Connecter un outil de BI**
  n'apparaît pas sur la page des entrepôts SQL.
- Votre organisation a un Trino dédié qui lit le lac, et vous avez le droit de l'utiliser.
- Vous avez un jeton personnel avec la portée de requête du lac. Créez-le dans vos préférences.

## Réglages

Le bouton **Connecter un outil de BI** donne les valeurs de votre installation.

| Réglage | Valeur |
|---|---|
| Hôte | l'adresse du point d'accès SQL |
| Port | 443, avec TLS |
| Catalogue | `iceberg` |
| Nom d'utilisateur | n'importe lequel : il n'est pas utilisé |
| Mot de passe | votre jeton personnel |

Un client qui envoie un jeton « bearer » peut aussi envoyer le jeton personnel de cette façon.

**JDBC** (DBeaver et les autres outils Java) :

```text
jdbc:trino://<hote>:443/iceberg?SSL=true
```

**Python** :

```python
import os
import trino

connection = trino.dbapi.connect(
    host="<hote>", port=443, http_scheme="https", catalog="iceberg",
    auth=trino.auth.BasicAuthentication("moi", os.environ["GRAAL_TOKEN"]),
)
```

Ne mettez pas le jeton dans un fichier que vous partagez.

### Ce qui a été essayé

| Client | Essayé |
|---|---|
| Pilote JDBC Trino (436) | oui : métadonnées, requêtes, requêtes préparées, annulation |
| Ligne de commande Trino (483) | oui |
| Client Python `trino`, avec SQLAlchemy | oui |
| Apache Superset (6.0.0) | oui : schémas, tables, SQL Lab, un graphique |
| DBeaver (26.3.1, avec le pilote Trino 484 qu'il télécharge) | oui : l'arbre des tables, la complétion des colonnes, des requêtes, des refus clairs |
| Tableau | non ; son connecteur Trino utilise le pilote JDBC Trino |
| Power BI | non ; il lui faut un pilote ODBC Trino ou un connecteur de son éditeur |

## Les requêtes préparées longues

Un client JDBC renvoie une requête préparée avec chaque appel, dans un en-tête de la requête HTTP. Un en-tête a une
limite : le point d'accès refuse donc de préparer une requête qui demande plus de 6 Ko une fois compressée, toutes les
requêtes préparées d'une connexion comprises. Une longue liste de valeurs dans `IN (…)` peut l'atteindre. Vous voyez
alors :

```text
this statement is too long to be prepared through this endpoint (6 KB once compressed, all prepared statements
together): add explicitPrepare=false to the JDBC URL, or write fewer values
```

Avec `explicitPrepare=false`, le pilote envoie la requête dans le corps de l'appel, jusqu'à 100 000 caractères :

```text
jdbc:trino://<hote>:443/iceberg?SSL=true&explicitPrepare=false
```

## Ce que la connexion permet

Elle lit. Elle accepte les requêtes, `SHOW CATALOGS`, `SHOW SCHEMAS`, `SHOW TABLES`, `SHOW COLUMNS`,
`SHOW FUNCTIONS`, `DESCRIBE`, `USE`, `EXPLAIN` et les requêtes préparées de ces instructions, une à la fois.

## Ce qu'elle refuse, et pourquoi

| Refusé | Pourquoi |
|---|---|
| Toute écriture (`INSERT`, `UPDATE`, `DELETE`, `CREATE`, `DROP`, `CALL`, `GRANT`…) | cette porte sert à lire |
| `SHOW STATS`, `EXPLAIN ANALYZE` | ils comptent des lignes que vous n'avez pas le droit de lire |
| Fonctions de table, fonctions déclarées dans une requête | elles peuvent exécuter ce qui ne peut pas être vérifié |
| `SET SESSION`, `SET ROLE`, propriétés de session | la session décide de ce que vous pouvez lire |
| Transactions | utilisez la validation automatique |
| L'interface web du moteur et la liste des requêtes | elles montrent les requêtes d'autres personnes |

Les chiffres sur l'exécution d'une requête (lignes et octets traités) valent zéro, `EXPLAIN` ne montre aucune
estimation, et une erreur donne sa nature sans les détails internes du moteur.

Une table ou un schéma qui n'existe pas répond comme une table que vous n'avez pas le droit de lire,
`Access Denied: you may not do this, or there is no such table for you` : vérifiez l'orthographe, puis vos droits.

## Limites

Votre administrateur peut changer ces valeurs :

- 10 instructions en cours à la fois pour une personne, 50 pour une organisation.
- Une instruction dure une heure au plus.
- Une instruction que l'outil ne suit plus depuis cinq minutes est annulée. Une page dont la lecture prend plus
  longtemps met fin à la connexion, même sur un réseau lent.
- Un mot de passe trop souvent refusé depuis une même adresse n'est plus vérifié pendant une minute.

Ces limites sont fixes :

- Une instruction a 100 000 caractères au plus. Une instruction qui demande plus de cinq secondes de vérification,
  parce qu'elle est imbriquée très profondément, est refusée.
- Une ligne de plus de 2 Mo n'est pas transmise, ni une valeur imbriquée sur plus de 500 niveaux. La requête s'arrête
  là avec une erreur, après les lignes qui précèdent. Lisez moins de colonnes, ou raccourcissez les valeurs dans la
  requête, par exemple avec `substr`.
- La dernière page d'un résultat peut être redemandée, par vous seul, pendant une minute. Ensuite, relancez la requête.

## Quand un droit est retiré

- Un droit sur l'entrepôt de données : la page suivante d'un résultat est refusée.
- Un droit sur une table : la requête suivante est refusée. Une requête en cours va jusqu'à son terme.
- Un jeton révoqué, ou un compte désactivé : la connexion est refusée en moins d'une minute.

## En cas de problème

| Ce que vous voyez | Que faire |
|---|---|
| Échec d'authentification | vérifiez que le jeton a la portée de requête du lac et qu'il n'a pas expiré |
| Le moteur ne demande pas ses décisions d'accès à graal (« does not ask graal ») | un administrateur redémarre l'entrepôt de données |
| Aucun entrepôt de données à utiliser (« no data warehouse ») | demandez le droit sur l'entrepôt, ou créez-en un |
| Une table manque dans la liste | vous n'avez pas le droit de la lire |
| Accès refusé, ou table inexistante pour vous (« Access Denied ») | vérifiez le nom de chaque table de la requête, puis demandez le droit de la lire |

## Pour l'administrateur

Dans le chart, mettez `sqlEndpoint.enabled: true` et `api.personalTokens.enabled: true` : un jeton personnel est le seul
mot de passe que le point d'accès accepte. Créez l'enregistrement DNS du nom d'hôte. TLS est obligatoire, et le lac doit
être sur le catalogue REST Iceberg (`trino.catalog.type: rest`). Le chart refuse le point d'accès sans les jetons
personnels ou sans TLS. Sans le catalogue, le point d'accès ne démarre pas : son adresse répond 501, et le journal de
graal-api dit pourquoi.

Chaque requête acceptée par un moteur est dans le journal d'audit, comme une requête de la console : qui, quand, depuis
quelle adresse, sur quel entrepôt de données, et l'identifiant de la requête. Le texte de la requête n'est pas gardé.
Si vous désactivez le journal des lectures, ces lignes s'arrêtent aussi.

Une requête qui vous est refusée (une table que vous n'avez pas le droit de lire ou qui n'existe pas, un entrepôt de
données qui n'est plus le vôtre) laisse une ligne marquée `DENIED`, avec l'identifiant que montre votre outil. Elle est
écrite même quand le journal des lectures est désactivé.

Chaque ligne dit quel jeton a servi : sa colonne `azp` vaut `personal-token:<identifiant du jeton>`. Retrouvez cet
identifiant dans la liste de vos jetons pour révoquer le bon.

Quand le point d'accès est actif, chaque moteur dédié qui lit le lac interroge graal avant chaque lecture. Redémarrez
les moteurs créés auparavant. Les réglages sont `sqlEndpoint.*` dans le chart, ou `graal.lake.sql-endpoint.*` dans
graal-api.
