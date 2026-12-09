/* graal-corpus
   exit: 3
   error: PROC SQL CONNECT
*/
proc sql;
  connect to postgres (server="h");
quit;
