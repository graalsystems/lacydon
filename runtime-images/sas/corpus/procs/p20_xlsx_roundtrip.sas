/* graal-corpus
   exit: 0
   tables: WORK.BACK, WORK.REF
   outputs: classeur.xlsx
   construct: PROC EXPORT / PROC IMPORT DBMS=XLSX (SHEET=, RANGE=), dates and numbers preserved
*/
data ventes;
  length region $ 10;
  format jour date9.;
  input region $ jour :date9. montant;
  datalines;
Nord 02JAN2024 1500.25
Sud 15FEB2024 .
Est 31DEC2023 42
;
run;
proc export data=ventes outfile='classeur.xlsx' dbms=xlsx replace; sheet='Ventes'; run;
data seuils; input classe $ mini; datalines;
bas 0
haut 1000
;
run;
proc export data=seuils outfile='classeur.xlsx' dbms=xlsx; sheet='Seuils'; run;
proc import datafile='classeur.xlsx' out=back dbms=xlsx replace; sheet='Ventes'; getnames=yes; run;
proc import datafile='classeur.xlsx' out=ref dbms=xlsx replace; range='Seuils$A1:B3'; run;
