/* graal-corpus
   exit: 0
   tables: WORK.Q
   log: liste=a;b
   log: brut=&v
   construct: %STR, %NRSTR, %BQUOTE, %SUPERQ
*/
%let liste = %str(a;b);
%put liste=&liste;
%let v = 1;
%put brut=%nrstr(&v);
%let t = %str(Rock%'n roll);
data q;
  t = "&t";
  n = countw("%bquote(&liste)", ';');
run;
