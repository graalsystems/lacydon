/* graal-corpus
   exit: 0
   tables: WORK.EMP
*/
data emp;
  input id 1-3 name $ 5-14 salary 16-21 dept $ 23-24;
  datalines;
101 Martin     045000 RH
102 Durand     052500 IT
103 Petit      .      IT
;
run;
