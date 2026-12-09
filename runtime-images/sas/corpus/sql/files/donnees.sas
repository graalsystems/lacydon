data emp;
  input id name $ dept $ salary;
  datalines;
1 Ana IT 3000
2 Ben IT 2500
3 Cid RH 2000
4 Dan . 1800
5 Eve RH .
;
run;
data dept;
  input dept $ libelle :$20.;
  datalines;
IT Informatique
RH Ressources
FI Finance
;
run;
