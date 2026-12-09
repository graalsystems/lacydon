/* graal-corpus
   exit: 0
   tables: WORK.J, WORK.G
   construct: LEFT JOIN, GROUP BY, HAVING, COUNT, SUM, AVG
*/
%include "donnees.sas";
proc sql;
  create table j as
    select e.name, d.libelle
    from emp as e left join dept d on e.dept = d.dept
    order by e.id;
  create table g as
    select dept, count(*) as n, sum(salary) as tot, avg(salary) as moy
    from emp group by dept having count(*) >= 1 order by dept;
quit;
