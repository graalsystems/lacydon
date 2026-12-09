/* graal-corpus
   exit: 2
   error: n'existe pas
   log: n'a pas été exécutée
*/
data a; set absente; run;
data b; x = 1; run;
/* l'étape suivante n'est pas exécutée : WORK.B ne doit pas exister */
