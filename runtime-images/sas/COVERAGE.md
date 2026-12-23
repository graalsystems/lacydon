# graal-sas — the published list

graal-sas runs a **published subset** of the SAS language, without a SAS license ([ADR 0052](../../docs/adr/0052-sas-programs-without-a-license.md)).
SAS is a trademark of SAS Institute Inc. What is not in this list **fails**: `ERROR: … is not supported
by graal-sas`, exit code **3**. Nothing is silently ignored.

Each "supported" line is covered by at least one program of the corpus (`corpus/`), with expected
outputs, replayed at each image build:

```
cd runtime-images/sas && PYTHONPATH=. python3 -m graal_sas.conformance corpus
```

Measurement of 2026-10-19: **131 conforming programs out of 131** (datastep 42, procs 21, sql 11, macro 11,
libraries 3, constructs outside the list 31 → code 3, errors 12 → code 2). SAS Institute's public corpus
(`sassoftware/sas-code-examples`, 51 programs, `bench/corpus_public.py`, substitute SASHELP):
**26 executed without ERROR, 19 refused for an explicit construct outside the list (code 3), 6 in ERROR**, including 4
programs whose header comment is badly closed, 1 macOS alias (binary file) and 1 typo
(`by Age desending`) — 0 engine failure (replayed on 2026-10-19: same breakdown).

**Real project** (2026-10-19): the CDC's official program for the 2000 growth charts
(`cdc-source-code.sas`, 2022 revision, public domain, **unchanged**) called by `%INCLUDE` on the 2,882 children
aged 2 to 19 of NHANES 2017-2018 (`DEMO_J.xpt`, `BMX_J.xpt`, CDC, public domain): 0 ERROR, 0 WARNING;
the 11,288 `bmiz`, `bmipct`, `haz`, `waz` values are equal (difference 0) to an independent LMS calculation written in
Python from the published method. It required implicit arrays (`DO OVER`), `UPDATE`, library
concatenation and an SQL condition treated as a number. Scenario: [`dev/demo-data/sas-nhanes/`](../../dev/demo-data/sas-nhanes/).

**Multi-file project** (2026-10-19): "regional electricity balance" ([`dev/demo-data/sas-energy/`](../../dev/demo-data/sas-energy/)),
five programs, autocall macros, Excel reference data, CSV parameter table → formats (`CNTLIN=`), parameters
through environment variables, ODS HTML report (PROC REPORT, TABULATE, SGPLOT) and Excel workbooks, tables in the lake,
on the real ODRÉ 2024 data (210,816 half-hours): 62 steps, 0 ERROR, 20.5 s on 1 vCPU / 2 GiB.

## Projects, parameters, outputs

| What | How |
|---|---|
| Multi-file project | `graal-sas run <program> --project-zip <archive.zip>` (protected extraction) or `--project-git https://… [--git-revision --git-subdir --git-user]` (dulwich; password `GRAAL_GIT_PASSWORD`); the working directory is the project root, a relative path (`%INCLUDE`, `LIBNAME`, `SASAUTOS`, `PROC IMPORT`) resolves there |
| Parameters | environment variables (those of the job in graal): `%SYSGET`, `SYSGET()`, `ENVLEN()`; `&SYSPARM` = job and run parameters |
| Outputs | `--out` (listing, `status.json`, ODS files, exports, tables of a relative LIBNAME); `--publish s3://bucket/prefix` copies them at the end (success or failure); `GRAAL_RUN_RESULTS` lists them (`outputs`: `kind`, `name`, `bytes`, `uri`) |

## Exit codes

| Code | Meaning | Kubernetes Job |
|---|---|---|
| 0 | no ERROR (WARNINGs are possible) | `Complete` |
| 1 | engine failure (untranslated exception) | `Failed`; retries (`max_retries`) apply |
| 2 | at least one ERROR from the program; the following steps do not run | `Failed`, without retry (`podFailurePolicy`) |
| 3 | construct outside this list | `Failed`, without retry |

## Support

