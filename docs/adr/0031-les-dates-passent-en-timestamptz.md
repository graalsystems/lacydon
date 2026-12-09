# ADR 0031 — Les dates passent en `timestamptz`, et le codec `Instant` maison disparaît

**Date** : 2026-10-03 · **Statut** : proposée (cadrage, aucun code) · **Portée** : `backend/` (changelogs
Liquibase des neuf schémas, `GraalInstantCodec`, `GraalCodecRegistrar`, `AuditActionCursor`,
connexions R2DBC et JDBC), `deploy/graal` (`JAVA_TOOL_OPTIONS`) · **Répond à** : dette 9 de
`backend/CLAUDE.md` · **Remplace en partie** : la réserve « codec forké » de l'[ADR 0008](0008-boot-4-java-25.md)

## Contexte

**Mesuré le 2026-10-03** sur la base locale (`graal-dev-postgres-1`, base `graal`, schémas `s_*`) :

| | |
|---|---|
| Colonnes `timestamp without time zone` | **117** (et non 99, chiffre périmé de `backend/CLAUDE.md` et de la javadoc du codec) : `s_system` 58, `s_iam` 18, `s_billing` 15, `s_meta` 10, `s_firewall` 4, `s_notification` 4, `s_support` 4, `s_tenant` 4 |
| Colonnes `timestamp with time zone` | **3** : `s_system.job_schedule.{next_fire_at, last_fired_at, updated}` (planificateur R2.3, qui lie des `OffsetDateTime` en UTC pour cette raison) |
| Taille totale des tables concernées | **4,3 Mo** en local. Dev et prod : **non mesurées** |
| `TimeZone` du serveur | `UTC` en local, `Etc/UTC` sur le Spilo de **dev** (`show timezone`). Prod : **non lue** (règle : pas de lecture de la prod) |
| Fuseau de la JVM | UTC forcé par **`GraalApplication.main()`** (`TimeZone.setDefault(UTC)`, depuis c4c3a57e, 2026-09-30) et par le chart (`-Duser.timezone=UTC` dans `JAVA_TOOL_OPTIONS`). Les tests d'intégration (failsafe) posent `-Duser.timezone=UTC` ; **surefire ne le pose pas**. Les tests du vrai contexte passent par `main()` (`useMainMethod = ALWAYS`) ; les tests unitaires et de dépôt, et les contextes démarrés par `GraalApplication.application()` (une partie de `FeatureFlagsContractTest`), **non** : ils prennent le fuseau du poste, ou celui qu'un `main()` antérieur a posé dans la même JVM — dépendant de l'ordre des tests |
| `TimeZone` des sessions R2DBC et JDBC | **non fixé** par graal-api : celui du serveur |
| `now()` / `current_timestamp` côté SQL | **aucun** dans le code ni dans les changelogs : toutes les dates partent de Java (`InstantFactory`) |

Comment ça tient aujourd'hui. `GraalInstantCodec` (enregistré en tête du registre R2DBC) envoie un
`Instant` avec l'OID `TIMESTAMP` (1114), en texte UTC : l'**écriture** ne dépend pas du serveur. La
**lecture** convertit la valeur sans fuseau en `Instant` avec `ZoneId.systemDefault()`, donc le
fuseau de la **JVM**. La justesse repose sur trois invariants que rien ne vérifie :

1. **la JVM tourne en UTC** — vrai pour tout démarrage par `main()` (production, `dev/api-image.sh`,
   tests du vrai contexte) ; **pas garanti** hors de `main()` : tests unitaires et de dépôt sous
   surefire sur un poste en `Europe/Paris`, contexte démarré par `application()`, tout autre point
   d'entrée futur. Là, chaque date relue est **décalée d'une à deux heures**, sans erreur ;
2. **personne n'écrit de `now()` en SQL** — le premier `default now()` ou `where created < now() - interval …`
   dépendrait du `TimeZone` de la session ;
3. **un `Instant` lié vers une colonne `timestamptz`** passe par une conversion d'affectation qui
   dépend du `TimeZone` de la session : c'est pourquoi `job_schedule` contourne le codec avec des
   `OffsetDateTime`, et pourquoi `AuditActionCursor` encode son curseur en texte sans fuseau au lieu
   d'un `Instant` décodé.

