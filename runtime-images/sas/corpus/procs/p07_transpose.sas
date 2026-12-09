/* graal-corpus
   exit: 0
   tables: WORK.WIDE, WORK.T1, WORK.LONG
   construct: PROC TRANSPOSE, BY, ID, VAR, PREFIX=, NAME=
*/
data scores; input id test $ score; datalines;
1 math 10
1 fr 12
2 math 14
2 fr 8
;
run;
proc transpose data=scores out=wide prefix=t_; by id; id test; var score; run;
proc transpose data=scores(where=(id=1)) out=t1; var score; run;
data w2; input id a b; datalines;
1 5 6
2 7 8
;
run;
proc transpose data=w2 out=long(rename=(col1=val)) name=var; by id; var a b; run;
