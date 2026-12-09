/* graal-corpus
   exit: 0
   tables: WORK.O, WORK.TOT, WORK.STATS
   log: La table WORK.O contient 9 observations et 6 variables
   construct: PROC REPORT, COLUMN, DEFINE GROUP ANALYSIS COMPUTED, SUM MEAN N MIN MAX, alias, FORMAT=, BREAK AFTER / SUMMARIZE, RBREAK AFTER / SUMMARIZE, COMPUTE var.sum, COMPUTE AFTER, OUT=, _BREAK_
*/
/* Sorties calculées à la main :
   ca = qte*prix ; Est A : qte 3+1=4, ca 30+10=40 ; Est B : 1, 20 ; Nord A : qte manquant -> SUM manquant ;
   Ouest A : 2, 20 ; Ouest B : 4, 80. ORDER=FORMATTED : Est < Nord < Ouest, A < B.
   moy = ca.sum / qte.sum : 10, 20, Est 60/5=12, Nord ., Ouest 100/6, total 160/11.
   Rapport sans COLUMN, toutes variables numériques : UNE ligne de sommes (11, 160).
   STATS : Est qte (1,3,1) n=3 min 1 max 3, prix moyen (20+10+10)/3 ; Nord qte manquant n=0 ;
   Ouest qte (2,4), prix (10,20) -> 15 ; N = nombre d'observations. */
data ventes;
  input region $ produit $ qte prix;
  ca = qte * prix;
  datalines;
Ouest A 2 10
Est B 1 20
Est A 3 10
Ouest B 4 20
Nord A . 10
Est A 1 10
;
run;
proc report data=ventes nowd headline headskip split='*' out=o;
  column region produit qte ca moy;
  define region / group 'Région' width=10;
  define produit / group;
  define qte / analysis sum;
  define ca / analysis sum format=8.2 style(column)=[just=right];
  define moy / computed format=6.2 'Prix*moyen';
  compute moy;
    if qte.sum > 0 then moy = ca.sum / qte.sum;
    else moy = .;
  endcomp;
  break after region / summarize ol skip;
  rbreak after / summarize dol;
  compute after;
    region = 'Total';
  endcomp;
run;
proc report data=ventes(keep=qte ca) nowd out=tot;
run;
proc report data=ventes nowd out=stats;
  column region qte=qn qte=qmin qte=qmax prix=pmoy n;
  define region / group;
  define qn / n 'Nb qte';
  define qmin / min;
  define qmax / max;
  define pmoy / mean format=6.2;
run;
