/* graal-corpus
   exit: 0
   tables: WORK.MJ
*/
/* en SQL SAS, deux valeurs manquantes sont égales, y compris dans une jointure */
data a; input k v; datalines;
1 10
. 20
;
run;
data b; input k w; datalines;
. 200
1 100
;
run;
proc sql;
  create table mj as select a.k, v, w from a inner join b on a.k = b.k order by v;
quit;
