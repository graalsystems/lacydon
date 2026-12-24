/* graal-corpus
   exit: 0
   tables: WORK.RES
   construct: CALL SYMPUT in a macro, step execution suspending the macro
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
