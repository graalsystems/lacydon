/* graal-corpus
   exit: 0
   tables: WORK.LAST, WORK.REV
*/
data a; do i = 1 to 4; v = i * 10; output; end; run;
data last;
  set a end=fin nobs=total;
  if fin then do; n = total; output; end;
run;
data rev;
  do p = total to 1 by -1;
    set a point=p nobs=total;
    output;
  end;
  stop;
run;
