/* graal-corpus
   exit: 0
   log: 3 observations ont été lues dans la table WORK.D
   log: Total des ventes
   construct: PROC PRINT, VAR, SUM, NOOBS, LABEL, TITLE
*/
title 'Total des ventes';
data d; input r $ v; label v = 'Ventes'; datalines;
a 1
b 2
c 3
;
run;
proc print data=d noobs label; var r v; sum v; run;
