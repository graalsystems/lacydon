/* graal-corpus
   exit: 0
   tables: WORK.R
   construct: PROC REPORT, colonne calculée nommée comme une instruction globale (x, title)
*/
/* « x = … » dans un COMPUTE est une affectation, pas l'instruction X. g a : 1+2=3 -> x=30 ; b : 5 -> 50. */
data a;
  input g $ v;
  datalines;
a 1
a 2
b 5
;
run;
proc report data=a nowd out=r;
  column g v x;
  define g / group;
  define v / analysis sum;
  define x / computed;
  compute x;
    x = v.sum * 10;
  endcomp;
run;
