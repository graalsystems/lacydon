# dev/demo-data/sas-nhanes — un vrai programme SAS, sans licence SAS

Le **programme officiel du CDC** pour les courbes de croissance 2000 (`cdc-source-code.sas`, révision 2022), tel
quel, appelé par `%INCLUDE` sur les enfants de 2 à 19 ans de l'enquête **NHANES 2017-2018** (fichiers SAS
transport `.xpt` publiés par le CDC). Il tourne dans graal en job `sas` (graal-sas, [ADR 0052](../../../docs/adr/0052-programmes-sas-sans-licence.md)),
dans le projet `previsions` du locataire de démo, et écrit ses résultats dans le catalogue Iceberg du locataire,
interrogeable en SQL.

Scripts suivis par git ; les fichiers téléchargés vont dans `dev/data/sas-nhanes/` (gitignoré).

## Sources (relevées le 2026-10-19)

| Fichier | Éditeur | URL | sha256 |
|---|---|---|---|
| `cdc-source-code.sas` | CDC, programme SAS des courbes de croissance 2000 | https://www.cdc.gov/growth-chart-training/media/files/cdc-source-code.sas (page : https://www.cdc.gov/growth-chart-training/hcp/computer-programs/sas.html) | `e0d313c4…a14d` |
| `CDCref_d.csv` | CDC, données de référence LMS du même programme | https://www.cdc.gov/growth-chart-training/media/files/CDCref_d.csv | `b174439c…9b71` |
| `DEMO_J.xpt` | CDC/NCHS, NHANES 2017-2018, démographie | https://wwwn.cdc.gov/Nchs/Data/Nhanes/Public/2017/DataFiles/DEMO_J.xpt | `c0b46e03…73ec` |
| `BMX_J.xpt` | CDC/NCHS, NHANES 2017-2018, mesures corporelles | https://wwwn.cdc.gov/Nchs/Data/Nhanes/Public/2017/DataFiles/BMX_J.xpt | `8d675e42…838a` |

Empreintes complètes dans `fetch.sh`, qui s'arrête si un fichier a changé à la source.

**Licence** : œuvres du gouvernement fédéral des États-Unis, domaine public (17 U.S.C. § 105). Attribution
d'usage : « Source : CDC/NCHS, National Health and Nutrition Examination Survey 2017-2018 ; programme SAS des
courbes de croissance du CDC. » SAS est une marque de SAS Institute Inc. ; aucune partie de SAS n'est utilisée.

## Ce que fait `croissance.sas`

1. `LIBNAME nhanes '.'` lit les deux `.xpt` (fichiers du job, déposés dans le répertoire de travail du run) ;
   `PROC IMPORT` charge la référence CSV, `LIBNAME refdir (work)` la présente au programme du CDC sous le nom qu'il
   attend ;
2. `MERGE` démographie et mesures, âge en mois, filtre 2-19 ans ;
3. `%INCLUDE 'cdc-source-code.sas'` — **inchangé** : macros, tableaux implicites et `DO OVER`, interpolation
   LMS, `UPDATE` ;
4. classes de corpulence (percentiles du CDC, obésité sévère ≥ 120 % du 95ᵉ), `PROC FREQ`, `PROC MEANS`,
   `PROC SQL` ;
5. écrit `nhanes_corpulence` (2 822 lignes) et `nhanes_synthese` (6 lignes) dans `LIBNAME sortie iceberg`
   (paramètre de job `local` : un répertoire, pour l'essai hors graal).

Chiffres **non pondérés** (sans les poids d'enquête NHANES, `PROC SURVEY*` est hors liste) : ils illustrent le
calcul, ils ne sont pas une estimation de prévalence.

## Vérifier sans graal

```bash
dev/demo-data/sas-nhanes/fetch.sh
# graal-sas de l'image runtime-images/sas, fichiers montés en lecture seule, paramètre « local »
docker build -t graal-sas-local runtime-images/sas
docker run --rm --user 10001 -e GRAAL_SAS_SYSPARM=local -v "$PWD/dev/data/sas-nhanes:/w:ro" \
  -v "$PWD/dev/demo-data/sas-nhanes/croissance.sas:/p/croissance.sas:ro" -v /tmp/nhanes-out:/out -w /w \
  graal-sas-local graal-sas run /p/croissance.sas --out /out
# contrôle indépendant : LMS recalculé en Python d'après la méthode publiée, écart attendu 0
docker run --rm -v "$PWD/dev:/d:ro" -v /tmp/nhanes-out:/o:ro graal-sas-local \
  python3 -I /d/demo-data/sas-nhanes/verifier_lms.py /d/data/sas-nhanes/CDCref_d.csv /o/sortie/nhanes_corpulence.parquet
```

Mesuré le 2026-10-19 : 0 ERROR, 0 WARNING, 36 étapes en ≈ 1,5 s ; **11 288 valeurs** (`bmiz`, `bmipct`, `haz`,
`waz` de 2 822 enfants) égales au calcul indépendant, écart 0.

## Jouer la démo sur dev

```bash
dev/demo-data/sas-nhanes/fetch.sh
uv run dev/demo-data/sas-nhanes/demo.py                 # le vrai projet : run complete, synthèse en SQL
uv run dev/demo-data/sas-nhanes/demo.py --cas erreur    # table absente : failed, code 2, pas de nouvel essai
uv run dev/demo-data/sas-nhanes/demo.py --cas hors-liste  # PROC GLM : failed, code 3, nommé
```

Prérequis : l'image `graal-runtime/sas` publiée par la CI et posée dans `deploy/graal/values*.yaml` ;
`GRAAL_DEMO_PASSWORD` (claire). Dans la console, le même parcours : **Bibliothèques** → téléverser les quatre
fichiers ; **Jobs** → Nouveau → **SAS** → coller `croissance.sas` ; **Avancé** → identité `previsions-runner`,
bibliothèques = les quatre fichiers ; **Lancer** ; le listing SAS est dans le journal du run, les tables dans
le **Catalogue** et l'éditeur **SQL** (`SELECT * FROM nhanes_synthese`).
