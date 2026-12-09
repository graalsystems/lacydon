/* graal-corpus
   exit: 0
   tables: WORK.F
*/
data f;
  input d date9. +1 amount comma8. +1 code $3. pct 5.2;
  format d yymmdd10.;
  datalines;
15MAR2024 1,234.50 ABC 1234
01JAN1960      100 XYZ 5
;
run;
