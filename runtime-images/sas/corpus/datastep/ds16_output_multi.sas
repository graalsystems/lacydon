/* graal-corpus
   exit: 0
   tables: WORK.PAIR, WORK.IMPAIR, WORK.TOUS
*/
data pair impair tous(keep=n);
  do n = 1 to 5;
    if mod(n, 2) = 0 then output pair;
    else output impair;
    output tous;
  end;
run;
