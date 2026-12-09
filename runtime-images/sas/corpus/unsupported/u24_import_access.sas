/* graal-corpus
   exit: 3
   error: PROC IMPORT DBMS=ACCESS
*/
proc import datafile='base.accdb' out=a dbms=access replace; run;
