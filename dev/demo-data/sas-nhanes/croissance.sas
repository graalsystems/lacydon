/* Body mass of 2-19 year olds, NHANES 2017-2018 (CDC, public domain), through the official CDC program
   (cdc-source-code.sas, unchanged). Project files: DEMO_J.xpt, BMX_J.xpt, CDCref_d.csv,
   cdc-source-code.sas. */
options nocenter;
libname nhanes '.' access=readonly;

proc import datafile='CDCref_d.csv' out=work.cdcref_d dbms=csv replace; getnames=yes; run;
libname refdir (work);

proc sort data=nhanes.demo_j(keep=seqn riagendr ridexagm ridageyr) out=demo; by seqn; run;
proc sort data=nhanes.bmx_j(keep=seqn bmxwt bmxht bmxbmi) out=bmx; by seqn; run;

data mydata;
  merge demo(in=d) bmx(in=b);
  by seqn;
  if d and b and 2 <= ridageyr <= 19 and ridexagm >= 24;
  sex = riagendr;          /* 1 = boy, 2 = girl, CDC coding */
  agemos = ridexagm + 0.5; /* age in completed months -> middle of the month, CDC recommendation */
  height = bmxht;
  weight = bmxwt;
  bmi = bmxbmi;
  headcir = .;
  keep seqn sex agemos height weight bmi headcir;
run;

%include 'cdc-source-code.sas';

proc format;
  value sexf 1 = 'Boys' 2 = 'Girls';
  value $classe 'insuffisance' = '1 Underweight' 'normal' = '2 Normal' 'surpoids' = '3 Overweight'
                'obesite' = '4 Obesity' 'obesite_severe' = '5 Severe obesity';
run;

data corpulence;
  set _cdcdata;
  where bmiz > . and _bivbmi = 0;
  length classe $ 16 tranche $ 9;
  if bmipct < 5 then classe = 'insuffisance';
  else if bmipct < 85 then classe = 'normal';
  else if bmipct < 95 then classe = 'surpoids';
  else if bmi >= bmi120 then classe = 'obesite_severe';
  else classe = 'obesite';
  if agemos < 72 then tranche = '2-5 yrs';
  else if agemos < 144 then tranche = '6-11 yrs';
  else tranche = '12-19 yrs';
  format sex sexf.;
run;

proc freq data=corpulence order=formatted;
  tables sex*classe / nocol nopercent;
  format classe $classe.;
run;

proc means data=corpulence n mean std min max maxdec=2;
  class tranche sex;
  var bmiz bmipct;
run;

proc sql;
  create table synthese as
  select tranche, sex, count(*) as enfants,
         mean(classe in ('obesite', 'obesite_severe')) * 100 as pct_obesite format=5.1,
         mean(bmiz) as bmiz_moyen format=6.3
  from corpulence
  group by tranche, sex
  order by tranche, sex;
quit;

proc print data=synthese noobs; run;

/* Results: the tenant's Iceberg catalog in graal; a local directory otherwise ("local" parameter). */
%macro sortie;
  %if %upcase(&sysparm) = LOCAL %then %do; libname sortie 'sortie'; %end;
  %else %do; libname sortie iceberg; %end;
%mend sortie;
%sortie
data sortie.nhanes_corpulence; set corpulence; run;
data sortie.nhanes_synthese; set synthese; run;
