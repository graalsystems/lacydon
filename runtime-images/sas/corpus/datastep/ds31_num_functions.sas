/* graal-corpus
   exit: 0
   tables: WORK.N
   construct: ROUND, INT, CEIL, FLOOR, MOD, ABS, SQRT, EXP, LOG, LOG10, SUM, MEAN, MIN, MAX, N, NMISS, STD, VAR, MEDIAN, RANGE, COALESCE, IFN, LARGEST, SMALLEST
*/
data n;
  r1 = round(2.5);
  r2 = round(-2.5);
  r3 = round(3.14159, 0.01);
  r4 = round(1234, 100);
  i1 = int(-3.7);
  c1 = ceil(2.1);
  f1 = floor(-2.1);
  m1 = mod(10, 3);
  m2 = mod(-10, 3);
  a1 = abs(-4);
  s1 = sqrt(16);
  e1 = exp(0);
  lg = log(1);
  l10 = log10(1000);
  su = sum(1, ., 3);
  me = mean(2, ., 4);
  mn = min(5, ., 3);
  mx = max(5, ., 3);
  nn = n(1, ., 3);
  nm = nmiss(1, ., .);
  sd = std(2, 4, 4, 4, 5, 5, 7, 9);
  va = var(1, 2, 3, 4);
  md = median(3, 1, 4, 2);
  rg = range(3, 9, 1);
  co = coalesce(., ., 6);
  ifv = ifn(1 > 2, 10, 20);
  lgst = largest(2, 4, 9, 1);
  smst = smallest(1, 4, 9, 1);
  allmiss = sum(., .);
run;
