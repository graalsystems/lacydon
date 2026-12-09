/* graal-corpus
   exit: 0
   tables: WORK.M, WORK.FL
*/
data m;
  infile datalines missover;
  input a b c;
  datalines;
1 2 3
4 5
6
;
run;
/* FLOWOVER (défaut) : la ligne suivante complète l'observation */
data fl;
  input a b c;
  datalines;
1 2 3
4 5
6
7 8 9
;
run;
