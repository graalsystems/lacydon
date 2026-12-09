/* graal-corpus
   exit: 0
   tables: WORK.T
   construct: INSERT INTO VALUES, INSERT INTO SET, UPDATE, DELETE
*/
%include "donnees.sas";
proc sql;
  create table t as select * from dept;
  insert into t values ('MK', 'Marketing');
  insert into t set dept = 'XX', libelle = 'Autre';
  update t set libelle = upcase(libelle) where dept = 'IT';
  delete from t where dept = 'FI';
quit;
