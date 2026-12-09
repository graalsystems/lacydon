/* graal-corpus
   exit: 3
   error: LINK
*/
data a;
  link sub;
  return;
sub: x = 1;
  return;
run;
