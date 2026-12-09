/* graal-corpus
   exit: 0
   tables: WORK.F1, WORK.F2, WORK.F3, WORK.F4
   construct: PROC FREQ, TABLES, OUT=, MISSING, ORDER=FREQ, WEIGHT
*/
data c;
  input color $ w;
  datalines;
red 1
blue 2
red 1
green 5
. 1
red 1
blue 2
;
run;
proc freq data=c noprint; tables color / out=f1; run;
proc freq data=c noprint; tables color / missing out=f2; run;
proc freq data=c(where=(color ne ' ')) order=freq noprint; tables color / out=f3; run;
proc freq data=c(where=(color ne ' ')) noprint; tables color / out=f4; weight w; run;
