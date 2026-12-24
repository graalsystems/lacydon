/* graal-corpus
   exit: 3
   error: Table options in PROC SQL
*/
data a; x=1; run;
proc sql; create table b as select * from a(where=(x=1)); quit;
