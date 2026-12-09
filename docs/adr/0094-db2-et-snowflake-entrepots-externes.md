# ADR 0094 — DB2 et Snowflake entrepôts externes de plein droit : Snowflake embarqué, pilote DB2 fourni par l'exploitant

**Date** : 2026-10-27 · **Statut** : proposée (décision de Vincent du 2026-10-27 : « DB2 et Snowflake,
c'est intéressant de pouvoir interagir avec, fais-le ») · **Portée** : `backend/app` (`ExternalJdbc`,
`ExternalDrivers`, `JdbcDataWarehouseSqlAdapter`), contrat (`SnowflakeOptions`, `DB2Options`, `ssl_mode`),
console (« Nouvel entrepôt »)

> Numéro : `0094`, pas le premier libre de `main` (`0090`) — le 2026-10-27, trois branches parallèles
> écrivaient déjà une `0090` (numérotation des factures, coffre des secrets, droits des ressources de
> données) ; `0091` à `0093` leur restent pour la renumérotation à la fusion.

## Contexte

Les entrepôts externes PostgreSQL, MySQL, MariaDB, Oracle et SQL Server sont joints pour de vrai depuis le
lot L07 ([ADR 0070](0070-pilotes-sql-des-connexions-externes.md)). DB2 et Snowflake existaient au contrat
mais répondaient 501 `datawarehouse.driver.<type>` : `snowflake-jdbc` avait été retiré le 2026-10-03
(dette 11, 85 Mo), le pilote d'IBM n'avait jamais été ajouté.

Pilotes officiels, relevés sur Maven Central le 2026-10-27 :

| Pilote | Version | Licence (pom) | Taille | Dépendances obligatoires |
|---|---|---|---|---|
| `net.snowflake:snowflake-jdbc` | **4.4.0** (2026-09-30) | Apache-2.0 | 98,6 Mo (bibliothèques ombrées) | aucune (`jna` optionnel) |
| `com.ibm.db2:jcc` | **12.1.5.0** (2026-06-05 ; la `12.1.5.0_special_89304` écartée) | « International Program License Agreement (IPLA) », terme `L-HJHH-A2W6TH` | 6,6 Mo | aucune |

**La licence d'IBM n'est pas vérifiable comme redistribuable.** L'IPLA est la licence commerciale générique
d'IBM : la redistribution n'y est accordée qu'aux composants listés dans un fichier REDIST qui accompagne
le programme (texte de l'IPLA reproduit par un tiers ; la page de termes d'IBM exige une session). Le jar de
Maven Central ne porte ni REDIST, ni fichier de licence (hors classes : `MANIFEST.MF`, la déclaration
`java.sql.Driver`, un `messages.properties` et un profil SQLJ ; `unzip -l`, 2026-10-27). Rien ne permet donc d'affirmer qu'une image publique de graal peut l'embarquer.

## Décision

