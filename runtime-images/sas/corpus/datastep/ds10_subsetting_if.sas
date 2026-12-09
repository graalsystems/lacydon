/* graal-corpus
   exit: 0
   tables: WORK.KEEP1, WORK.W
*/
data base;
  do i = 1 to 10; output; end;
run;
data keep1;
  set base;
  if mod(i, 3) = 0;
run;
data w;
  set base;
  where i between 4 and 6 or i = 9;
run;
