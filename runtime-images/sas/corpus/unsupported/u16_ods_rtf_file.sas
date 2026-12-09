/* graal-corpus
   exit: 3
   error: ODS RTF
*/
data a; x = 1; run;
ods rtf file='rapport.rtf';
proc print data=a; run;
ods rtf close;
