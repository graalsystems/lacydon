/* 05 — Export: the indicators go to the lake (tenant's Iceberg catalog) when SORTIE=iceberg, otherwise into
   the run directory; the raw indicators workbook is always produced. */
%log_step(05 export - output &output)

proc export data=mensuel outfile="indicateurs_&year..xlsx" dbms=xlsx replace;
  sheet='Mensuel';
run;
proc export data=thermo outfile="indicateurs_&year..xlsx" dbms=xlsx replace;
  sheet='Thermosensibilite';
run;

%macro exporter;
  %if %upcase(&output) = ICEBERG %then %do;
    libname lac iceberg;
  %end;
  %else %do;
    libname lac 'lac';
  %end;
  data lac.bilan_synthese_&year;   set synthese; run;
  data lac.bilan_mensuel_&year;    set mensuel;  run;
  data lac.bilan_thermo_&year;     set thermo;   run;
  data lac.bilan_jour_region_&year; set jour_region; run;
%mend exporter;
%exporter
