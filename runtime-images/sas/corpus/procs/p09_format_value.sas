/* graal-corpus
   exit: 0
   tables: WORK.F, WORK.FQ
   construct: PROC FORMAT, VALUE, LOW, HIGH, OTHER, excluded ranges, character formats
*/
proc format;
  value agef low-<13 = 'enfant' 13-<18 = 'ado' 18-high = 'adulte' other = '?';
  value $sx 'M' = 'Homme' 'F' = 'Femme';
  value notes 0 - 9.99 = 'insuffisant' 10, 11, 12 = 'passable' 12 <- 20 = 'bien';
run;
data f;
  input age sex $ note;
  ag = put(age, agef.);
  sl = put(sex, $sx.);
  nl = put(note, notes.);
  datalines;
5 M 9.5
13 F 12
17.9 M 12.5
40 F 20
. X 15
;
run;
proc freq data=f noprint; tables age / out=fq; format age agef.; run;
