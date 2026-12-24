/* graal-corpus
   exit: 3
   error: WEIGHT statement of PROC MEANS
*/
data a; x=1; w=2; run;
proc means data=a; var x; weight w; run;
