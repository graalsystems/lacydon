/* graal-corpus
   exit: 0
   tables: WORK.RES
   construct: CALL SYMPUT dans une macro, exécution d'étape suspendant la macro
*/
%macro two;
  data _null_;
    call symputx('cnt', 42);
  run;
  data res;
    v = &cnt;
  run;
%mend;
%two
