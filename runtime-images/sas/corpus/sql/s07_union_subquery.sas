/* graal-corpus
   exit: 0
   tables: WORK.U, WORK.SQ, WORK.DD
   unordered: WORK.U, WORK.SQ
   construct: UNION, sous-requête IN, DISTINCT, LIKE
*/
%include "donnees.sas";
proc sql;
  create table u as select dept from emp where dept is not missing union select dept from dept;
  create table sq as select name from emp where dept in (select dept from dept where libelle like 'R%');
  create table dd as select distinct dept from emp order by dept;
quit;
