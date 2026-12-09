/* graal-corpus
   exit: 0
   tables: WORK.B
*/
data a;
  input k x y $;
  datalines;
1 10 a
2 20 b
3 30 c
4 40 d
;
run;
data b;
  set a(keep=k x rename=(x=val) where=(val > 15) firstobs=1 obs=2);
run;
