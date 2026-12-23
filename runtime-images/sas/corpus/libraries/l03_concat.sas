/* graal-corpus
   exit: 0
   tables: WORK.A, WORK.B, WORK.C
   construct: concatenated LIBNAME (already assigned libraries), numeric LENGTH after SET
*/
/* LIBNAME x (a b): reads from the first library that has the table, writes to the first one.
   Shape of the programs that call cdc-source-code.sas (refdir.CDCref_d read in WORK). LENGTH of an
   already read numeric variable: no effect and no warning. */
libname perm 'concat';
data perm.ref; x = 1; run;
data a; x = 2; run;
libname both (work perm);
data b; set both.ref both.a; length x 3; run;
data both.c; y = 3; run;
data c; set work.c; run;
