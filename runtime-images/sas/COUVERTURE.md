# graal-sas — la liste publiée

graal-sas exécute un **sous-ensemble publié** du langage SAS, sans licence SAS ([ADR 0052](../../docs/adr/0052-programmes-sas-sans-licence.md)).
SAS est une marque de SAS Institute Inc. Ce qui n'est pas dans cette liste **échoue** : `ERROR: … n'est pas prise
en charge par graal-sas`, code de sortie **3**. Rien n'est ignoré en silence.

Chaque ligne « prise en charge » est couverte par au moins un programme du corpus (`corpus/`), à sorties
attendues, rejoué à chaque build de l'image :

```
cd runtime-images/sas && PYTHONPATH=. python3 -m graal_sas.conformance corpus
```

Mesure du 2026-10-19 : **131 programmes conformes sur 131** (datastep 42, procs 21, sql 11, macro 11,
libraries 3, constructions hors liste 31 → code 3, erreurs 12 → code 2). Corpus public de SAS Institute
(`sassoftware/sas-code-examples`, 51 programmes, `bench/corpus_public.py`, SASHELP de substitution) :
**26 exécutés sans ERROR, 19 refusés par une construction hors liste nommée (code 3), 6 en ERROR**, dont 4
programmes dont le commentaire d'en-tête est mal fermé, 1 alias macOS (fichier binaire) et 1 coquille
(`by Age desending`) — 0 panne du moteur (rejoué le 2026-10-19 : même répartition).

**Projet réel** (2026-10-19) : le programme officiel du CDC pour les courbes de croissance 2000
(`cdc-source-code.sas`, révision 2022, domaine public, **inchangé**) appelé par `%INCLUDE` sur les 2 882 enfants
de 2 à 19 ans de NHANES 2017-2018 (`DEMO_J.xpt`, `BMX_J.xpt`, CDC, domaine public) : 0 ERROR, 0 WARNING ;
les 11 288 valeurs `bmiz`, `bmipct`, `haz`, `waz` sont égales (écart 0) à un calcul LMS indépendant écrit en
Python d'après la méthode publiée. Il a demandé les tableaux implicites (`DO OVER`), `UPDATE`, la concaténation
de bibliothèques et une condition SQL tenue pour un nombre. Scénario : [`dev/demo-data/sas-nhanes/`](../../dev/demo-data/sas-nhanes/).

**Projet multi-fichiers** (2026-10-19) : « bilan électrique régional » ([`dev/demo-data/sas-energie/`](../../dev/demo-data/sas-energie/)),
cinq programmes, macros d'autocall, référentiel Excel, table de paramétrage CSV → formats (`CNTLIN=`), paramètres
par variables d'environnement, rapport ODS HTML (PROC REPORT, TABULATE, SGPLOT) et classeurs Excel, tables au lac,
sur les données ODRÉ 2024 réelles (210 816 demi-heures) : 62 étapes, 0 ERROR, 20,5 s en 1 vCPU / 2 Gio.

## Projets, paramètres, sorties

| Quoi | Comment |
|---|---|
| Projet multi-fichiers | `graal-sas run <programme> --project-zip <archive.zip>` (extraction protégée) ou `--project-git https://… [--git-revision --git-subdir --git-user]` (dulwich ; mot de passe `GRAAL_GIT_PASSWORD`) ; le répertoire de travail est la racine du projet, un chemin relatif (`%INCLUDE`, `LIBNAME`, `SASAUTOS`, `PROC IMPORT`) s'y résout |
| Paramètres | variables d'environnement (celles du job dans graal) : `%SYSGET`, `SYSGET()`, `ENVLEN()` ; `&SYSPARM` = paramètres du job et du run |
| Sorties | `--out` (listing, `status.json`, fichiers ODS, exports, tables d'un LIBNAME relatif) ; `--publish s3://bucket/préfixe` les copie à la fin (succès ou échec) ; `GRAAL_RUN_RESULTS` les liste (`outputs` : `kind`, `name`, `bytes`, `uri`) |

## Codes de sortie

| Code | Sens | Job Kubernetes |
|---|---|---|
| 0 | aucune ERROR (des WARNING sont possibles) | `Complete` |
| 1 | panne du moteur (exception non traduite) | `Failed` ; les nouveaux essais (`max_retries`) s'appliquent |
| 2 | au moins une ERROR du programme ; les étapes suivantes ne s'exécutent pas | `Failed`, sans nouvel essai (`podFailurePolicy`) |
| 3 | construction hors de cette liste | `Failed`, sans nouvel essai |

## Prise en charge

| Famille | Constructions |
|---|---|
| Global | `DATA`, `PROC`, `RUN`, `QUIT`, `RUN CANCEL`, `ENDSAS`, `TITLE1-10`, `FOOTNOTE1-10`, `LIBNAME` (voir plus bas, `CLEAR`, `LIST`), `FILENAME` (fichier, `TEMP`, `CLEAR`), `OPTIONS` (sans effet sur les données : `NOCENTER`, `LS=`, `MPRINT`…, et `OBS=`, `FIRSTOBS=`, `MISSING=`, `YEARCUTOFF=`), `ODS LISTING [CLOSE]`, `ODS _ALL_ CLOSE`, `ODS HTML|HTML5 FILE=|BODY= [PATH= TITLE=]` (document autonome, tableaux, graphiques SVG, titres et notes), `ODS EXCEL FILE= [OPTIONS(SHEET_NAME= SHEET_INTERVAL=TABLE|PROC|NONE|NOW)]` (xlsx, nombres rendus comme nombres), `ODS CSV|CSVALL FILE=`, `ODS TEXT=`, `ODS NOPROCTITLE`, `ODS GRAPHICS ON/OFF`, `OPTIONS SASAUTOS=(…) APPEND=/INSERT=(SASAUTOS=…) MAUTOSOURCE` (macros d'autocall : `<nom>.sas`), commentaires `/* */` et `* … ;`, `%INCLUDE` |
| Macro | `%LET`, `&var`, `&var.`, `&&var&n`, `&=var`, `%PUT` (`_ALL_`, `_USER_`, `_GLOBAL_`, `_LOCAL_`, `_AUTOMATIC_`), `%MACRO`/`%MEND` (paramètres positionnels et par mot-clé, `PARMBUFF`, `MINOPERATOR`), appel `%nom(…)`, `%IF %THEN %ELSE` (macros et code ouvert), `%DO` (bloc, itératif `%TO %BY`, `%WHILE`, `%UNTIL`), `%GLOBAL`, `%LOCAL`, `%SYMDEL`, `%RETURN`, `%ABORT`, `%EVAL`, `%SYSEVALF`, `%STR`, `%NRSTR`, `%QUOTE`, `%BQUOTE`, `%NRBQUOTE`, `%SUPERQ`, `%UNQUOTE`, `%UPCASE`, `%LOWCASE`, `%SUBSTR`, `%SCAN`, `%INDEX`, `%LENGTH`, `%CMPRES`, `%LEFT`, `%TRIM`, `%VERIFY`, `%SYMEXIST`, `%SYMGLOBL`, `%SYMLOCAL`, `%SYSGET`, `%DATATYP`, `%SYSFUNC`/`%QSYSFUNC` (fonctions de l'étape DATA, `SYSGET`, `ENVLEN`, `EXIST`, `FILEEXIST`, `OPEN`/`ATTRN`/`VARNUM`/`CLOSE`, `PATHNAME`, `GETOPTION`), `CALL SYMPUT`/`SYMPUTX` (visibles à l'étape suivante, y compris au milieu d'une macro), `SYMGET`, `CALL EXECUTE`, variables automatiques (`SYSDATE9`, `SYSDAY`, `SYSLAST`, `SYSERR`, `SQLOBS`, `SYSPARM` = paramètres du job…) |
| Étape DATA | `SET` (plusieurs tables, `IN=`, `END=`, `NOBS=`, `POINT=`), `MERGE` (avec `BY` = vraie fusion SAS un-à-plusieurs, sans `BY` = un-à-un), `UPDATE` (maître et transaction, `BY`, `UPDATEMODE=MISSINGCHECK|NOMISSINGCHECK`, `IN=`, `END=`), `BY` (`DESCENDING`, `NOTSORTED`, `FIRST.`/`LAST.`, contrôle du tri), entrelacement `SET … BY`, `INPUT` (liste, `$`, colonnes `a-b`, formaté `w.d` `date9.` `$20.`, modifié `:` `&`, pointeurs `@n` `+n` `/`, `@`, `@@`, groupes `(x1-x3)(3.)`), `INFILE` (fichier, référence, `DATALINES`; `DLM=`, `DSD`, `FIRSTOBS=`, `OBS=`, `MISSOVER`, `TRUNCOVER`, `FLOWOVER`, `STOPOVER`, `END=`, `ENCODING=`), `DATALINES`/`CARDS` (et `4`), affectation, instruction somme, `IF … THEN … ELSE`, `IF` filtrant, `WHERE` (et `WHERE ALSO`, `BETWEEN`, `CONTAINS`, `LIKE`, `IS MISSING`), `DO` (bloc, itératif, liste, `WHILE`, `UNTIL`), `LEAVE`, `CONTINUE`, `SELECT`/`WHEN`/`OTHERWISE`, `ARRAY` (dimension, `*`, bornes, multidimensionnel, `$`, `_TEMPORARY_`, valeurs initiales, `_NUMERIC_`/`_CHARACTER_` ; tableaux implicites sans dimension, indice `_I_` ou nommé `ARRAY a(i) …`, `DO OVER`), `RETAIN`, `OUTPUT` (vers une ou plusieurs tables), `DELETE`, `RETURN`, `STOP`, `ABORT`, `LENGTH`, `FORMAT`, `INFORMAT`, `LABEL`, `ATTRIB`, `KEEP`, `DROP`, `RENAME`, `PUT`/`PUTLOG` (liste, formaté, `var=`, `_ALL_`, `_INFILE_`, pointeurs), `FILE` (`LOG`, `PRINT`, fichier, `DSD`, `DLM=`, `MOD`), `ERROR`, `CALL MISSING`, `CALL STREAMINIT`, `_N_`, `_ERROR_`, `_INFILE_`, `SUBSTR` à gauche, options de table `KEEP=`, `DROP=`, `RENAME=`, `WHERE=`, `FIRSTOBS=`, `OBS=`, `IN=`, `LABEL=` |
| Sémantique | manquant numérique `.` (plus petit que tout nombre), propagation dans les calculs, division par zéro → manquant ; caractère de longueur fixe (longueur à la première définition, 8 par défaut en lecture `$`, blancs de fin rendus en concaténation, `LENGTHC`) ; conversions implicites numérique ↔ caractère (BEST12., BESTw. à l'affectation) ; variables remises à manquant en tête d'itération sauf retenues ; OUTPUT implicite ; arrêt sur fin de fichier ; détection de boucle sans lecture |
| Fonctions (≈ 130) | caractères : `SUBSTR`, `SUBSTRN`, `SCAN`, `COUNTW`, `UPCASE`, `LOWCASE`, `PROPCASE`, `TRIM`, `TRIMN`, `STRIP`, `LEFT`, `RIGHT`, `COMPRESS` (modificateurs), `COMPBL`, `INDEX`, `INDEXC`, `INDEXW`, `FIND`, `FINDC`, `TRANWRD`, `TRANSTRN`, `TRANSLATE`, `CAT`, `CATS`, `CATT`, `CATX`, `LENGTH`, `LENGTHN`, `LENGTHC`, `LENGTHM`, `REPEAT`, `REVERSE`, `QUOTE`, `DEQUOTE`, `VERIFY`, `CHAR`, `FIRST`, `BYTE`, `RANK`, `COUNT`, `COUNTC`, `ANY*`/`NOT*`, `PRXMATCH`, `PRXCHANGE`, `COALESCEC`, `IFC` ; numériques : `ABS`, `CEIL`, `FLOOR`, `INT`, `ROUND`, `MOD`, `SQRT`, `EXP`, `LOG`, `LOG10`, `LOG2`, `SIGN`, `SUM`, `MEAN`, `MEDIAN`, `STD`, `VAR`, `N`, `NMISS`, `CMISS`, `MIN`, `MAX`, `RANGE`, `CSS`, `USS`, `CV`, `LARGEST`, `SMALLEST`, `COALESCE`, `IFN`, `FACT`, `COMB`, `PERM`, `PROBNORM`, `PROBIT`, `MISSING`, `RAND`, `RANUNI`, `RANNOR` ; dates : `TODAY`, `DATE`, `DATETIME`, `TIME`, `MDY`, `YEAR`, `MONTH`, `DAY`, `QTR`, `WEEKDAY`, `DATEPART`, `TIMEPART`, `DHMS`, `HMS`, `HOUR`, `MINUTE`, `SECOND`, `INTCK` (discret et continu), `INTNX` (`B`, `M`, `E`, `S`), `YRDIF`, `DATDIF` ; conversion : `PUT`, `PUTN`, `PUTC`, `INPUT`, `INPUTN`, `INPUTC` ; `LAG`, `LAGn`, `DIF`, `DIFn`, `DIM`, `HBOUND`, `LBOUND`, `VNAME`, `SYMGET`, `SYSGET`, `ENVLEN` ; listes `OF x1-x3`, `OF a[*]`, `OF _NUMERIC_` |
| Formats | `w.d`, `BESTw.`, `COMMAw.d`, `COMMAXw.d`, `DOLLARw.d`, `EUROw.d`, `PERCENTw.d`, `Zw.d`, `Ew.`, `$w.`, `$CHARw.`, `$UPCASEw.`, `$QUOTEw.`, `DATEw.`, `DDMMYYw.` / `MMDDYYw.` / `YYMMDDw.` (et séparateurs `B C D N P S`), `MONYYw.`, `MONNAME`, `DOWNAME`, `WEEKDAY`, `YEAR`, `MONTH`, `DAY`, `QTR`, `YYQ`, `YYMM`, `WORDDATE`, `WEEKDATE`, `DATETIMEw.d`, `TIMEw.d`, `HHMMw.`, `TOD`, `E8601DA`, `IS8601DA`, `E8601DT`, `IS8601DT`, et les formats utilisateur `VALUE` |
| Informats | `w.d`, `BEST`, `COMMA`, `COMMAX`, `DOLLAR`, `PERCENT`, `$w.`, `$CHARw.`, `$UPCASE`, `DATE`, `DDMMYY`, `MMDDYY`, `YYMMDD`, `E8601DA`, `ANYDTDTE`, `DATETIME`, `E8601DT`, `ANYDTDTM`, `TIME`, `MONYY`, et `INVALUE` |
| PROC SORT | `BY` (`DESCENDING`, `_ALL_`), `OUT=`, `NODUPKEY`, `NODUPRECS`/`NODUP`, `DUPOUT=`, `WHERE`, tri stable, manquant en tête |
| PROC PRINT | `DATA=` (options de table), `VAR`, `ID`, `BY`, `SUM`, `NOOBS`, `LABEL`, `N`, `WHERE`, `FORMAT`, `LABEL` ; les N **premières** observations |
| PROC MEANS / SUMMARY | statistiques `N NMISS MEAN STD VAR MIN MAX RANGE SUM MEDIAN P1…P99 Q1 Q3 QRANGE USS CSS CV STDERR MODE SKEWNESS KURTOSIS SUMWGT`, `CLASS` (`/ MISSING`, regroupement par valeur formatée), `NWAY`, `_TYPE_`, `_FREQ_`, `BY`, `VAR`, `FREQ`, `OUTPUT OUT=` (`stat=`, `stat(var)=noms`, `AUTONAME`, sortie par défaut `_STAT_`), `MAXDEC=`, `NOPRINT`, `PCTLDEF=5` |
| PROC FREQ | `TABLES a b a*b (a b)*c / OUT= MISSING NOCUM NOPERCENT NOROW NOCOL NOFREQ LIST NOPRINT`, `ORDER=INTERNAL|FREQ|DATA|FORMATTED`, `WEIGHT`, `BY`, regroupement par valeur formatée |
| PROC REPORT | `DATA=`, `OUT=` (une ligne par ligne du rapport, `_BREAK_`, colonnes ACROSS `_Cn_`), `MISSING` ; `COLUMN` (variables, alias `var=alias`, colonnes calculées, `N` et `PCTN` seuls, groupes d'en-têtes `('Titre' a b)`, ACROSS simple `a,x` `a,(x y)` `x,a` `a`) ; `DEFINE` `GROUP ORDER ACROSS ANALYSIS DISPLAY COMPUTED`, statistiques `SUM` (défaut) `MEAN N NMISS MIN MAX RANGE STD VAR MEDIAN PCTN PCTSUM` (PCTN et PCTSUM en **proportion**), `FORMAT=`, libellé, `ORDER=INTERNAL|FORMATTED|DATA|FREQ` (défaut FORMATTED), `DESCENDING`, `NOPRINT`, `MISSING` ; `BREAK BEFORE|AFTER var / SUMMARIZE`, `RBREAK BEFORE|AFTER / SUMMARIZE` ; `COMPUTE col|BEFORE|AFTER [var] [/ CHARACTER LENGTH=]` … `ENDCOMP` (affectations, `IF THEN ELSE`, `DO … END`, expressions et fonctions de l'étape DATA, `var.stat`, alias, `_Cn_`, `_BREAK_`, variables temporaires retenues) ; `BY`, `WHERE`, `FORMAT`, `LABEL`. Rapport consolidé sans DISPLAY ni ORDER, sinon détaillé ; observations à GROUP/ORDER/ACROSS manquant exclues sauf `MISSING`. Cosmétiques acceptées sans effet : `NOWD NOWINDOWS HEADLINE HEADSKIP SPLIT= SPACING= STYLE(…)=[…] WIDTH=`, `SKIP OL UL DOL DUL SUPPRESS`, `CALL DEFINE(…, 'STYLE', …)`. Rendu : en-têtes empilés joints par « / » |
| PROC TABULATE | `DATA=`, `OUT=` (BY, CLASS, `_TYPE_`, `_PAGE_`, `_TABLE_`, `var_Sum`, `N`, `PctN_<type>`…), `MISSING`, `FORMAT=` (défaut 12.2), `ORDER=` ; `CLASS` (`/ MISSING ORDER= DESCENDING`), `VAR`, `TABLE [page,] [ligne,] colonne` : `*`, concaténation, parenthèses, `ALL`, `N NMISS SUM MEAN MIN MAX RANGE STD VAR MEDIAN PCTN PCTSUM ROWPCTN COLPCTN ROWPCTSUM COLPCTSUM` (en pourcentage, rapportés à la page, à la ligne, à la colonne), `F=fmt.`, libellés `='…'`, `/ BOX= MISSTEXT= RTS=` ; `KEYLABEL` ; `BY`, `WHERE`, `FORMAT`, `LABEL` ; `CLASSLEV`, `KEYWORD`, `STYLE=` sans effet. Rendu aplati : une colonne de titre par position de la dimension ligne, en-têtes de colonnes joints par « / », une page = un tableau |
| PROC SQL (DuckDB) | `SELECT` (impression), `CREATE TABLE … AS`, `CREATE TABLE … LIKE`, `CREATE TABLE (colonnes)`, `CREATE VIEW` (matérialisée), `INSERT INTO … VALUES / SET / SELECT`, `UPDATE`, `DELETE`, `DROP TABLE`, `ALTER TABLE ADD/DROP`, `DESCRIBE TABLE`, `VALIDATE`, `RESET`, jointures, sous-requêtes, `GROUP BY`, `HAVING`, `ORDER BY` (manquant en tête), `DISTINCT`, `UNION`/`EXCEPT`/`INTERSECT`, `OUTER UNION CORR`, `CASE`, `CALCULATED`, `CONTAINS`, `IS MISSING`, `EQ NE GT LT GE LE`, modificateurs `FORMAT= LABEL= LENGTH= INFORMAT=`, `INTO :v`, `:v1 - :vN`, `:v1 -`, `SEPARATED BY`, `TRIMMED`, la **refusion** (remerge) d'un agrégat avec des colonnes non groupées, la sémantique SAS du manquant (égal à lui-même, y compris en jointure ; plus petit que tout), les fonctions SAS ci-dessus, `OUTOBS=`, `NOPRINT`, `NUMBER`, une condition employée comme valeur (`mean(x in (…))`, `sum(a > b)`, `(a = b) * 10`) vaut 1 ou 0, jamais manquant |
| PROC TRANSPOSE | `BY`, `ID`, `IDLABEL`, `VAR`, `PREFIX=`, `SUFFIX=`, `NAME=`, `LABEL=`, `LET`, `DELIMITER=` |
| PROC CONTENTS | `DATA=` (table ou `lib._ALL_`), `OUT=`, `VARNUM`, `SHORT`, `NOPRINT` |
| PROC DATASETS | `LIB=`, `NOLIST`, `KILL`, `DELETE`, `SAVE`, `CHANGE`, `APPEND`, `MODIFY` + `RENAME` / `LABEL` / `FORMAT` / `INFORMAT` |
| PROC APPEND, DELETE | `BASE=`, `DATA=`, `FORCE` ; `PROC DELETE DATA=` |
| PROC FORMAT | `VALUE`, `INVALUE`, plages (`-`, `-<`, `<-`, `<-<`), listes, `LOW`, `HIGH`, `OTHER`, `.`, formats imbriqués `[fmt.]`, `(DEFAULT=)` ; `CNTLIN=` (`FMTNAME`, `START`, `END`, `LABEL`, `TYPE` N/C/I/J, `HLO` L/H/O, `SEXCL`, `EEXCL`, `DEFAULT`) |
| PROC SGPLOT | `VBAR`, `HBAR`, `VLINE`, `HLINE` (`RESPONSE=`, `STAT=SUM|MEAN|FREQ|PERCENT`, `GROUP=`, `GROUPDISPLAY=CLUSTER|STACK`, `DATALABEL` au format de la réponse, `CATEGORYORDER=RESPASC|RESPDESC`, `MARKERS`), `SERIES`, `SCATTER` (`X=`, `Y=`, `GROUP=`, `MARKERS`), `XAXIS`/`YAXIS` (`LABEL=`, `GRID`), `KEYLEGEND`, `WHERE`, `FORMAT`, `LABEL`. Dessin SVG (ODS HTML), données du graphique au listing et à ODS EXCEL |
| PROC IMPORT / EXPORT | `DBMS=CSV|TAB|DLM|XLSX|EXCEL` (XLSX : `SHEET=`, `RANGE='Feuille$A1:D20'`, nombres, dates et dates-heures conservés ; un classeur existant reçoit une feuille de plus), `DATAFILE=`/`FILE=`/`OUTFILE=`, `OUT=`/`DATA=`, `REPLACE`, `GETNAMES`, `DATAROW`, `DELIMITER`, `PUTNAMES` ; types devinés (nombre, `COMMA`, dates ISO, `MMDDYY`, `DATE9`) |
| Bibliothèques | WORK ; concaténation de bibliothèques affectées (`LIBNAME x (a b)` : lecture dans la première qui a la table, écriture dans la première) ; répertoire (`BASE`, `V9`, `PARQUET` : lecture `.sas7bdat`, `.xpt`, Parquet ; écriture Parquet avec longueurs, formats et libellés, une variable au format date ou datetime en `date32` ou `timestamp` (lue comme une date par Trino et Spark) ; `ACCESS=READONLY`) ; `S3` (`s3://bucket/préfixe`, `ENDPOINT=`, `REGION=`, `ACCESSKEY=`/`SECRETKEY=` par `${secret:…}`, ou la chaîne d'identifiants AWS du pod) ; `ICEBERG` (catalogue du locataire, façade REST de graal-api, jeton de run, ADR 0029) ; `POSTGRES` / `JDBC` (`jdbc:postgresql://` seulement ; `PASSWORD="${secret:<nom>}"` obligatoire) |

## Hors liste (code 3)

PROC statistiques et graphiques (REG, LOGISTIC, GLM, MIXED, GENMOD, SURVEY*, UNIVARIATE, CORR, TTEST, ANOVA,
NPAR1WAY, PHREG, LIFETEST, ARIMA, SGSCATTER, SGPANEL, G*), FCMP, DS2, IML, LUA, HTTP, CATALOG, COMPARE,
STANDARD, RANK, PRINTTO, OPTIONS, CAS ; `PICTURE`, `CNTLIN=`, `MULTILABEL` ; objets `HASH`, `MODIFY`,
`LINK`/`GOTO`, étiquettes, `%GOTO`, `%SYSEXEC`, `%WINDOW`, `X`, `SYSTASK`, `FILENAME … PIPE|URL|EMAIL|S3` ;
ODS `OUTPUT`, `SELECT`/`EXCLUDE`, `PDF`, `RTF`, `POWERPOINT`, ODS vers `s3://` (écrire dans le répertoire du run : graal publie) ; PROC SGPLOT `HISTOGRAM DENSITY REG LOESS VBOX HBOX BUBBLE HEATMAP…` et `BY` ; PROC IMPORT `DBMS=ACCESS|XLS|JMP|SPSS…` ; `LIBNAME` ORACLE, ODBC, SQLSVR,
TERADATA, DB2, MYSQL, HADOOP, SPARK, CAS, XLSX ; `PROC SQL CONNECT TO` (passage direct) et options de table
dans PROC SQL ; `INPUT @'texte'`, `#n` ; `LIBNAME` concaténant des chemins ; `PROC MEANS WEIGHT`, `TYPES`, `WAYS` ;
`PROC FREQ` tests statistiques (`CHISQ`…), `OUTPCT`, `SPARSE` ; `PROC REPORT` `WINDOWS`, `LINE`, `COMPUTE … _PAGE_`,
`CALL DEFINE` autre que STYLE, empilement `var,stat`, ACROSS dans un rapport détaillé ou à plusieurs niveaux, PCTN/PCTSUM sous
ACROSS, `FREQ`, `WEIGHT`, `NOZERO`, `PRELOADFMT`, `EXCLUSIVE`, `MLF` ; `PROC TABULATE` dénominateurs `PCTN<…>`,
`PRINTMISS`, `CONDENSE`, `REPPCT*`/`PAGEPCT*`, centiles, `CLASS / MLF PRELOADFMT EXCLUSIVE`, `FREQ`, `WEIGHT`,
`CLASSDATA=` ; options système inconnues ; toute fonction,
tout format, tout informat absent des listes ci-dessus.

## Écarts connus et assumés

- Les nombres aléatoires (`RAND`, `RANUNI`) ne reproduisent pas la suite de SAS.
- Les valeurs manquantes spéciales `.A`–`.Z` sont lues comme `.`.
- Un programme dont le comportement dépend de l'ordre des lignes rendu par un `SELECT` SQL sans `ORDER BY`
  peut différer (SAS ne le garantit pas non plus).
- Le listing (`/workspace/out/listing.txt`, recopié dans le journal) a la forme d'un listing SAS, pas sa mise
  en page : le banc compare les **tables**, jamais le texte du listing.
