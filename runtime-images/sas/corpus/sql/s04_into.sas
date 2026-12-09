/* graal-corpus
   exit: 0
   tables: WORK.OUT
   log: n=[       5]
   construct: INTO :var, SEPARATED BY, TRIMMED, &SQLOBS
*/
%include "donnees.sas";
proc sql noprint;
  select count(*) into :n from emp;
  select name into :names separated by ',' from emp order by name;
  select max(salary) format=8. into :mx trimmed from emp;
  select name into :first1 - :first3 from emp order by id;
quit;
%put n=[&n];
data out;
  n = &n; names = "&names"; mx = &mx; f3 = "&first3"; obs = &sqlobs;
run;
