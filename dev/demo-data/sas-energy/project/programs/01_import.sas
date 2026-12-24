/* 01 — Import: project reference data and ODRÉ extracts (semicolon CSV, header, UTF-8). */
%log_step(01 import - reference data and &year data from &datadir)

/* The regions reference data is an Excel workbook maintained by the business. */
proc import datafile='reference/regions.xlsx' out=ref_regions dbms=xlsx replace;
  sheet='Regions';
  getnames=yes;
run;

/* The temperature classes are a parameter table: it becomes a format (formats.sas). */
proc import datafile='reference/temperature_classes.csv' out=ctl_temp dbms=csv replace;
  getnames=yes;
run;
%include 'formats/formats.sas';

/* Regional éCO2mix, 30-minute step (MW): PROC IMPORT recognizes the ISO date. */
proc import datafile="&datadir/eco2mix_&year..csv" out=eco_brut dbms=dlm replace;
  delimiter=';';
  getnames=yes;
run;

/* Daily temperatures: explicit read (INFILE/INPUT), ISO 8601 dates. */
data temperatures;
  infile "&datadir/temperatures_&year..csv" dsd dlm=';' firstobs=2 truncover encoding='utf-8';
  length id $ 40 region $ 40;
  input id $ jour :yymmdd10. code_insee_region region $ tmin tmax tmoy;
  format jour date9.;
  drop id;
run;

%quality_check(table=eco_brut, key=code_insee_region date heure,
                  vars=consommation thermique nucleaire eolien solaire hydraulique bioenergies)
%quality_check(table=temperatures, key=code_insee_region jour, vars=tmin tmax tmoy)
