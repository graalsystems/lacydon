/* graal-corpus
   exit: 0
   tables: WORK.F
   construct: SUBSTR, SCAN, UPCASE, LOWCASE, PROPCASE, STRIP, TRIM, LEFT, COMPRESS, COMPBL, INDEX, FIND, TRANWRD, TRANSLATE, CATS, CATX, COUNTW, REVERSE, REPEAT, QUOTE, LENGTHN, INDEXC, VERIFY
*/
data f;
  length s $ 30;
  s = '  Jean-Pierre de La Fontaine ';
  sub = substr(s, 3, 4);
  w2 = scan(s, 2, ' ');
  w2b = scan(s, 2);
  wl = scan(s, -1, ' ');
  up = upcase(strip(s));
  lo = lowcase(strip(s));
  pc = propcase('le PETIT prince');
  st = strip(s);
  lf = left(s);
  cp = compress(s);
  cpd = compress('a1b2c3', '0123456789');
  cpk = compress('a1b2c3', , 'kd');
  cb = compbl('a   b    c');
  ix = index(s, 'de');
  fd = find(s, 'LA', 'i');
  tw = tranwrd(s, 'de La', 'du');
  tl = translate('abc', 'xy', 'ab');
  ca = cats(' a ', 'b', 3);
  cx = catx(', ', 'x', ' ', 'y', 2.5);
  nw = countw(s, ' ');
  rv = reverse('abc');
  rp = repeat('ab', 2);
  qt = quote('it"s');
  ln = lengthn('');
  l1 = length('');
  ic = indexc('hello', 'ol');
  vf = verify('abc1', 'abc');
run;
