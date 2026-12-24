/* graal-corpus
   exit: 3
   error: The WINDOWS option of PROC REPORT
*/
data a; x=1; run;
proc report data=a windows; column x; run;
