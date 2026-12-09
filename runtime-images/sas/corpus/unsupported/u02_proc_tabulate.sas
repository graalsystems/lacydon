/* graal-corpus
   exit: 3
   error: PROC TABULATE TABLE / PRINTMISS
*/
data a; x=1; g='A'; run;
proc tabulate data=a; class g; var x; table g, x / printmiss; run;
