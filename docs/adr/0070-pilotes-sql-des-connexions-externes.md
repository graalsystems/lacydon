# ADR 0070 — Pilotes SQL des connexions externes : MariaDB Connector/J pour MySQL et MariaDB, ojdbc11 pour Oracle, mssql-jdbc pour SQL Server

**Date** : 2026-10-10 · **Statut** : proposée (lot L07, brief « graal complet ») ·
**Portée** : `backend/app` (`ExternalJdbc`, entrepôts externes, connexions de données),
`runtime-images/{python,spark-py}`, moteur `lowcode/`

## Contexte

`ExternalJdbc` (revue sécurité du 2026-10-02) ne portait que PostgreSQL et SQL Server (Synapse) :
MySQL, MariaDB et Oracle répondaient 501 `datawarehouse.driver.<type>`, « leurs licences demandent un
arbitrage ». Le low-code ne savait exécuter que PostgreSQL (dette 54 de `backend/CLAUDE.md`). Le site
annonce PostgreSQL, Oracle, SQL Server et MySQL (F1.1).

## Décision

| SGBD | Java (graal-api, spark-py) | Python (image `python`, code pandas généré) |
|---|---|---|
| PostgreSQL | pgjdbc (BSD-2) — déjà là | psycopg2-binary (LGPL, déjà là) |
| MySQL | **MariaDB Connector/J** 3.5.10 (LGPL-2.1), URL `jdbc:mariadb://` | PyMySQL 1.2.3 (MIT) |
| MariaDB | MariaDB Connector/J | PyMySQL |
| SQL Server | mssql-jdbc 13.4 (MIT) — déjà là ; nouveau type d'entrepôt `sqlserver` | python-tds + sqlalchemy-pytds (MIT) |
| Oracle | **ojdbc11** 23.26.3 (Oracle Free Use Terms and Conditions) | oracledb 3.4 (UPL-1.0 ou Apache-2.0), mode thin |

1. **Pas de Connector/J d'Oracle (GPL-2.0 + exception FOSS)** : le pilote MariaDB parle le même
   protocole et gère `caching_sha2_password` de MySQL 8. Les bibliothèques LGPL sont embarquées
   **non modifiées**, chargées dynamiquement : la LGPL n'impose rien de plus au produit.
2. **ojdbc11 et oracledb** : licences permissives de fait (redistribution gratuite, pas de copyleft),
   aucune n'est AGPL, SSPL ni BSL (règle du brief). Oracle TLS (TCPS, portefeuille) est hors
   périmètre : `ssl_mode` `require|verify` est **refusé** pour Oracle plutôt qu'ignoré.
3. **`ssl_mode`** (`disable|require|verify`, additif `NON_EMPTY`) se traduit par pilote ; SQL Server est
   chiffré et vérifié par défaut ; `allowPublicKeyRetrieval` (MySQL sans TLS) n'est posé que si
   l'utilisateur a choisi `disable`.
4. **Exception de l'exploitant** : la règle anti-SSRF (adresses privées refusées) passe dans
   `graal.systems.core.net.DestinationPolicy` ; `graal.connections.allowed-cidrs` (vide par défaut)
   ouvre des plages privées pour une installation sur site — jamais la boucle locale, le lien local ni
   « toute adresse ».

## Conséquences

- Jar de graal-api : +8,6 Mo (MariaDB 0,8 Mo, ojdbc11 7,8 Mo) ; spark-py : mêmes trois jars (sha1 =
  Maven Central, sha256 figé dans le Dockerfile).
- Preuve : `ExternalEnginesContainersTest` (une vraie base par SGBD, Testcontainers),
  `tests/e2e_connecteurs` du moteur (pandas et PySpark contre les mêmes images).
- DB2 et Snowflake restent en 501 (pilotes absents). — Levé le 2026-10-27 par l'[ADR 0094](0094-db2-et-snowflake-entrepots-externes.md) : Snowflake embarqué, DB2 fourni par l'exploitant.

## Ce qui ferait changer d'avis

Une exigence client d'un pilote certifié par l'éditeur (Connector/J d'Oracle avec licence commerciale)
ou d'Oracle TCPS : un pilote ou une option de plus, derrière la même forme fermée.
