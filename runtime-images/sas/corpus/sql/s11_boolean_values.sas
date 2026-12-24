/* graal-corpus
   exit: 0
   tables: WORK.R, WORK.F
   unordered: WORK.F
   construct: PROC SQL — a condition is worth 1 or 0 (aggregates, arithmetic, column)
*/
/* In SAS a condition is a number, never missing: x > y with x missing is 0 (missing is
   smaller than everything), x IN (…) with x missing is 0. */
data t;
  input g $ x y;
  datalines;
a 1 5
a 3 2
b . 4
b 7 7
;
run;
proc sql;
  create table r as
    select g, sum(x > y) as n_sup, mean(x in (1, 7)) as part, max((x = y) * 10) as dix
    from t group by g order by g;
  create table f as select g, x, (x > 2) as grand from t;
quit;
