/* graal-corpus
   exit: 0
   tables: WORK.P
   construct: PUT, INPUT, formats DATE9 DDMMYY10 YYMMDD10 COMMA DOLLAR PERCENT Z BEST w.d MONYY DATETIME TIME
*/
data p;
  d = '05JUL2023'd;
  f1 = put(d, date9.);
  f2 = put(d, ddmmyy10.);
  f3 = put(d, yymmdd10.);
  f4 = put(d, mmddyy8.);
  f5 = put(d, monyy7.);
  f6 = put(d, yymmddn8.);
  f7 = put(1234567.891, comma12.2);
  f8 = put(1234.5, dollar10.2);
  f9 = put(0.256, percent8.1);
  f10 = put(42, z5.);
  f11 = put(3.14159, 6.3);
  f12 = put(1/3, best8.);
  f13 = put(dhms(d, 8, 5, 3), datetime19.);
  f14 = put(3725, time8.);
  f15 = put('abc', $5.);
  f16 = strip(put(12, 8.));
  i1 = input('2023-07-05', yymmdd10.);
  i2 = input('1,234.56', comma10.);
  i3 = input('05/07/2023', ddmmyy10.);
  i4 = input('12345', 5.2);
  i5 = input('xyz', 8.);
  i6 = input('  abc', $5.);
run;
