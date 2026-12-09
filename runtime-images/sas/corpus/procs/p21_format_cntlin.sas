/* graal-corpus
   exit: 0
   tables: WORK.F
   construct: PROC FORMAT CNTLIN= (FMTNAME, START, END, LABEL, TYPE, HLO)
*/
/* Formats construits depuis une table de référence (forme courante : un référentiel importé d'un fichier). */
data ctl;
  length fmtname $8 start $10 end $10 label $20 type $1 hlo $1;
  fmtname = 'TRANCHE'; type = 'N';
  start = '0';  end = '17'; label = 'Mineur'; hlo = ' '; output;
  start = '18'; end = '64'; label = 'Adulte'; output;
  start = '65'; end = ' ';  label = 'Senior'; hlo = 'H'; output;
  start = ' ';  end = ' ';  label = 'Inconnu'; hlo = 'O'; output;
  fmtname = '$REGION'; type = 'C'; hlo = ' ';
  start = '44'; end = '44'; label = 'Grand Est'; output;
  start = '11'; end = '11'; label = 'Ile-de-France'; output;
run;
proc format cntlin=ctl; run;
data f;
  input age code $;
  length t r $ 20;
  t = put(age, tranche.);
  r = put(code, $region.);
  datalines;
5 44
30 11
70 99
. 44
;
run;
