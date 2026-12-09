/* graal-corpus
   exit: 0
   tables: WORK.G
*/
data g;
  input score;
  length grade $ 5;
  if score >= 16 then grade = 'TB';
  else if score >= 14 then grade = 'B';
  else if score >= 10 then grade = 'P';
  else if missing(score) then grade = 'ABS';
  else grade = 'AJ';
  datalines;
18
15
11
.
4
;
run;
