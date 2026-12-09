/* graal-corpus
   exit: 3
   error: PROC SORT SORTSEQ=
*/
data a; x=1; run;
proc sort data=a sortseq=linguistic; by x; run;
