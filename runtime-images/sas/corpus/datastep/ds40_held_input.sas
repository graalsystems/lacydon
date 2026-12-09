/* graal-corpus
   exit: 0
   tables: WORK.H, WORK.T
*/
data h;
  input x @@;
  datalines;
1 2 3
4 5
;
run;
data t;
  input type $ @;
  if type = 'A' then input v1 v2;
  else input v1;
  datalines;
A 1 2
B 9
;
run;
