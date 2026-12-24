/* graal-corpus
   exit: 0
   tables: WORK.AC
   log: compiled from the autocall library
   log: SYSGET: the environment variable GRAAL_CORPUS_ABSENTE does not exist
   construct: OPTIONS SASAUTOS= / MAUTOSOURCE (autocall), %SYSGET and SYSGET()
*/
options mautosource sasautos=('macros' sasautos);
%let absente = %sysget(GRAAL_CORPUS_ABSENTE);
data ac;
  x = %carre_auto(7);
  y = %carre_auto(3);
  vide = "[&absente]";
run;
