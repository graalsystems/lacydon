/* graal-corpus
   exit: 0
   tables: WORK.BOTH, WORK.ONLYA
*/
data a; input k va; datalines;
1 10
2 20
3 30
;
run;
data b; input k vb; datalines;
2 200
3 300
3 301
5 500
;
run;
data both onlya;
  merge a(in=ina) b(in=inb);
  by k;
  if ina and inb then output both;
  else if ina then output onlya;
run;
