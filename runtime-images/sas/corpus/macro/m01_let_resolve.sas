/* graal-corpus
   exit: 0
   tables: WORK.R
   log: v=abc / suffixe=abcxyz / point=abc.txt / indirect=valeur2
   construct: %LET, &var, &var., &&var&n
*/
%let v = abc;
%let n = 2;
%let val2 = valeur2;
%put v=&v / suffixe=&v.xyz / point=&v..txt / indirect=&&val&n;
%let lib = work;
data &lib..r;
  s = "&v";
  t = '&v';
run;
