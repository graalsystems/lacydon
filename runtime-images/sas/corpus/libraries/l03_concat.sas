/* graal-corpus
   exit: 0
   tables: WORK.A, WORK.B, WORK.C
   construct: LIBNAME concaténée (bibliothèques déjà affectées), LENGTH numérique après SET
*/
/* LIBNAME x (a b) : lecture dans la première bibliothèque qui a la table, écriture dans la première.
   Forme des programmes qui appellent cdc-source-code.sas (refdir.CDCref_d lu dans WORK). LENGTH d'une
   variable numérique déjà lue : sans effet ni avertissement. */
libname perm 'concat';
data perm.ref; x = 1; run;
data a; x = 2; run;
libname both (work perm);
data b; set both.ref both.a; length x 3; run;
data both.c; y = 3; run;
data c; set work.c; run;
