/* graal-corpus
   exit: 0
   tables: WORK.P
*/
/* a character variable keeps its length in a concatenation (trailing blanks) */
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
