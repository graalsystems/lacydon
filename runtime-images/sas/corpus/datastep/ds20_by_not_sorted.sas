/* graal-corpus
   exit: 2
   error: ne sont pas triées
*/
data d;
  input k;
  datalines;
2
1
;
run;
data e;
  set d;
  by k;
run;
