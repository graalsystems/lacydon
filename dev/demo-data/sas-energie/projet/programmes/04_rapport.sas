/* 04 — Rapports : un document HTML (tableaux et graphiques) et un classeur Excel (une feuille par procédure). */
%log_etape(04 rapports HTML et Excel)

ods html file="rapport_bilan_&annee..html" title="Bilan électrique régional &annee";
ods excel file="bilan_&annee..xlsx" options(sheet_interval='proc' sheet_name='Synthèse');

title1 "Bilan électrique régional &annee";
footnote1 "Source : RTE éCO2mix régional consolidé et définitif ; températures Weathernews France (ODRÉ, Licence Ouverte v2.0).";

ods text="Consommation, production par filière, part renouvelable et sensibilité à la température des 12 régions de France métropolitaine continentale.";

title2 "Synthèse annuelle par zone et région";
proc report data=synthese nowd;
  column zone libelle conso_twh production_twh solde_twh part_enr pointe_mw;
  define zone / group 'Zone';
  define libelle / group 'Région';
  define conso_twh / analysis sum format=8.2 'Consommation (TWh)';
  define production_twh / analysis sum format=8.2 'Production (TWh)';
  define solde_twh / analysis sum format=8.2 'Solde (TWh)';
  define part_enr / analysis mean format=percent8.1 'Part renouvelable';
  define pointe_mw / analysis max format=comma10.0 'Pointe (MW)';
  break after zone / summarize;
  rbreak after / summarize;
run;

ods excel options(sheet_name='Saisons');
title2 "Consommation par zone et saison (GWh)";
proc tabulate data=jour_region format=comma12.1 order=formatted;
  class zone saison;
  var conso_gwh;
  table zone all='France continentale', (saison='' all='Année')*conso_gwh=''*sum='' / box='Zone';
  format saison $saison.;
run;

ods excel options(sheet_name='Mix');
title2 "Production nationale par filière (TWh)";
proc sgplot data=mix;
  vbar libelle_filiere / response=twh stat=sum datalabel categoryorder=respdesc;
  xaxis label='Filière';
  yaxis label='TWh' grid;
run;

ods excel options(sheet_name='Focus');
title2 "&nom_focus : consommation mensuelle (GWh) et température";
proc sgplot data=mensuel(where=(code_insee_region = &region_focus));
  vline mois / response=conso_gwh stat=sum markers datalabel;
  xaxis label='Mois';
  yaxis label='GWh' grid;
run;
title2 "&nom_focus : consommation journalière selon la température (jours ouvrés et week-ends)";
proc sgplot data=focus;
  scatter x=tmoy y=conso_gwh / group=ouvre;
  xaxis label='Température moyenne (°C)';
  yaxis label='GWh par jour' grid;
run;
title2 "&nom_focus : jours par classe de température";
proc freq data=focus;
  tables classe_temp / nocum;
run;

ods excel options(sheet_name='Thermosensibilité');
title2 "Thermosensibilité hivernale (jours ouvrés sous 15 °C)";
proc print data=thermo noobs label;
  var libelle zone jours pente conso_moy;
run;

ods excel options(sheet_name='Qualité');
title2 "Contrôles qualité des données importées";
proc print data=qualite_eco_brut noobs; run;
proc print data=qualite_temperatures noobs; run;

ods _all_ close;
ods listing;
title;
footnote;
