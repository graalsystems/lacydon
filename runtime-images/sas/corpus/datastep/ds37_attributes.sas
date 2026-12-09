/* graal-corpus
   exit: 0
   tables: WORK.META
   construct: LENGTH, FORMAT, LABEL, ATTRIB, PROC CONTENTS OUT=
*/
data a;
  attrib nom length=$12 label='Nom complet';
  length code $ 3;
  format d date9. montant comma10.2;
  label montant = 'Montant TTC';
  nom = 'x'; code = 'abcdef'; d = 0; montant = 1;
run;
proc contents data=a out=meta(keep=name type length label format) noprint; run;
proc sort data=meta; by name; run;
