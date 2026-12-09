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
   construct: PROC TABULATE, dimension page, CLASS / MISSING, CLASS / DESCENDING, format de classe, N NMISS SUM MIN MAX RANGE MEDIAN STD, FORMAT=, BY, WHERE
*/
/* Sorties calculées à la main.
   PG : pages = cat avec MISSING (manquant d'abord, puis X, Y) ; ligne ALL.
     cat vide : v (3) -> N 1, NMiss 0, Sum 3, Min 3, Max 3, Range 0, Median 3, Std . (n < 2)
     X : v (5, 1, 6) -> 3, 0, 12, 1, 6, 5, médiane 5, Std = racine(((5-4)²+(1-4)²+(6-4)²)/2) = racine(7)
     Y : v (7, 4, .) -> 2, 1, 11, 4, 7, 3, médiane 5,5, Std = racine(4,5)
   Table 2 (journal) : âge formaté (Jeune < 40 <= Senior), DESCENDING -> Senior puis Jeune ;
     Senior : cat vide sans observation (.), X 1+6 = 7, Y 7 ; Jeune : 3, 5, 4 ; All : 3, 12, 11.
   Table 3 (journal, BY g, WHERE v > 2, cat manquant exclu) :
     g=1 : X 5 (moyenne 5), Y 7 (7), All 12 (6) ; g=2 : X 6 (6), Y 4 (4), All 10 (5). */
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
