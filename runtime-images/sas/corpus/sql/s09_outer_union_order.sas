/* graal-corpus
   exit: 0
   tables: WORK.OU, WORK.O, WORK.OD
   construct: OUTER UNION CORR, ORDER BY avec valeurs manquantes
*/
%include "donnees.sas";
proc sql;
  create table ou as
    select id, name from emp where id = 1
    outer union corr
    select id, salary from emp where id = 2;
  create table o as select id, salary from emp order by salary;
  create table od as select id, salary from emp order by salary desc;
quit;
