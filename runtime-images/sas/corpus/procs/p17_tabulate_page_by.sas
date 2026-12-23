/* graal-corpus
   exit: 0
   tables: WORK.PG
   unordered: WORK.PG
   log: All   3.00       0.00    12.00     1.00     6.00       5.00        5.00     2.65
   log: Senior              .                  7                  7
   log: Jeune               3                  5                  4
   log: All                 3                 12                 11
   log: All    12.00      6.00
   log: All    10.00      5.00
   construct: PROC TABULATE, dimension page, CLASS / MISSING, CLASS / DESCENDING, class format, N NMISS SUM MIN MAX RANGE MEDIAN STD, FORMAT=, BY, WHERE
*/
/* Outputs computed by hand.
   PG: pages = cat with MISSING (missing first, then X, Y); ALL row.
     empty cat: v (3) -> N 1, NMiss 0, Sum 3, Min 3, Max 3, Range 0, Median 3, Std . (n < 2)
     X: v (5, 1, 6) -> 3, 0, 12, 1, 6, 5, median 5, Std = sqrt(((5-4)²+(1-4)²+(6-4)²)/2) = sqrt(7)
     Y: v (7, 4, .) -> 2, 1, 11, 4, 7, 3, median 5.5, Std = sqrt(4.5)
   Table 2 (log): formatted age (Jeune < 40 <= Senior), DESCENDING -> Senior then Jeune;
     Senior: empty cat without observation (.), X 1+6 = 7, Y 7; Jeune: 3, 5, 4; All: 3, 12, 11.
   Table 3 (log, BY g, WHERE v > 2, missing cat excluded):
     g=1 : X 5 (mean 5), Y 7 (7), All 12 (6) ; g=2 : X 6 (6), Y 4 (4), All 10 (5). */
proc format;
  value agef low-<40 = 'Jeune' 40-high = 'Senior';
run;
data s;
  input g $ cat $ age v;
  datalines;
1 X 30 5
1 Y 45 7
1 X 50 1
1 . 20 3
2 Y 35 4
2 Y 60 .
2 X 41 6
;
run;
proc tabulate data=s out=pg format=8.2;
  class cat / missing;
  class age / descending;
  format age agef.;
  var v;
  table cat, all, v*(n nmiss sum min max range median std);
run;
proc tabulate data=s;
  class cat / missing;
  class age / descending;
  format age agef.;
  var v;
  table age all, cat*v*sum*f=6.0;
run;
proc tabulate data=s;
  by g;
  where v > 2;
  class cat;
  var v;
  table cat all, v*(sum mean);
run;
