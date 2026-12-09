/* graal-corpus
   exit: 0
   log: g=modifié l=absent
   construct: %GLOBAL, %LOCAL, portée des variables
*/
%let g = initial;
%macro m;
  %local l;
  %let l = local;
  %let g = modifié;
%mend;
%m
%macro show; %if %symexist(l) %then %put g=&g l=present; %else %put g=&g l=absent; %mend;
%show
