/* graal-corpus
   exit: 0
   tables: WORK.L
   construct: LAG, DIF
*/
data l;
  input x;
  prev = lag(x);
  prev2 = lag2(x);
  d = dif(x);
  datalines;
5
8
12
;
run;
