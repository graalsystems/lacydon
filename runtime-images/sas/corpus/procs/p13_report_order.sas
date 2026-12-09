/* graal-corpus
   exit: 0
   tables: WORK.DET, WORK.DET2
   construct: PROC REPORT, DEFINE ORDER DISPLAY, DESCENDING, ORDER=DATA, NOPRINT, PCTSUM, PCTN, N, groupe d'en-têtes, WHERE, MISSING, BREAK AFTER (rapport détaillé), RBREAK
*/
/* Sorties calculées à la main :
   DET : WHERE anc ne 2 retire Gael ; Fabien (service manquant) est exclu sans MISSING. Reste 5 salariés,
   total des salaires 14500. ORDER=FORMATTED DESCENDING : RH > Info > Compta ; dans un service, l'ordre des
   données. part = PCTSUM en proportion : 2800/14500, 3000/14500… ; anc (NOPRINT) sommée aux ruptures.
   DET2 : MISSING garde Fabien ; ORDER=DATA : Info, Compta, RH, puis le service vide. pa = PCTN de anc
   (6 valeurs non manquantes : 1/6, Denis 0) ; PCTN seul = 1/7 par observation ; RBREAK : 25, 1, 1. */
data emp;
  input service $ nom $ salaire anc;
  datalines;
Info Alice 3000 5
Compta Bruno 2500 3
Info Chloe 3500 8
RH Denis 2800 .
Compta Emma 2700 6
. Fabien 2000 1
Info Gael 3200 2
;
run;
proc report data=emp nowd out=det;
  where anc ne 2;
  column ('--Équipe--' service nom) salaire salaire=part anc;
  define service / order descending 'Service';
  define nom / display;
  define salaire / analysis sum format=comma8.;
  define part / pctsum format=percent8.1 'Part';
  define anc / analysis noprint;
  break after service / summarize suppress;
run;
proc report data=emp nowd missing out=det2;
  column service nom anc anc=pa pctn;
  define service / order order=data;
  define nom / display;
  define pa / pctn;
  rbreak after / summarize;
run;
