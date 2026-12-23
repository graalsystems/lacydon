/* graal-corpus
   exit: 0
   log: big
   log: string=1
   log: decimal=1
   log: e1=7 e2=2 e3=1 e4=0 f1=2.5
   construct: %IF %THEN %ELSE, %EVAL, %SYSEVALF
*/
%macro test(x);
  %if &x > 10 %then %put big;
  %else %put small;
%mend;
%test(15)
%let a = abc;
%put string=%eval(&a = abc);
/* %EVAL compares 1.5 and 1 as strings, %SYSEVALF as numbers */
%put decimal=%sysevalf(1.5 > 1);
%put e1=%eval(1 + 2 * 3) e2=%eval(7 / 3) e3=%eval(2 >= 2 and 1) e4=%eval(not 1) f1=%sysevalf(5 / 2);
