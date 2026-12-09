/* graal-corpus
   exit: 0
   log: grand
   log: chaine=1
   log: decimal=1
   log: e1=7 e2=2 e3=1 e4=0 f1=2.5
   construct: %IF %THEN %ELSE, %EVAL, %SYSEVALF
*/
%macro test(x);
  %if &x > 10 %then %put grand;
  %else %put petit;
%mend;
%test(15)
%let a = abc;
%put chaine=%eval(&a = abc);
/* %EVAL compare 1.5 et 1 comme des chaînes, %SYSEVALF comme des nombres */
%put decimal=%sysevalf(1.5 > 1);
%put e1=%eval(1 + 2 * 3) e2=%eval(7 / 3) e3=%eval(2 >= 2 and 1) e4=%eval(not 1) f1=%sysevalf(5 / 2);