Le codec vit en outre dans le paquet `io.r2dbc.postgresql.codec` (visibilité paquet
d'`AbstractTemporalCodec`) : chaque montée de r2dbc-postgresql peut le casser.

## Décision

**Toutes les colonnes de date des schémas `s_*` passent en `timestamptz` en une seule version,
puis le codec maison est retiré.** Étapes, dans cet ordre, chacune livrable et vérifiable seule :

1. **Supprimer les invariants implicites, avant la migration** (petit lot de code) :
   - `GraalInstantCodec` **décode en `ZoneOffset.UTC`**, plus en `ZoneId.systemDefault()` : il
     écrit déjà en UTC, la lecture cesse de dépendre du fuseau de la JVM, quel que soit le point
     d'entrée (le `TimeZone.setDefault` de `main()` reste, pour le reste du code) ;
   - surefire pose `-Duser.timezone=UTC` comme failsafe, pour que les tests ne dépendent plus de
     l'ordre d'exécution ni du poste ;
   - les connexions **R2DBC et JDBC** (Liquibase, `ReplicaBus`, `LeaderElection`) imposent
     `TimeZone=UTC` à la session, indépendamment du serveur et de la JVM : option de démarrage
     `options` côté r2dbc-postgresql, `SET TIME ZONE 'UTC'` à l'ouverture côté JDBC — pas
     `options=-c TimeZone=UTC`, que le paramètre `TimeZone` envoyé par pgjdbc (celui de la JVM)
     écrase (mesuré le 2026-10-03). C'est ce qui rend la transition sûre (étape 4).

   **Fait le 2026-10-03** (branche `fix/dates-utc`, `UtcEverywhereContextTest` : rouge sur main —
   date relue `11:00Z` au lieu de `12:00Z`, session JDBC en `Europe/Paris` — vert ensuite).
   **Correction du même jour** : côté R2DBC, l'option n'agissait pas — `R2dbcConfiguration` court-
   circuitait l'autoconfiguration (et graal-api n'avait **aucun pool**) ; l'UTC venait du pilote, qui
   envoie le fuseau de la JVM. Effective depuis `fix/delais-base` (2eb44025), avec un vrai pool et
   `lock_timeout`/`statement_timeout` de session.
2. **Migration Liquibase, un changeset PAR TABLE** (`<schéma>-updates-…-timestamptz-<table>`) :
   `ALTER TABLE … ALTER COLUMN … TYPE timestamptz USING <col> AT TIME ZONE 'UTC'`, toutes les
   colonnes d'une table dans **un** `ALTER TABLE` (une seule réécriture par table), précédé dans le
   même changeset de `SET LOCAL lock_timeout = '10s'` : la migration n'attend pas indéfiniment une
   transaction longue de l'application (elle échoue, et se rejoue au déploiement suivant). **Pas un
   changeset par schéma** : Liquibase joue chaque changeset dans UNE transaction, les verrous et
   l'ancienne copie de chaque table tiendraient jusqu'au commit du schéma entier (mesures ci-dessous). La propriété
   `timestamp.type` passe à `timestamptz` pour les changesets à venir ; l'entrée `mssql`
   (`datetime2`) est retirée — graal ne vise que PostgreSQL. **Rollback écrit** :
   `TYPE timestamp USING <col> AT TIME ZONE 'UTC'`, rejoué sur le banc (schéma seul, données synthétiques) avant d'être admis.
3. **Garde** : un test du vrai contexte (exécution `gardes`) exige **0** colonne
   `timestamp without time zone` dans `s_*` après migrations — sinon la prochaine table créée avec
   un `type="timestamp"` en dur rouvre la dette.
4. **Retrait du codec, dans la même version que la migration** : `GraalInstantCodec` et
   `GraalCodecRegistrar` supprimés ; le codec natif lie `Instant` en `TIMESTAMPTZ` (1184), exact
   quel que soit le fuseau. `AuditActionCursor` revient à un `Instant` ; les `OffsetDateTime` de
   `job_schedule` restent valides. **Pendant le déploiement** à deux répliques (dette 23), une
   ancienne réplique écrit encore en OID 1114 vers une colonne déjà `timestamptz` : la conversion
   d'affectation suit la session, que l'étape 1 a fixée à UTC — la valeur est juste.
5. **Vérification avant dev, puis avant prod** :
   - **jamais une copie des données de dev ou de prod** (comptes, courriels, secrets chiffrés : une
     copie locale est une sortie de données) : le banc ci-dessous tourne sur le schéma seul et des
     volumes synthétiques ; l'égalité `extract(epoch from col)` avant/après, ligne à ligne, se vérifie
     sur ces données synthétiques, puis sur dev après déploiement par un échantillon ;
   - les **comptes réels** viennent de Vincent, sur dev et en prod (lecture des statistiques seules) :
     `select schemaname, relname, n_live_tup, pg_size_pretty(pg_total_relation_size(relid)) from
     pg_stat_user_tables where schemaname like 's\_%' order by pg_total_relation_size(relid) desc;` ;
   - dev : déploiement ordinaire (ArgoCD), puis `seed --check` et le run réel de l'acte 4 ;
   - prod : **action de Vincent**, avec sauvegarde (snapshot du cluster Zalando) juste avant, et la
     durée estimée par le banc (≈ 10 s par Go réécrit) appliquée aux tailles réelles comme ordre de grandeur de la fenêtre.

