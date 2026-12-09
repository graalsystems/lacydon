/* graal-corpus
   exit: 0
   tables: WORK.ACR, WORK.CNT, WORK.FMT1, WORK.FMT2
   construct: PROC REPORT, ACROSS, _Cn_, BY, ORDER=FREQ, ORDER=INTERNAL, format utilisateur (ORDER=FORMATTED), COMPUTE BEFORE, variable temporaire
*/
/* Sorties calculées à la main :
   ACR (BY annee) : colonnes 1 region, 2 T1/ca, 3 T2/ca, 4 tot, 5 ecart = _c3_ - _c2_.
     2024 : Est T1 10, T2 20, tot 30, écart 10 ; Ouest T1 5+7=12, T2 sans observation (.), tot 12, écart . ;
            total 22, 20, 42, -2.
     2025 : Est T1 3, T2 ., tot 3 ; Ouest T1 ., T2 8+2=10 ; total 3, 10, 13, 7.
   CNT : ACROSS seul = N ; ORDER=FREQ : Ouest (4 obs) avant Est (3) ; 2024/2025 : Ouest 2/2, Est 2/1.
   FMT1 : $reg. (Est='Zone B', Ouest='Zone A'), ORDER=FORMATTED -> Ouest d'abord ; ca Ouest 5+7+8+2=22,
     Est 10+20+3=33 ; part = ca.sum / tot, tot retenu par COMPUTE BEFORE = 55 : 0,4 et 0,6.
   FMT2 : ORDER=INTERNAL -> Est puis Ouest. */
data ventes2;
  input annee trim $ region $ ca;
  datalines;
2024 T1 Est 10
2024 T2 Est 20
2024 T1 Ouest 5
2024 T1 Ouest 7
2025 T1 Est 3
2025 T2 Ouest 8
2025 T2 Ouest 2
;
run;
proc report data=ventes2 nowd out=acr;
  by annee;
  column region trim,ca ca=tot ecart;
  define region / group;
  define trim / across 'Trimestre';
  define ca / sum;
  define tot / sum 'Total';
  define ecart / computed;
  compute ecart;
    ecart = _c3_ - _c2_;
  endcomp;
  rbreak after / summarize;
run;
proc report data=ventes2 nowd out=cnt;
  column region annee;
  define region / group order=freq;
  define annee / across;
run;
proc format;
  value $reg 'Est'='Zone B' 'Ouest'='Zone A';
run;
proc report data=ventes2 nowd out=fmt1;
  column region ca part;
  define region / group format=$reg.;
  define ca / sum;
  define part / computed format=percent8.1;
  compute before;
    tot = ca.sum;
  endcomp;
  compute part;
    part = ca.sum / tot;
  endcomp;
run;
proc report data=ventes2 nowd out=fmt2;
  column region ca;
  define region / group format=$reg. order=internal;
  define ca / sum;
run;
