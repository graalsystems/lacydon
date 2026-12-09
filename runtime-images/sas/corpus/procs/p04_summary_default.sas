/* graal-corpus
   exit: 0
   tables: WORK.SM
   construct: PROC SUMMARY, _STAT_
*/
data d; input g x y; datalines;
1 2 4
1 4 8
2 6 .
;
run;
proc summary data=d nway;
  class g;
  var x y;
  output out=sm;
run;
