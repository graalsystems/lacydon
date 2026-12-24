/* graal-corpus
   exit: 2
   error: out of bounds
*/
data a; array t{2} x1-x2; i = 3; t{i} = 1; run;
