/* graal-corpus
   exit: 3
   error: PROC REG
*/
data a; x=1; y=2; run;
proc reg data=a; model y = x; run;
