/* graal-corpus
   exit: 0
   tables: WORK.R
   log: v=abc / suffix=abcxyz / dot=abc.txt / indirect=value2
   construct: %LET, &var, &var., &&var&n
*/
%let v = abc;
%let n = 2;
%let val2 = value2;
%put v=&v / suffix=&v.xyz / dot=&v..txt / indirect=&&val&n;
%let lib = work;
data &lib..r;
  s = "&v";
  t = '&v';
run;
