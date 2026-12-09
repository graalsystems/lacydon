/* graal-corpus
   exit: 0
   tables: WORK.B
*/
data a;
  do i = 1 to 10; output; end;
run;
data b;
  set a;
  if i = 2 then delete;
  if i > 5 then stop;
  sq = i * i;
run;
