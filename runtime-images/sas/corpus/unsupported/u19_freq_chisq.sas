/* graal-corpus
   exit: 3
   error: tests statistiques
*/
data a; x=1; y=2; run;
proc freq data=a; tables x*y / chisq; run;
