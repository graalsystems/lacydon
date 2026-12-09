/* graal-corpus
   exit: 0
   tables: WORK.A
*/
data a;
  x = 2; y = 3;
  z = x * y;
  w = x ** y - 1;
  v = (x + y) / 2;
  m = x - .;
  d = 7 / 0;
  neg = -x ** 2;
  s = 'abc';
  t = s || 'de';
run;
