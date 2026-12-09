/* graal-corpus
   exit: 0
   tables: WORK.O
*/
data a; input x; datalines;
1
2
3
;
run;
data b; input y; datalines;
10
20
;
run;
data o; merge a b; run;
