/* autocall library: one file per macro, named after it */
%macro carre_auto(x);
  %eval(&x * &x)
%mend carre_auto;
