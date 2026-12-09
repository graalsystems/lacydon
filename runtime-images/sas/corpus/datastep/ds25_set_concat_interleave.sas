/* graal-corpus
   exit: 0
   tables: WORK.CAT, WORK.INTL
*/
data a; input k s $; datalines;
1 a1
3 a3
;
run;
data b; input k t $; datalines;
2 b2
3 b3
;
run;
data cat; set a b; run;
data intl; set a b; by k; run;
