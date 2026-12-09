/* graal-corpus
   exit: 3
   error: PROC UNIVARIATE
*/
data a; x=1; run;
proc univariate data=a; run;
