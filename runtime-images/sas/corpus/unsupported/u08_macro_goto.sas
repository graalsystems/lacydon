/* graal-corpus
   exit: 3
   error: %GOTO
*/
%macro m;
  %goto fin;
  %fin: %put fin;
%mend;
%m
