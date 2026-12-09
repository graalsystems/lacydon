/* graal-corpus
   exit: 0
   tables: WORK.I
*/
data i;
  input c $ n;
  f1 = c in ('a', 'b');
  f2 = n in (1 2 3);
  f3 = n not in (2);
  f4 = 0 < n <= 2;
  f5 = c =: 'ab';
  datalines;
a 1
abc 2
z 3
;
run;
