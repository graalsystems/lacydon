/* graal-corpus
   exit: 0
   tables: WORK.R
   unordered: WORK.R
   log: refusionner
   construct: refusion (remerge), FORMAT=
*/
%include "donnees.sas";
proc sql;
  create table r as select name, salary, salary / sum(salary) as part format=percent8.1
    from emp where salary is not missing;
quit;
