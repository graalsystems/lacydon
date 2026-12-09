/* graal-corpus
   exit: 0
   tables: WORK.T
   log: ODS HTML : 
   log: ODS EXCEL : 
   log: ODS CSV : 
   log: Graphique (VBAR)
   construct: ODS HTML/HTML5, ODS EXCEL (OPTIONS(SHEET_NAME= SHEET_INTERVAL=)), ODS CSV/CSVALL, ODS TEXT, ODS LISTING CLOSE, PROC SGPLOT (VBAR, SERIES)
*/
data t; input region $ mois ventes; datalines;
nord 1 10
sud 1 22
nord 2 18
sud 2 9
;
run;
title 'Ventes';
ods html5 file='rapports/ventes.html';
ods excel file='rapports/ventes.xlsx' options(sheet_name='Ventes' sheet_interval='proc');
ods csvall file='rapports/ventes.csv';
ods text='Synthèse';
proc print data=t noobs; run;
proc sgplot data=t; vbar region / response=ventes stat=sum group=mois groupdisplay=cluster datalabel; yaxis grid label='Ventes'; run;
ods listing close;  /* la suite ne va plus au journal, seulement aux fichiers */
proc sgplot data=t; series x=mois y=ventes / group=region markers; run;
ods _all_ close;
