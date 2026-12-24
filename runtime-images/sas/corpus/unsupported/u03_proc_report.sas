/* graal-corpus
   exit: 3
   error: The LINE statement in a PROC REPORT COMPUTE block
*/
data a; x=1; g='A'; run;
proc report data=a nowd;
  column g x;
  define g / group;
  compute after;
    line 'Grand total: ' x.sum 8.;
  endcomp;
run;
