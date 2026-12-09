/* graal-corpus
   exit: 0
   tables: WORK.PCT
   unordered: WORK.PCT
   log: A                       10.00                          14.29                    30.00                          37.50                40.00                   26.67
   log: B                       60.00                          85.71                        .                              .                60.00                   40.00
   log: C                           .                              .                    50.00                          62.50                50.00                   33.33
   log: All                     70.00                         100.00                    80.00                         100.00               150.00                  100.00
   construct: PROC TABULATE, PCTN, ROWPCTN, COLPCTN, PCTSUM, COLPCTSUM, cellule vide
*/
/* Sorties calculées à la main. 6 observations, aucune classe manquante.
   Effectifs : A X 1, A Y 1, B X 2, B Y 1, C Y 1 (C X vide) ; lignes A 2, B 3, C 1 ; colonnes X 3, Y 3.
   PCT (OUT=) : PCTN = n/6*100, ROWPCTN = n/ligne*100, COLPCTN = n/colonne*100 :
     A X 16,67 50 33,33 ; A Y 16,67 50 33,33 ; B X 33,33 66,67 66,67 ; B Y 16,67 33,33 33,33 ;
     C Y 16,67 100 33,33. Nom de colonne : PctN_<type du dénominateur> (00 page, 10 ligne dept, 01 colonne cat).
   Montants (journal) : A X 10, A Y 30, B X 20+40=60, B Y montant manquant (cellule non vide, somme .),
     C Y 50 ; colonnes X 70, Y 80 ; total 150.
     COLPCTSUM : A X 10/70 = 14,29, A Y 30/80 = 37,50, B X 60/70 = 85,71, C Y 50/80 = 62,50 ;
     PCTSUM (all) : A 40/150 = 26,67, B 60/150 = 40, C 50/150 = 33,33. */
data p;
  input dept $ cat $ montant;
  datalines;
A X 10
A Y 30
B X 20
B X 40
B Y .
C Y 50
;
run;
proc tabulate data=p out=pct;
  class dept cat;
  table dept, cat*(n pctn rowpctn colpctn);
run;
proc tabulate data=p;
  class dept cat;
  var montant;
  table dept all, cat*montant*(sum colpctsum) all*montant*(sum pctsum);
run;
