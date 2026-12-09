/* graal-corpus
   exit: 0
   tables: WORK.N
*/
/* une variable caractère lue en liste a une longueur de 8 par défaut */
data n;
  input name $ city :$20.;
  len = length(name);
  datalines;
Bartholomew Saint-Etienne-du-Rouvray
Ann Lyon
;
run;
