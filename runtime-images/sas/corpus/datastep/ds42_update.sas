/* graal-corpus
   exit: 0
   tables: WORK.UPD, WORK.UPD2
   construct: UPDATE
*/
/* UPDATE maître transaction; BY : une observation par groupe, écrite à la fin du groupe ; une valeur
   manquante de la transaction ne remplace rien (MISSINGCHECK), sauf UPDATEMODE=NOMISSINGCHECK ; une clé
   absente du maître est ajoutée ; l'étape s'exécute une fois par transaction (n_iter). */
data master;
  input id name $ score;
  datalines;
1 Ana 10
2 Bob 20
4 Dan 40
;
run;
data trans;
  input id name $ score;
  datalines;
1 . 15
1 Anna .
3 Cyd 30
4 . .
;
run;
data upd;
  update master trans;
  by id;
  n_iter + 1;
run;
data upd2;
  update master trans updatemode=nomissingcheck;
  by id;
run;