## Mesures (banc du 2026-10-03, aucune donnée réelle)

**Banc** : PostgreSQL 16 jetable (`postgres:16-alpine`, poste de développement, charge moyenne 5 à 6
pendant la mesure — k3d tournait), schéma de `main` (`pg_dump --schema-only` de la pile A, aucune
ligne), les **70 tables** qui portent les 117 colonnes remplies par `generate_series` (texte
`md5`, entiers, dates étalées ; 2 clés étrangères retirées et déclencheurs de l'audit désactivés
pour le remplissage). Chaque mesure tient le verrou `/tmp/graal-pile-a.lock` (machine seule). Les
durées absolues dépendent du disque : le **rapport** (≈ 10 s par Go réécrit) est ce qui se transpose.

**A — un `ALTER TABLE` par transaction (un changeset par table)** :

| Lignes par table | Taille des 70 tables | Somme des 70 `ALTER` | Table la plus longue |
|---|---|---|---|
| 10⁴ | 270 Mo | 3,2 s | `s_iam.audit_action` : 0,1 s (8,9 Mo) |
| 10⁵ | 2,7 Go | 21 s | `s_system.event` : 0,7 s (77 Mo) |
| 10⁶ | 26,7 Go | 262 s | `s_iam.audit_action` : 8,8 s (893 Mo) |

Chaque table n'est verrouillée (`ACCESS EXCLUSIVE`) que le temps de **son** `ALTER` ; pic de disque
supplémentaire = la plus grosse table en cours de réécriture (< 1 Go à 10⁶).

**B — un changeset par schéma (une transaction pour tout le schéma), à 10⁶ lignes par table** :

| Schéma | Tables | Durée de la transaction (verrous tenus) | Disque : avant → pic → après | WAL écrit |
|---|---|---|---|---|
| `s_system` | 32 | 136 s | 25 → 38 → 25 Go | 13 Go |
| `s_iam` | 11 | 45 s | 26 → 30 → 26 Go | 4,5 Go |
| `s_meta` | 6 | 26 s | 26 → 28 → 25 Go | 2,3 Go |
| `s_billing` | 8 | 25 s | 26 → 29 → 26 Go | 2,6 Go |
| `s_tenant`, `s_support`, `s_firewall`, `s_notification` | 3–4 | 5 à 7 s | +1 Go | 0,6 à 0,8 Go |

En mode B, les **32 tables de `s_system`** restent verrouillées 136 s, et l'ancienne copie de chacune
reste sur disque jusqu'au commit (+13 Go). Le WAL écrit est le même dans les deux modes (≈ la taille
réécrite, ≈ 27 Go à 10⁶) : il pèse sur l'archivage WAL-G et sur une réplique.

**Une requête concurrente** (une autre session, pendant un `ALTER` tenu 12 s) : sans délai, le
`SELECT` **attend** la fin de la transaction (11,2 s) ; avec `lock_timeout = 1s`, il échoue en 1,1 s
(`canceling statement due to lock timeout`, SQLSTATE `55P03`). Depuis 2eb44025, graal-api porte
`lock_timeout = 5s` : une requête sur une table en cours de migration rend **503 `DATABASE_BUSY`**
au bout de 5 s, les autres tables servent (`DatabaseTimeoutsContextTest`).

**Effet sur graal-api pendant la migration**, selon la façon de la jouer :

