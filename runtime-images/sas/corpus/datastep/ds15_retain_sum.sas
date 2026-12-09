/* graal-corpus
   exit: 0
   tables: WORK.R
   construct: RETAIN, instruction somme
*/
data r;
  input x;
  retain maxv . first 'n';
  cum + x;
  if x > maxv then maxv = x;
  cnt + 1;
  noret = sum(noret, x);
  datalines;
3
.
7
2
;
run;
