/* graal-corpus
   exit: 0
   tables: WORK.ALLP
   construct: macro qui génère des étapes, %DO sur une liste, SQL INTO, CALL EXECUTE
*/
data p; input region $ v; datalines;
nord 1
sud 2
nord 3
;
run;
proc sql noprint; select distinct region into :regs separated by ' ' from p order by region; quit;
%macro split;
  %let k = 1;
  %do %while (%scan(&regs, &k) ne );
    %let r = %scan(&regs, &k);
    data p_&r; set p; where region = "&r"; run;
    %let k = %eval(&k + 1);
  %end;
%mend;
%split
data allp; set p_nord p_sud; run;
