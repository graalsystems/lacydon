/* graal-corpus
   exit: 0
   tables: WORK.N
*/
/* a character variable read in list input has a default length of 8 */
data n;
  input name $ city :$20.;
  len = length(name);
  datalines;
Bartholomew Saint-Etienne-du-Rouvray
Ann Lyon
;
run;
