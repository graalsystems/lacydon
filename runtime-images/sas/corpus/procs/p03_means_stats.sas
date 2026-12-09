/* graal-corpus
   exit: 0
   tables: WORK.ST
   construct: STD, VAR, MEDIAN, Q1, Q3, P90, RANGE, MIN, MAX, CV, STDERR
*/
data d; input x @@; datalines;
1 2 3 5 10
;
run;
proc means data=d noprint;
  var x;
  output out=st(drop=_type_ _freq_) std=sd var=v median=med q1=lq q3=uq p90=p9 range=rg min=mn max=mx stderr=se cv=cvv;
run;
