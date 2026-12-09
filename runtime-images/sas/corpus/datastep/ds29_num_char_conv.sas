/* graal-corpus
   exit: 0
   tables: WORK.C
*/
data c;
  length s $ 8;
  n = '42' + 1;
  s = 7;
  t = 'v' || 3;
  bad = 'abc' * 1;
run;
