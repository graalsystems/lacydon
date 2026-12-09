/* graal-corpus
   exit: 0
   tables: WORK.B
*/
data a; a1 = 1; a2 = 2; a3 = 3; b = 4; c = 'x'; run;
data b(rename=(b=bb));
  set a;
  drop a2;
  keep a1-a3 b;
  rename a1 = premier;
run;
