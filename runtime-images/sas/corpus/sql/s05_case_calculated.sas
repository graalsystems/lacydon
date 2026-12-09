/* graal-corpus
   exit: 0
   tables: WORK.C
   construct: CASE, CALCULATED, LENGTH=
*/
%include "donnees.sas";
proc sql;
  create table c as
    select name,
           case when salary >= 2500 then 'haut' when salary is missing then 'inconnu' else 'bas' end as niveau length=8,
           salary * 1.1 as aug,
           calculated aug - salary as diff
    from emp order by id;
quit;
