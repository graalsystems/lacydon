/* graal-corpus
   exit: 0
   tables: WORK.UPD, WORK.UPD2
   construct: UPDATE
*/
/* UPDATE master transaction; BY: one observation per group, written at the end of the group; a missing
   value of the transaction replaces nothing (MISSINGCHECK), except with UPDATEMODE=NOMISSINGCHECK; a key
   absent from the master is added; the step runs once per transaction (n_iter). */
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
