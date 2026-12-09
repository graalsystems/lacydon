/* graal-corpus
   exit: 3
   error: La fonction SOUNDEX dans PROC SQL
*/
data a; s="x"; run;
proc sql; create table b as select soundex(s) as z from a; quit;
