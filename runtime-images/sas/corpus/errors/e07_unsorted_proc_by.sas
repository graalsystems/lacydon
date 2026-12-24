/* graal-corpus
   exit: 2
   error: are not sorted
*/
data a; input g x; datalines;
2 1
1 2
;
run;
proc means data=a noprint; by g; var x; output out=s; run;
