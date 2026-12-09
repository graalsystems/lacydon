# dev/demo-data/sas-energie — un projet SAS complet, exécuté par graal sans licence SAS

Un projet SAS tel qu'une équipe le maintient : plusieurs programmes, des macros d'autocall, des
référentiels métier (classeur Excel, table de paramétrage CSV), des paramètres passés par variables
d'environnement, des contrôles qualité, un rapport HTML et des classeurs Excel, des tables écrites au lac.
Il calcule le **bilan électrique régional** d'une année à partir des données publiques d'ODRÉ.

Le moteur est graal-sas ([ADR 0052](../../../docs/adr/0052-programmes-sas-sans-licence.md), liste publiée :
[`runtime-images/sas/COUVERTURE.md`](../../../runtime-images/sas/COUVERTURE.md)). SAS est une marque de SAS
Institute Inc. ; aucune partie de SAS n'est utilisée.

## Le projet (`projet/`)

| Fichier | Rôle | Constructions |
|---|---|---|
| `main.sas` | programme principal : enchaîne les cinq programmes | `%INCLUDE` relatifs à la racine du projet |
| `autoexec.sas` | paramètres `ANNEE`, `DONNEES`, `REGION_FOCUS`, `SORTIE`, `SEUIL_QUALITE` (variables d'environnement du job, valeurs par défaut) | `ENVLEN`, `SYSGET`, `OPTIONS SASAUTOS=`, `%GLOBAL` |
| `macros/log_etape.sas`, `macros/controle_qualite.sas` | macros d'autocall (chargées au premier appel) | `%DO %WHILE`, `%SCAN`, `%SYSEVALF`, `%ABORT`, `PROC SQL INTO :`, `INSERT … SET` |
| `referentiels/regions.xlsx` | référentiel des régions (code INSEE, libellé, chef-lieu, zone d'analyse) | `PROC IMPORT DBMS=XLSX SHEET=` |
| `referentiels/classes_temperature.csv` | table de paramétrage des classes de température | `PROC IMPORT DBMS=CSV`, `PROC FORMAT CNTLIN=` (HLO, SEXCL/EEXCL) |
| `formats/formats.sas` | formats du projet | `CNTLIN=` depuis le référentiel Excel, `VALUE` |
| `programmes/01_import.sas` | import des extraits ODRÉ, contrôles qualité | `PROC IMPORT DBMS=DLM`, `INFILE … DSD DLM= ENCODING=`, `INPUT :yymmdd10.` |
| `programmes/02_preparation.sas` | bilan journalier (puissance demi-horaire × 0,5 h), jointure des températures, saison, classe | `SET … BY`, `FIRST./LAST.`, tableaux, `RETAIN`, `MERGE … END=`, `SELECT`, `CALL SYMPUTX`, `%IF` en code ouvert |
| `programmes/03_indicateurs.sas` | synthèse annuelle, mensuel, mix national, thermosensibilité (moindres carrés en SQL) | `PROC SUMMARY/MEANS OUTPUT`, `PROC SQL` (jointures, `CALCULATED`, sous-requête), `PROC TRANSPOSE` |
| `programmes/04_rapport.sas` | rapport HTML et classeur Excel (une feuille par procédure) | `ODS HTML`, `ODS EXCEL OPTIONS(SHEET_NAME= SHEET_INTERVAL=)`, `ODS TEXT`, `PROC REPORT` (ruptures), `PROC TABULATE`, `PROC SGPLOT` (VBAR, VLINE, SCATTER), `PROC FREQ`, `PROC PRINT` |
| `programmes/05_export.sas` | indicateurs en classeur, tables au lac | `PROC EXPORT DBMS=XLSX SHEET=`, `LIBNAME ICEBERG` (ou un répertoire hors graal) |

## Données (relevées le 2026-10-19)

| Fichier | Source | Licence |
|---|---|---|
| `donnees/eco2mix_<ANNEE>.csv` | RTE, « Données éCO2mix régionales consolidées et définitives », https://odre.opendatasoft.com/explore/dataset/eco2mix-regional-cons-def/ | Licence Ouverte v2.0 (Etalab) |
| `donnees/temperatures_<ANNEE>.csv` | Weathernews France, « Température quotidienne régionale », https://odre.opendatasoft.com/explore/dataset/temperature-quotidienne-regionale/ | Licence Ouverte v2.0 (Etalab) |

Attribution : « Données : RTE (éCO2mix) et Weathernews France, mises à disposition par ODRÉ
(odre.opendatasoft.com) sous Licence Ouverte v2.0. » `prepare.sh` les télécharge (gitignoré) et zippe le
projet avec elles. En 2024, la source ne publie pas les températures de certaines fins de mois (355 jours sur
366 pour l'Île-de-France, vérifié sur l'API le 2026-10-19) : le projet le signale une fois (132 jours-régions)
et les exclut de la thermosensibilité.

## Mesuré hors graal (2026-10-19)

Archive extraite par graal-sas comme dans un run (rootfs en lecture seule, uid 10001, 1 vCPU, 2 Gio) :
210 816 demi-heures et 4 615 jours-régions lus, **62 étapes, 0 ERROR, 20,5 s** ; sorties :
`rapport_bilan_2024.html` (synthèse avec ruptures, tableau zone × saison, 3 graphiques, contrôles qualité),
`bilan_2024.xlsx` (une feuille par procédure), `indicateurs_2024.xlsx`, `listing.txt`, tables `lac/*.parquet`.

## Jouer la démo

```bash
dev/demo-data/sas-energie/prepare.sh 2024                 # données ODRÉ + dev/data/sas-energie/projet-energie.zip
uv run dev/demo-data/sas-energie/demo.py                  # dev (claire, projet previsions)
uv run dev/demo-data/sas-energie/demo.py --region 84      # autre focus : une variable du job, pas le code
```

Dans la console : **Bibliothèques** → téléverser `projet-energie.zip` ; **Jobs** → Nouveau → **SAS** :
archive du projet = `projet-energie.zip`, programme principal = `main.sas`, publication =
`s3://<bucket du projet>/rapports-sas`, **Environnement** : `ANNEE=2024`, `REGION_FOCUS=44`,
`SORTIE=iceberg` ; **Lancer**. Le journal montre les étapes horodatées du projet ; la fiche du run liste les
fichiers produits (rapport HTML, classeurs) ; le **Catalogue** et l'éditeur **SQL** montrent
`bilan_synthese_2024`, `bilan_mensuel_2024`, `bilan_thermo_2024`, `bilan_jour_region_2024`.

Hors graal :

```bash
cd projet && mkdir -p donnees && cp ../../../data/sas-energie/*.csv donnees/
graal-sas run main.sas --out /tmp/sortie          # image runtime-images/sas
```
