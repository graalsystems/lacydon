/* graal-corpus
   exit: 0
   tables: WORK.F
*/
data d;
  input a $ b x;
  datalines;
p 1 1
p 1 2
p 2 3
q 2 4
q 2 5
;
run;
data f;
  set d;
  by a b;
  fa = first.a; la = last.a; fb = first.b; lb = last.b;
run;
