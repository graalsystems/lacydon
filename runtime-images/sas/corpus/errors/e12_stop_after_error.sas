/* graal-corpus
   exit: 2
   error: does not exist
   log: was not executed
*/
data a; set absente; run;
data b; x = 1; run;
/* the next step is not executed: WORK.B must not exist */
