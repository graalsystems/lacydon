/* graal-corpus
   exit: 3
   error: L'instruction LINE dans un bloc COMPUTE de PROC REPORT
*/
data a; x=1; g='A'; run;
proc report data=a nowd;
  column g x;
  define g / group;
  compute after;
    line 'Total général : ' x.sum 8.;
  endcomp;
run;
