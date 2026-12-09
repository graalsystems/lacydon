/* graal-corpus
   exit: 0
   tables: WORK.TOT
   construct: BY, FIRST., LAST.
*/
data ventes;
  input region $ mois montant;
  datalines;
Est 1 10
Est 2 20
Nord 1 5
Ouest 1 7
Ouest 2 3
Ouest 3 1
;
run;
data tot;
  set ventes;
  by region;
  if first.region then total = 0;
  total + montant;
  n + 1;
  if first.region then n = 1;
  if last.region then output;
  keep region total n;
run;
