/* graal-corpus
   exit: 3
   error: COLUMN : la statistique SUM
*/
data a; x=1; g='A'; run;
proc report data=a nowd; column g x,(sum mean); define g / group; run;
