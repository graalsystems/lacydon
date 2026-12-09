/* graal-corpus
   exit: 0
   tables: WORK.V, WORK.V2
   construct: PROC IMPORT, PROC EXPORT, DBMS=CSV
*/
proc import datafile='ventes.csv' out=v dbms=csv replace; getnames=yes; run;
proc export data=v outfile='ventes_out.csv' dbms=csv replace; run;
proc import datafile='ventes_out.csv' out=v2 dbms=csv replace; run;
