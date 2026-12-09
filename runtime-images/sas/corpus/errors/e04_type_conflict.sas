/* graal-corpus
   exit: 2
   error: à la fois
*/
data a; x = 1; run;
data b; set a; length x $ 3; run;
