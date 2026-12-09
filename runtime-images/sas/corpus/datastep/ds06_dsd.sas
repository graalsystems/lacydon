/* graal-corpus
   exit: 0
   tables: WORK.C
*/
data c;
  infile datalines dsd dlm=',' truncover;
  input id name :$20. city :$15. score;
  datalines;
1,"Dupont, Jean",Paris,12.5
2,Martin,,15
3,"Le ""Grand""",Nice,
;
run;
