/* graal-corpus
   exit: 0
   tables: WORK.P
*/
/* une variable caractère garde sa longueur dans une concaténation (blancs de fin) */
data p;
  length a $ 6 b $ 4;
  a = 'ab'; b = 'cd';
  raw = a || b;
  trimmed = trim(a) || b;
  cx = catx('-', a, b, 'e');
  l1 = length(a);
  l2 = lengthc(a);
  l3 = length(raw);
run;
