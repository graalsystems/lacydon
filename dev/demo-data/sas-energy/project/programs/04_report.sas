/* 04 — Reports: an HTML document (tables and charts) and an Excel workbook (one sheet per procedure). */
%log_step(04 HTML and Excel reports)

ods html file="rapport_bilan_&year..html" title="Regional electricity balance &year";
ods excel file="bilan_&year..xlsx" options(sheet_interval='proc' sheet_name='Summary');

title1 "Regional electricity balance &year";
footnote1 "Source: RTE éCO2mix regional consolidated and definitive; Weathernews France temperatures (ODRÉ, Licence Ouverte v2.0).";

ods text="Consumption, production by source, renewable share and temperature sensitivity of the 12 regions of continental metropolitan France.";

title2 "Annual summary by zone and region";
proc report data=synthese nowd;
  column zone libelle conso_twh production_twh solde_twh part_enr pointe_mw;
  define zone / group 'Zone';
  define libelle / group 'Region';
  define conso_twh / analysis sum format=8.2 'Consommation (TWh)';
  define production_twh / analysis sum format=8.2 'Production (TWh)';
  define solde_twh / analysis sum format=8.2 'Solde (TWh)';
  define part_enr / analysis mean format=percent8.1 'Part renouvelable';
  define pointe_mw / analysis max format=comma10.0 'Pointe (MW)';
  break after zone / summarize;
  rbreak after / summarize;
run;

ods excel options(sheet_name='Saisons');
title2 "Consumption by zone and season (GWh)";
proc tabulate data=jour_region format=comma12.1 order=formatted;
  class zone saison;
  var conso_gwh;
  table zone all='Continental France', (saison='' all='Year')*conso_gwh=''*sum='' / box='Zone';
  format saison $saison.;
run;

ods excel options(sheet_name='Mix');
title2 "National production by source (TWh)";
proc sgplot data=mix;
  vbar libelle_filiere / response=twh stat=sum datalabel categoryorder=respdesc;
  xaxis label='Source';
  yaxis label='TWh' grid;
run;

ods excel options(sheet_name='Focus');
title2 "&nom_focus: monthly consumption (GWh) and temperature";
proc sgplot data=mensuel(where=(code_insee_region = &region_focus));
  vline mois / response=conso_gwh stat=sum markers datalabel;
  xaxis label='Mois';
  yaxis label='GWh' grid;
run;
title2 "&nom_focus: daily consumption against temperature (working days and weekends)";
proc sgplot data=focus;
  scatter x=tmoy y=conso_gwh / group=ouvre;
  xaxis label='Average temperature (°C)';
  yaxis label='GWh per day' grid;
run;
title2 "&nom_focus: days by temperature class";
proc freq data=focus;
  tables classe_temp / nocum;
run;

ods excel options(sheet_name='Thermal sensitivity');
title2 "Winter thermal sensitivity (working days below 15 °C)";
proc print data=thermo noobs label;
  var libelle zone jours pente conso_moy;
run;

ods excel options(sheet_name='Quality');
title2 "Quality checks of the imported data";
proc print data=qualite_eco_brut noobs; run;
proc print data=qualite_temperatures noobs; run;

ods _all_ close;
ods listing;
title;
footnote;
