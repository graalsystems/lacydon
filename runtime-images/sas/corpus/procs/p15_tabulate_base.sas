/* graal-corpus
   exit: 0
   tables: WORK.O1
   unordered: WORK.O1
   log: Total                6.00                 670.00                111.67  7.00
   log: Ouest   F                 80           -
   construct: PROC TABULATE, CLASS, VAR, TABLE ligne colonne, croisement *, concaténation, parenthèses, ALL, N SUM MEAN, F=, libellés ='…', KEYLABEL, BOX=, MISSTEXT=, OUT= (_TYPE_ _PAGE_ _TABLE_ var_stat), CLASSLEV, KEYWORD
*/
/* Sorties calculées à la main. La dernière observation (région manquante) est exclue : 7 observations.
   Table 1 (region all, revenu*(n sum mean) n) :
     Est : revenu 100, 200, . -> N 2, Sum 300, Mean 150 ; 3 observations
     Nord : 90 -> 1, 90, 90 ; 1      Ouest : 50, 150, 80 -> 3, 280, 93,33 ; 3
     Total : 6, 670, 111,67 ; 7
   Table 2 (region*sexe, revenu*sum age*mean) : Est F revenu 100, âge (30+50)/2 = 40 ; Est H 200, 40 ;
     Nord F 90, 35 ; Ouest F 80, âge manquant -> MISSTEXT ; Ouest H 50+150 = 200, (20+60)/2 = 40.
   OUT= : _TYPE_ sur (region sexe), une ligne par combinaison de classes et par TABLE. */
data t;
  input region $ sexe $ age revenu;
  label revenu = 'Revenu annuel';
  datalines;
Est F 30 100
Est H 40 200
Est F 50 .
Ouest H 20 50
Ouest H 60 150
Ouest F . 80
Nord F 35 90
. H 45 70
;
run;
proc tabulate data=t out=o1 noseps;
  class region sexe;
  var age revenu;
  classlev region / style=[font_weight=bold];
  keyword all / style=[background=lightgray];
  keylabel sum='Somme' all='Total';
  table region all, revenu*(n sum mean) n;
  table region*sexe, revenu='Revenu'*sum*f=8.0 age*mean*f=6.1 / box='Zone' misstext='-' rts=20;
run;
