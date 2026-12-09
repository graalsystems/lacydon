/* 01 — Import : référentiels du projet et extraits ODRÉ (CSV au point-virgule, en-tête, UTF-8). */
%log_etape(01 import - référentiels et données &annee depuis &donnees)

/* Le référentiel des régions est un classeur Excel tenu par le métier. */
proc import datafile='referentiels/regions.xlsx' out=ref_regions dbms=xlsx replace;
  sheet='Regions';
  getnames=yes;
run;

/* Les classes de température sont une table de paramétrage : elle devient un format (formats.sas). */
proc import datafile='referentiels/classes_temperature.csv' out=ctl_temp dbms=csv replace;
  getnames=yes;
run;
%include 'formats/formats.sas';

/* éCO2mix régional, pas de 30 minutes (MW) : PROC IMPORT reconnaît la date ISO. */
proc import datafile="&donnees/eco2mix_&annee..csv" out=eco_brut dbms=dlm replace;
  delimiter=';';
  getnames=yes;
run;

/* Températures quotidiennes : lecture explicite (INFILE/INPUT), dates ISO 8601. */
data temperatures;
  infile "&donnees/temperatures_&annee..csv" dsd dlm=';' firstobs=2 truncover encoding='utf-8';
  length id $ 40 region $ 40;
  input id $ jour :yymmdd10. code_insee_region region $ tmin tmax tmoy;
  format jour date9.;
  drop id;
run;

%controle_qualite(table=eco_brut, cle=code_insee_region date heure,
                  vars=consommation thermique nucleaire eolien solaire hydraulique bioenergies)
%controle_qualite(table=temperatures, cle=code_insee_region jour, vars=tmin tmax tmoy)
