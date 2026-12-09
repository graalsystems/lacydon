/* bibliothèque d'autocall : un fichier par macro, nommé comme elle */
%macro carre_auto(x);
  %eval(&x * &x)
%mend carre_auto;
