/* graal-corpus
   exit: 2
   error: PROC SQL
*/
data a; x=1; run;
proc sql; create table b as select x from a where; quit;
