/* graal-corpus
   exit: 3
   error: ODS OUTPUT
*/
data a; x=1; run;
ods output summary=s;
proc means data=a; run;
