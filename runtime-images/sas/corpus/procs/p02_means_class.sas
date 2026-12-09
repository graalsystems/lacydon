/* graal-corpus
   exit: 0
   tables: WORK.S, WORK.ALLT, WORK.AUTO
   construct: PROC MEANS, CLASS, NWAY, OUTPUT OUT=, AUTONAME, _TYPE_, _FREQ_
*/
data d;
  input grp $ x;
  datalines;
A 1
A 3
B 2
B .
B 10
C 5
;
run;
proc means data=d nway noprint;
  class grp;
  var x;
  output out=s mean=mx sum=sx n=nx;
run;
proc means data=d noprint;
  class grp;
  var x;
  output out=allt max=;
run;
proc means data=d noprint;
  var x;
  output out=auto mean= sum= nmiss= / autoname;
run;
