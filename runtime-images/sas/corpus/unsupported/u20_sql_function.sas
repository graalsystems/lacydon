/* graal-corpus
   exit: 3
   error: The SOUNDEX function in PROC SQL
*/
data a; s="x"; run;
proc sql; create table b as select soundex(s) as z from a; quit;
