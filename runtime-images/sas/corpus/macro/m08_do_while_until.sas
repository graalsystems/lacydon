/* graal-corpus
   exit: 0
   log: w=1 2 3
   log: u=10
   construct: %DO %WHILE, %DO %UNTIL
*/
%macro w;
  %let i = 1; %let out =;
  %do %while (&i <= 3);
    %let out = &out &i;
    %let i = %eval(&i + 1);
  %end;
  %put w=&out;
  %let k = 1;
  %do %until (&k >= 10);
    %let k = %eval(&k * 10);
  %end;
  %put u=&k;
%mend;
%w
