/* graal-corpus
   exit: 3
   error: denominator PCTN<
*/
data a; x=1; g='A'; h='B'; run;
proc tabulate data=a; class g h; table g*h, pctn<h>; run;
