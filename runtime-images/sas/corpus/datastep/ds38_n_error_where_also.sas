/* graal-corpus
   exit: 0
   tables: WORK.W
*/
data a; do i = 1 to 8; output; end; run;
data w;
  set a;
  where i > 2;
  where also i < 7;
  obs = _n_;
run;
