/* graal-corpus
   exit: 0
   tables: WORK.INC
   construct: %INCLUDE
*/
%let factor = 3;
%include 'lib_include.sas';
data inc; x = %triple(5); run;