| | 1 réplique (aujourd'hui) | 2 répliques |
|---|---|---|
| Migration au démarrage du pod (aujourd'hui) | API **coupée** toute la durée (`maxSurge: 0`). La `startupProbe` laisse 30 × 10 s = **5 min**, démarrage compris : au-delà, le pod est tué, la migration en cours annulée, et elle recommence **en boucle** (à 10⁶ lignes par table, 262 s de migration : à la limite) | L'autre pod sert ; une table en cours de réécriture rend 503 pendant son `ALTER` (mode A : quelques secondes par table ; mode B : jusqu'à 136 s pour tout `s_system`) |
| Job ArgoCD PreSync | L'ancien pod **sert pendant la migration** (503 table par table), puis le rollout | Idem |

## Exécuter la migration : deux options (Vincent tranche)

| | **Option 1 — marge de la `startupProbe`** | **Option 2 — Job ArgoCD `PreSync`** |
|---|---|---|
| Principe | `failureThreshold` de la `startupProbe` porté à la durée mesurée × 3 (sur ces mesures : 90 × 10 s = 15 min) ; les migrations restent au démarrage de graal-api | Un `Job` hook `PreSync` lance l'image de graal-api en **mode migration seule** (`GraalMigrations`, puis sortie), avant le rollout ; un échec du Job **bloque la sync** |
| Coupure à 1 réplique | toute la durée de la migration | aucune, hors 503 table par table |
| Coût | une valeur dans `values.yaml` | un mode d'entrée « migrer et sortir » dans `GraalApplication`, un template `Job` (PSA restricted, même `envFrom` que l'API, sans Secret propre), le hook et son nettoyage (`hook-delete-policy`), une règle d'admission à vérifier sur le paved road |
| Risque | un démarrage réellement bloqué est vu 15 min plus tard ; la migration de la prochaine version reste couplée au démarrage | l'ancien code tourne contre le nouveau schéma pendant le rollout — admis ici (étape 4 : session en UTC) mais à revérifier à chaque changeset non additif ; deux chemins d'exécution des migrations à tenir (Job et démarrage, ou retirer celui du démarrage) |
| Réversibilité | immédiate | retirer le hook remet la migration au démarrage |

**Recommandation** : mode A (un changeset par table, `lock_timeout` de migration) dans les deux cas ;
option 1 pour cette migration si les comptes de prod la placent sous 5 minutes avec marge, option 2
sinon — et dans tous les cas avant de passer à 2 répliques en prod.

## Options écartées

- **Statu quo + gardes seules (étape 1 sans la suite)** : cheap et utile, mais garde le codec dans
  un paquet tiers, les contournements (`job_schedule`, curseur d'audit) et une sémantique que tout
  lecteur externe (psql, un outil de BI branché sur la base) doit deviner. Retenu comme **première
  étape**, pas comme fin.
- **Migration colonne par colonne, sur plusieurs versions** : un codec R2DBC choisit par **type
  Java**, pas par colonne ; un état mixte durable obligerait à lier `Instant` différemment selon la
  table, ou à reposer entièrement sur le `TimeZone` de session — exactement l'invariant implicite
  qu'on veut supprimer.
- **`LocalDateTime` partout côté Java** : déplace le problème dans 117 champs du domaine, et les
  `Instant` du contrat REST resteraient à convertir à la main.

## Conséquences

- `ALTER COLUMN … TYPE` réécrit chaque table sous verrou `ACCESS EXCLUSIVE` : les tables sont
  petites en local (4,3 Mo) ; le banc donne ≈ 10 s par Go réécrit (voir « Mesures »), la durée réelle
  suit des tailles de dev et de prod, à obtenir de Vincent. Les migrations sont déjà sérialisées entre répliques (`pg_advisory_lock`, dette 23).
- Les valeurs relues sont identiques (même instant) ; le JSON de l'API ne change pas (`Instant`
  ISO-8601 en `Z`) ; aucun changement de contrat.
- Une valeur écrite à la main en SQL sans fuseau est désormais interprétée dans le `TimeZone` de la
  session (UTC par l'étape 1) au lieu d'être tenue pour UTC par construction.

## Ce qui ferait changer d'avis

- **Une base de prod bien plus volumineuse** que celle de dev, au point que la réécriture sous
  verrou dépasse une fenêtre acceptable : migrer alors table par table, avec
  `TimeZone=UTC` imposé aux sessions (étape 1) comme seul garant pendant l'état mixte.
- **Un lecteur externe des schémas `s_*`** qui attend des `timestamp` sans fuseau : le recenser et
  le migrer avant, ou lui exposer une vue.
- **r2dbc-postgresql qui offrirait un codec `Instant` → `TIMESTAMP` public et maintenu** : l'étape 4
  perdrait son intérêt de maintenance, pas son intérêt de sémantique.

## Non vérifié

Le `TimeZone` et le volume de la base de **prod** ; le nombre de colonnes sur dev et prod (les
contextes de seed diffèrent, voir dette 12) ; la durée réelle sur le disque de dev et de prod (le banc
tourne sur un poste chargé, sur données synthétiques) ; l'option 2 n'est ni écrite ni essayée ; le
comportement des outils qui liraient directement les schémas `s_*` (aucun connu à ce jour).