1. **Snowflake** : `snowflake-jdbc` 4.4.0 revient dans l'image, en scope `runtime` (aucune classe de
   graal-api ne l'importe, `DependencyHygieneTest`). Classe `net.snowflake.client.api.driver.SnowflakeDriver`
   (4.x).
   - **Hôte** : `<account>.snowflakecomputing.com` déduit du compte, ou un hôte explicite sous
     `snowflakecomputing.com`/`.cn` (PrivateLink compris), puis la règle anti-SSRF commune
     (`DestinationPolicy`). Le pilote suit les URL que le service lui rend (morceaux de résultat sur S3,
     Azure, GCS) : graal-api ne parle donc qu'au domaine de Snowflake, jamais à un « Snowflake » quelconque.
   - **Chiffrement** : toujours HTTPS vérifié ; `ssl_mode` `disable`/`require` refusés (400), `verify`
     ou absent acceptés ; OCSP vérifié (`disableOCSPChecks=false`).
   - **Authentification** : mot de passe, ou **paire de clés** (`authentication: key_pair`) — le secret de
     l'entrepôt porte la clé PKCS#8 non chiffrée en PEM, scellée dans le coffre du locataire (ADR 0015),
     lue en `PrivateKey` et passée au pilote en objet `privateKey`. Jamais `private_key_file`, jamais un
     `authenticator` (SSO, OAuth, Okta : des URL choisies par l'utilisateur), jamais de proxy.
   - `enablePutGet=false` (PUT/GET liraient et écriraient le disque de graal-api),
     `JDBC_QUERY_RESULT_FORMAT=JSON` (Arrow exige `--add-opens java.base/java.nio` sur Java 17+).
   - Ajouts au contrat, `NON_EMPTY` : `account`, `warehouse` (calcul), `role`, `authentication`.
2. **DB2** : le pilote d'IBM **n'entre pas dans l'image** (scope `test`, pour la preuve Testcontainers ;
   garde `DependencyHygieneTest#ibmDriverIsNeverShipped`). L'exploitant qui a ses droits IBM dépose
   `jcc-*.jar` dans `GRAAL_DATAWAREHOUSE_DRIVERS_DIR` (`/opt/graal/drivers` par défaut : image dérivée ou
   volume) et redémarre graal-api. `ExternalDrivers` charge les jars de ce répertoire dans un chargeur dont le
   parent est la plateforme Java (le pilote ne voit que le JDK) et l'inscrit auprès de `DriverManager` par une
   enveloppe. Sans le jar : 501 `datawarehouse.driver.db2`, le mécanisme existant.
   - URL `jdbc:db2://hôte:port/base` sans paramètre (la syntaxe `:prop=val;` de JCC est fermée par la
     validation des noms), `currentSchema` **replié en majuscules** (JCC le pose tel quel, sensible à la
     casse : un schéma « compta » cherchait `"compta".ITEMS`, mesuré sur DB2 12.1 le 2026-10-27),
     `loginTimeout`.
   - TLS : `require` = chiffré, chaîne vérifiée par la JVM, nom d'hôte non vérifié (JCC n'a pas de mode
     « sans vérification ») ; `verify` = en plus `sslClientHostnameValidation=BASIC`.
   - **Réacheminement client coupé** (`maxRetriesForClientReroute=0`, affinités, basculement, Sysplex) : un
     serveur DB2 annonce à la connexion des serveurs SECONDAIRES, que graal-api n'a pas contrôlés.
   - Propriétés JCC qui chargent une classe, écrivent un fichier ou désignent un autre serveur retirées
     (`traceFile`, `pluginClassName`, `sslTrustStoreLocation`, `clientRerouteAlternateServerName`…).
3. **SHOW TABLES** replie le schéma en majuscules quand le moteur range ainsi les identifiants non quotés
   (DB2, Snowflake, Oracle), comme `SHOW COLUMNS` le faisait déjà.
4. Les **connexions de données** d'un projet (ADR 0071) ne prennent pas DB2 ni Snowflake dans ce lot.

## Conséquences

- Jar de graal-api : **+~99 Mo** (Snowflake) — un tiers de plus ; c'est le prix d'un pilote officiel ombré.
  Le pilote « thin » (`snowflake-jdbc-thin`, dépendances non ombrées) réduirait la taille au prix de conflits
  probables (AWS SDK, Azure, Jackson 2, Netty) : non retenu sans mesure.
- Egress de graal-api : un entrepôt Snowflake sort vers `*.snowflakecomputing.com:443`, les répondeurs OCSP
  des autorités, et le stockage objet du compte (S3/Azure/GCS) pour les gros résultats. La NetworkPolicy
  d'egress de graal-api doit l'ouvrir si elle est fermée.
- Preuve DB2 : `ExternalEnginesContainersTest#db2` contre `icr.io/db2_community/db2:12.1.5.0` (privilégié,
  ~3 Go, plusieurs minutes de démarrage) ; `ExternalDriversTest` rejoue le dépôt du VRAI jar JCC dans un
  répertoire, chargeur isolé. Preuve Snowflake : tests unitaires de construction (`ExternalJdbcDb2SnowflakeTest`)
  seulement — **aucune connexion réelle** sans compte Snowflake.
- Console : DB2 et Snowflake dans « Nouvel entrepôt » ; Snowflake sans hôte, port ni chiffrement à choisir.

## Ce qui ferait changer d'avis

- Un texte d'IBM (License Information du pilote, ou accord écrit) listant `db2jcc4.jar`/`jcc` parmi les
  Redistributables : le pilote passerait en scope `runtime`, sans autre changement de code.
- Une mesure du jar `snowflake-jdbc-thin` sans conflit dans le réacteur : −90 Mo.
- Une exigence client d'OAuth ou de SSO Snowflake : un `authenticator` fermé (liste de valeurs, URL contrôlée).
