/* graal-corpus
   exit: 0
   log: g=modified l=absent
   construct: %GLOBAL, %LOCAL, variable scope
*/
%let g = initial;
%macro m;
  %local l;
  %let l = local;
  %let g = modified;
%mend;
%m
%macro show; %if %symexist(l) %then %put g=&g l=present; %else %put g=&g l=absent; %mend;
%show
