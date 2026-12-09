/* graal-corpus
   exit: 0
   tables: WORK.A, WORK.LST
   construct: PROC DATASETS, DELETE, CHANGE, MODIFY, RENAME, PROC APPEND
*/
data a; x = 1; run;
data b; x = 2; run;
data c; x = 3; run;
proc datasets lib=work nolist;
  delete c;
  change b = bb;
  modify bb;
  rename x = x;
quit;
proc append base=a data=bb; run;
proc append base=a data=bb(rename=(x=x)); run;
proc contents data=work._all_ out=lst(keep=memname name) noprint; run;
