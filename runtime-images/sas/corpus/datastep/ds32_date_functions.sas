/* graal-corpus
   exit: 0
   tables: WORK.D
   construct: MDY, YEAR, MONTH, DAY, QTR, WEEKDAY, INTCK, INTNX, DATEPART, TIMEPART, DHMS, HMS, YRDIF, littéraux de date
*/
data d;
  d0 = '01JAN1960'd;
  d1 = mdy(3, 15, 2024);
  d2 = '31DEC2024'd;
  y = year(d1); m = month(d1); dd = day(d1); q = qtr(d1); wd = weekday(d1);
  mo = intck('month', d1, d2);
  yr = intck('year', '31DEC2023'd, '01JAN2024'd);
  dy = intck('day', d1, d2);
  wk = intck('week', '01JAN2024'd, '15JAN2024'd);
  mc = intck('month', '15JAN2024'd, '14FEB2024'd, 'c');
  nb = intnx('month', d1, 1);
  ne = intnx('month', d1, 0, 'e');
  ns = intnx('month', '31JAN2024'd, 1, 's');
  ny = intnx('year', d1, -1, 'b');
  dt = dhms(d1, 13, 30, 15);
  dp = datepart(dt);
  tp = timepart(dt);
  hm = hms(1, 2, 3);
  age = yrdif('15MAR2000'd, d1, 'AGE');
  t1 = '13:30:15't;
run;
