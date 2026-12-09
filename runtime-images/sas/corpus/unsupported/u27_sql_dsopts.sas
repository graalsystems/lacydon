/* graal-corpus
   exit: 3
   error: options de table dans PROC SQL
*/
data a; x=1; run;
proc sql; create table b as select * from a(where=(x=1)); quit;
