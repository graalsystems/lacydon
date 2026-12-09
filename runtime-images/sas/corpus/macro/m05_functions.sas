/* graal-corpus
   exit: 0
   log: up=BONJOUR sub=onj scan=b idx=3 len=7 lo=bonjour
   log: date=ok
   log: n=3
   construct: %UPCASE, %SUBSTR, %SCAN, %INDEX, %LENGTH, %SYSFUNC, %LOWCASE
*/
%let s = Bonjour;
%put up=%upcase(&s) sub=%substr(&s, 2, 3) scan=%scan(a b c, 2) idx=%index(&s, nj) len=%length(&s) lo=%lowcase(&s);
%let d = %sysfunc(mdy(1, 15, 2024), date9.);
%macro chk; %if &d = 15JAN2024 %then %put date=ok; %else %put date=ko &d; %mend;
%chk
data x; do i = 1 to 3; output; end; run;
%let dsid = %sysfunc(open(work.x));
%let nobs = %sysfunc(attrn(&dsid, nobs));
%let rc = %sysfunc(close(&dsid));
%put n=&nobs;
