/* graal-corpus
   exit: 0
   tables: WORK.S1, WORK.S2, WORK.S3, WORK.DUP
   construct: PROC SORT, NODUPKEY, NODUPRECS, DESCENDING, OUT=, DUPOUT=
*/
data a;
  input k $ n x;
  datalines;
b 2 1
a 1 2
b 1 3
a 1 2
. 3 4
b 2 1
;
run;
proc sort data=a out=s1; by k descending n; run;
proc sort data=a out=s2 nodupkey dupout=dup; by k n; run;
proc sort data=a out=s3 noduprecs; by k n x; run;
