/* graal-corpus
   exit: 0
   tables: WORK.A
   construct: tableaux implicites, DO OVER
*/
/* Tableaux implicites (sans dimension) : une variable d'indice partagée (_I_, jamais écrite) ou nommée ;
   la mention du tableau sans indice désigne l'élément courant ; DO OVER parcourt 1..DIM et laisse
   l'indice à DIM + 1. Forme du programme public du CDC (courbes de croissance 2000). */
data a;
  input x1-x3 y1-y3;
  array xs x1-x3;
  array ys y1-y3;
  array zs z1-z3;
  do over xs;
    zs = xs + ys;
    xs = xs * 10;
  end;
  array ws(k) w1-w2;
  do over ws; ws = k * 100; end;
  drop k;
  last_i = _i_;
  datalines;
1 2 3 10 20 30
4 . 6 40 50 60
;
run;
