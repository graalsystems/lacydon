/* graal-corpus
   exit: 0
   tables: WORK.AC
   log: compilée depuis la bibliothèque d'autocall
   log: SYSGET : la variable d'environnement GRAAL_CORPUS_ABSENTE n'existe pas
   construct: OPTIONS SASAUTOS= / MAUTOSOURCE (autocall), %SYSGET et SYSGET()
*/
options mautosource sasautos=('macros' sasautos);
%let absente = %sysget(GRAAL_CORPUS_ABSENTE);
data ac;
  x = %carre_auto(7);
  y = %carre_auto(3);
  vide = "[&absente]";
run;
