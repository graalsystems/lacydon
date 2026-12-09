/* graal-corpus
   exit: 0
   tables: WORK.M
   construct: MERGE BY, IN=
*/
data clients;
  input id nom $;
  datalines;
1 Ana
2 Ben
4 Dan
;
run;
data commandes;
  input id montant;
  datalines;
1 100
1 150
2 80
3 60
;
run;
data m;
  merge clients(in=c) commandes(in=o);
  by id;
  inc = c; ino = o;
run;
