/* graal-corpus
   exit: 0
   tables: WORK.OUT, WORK.GEN2
   log: n=3 / pad=[           3]
   construct: CALL SYMPUT, CALL SYMPUTX, CALL EXECUTE, SYMGET
*/
data src; input v; datalines;
4
5
6
;
run;
data _null_;
  set src end=e;
  if e then do;
    call symput('pad', _n_);
    call symputx('n', _n_);
    call execute('data gen' || strip(put(_n_ - 1, 1.)) || '; x = ' || strip(put(v, 2.)) || '; run;');
  end;
run;
%put n=&n / pad=[&pad];
data out;
  n = symget('n');
  total = &n * 10;
run;
