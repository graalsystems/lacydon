/* graal-corpus
   exit: 0
   tables: WORK.T
   construct: ARRAY, DIM, OF
*/
data t;
  input q1-q4;
  array q{4} q1-q4;
  array c{4} $ 3 c1-c4;
  array tmp{3} _temporary_ (10 20 30);
  nmiss = 0;
  do i = 1 to dim(q);
    if q{i} = . then do;
      nmiss + 1;
      q{i} = 0;
    end;
    c{i} = put(q{i}, 3.);
  end;
  total = sum(of q1-q4);
  bonus = tmp{2} + tmp[3];
  mx = max(of q{*});
  drop i;
  datalines;
1 2 . 4
. . 3 3
;
run;