| Family | Constructs |
|---|---|
| Global | `DATA`, `PROC`, `RUN`, `QUIT`, `RUN CANCEL`, `ENDSAS`, `TITLE1-10`, `FOOTNOTE1-10`, `LIBNAME` (see below, `CLEAR`, `LIST`), `FILENAME` (file, `TEMP`, `CLEAR`), `OPTIONS` (no effect on data: `NOCENTER`, `LS=`, `MPRINT`…, and `OBS=`, `FIRSTOBS=`, `MISSING=`, `YEARCUTOFF=`), `ODS LISTING [CLOSE]`, `ODS _ALL_ CLOSE`, `ODS HTML|HTML5 FILE=|BODY= [PATH= TITLE=]` (standalone document, tables, SVG charts, titles and footnotes), `ODS EXCEL FILE= [OPTIONS(SHEET_NAME= SHEET_INTERVAL=TABLE|PROC|NONE|NOW)]` (xlsx, numbers rendered as numbers), `ODS CSV|CSVALL FILE=`, `ODS TEXT=`, `ODS NOPROCTITLE`, `ODS GRAPHICS ON/OFF`, `OPTIONS SASAUTOS=(…) APPEND=/INSERT=(SASAUTOS=…) MAUTOSOURCE` (autocall macros: `<name>.sas`), `/* */` and `* … ;` comments, `%INCLUDE` |
| Macro | `%LET`, `&var`, `&var.`, `&&var&n`, `&=var`, `%PUT` (`_ALL_`, `_USER_`, `_GLOBAL_`, `_LOCAL_`, `_AUTOMATIC_`), `%MACRO`/`%MEND` (positional and keyword parameters, `PARMBUFF`, `MINOPERATOR`), `%nom(…)` call, `%IF %THEN %ELSE` (macros and open code), `%DO` (block, iterative `%TO %BY`, `%WHILE`, `%UNTIL`), `%GLOBAL`, `%LOCAL`, `%SYMDEL`, `%RETURN`, `%ABORT`, `%EVAL`, `%SYSEVALF`, `%STR`, `%NRSTR`, `%QUOTE`, `%BQUOTE`, `%NRBQUOTE`, `%SUPERQ`, `%UNQUOTE`, `%UPCASE`, `%LOWCASE`, `%SUBSTR`, `%SCAN`, `%INDEX`, `%LENGTH`, `%CMPRES`, `%LEFT`, `%TRIM`, `%VERIFY`, `%SYMEXIST`, `%SYMGLOBL`, `%SYMLOCAL`, `%SYSGET`, `%DATATYP`, `%SYSFUNC`/`%QSYSFUNC` (DATA step functions, `SYSGET`, `ENVLEN`, `EXIST`, `FILEEXIST`, `OPEN`/`ATTRN`/`VARNUM`/`CLOSE`, `PATHNAME`, `GETOPTION`), `CALL SYMPUT`/`SYMPUTX` (visible at the next step, including in the middle of a macro), `SYMGET`, `CALL EXECUTE`, automatic variables (`SYSDATE9`, `SYSDAY`, `SYSLAST`, `SYSERR`, `SQLOBS`, `SYSPARM` = job parameters…) |
| DATA step | `SET` (several tables, `IN=`, `END=`, `NOBS=`, `POINT=`), `MERGE` (with `BY` = true SAS one-to-many merge, without `BY` = one-to-one), `UPDATE` (master and transaction, `BY`, `UPDATEMODE=MISSINGCHECK|NOMISSINGCHECK`, `IN=`, `END=`), `BY` (`DESCENDING`, `NOTSORTED`, `FIRST.`/`LAST.`, sort check), `SET … BY` interleaving, `INPUT` (list, `$`, columns `a-b`, formatted `w.d` `date9.` `$20.`, modified `:` `&`, pointers `@n` `+n` `/`, `@`, `@@`, groups `(x1-x3)(3.)`), `INFILE` (file, fileref, `DATALINES`; `DLM=`, `DSD`, `FIRSTOBS=`, `OBS=`, `MISSOVER`, `TRUNCOVER`, `FLOWOVER`, `STOPOVER`, `END=`, `ENCODING=`), `DATALINES`/`CARDS` (and `4`), assignment, sum statement, `IF … THEN … ELSE`, subsetting `IF`, `WHERE` (and `WHERE ALSO`, `BETWEEN`, `CONTAINS`, `LIKE`, `IS MISSING`), `DO` (block, iterative, list, `WHILE`, `UNTIL`), `LEAVE`, `CONTINUE`, `SELECT`/`WHEN`/`OTHERWISE`, `ARRAY` (dimension, `*`, bounds, multidimensional, `$`, `_TEMPORARY_`, initial values, `_NUMERIC_`/`_CHARACTER_`; implicit arrays without dimension, index `_I_` or named `ARRAY a(i) …`, `DO OVER`), `RETAIN`, `OUTPUT` (to one or several tables), `DELETE`, `RETURN`, `STOP`, `ABORT`, `LENGTH`, `FORMAT`, `INFORMAT`, `LABEL`, `ATTRIB`, `KEEP`, `DROP`, `RENAME`, `PUT`/`PUTLOG` (list, formatted, `var=`, `_ALL_`, `_INFILE_`, pointers), `FILE` (`LOG`, `PRINT`, file, `DSD`, `DLM=`, `MOD`), `ERROR`, `CALL MISSING`, `CALL STREAMINIT`, `_N_`, `_ERROR_`, `_INFILE_`, `SUBSTR` on the left side, data set options `KEEP=`, `DROP=`, `RENAME=`, `WHERE=`, `FIRSTOBS=`, `OBS=`, `IN=`, `LABEL=` |
| Semantics | numeric missing `.` (smaller than any number), propagation in calculations, division by zero → missing; fixed-length character (length at first definition, 8 by default with `$` input, trailing blanks rendered in concatenation, `LENGTHC`); implicit numeric ↔ character conversions (BEST12., BESTw. on assignment); variables reset to missing at the top of each iteration unless retained; implicit OUTPUT; stop at end of file; detection of a loop with no read |
| Functions (≈ 130) | character: `SUBSTR`, `SUBSTRN`, `SCAN`, `COUNTW`, `UPCASE`, `LOWCASE`, `PROPCASE`, `TRIM`, `TRIMN`, `STRIP`, `LEFT`, `RIGHT`, `COMPRESS` (modifiers), `COMPBL`, `INDEX`, `INDEXC`, `INDEXW`, `FIND`, `FINDC`, `TRANWRD`, `TRANSTRN`, `TRANSLATE`, `CAT`, `CATS`, `CATT`, `CATX`, `LENGTH`, `LENGTHN`, `LENGTHC`, `LENGTHM`, `REPEAT`, `REVERSE`, `QUOTE`, `DEQUOTE`, `VERIFY`, `CHAR`, `FIRST`, `BYTE`, `RANK`, `COUNT`, `COUNTC`, `ANY*`/`NOT*`, `PRXMATCH`, `PRXCHANGE`, `COALESCEC`, `IFC`; numeric: `ABS`, `CEIL`, `FLOOR`, `INT`, `ROUND`, `MOD`, `SQRT`, `EXP`, `LOG`, `LOG10`, `LOG2`, `SIGN`, `SUM`, `MEAN`, `MEDIAN`, `STD`, `VAR`, `N`, `NMISS`, `CMISS`, `MIN`, `MAX`, `RANGE`, `CSS`, `USS`, `CV`, `LARGEST`, `SMALLEST`, `COALESCE`, `IFN`, `FACT`, `COMB`, `PERM`, `PROBNORM`, `PROBIT`, `MISSING`, `RAND`, `RANUNI`, `RANNOR`; dates: `TODAY`, `DATE`, `DATETIME`, `TIME`, `MDY`, `YEAR`, `MONTH`, `DAY`, `QTR`, `WEEKDAY`, `DATEPART`, `TIMEPART`, `DHMS`, `HMS`, `HOUR`, `MINUTE`, `SECOND`, `INTCK` (discrete and continuous), `INTNX` (`B`, `M`, `E`, `S`), `YRDIF`, `DATDIF`; conversion: `PUT`, `PUTN`, `PUTC`, `INPUT`, `INPUTN`, `INPUTC`; `LAG`, `LAGn`, `DIF`, `DIFn`, `DIM`, `HBOUND`, `LBOUND`, `VNAME`, `SYMGET`, `SYSGET`, `ENVLEN`; lists `OF x1-x3`, `OF a[*]`, `OF _NUMERIC_` |
| Formats | `w.d`, `BESTw.`, `COMMAw.d`, `COMMAXw.d`, `DOLLARw.d`, `EUROw.d`, `PERCENTw.d`, `Zw.d`, `Ew.`, `$w.`, `$CHARw.`, `$UPCASEw.`, `$QUOTEw.`, `DATEw.`, `DDMMYYw.` / `MMDDYYw.` / `YYMMDDw.` (and separators `B C D N P S`), `MONYYw.`, `MONNAME`, `DOWNAME`, `WEEKDAY`, `YEAR`, `MONTH`, `DAY`, `QTR`, `YYQ`, `YYMM`, `WORDDATE`, `WEEKDATE`, `DATETIMEw.d`, `TIMEw.d`, `HHMMw.`, `TOD`, `E8601DA`, `IS8601DA`, `E8601DT`, `IS8601DT`, and `VALUE` user formats |
| Informats | `w.d`, `BEST`, `COMMA`, `COMMAX`, `DOLLAR`, `PERCENT`, `$w.`, `$CHARw.`, `$UPCASE`, `DATE`, `DDMMYY`, `MMDDYY`, `YYMMDD`, `E8601DA`, `ANYDTDTE`, `DATETIME`, `E8601DT`, `ANYDTDTM`, `TIME`, `MONYY`, and `INVALUE` |
| PROC SORT | `BY` (`DESCENDING`, `_ALL_`), `OUT=`, `NODUPKEY`, `NODUPRECS`/`NODUP`, `DUPOUT=`, `WHERE`, stable sort, missing first |
| PROC PRINT | `DATA=` (data set options), `VAR`, `ID`, `BY`, `SUM`, `NOOBS`, `LABEL`, `N`, `WHERE`, `FORMAT`, `LABEL`; the **first** N observations |
| PROC MEANS / SUMMARY | statistics `N NMISS MEAN STD VAR MIN MAX RANGE SUM MEDIAN P1…P99 Q1 Q3 QRANGE USS CSS CV STDERR MODE SKEWNESS KURTOSIS SUMWGT`, `CLASS` (`/ MISSING`, grouping by formatted value), `NWAY`, `_TYPE_`, `_FREQ_`, `BY`, `VAR`, `FREQ`, `OUTPUT OUT=` (`stat=`, `stat(var)=names`, `AUTONAME`, default `_STAT_` output), `MAXDEC=`, `NOPRINT`, `PCTLDEF=5` |
| PROC FREQ | `TABLES a b a*b (a b)*c / OUT= MISSING NOCUM NOPERCENT NOROW NOCOL NOFREQ LIST NOPRINT`, `ORDER=INTERNAL|FREQ|DATA|FORMATTED`, `WEIGHT`, `BY`, grouping by formatted value |
| PROC REPORT | `DATA=`, `OUT=` (one row per report line, `_BREAK_`, ACROSS columns `_Cn_`), `MISSING`; `COLUMN` (variables, alias `var=alias`, computed columns, `N` and `PCTN` alone, header groups `('Titre' a b)`, simple ACROSS `a,x` `a,(x y)` `x,a` `a`); `DEFINE` `GROUP ORDER ACROSS ANALYSIS DISPLAY COMPUTED`, statistics `SUM` (default) `MEAN N NMISS MIN MAX RANGE STD VAR MEDIAN PCTN PCTSUM` (PCTN and PCTSUM as a **proportion**), `FORMAT=`, label, `ORDER=INTERNAL|FORMATTED|DATA|FREQ` (default FORMATTED), `DESCENDING`, `NOPRINT`, `MISSING`; `BREAK BEFORE|AFTER var / SUMMARIZE`, `RBREAK BEFORE|AFTER / SUMMARIZE`; `COMPUTE col|BEFORE|AFTER [var] [/ CHARACTER LENGTH=]` … `ENDCOMP` (assignments, `IF THEN ELSE`, `DO … END`, DATA step expressions and functions, `var.stat`, alias, `_Cn_`, `_BREAK_`, retained temporary variables); `BY`, `WHERE`, `FORMAT`, `LABEL`. Summary report without DISPLAY or ORDER, otherwise detail report; observations with a missing GROUP/ORDER/ACROSS value excluded unless `MISSING`. Cosmetic options accepted without effect: `NOWD NOWINDOWS HEADLINE HEADSKIP SPLIT= SPACING= STYLE(…)=[…] WIDTH=`, `SKIP OL UL DOL DUL SUPPRESS`, `CALL DEFINE(…, 'STYLE', …)`. Rendering: stacked headers joined with " / " |
| PROC TABULATE | `DATA=`, `OUT=` (BY, CLASS, `_TYPE_`, `_PAGE_`, `_TABLE_`, `var_Sum`, `N`, `PctN_<type>`…), `MISSING`, `FORMAT=` (default 12.2), `ORDER=`; `CLASS` (`/ MISSING ORDER= DESCENDING`), `VAR`, `TABLE [page,] [row,] column`: `*`, concatenation, parentheses, `ALL`, `N NMISS SUM MEAN MIN MAX RANGE STD VAR MEDIAN PCTN PCTSUM ROWPCTN COLPCTN ROWPCTSUM COLPCTSUM` (as percentages, relative to the page, the row, the column), `F=fmt.`, labels `='…'`, `/ BOX= MISSTEXT= RTS=`; `KEYLABEL`; `BY`, `WHERE`, `FORMAT`, `LABEL`; `CLASSLEV`, `KEYWORD`, `STYLE=` without effect. Flattened rendering: one title column per position of the row dimension, column headers joined with " / ", one page = one table |
| PROC SQL (DuckDB) | `SELECT` (printing), `CREATE TABLE … AS`, `CREATE TABLE … LIKE`, `CREATE TABLE (columns)`, `CREATE VIEW` (materialized), `INSERT INTO … VALUES / SET / SELECT`, `UPDATE`, `DELETE`, `DROP TABLE`, `ALTER TABLE ADD/DROP`, `DESCRIBE TABLE`, `VALIDATE`, `RESET`, joins, subqueries, `GROUP BY`, `HAVING`, `ORDER BY` (missing first), `DISTINCT`, `UNION`/`EXCEPT`/`INTERSECT`, `OUTER UNION CORR`, `CASE`, `CALCULATED`, `CONTAINS`, `IS MISSING`, `EQ NE GT LT GE LE`, modifiers `FORMAT= LABEL= LENGTH= INFORMAT=`, `INTO :v`, `:v1 - :vN`, `:v1 -`, `SEPARATED BY`, `TRIMMED`, the **remerge** of an aggregate with ungrouped columns, the SAS semantics of missing (equal to itself, including in joins; smaller than everything), the SAS functions above, `OUTOBS=`, `NOPRINT`, `NUMBER`, a condition used as a value (`mean(x in (…))`, `sum(a > b)`, `(a = b) * 10`) is 1 or 0, never missing |
| PROC TRANSPOSE | `BY`, `ID`, `IDLABEL`, `VAR`, `PREFIX=`, `SUFFIX=`, `NAME=`, `LABEL=`, `LET`, `DELIMITER=` |
| PROC CONTENTS | `DATA=` (table or `lib._ALL_`), `OUT=`, `VARNUM`, `SHORT`, `NOPRINT` |
| PROC DATASETS | `LIB=`, `NOLIST`, `KILL`, `DELETE`, `SAVE`, `CHANGE`, `APPEND`, `MODIFY` + `RENAME` / `LABEL` / `FORMAT` / `INFORMAT` |
| PROC APPEND, DELETE | `BASE=`, `DATA=`, `FORCE`; `PROC DELETE DATA=` |
| PROC FORMAT | `VALUE`, `INVALUE`, ranges (`-`, `-<`, `<-`, `<-<`), lists, `LOW`, `HIGH`, `OTHER`, `.`, nested formats `[fmt.]`, `(DEFAULT=)`; `CNTLIN=` (`FMTNAME`, `START`, `END`, `LABEL`, `TYPE` N/C/I/J, `HLO` L/H/O, `SEXCL`, `EEXCL`, `DEFAULT`) |
| PROC SGPLOT | `VBAR`, `HBAR`, `VLINE`, `HLINE` (`RESPONSE=`, `STAT=SUM|MEAN|FREQ|PERCENT`, `GROUP=`, `GROUPDISPLAY=CLUSTER|STACK`, `DATALABEL` in the response's format, `CATEGORYORDER=RESPASC|RESPDESC`, `MARKERS`), `SERIES`, `SCATTER` (`X=`, `Y=`, `GROUP=`, `MARKERS`), `XAXIS`/`YAXIS` (`LABEL=`, `GRID`), `KEYLEGEND`, `WHERE`, `FORMAT`, `LABEL`. SVG drawing (ODS HTML), chart data in the listing and in ODS EXCEL |
| PROC IMPORT / EXPORT | `DBMS=CSV|TAB|DLM|XLSX|EXCEL` (XLSX: `SHEET=`, `RANGE='Sheet$A1:D20'`, numbers, dates and datetimes preserved; an existing workbook gets one more sheet), `DATAFILE=`/`FILE=`/`OUTFILE=`, `OUT=`/`DATA=`, `REPLACE`, `GETNAMES`, `DATAROW`, `DELIMITER`, `PUTNAMES`; guessed types (number, `COMMA`, ISO dates, `MMDDYY`, `DATE9`) |
| Libraries | WORK; concatenation of assigned libraries (`LIBNAME x (a b)`: read from the first that has the table, write to the first); directory (`BASE`, `V9`, `PARQUET`: reads `.sas7bdat`, `.xpt`, Parquet; writes Parquet with lengths, formats and labels, a variable with a date or datetime format as `date32` or `timestamp` (read as a date by Trino and Spark); `ACCESS=READONLY`); `S3` (`s3://bucket/prefix`, `ENDPOINT=`, `REGION=`, `ACCESSKEY=`/`SECRETKEY=` through `${secret:…}`, or the pod's AWS credential chain); `ICEBERG` (tenant catalog, graal-api REST facade, run token, ADR 0029); `POSTGRES` / `JDBC` (`jdbc:postgresql://` only; `PASSWORD="${secret:<name>}"` mandatory) |

## Outside the list (code 3)

Statistical and graphics PROCs (REG, LOGISTIC, GLM, MIXED, GENMOD, SURVEY*, UNIVARIATE, CORR, TTEST, ANOVA,
NPAR1WAY, PHREG, LIFETEST, ARIMA, SGSCATTER, SGPANEL, G*), FCMP, DS2, IML, LUA, HTTP, CATALOG, COMPARE,
STANDARD, RANK, PRINTTO, OPTIONS, CAS; `PICTURE`, `CNTLIN=`, `MULTILABEL`; `HASH` objects, `MODIFY`,
`LINK`/`GOTO`, labels, `%GOTO`, `%SYSEXEC`, `%WINDOW`, `X`, `SYSTASK`, `FILENAME … PIPE|URL|EMAIL|S3`;
ODS `OUTPUT`, `SELECT`/`EXCLUDE`, `PDF`, `RTF`, `POWERPOINT`, ODS to `s3://` (write to the run directory: graal publishes); PROC SGPLOT `HISTOGRAM DENSITY REG LOESS VBOX HBOX BUBBLE HEATMAP…` and `BY`; PROC IMPORT `DBMS=ACCESS|XLS|JMP|SPSS…`; `LIBNAME` ORACLE, ODBC, SQLSVR,
TERADATA, DB2, MYSQL, HADOOP, SPARK, CAS, XLSX; `PROC SQL CONNECT TO` (pass-through) and data set options
in PROC SQL; `INPUT @'text'`, `#n`; `LIBNAME` concatenating paths; `PROC MEANS WEIGHT`, `TYPES`, `WAYS`;
`PROC FREQ` statistical tests (`CHISQ`…), `OUTPCT`, `SPARSE`; `PROC REPORT` `WINDOWS`, `LINE`, `COMPUTE … _PAGE_`,
`CALL DEFINE` other than STYLE, `var,stat` stacking, ACROSS in a detail report or with several levels, PCTN/PCTSUM under
ACROSS, `FREQ`, `WEIGHT`, `NOZERO`, `PRELOADFMT`, `EXCLUSIVE`, `MLF`; `PROC TABULATE` `PCTN<…>` denominators,
`PRINTMISS`, `CONDENSE`, `REPPCT*`/`PAGEPCT*`, percentiles, `CLASS / MLF PRELOADFMT EXCLUSIVE`, `FREQ`, `WEIGHT`,
`CLASSDATA=`; unknown system options; any function,
any format, any informat absent from the lists above.

## Known and accepted departures

- Random numbers (`RAND`, `RANUNI`) do not reproduce the SAS sequence.
- The special missing values `.A`–`.Z` are read as `.`.
- A program whose behavior depends on the row order returned by an SQL `SELECT` without `ORDER BY`
  may differ (SAS does not guarantee it either).
- The listing (`/workspace/out/listing.txt`, copied into the log) has the shape of a SAS listing, not its
  layout: the bench compares the **tables**, never the listing text.
