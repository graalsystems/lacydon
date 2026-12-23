/* graal-corpus
   exit: 2
   error: are not sorted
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
