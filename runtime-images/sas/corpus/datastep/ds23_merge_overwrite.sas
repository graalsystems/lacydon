/* graal-corpus
   exit: 0
   tables: WORK.U
*/
/* variable commune hors BY : la table de droite l'emporte ; one-to-one sans BY */
data a; input k x; datalines;
1 1
2 2
;
run;
data b; input k x; datalines;
1 10
;
run;
data u; merge a b; by k; run;
data p; input y; datalines;
7
8
9
;
run;
