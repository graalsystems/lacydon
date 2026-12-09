/* 05 — Export : les indicateurs vont au lac (catalogue Iceberg du locataire) quand SORTIE=iceberg, sinon dans
   le répertoire du run ; le classeur des indicateurs bruts est toujours produit. */
%log_etape(05 export - sortie &sortie)

proc export data=mensuel outfile="indicateurs_&annee..xlsx" dbms=xlsx replace;
  sheet='Mensuel';
run;
proc export data=thermo outfile="indicateurs_&annee..xlsx" dbms=xlsx replace;
  sheet='Thermosensibilite';
run;

%macro exporter;
  %if %upcase(&sortie) = ICEBERG %then %do;
    libname lac iceberg;
  %end;
  %else %do;
    libname lac 'lac';
  %end;
  data lac.bilan_synthese_&annee;   set synthese; run;
  data lac.bilan_mensuel_&annee;    set mensuel;  run;
  data lac.bilan_thermo_&annee;     set thermo;   run;
  data lac.bilan_jour_region_&annee; set jour_region; run;
%mend exporter;
%exporter
