/* graal-corpus
   exit: 0
   tables: WORK.Q
   log: list=a;b
   log: raw=&v
   construct: %STR, %NRSTR, %BQUOTE, %SUPERQ
*/
%let list = %str(a;b);
%put list=&list;
%let v = 1;
%put raw=%nrstr(&v);
%let t = %str(Rock%'n roll);
data q;
  t = "&t";
  n = countw("%bquote(&list)", ';');
run;
