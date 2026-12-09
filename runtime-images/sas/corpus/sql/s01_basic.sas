/* graal-corpus
   exit: 0
   tables: WORK.T, WORK.LT
   unordered: WORK.LT
   construct: PROC SQL, CREATE TABLE AS, WHERE, ORDER BY, valeur manquante dans une comparaison
*/
%include "donnees.sas";
proc sql;
  create table t as select name, salary * 12 as annual from emp where salary > 2000 order by annual desc;
  create table lt as select id from emp where salary < 2100;
quit;
