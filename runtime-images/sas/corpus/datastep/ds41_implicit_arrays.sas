/* graal-corpus
   exit: 0
   tables: WORK.A
   construct: implicit arrays, DO OVER
*/
/* Implicit arrays (without dimension): an index variable that is shared (_I_, never written) or named;
   mentioning the array without an index designates the current element; DO OVER iterates 1..DIM and leaves
   the index at DIM + 1. Shape of the CDC public program (2000 growth charts). */
data a;
  input x1-x3 y1-y3;
  array xs x1-x3;
  array ys y1-y3;
  array zs z1-z3;
  do over xs;
    zs = xs + ys;
    xs = xs * 10;
  end;
  array ws(k) w1-w2;
  do over ws; ws = k * 100; end;
  drop k;
  last_i = _i_;
  datalines;
1 2 3 10 20 30
4 . 6 40 50 60
;
run;
