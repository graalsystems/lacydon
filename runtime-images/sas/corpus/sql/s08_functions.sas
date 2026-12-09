/* graal-corpus
   exit: 0
   tables: WORK.FN
   construct: fonctions SAS en SQL (UPCASE, SUBSTR, PUT, INPUT, MDY, YEAR, CATX, COALESCE)
*/
%include "donnees.sas";
proc sql;
  create table fn as
    select name, upcase(name) as up, substr(name, 1, 2) as s2, put(salary, comma8.) as fs,
           input('15', 8.) as i, mdy(1, 2, 2024) as d format=date9., year(calculated d) as y,
           catx('-', name, dept) as cx, coalesce(salary, 0) as c0
    from emp where id <= 2 order by id;
quit;
