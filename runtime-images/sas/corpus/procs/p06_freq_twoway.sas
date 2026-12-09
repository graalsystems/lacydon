/* graal-corpus
   exit: 0
   tables: WORK.CT
*/
data d; input a $ b; datalines;
x 1
y 2
x 1
x 2
y 2
;
run;
proc freq data=d; tables a*b / out=ct; run;
