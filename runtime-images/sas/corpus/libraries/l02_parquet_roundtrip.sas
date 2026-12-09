/* graal-corpus
   exit: 0
   tables: WORK.BACK, WORK.META, WORK.LISTE
   construct: LIBNAME (écriture Parquet), attributs conservés, LIBNAME CLEAR
*/
libname perm 'entrepot';
data perm.ventes(label='Ventes 2024');
  length region $ 12;
  format d date9. m comma10.2;
  label m = 'Montant';
  input region $ d :date9. m;
  datalines;
Nord 01JAN2024 1500.25
Sud 15FEB2024 .
;
run;
libname perm clear;
libname perm2 'entrepot';
data back; set perm2.ventes; run;
proc contents data=perm2.ventes out=meta(keep=name type length label format) noprint; run;
proc sort data=meta; by name; run;
proc contents data=perm2._all_ out=liste(keep=memname) noprint; run;
proc sort data=liste nodupkey; by memname; run;
