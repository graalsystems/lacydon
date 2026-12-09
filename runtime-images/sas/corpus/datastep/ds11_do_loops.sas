/* graal-corpus
   exit: 0
   tables: WORK.L
*/
data l;
  /* boucle itérative avec BY négatif, liste, WHILE et UNTIL */
  do i = 10 to 1 by -4;
    kind = 'iter '; v = i; output;
  end;
  do j = 2, 3, 5;
    kind = 'list '; v = j; output;
  end;
  n = 0;
  do while (n < 3);
    n + 1;
  end;
  kind = 'while'; v = n; output;
  k = 0;
  do until (k >= 5);
    k = k + 2;
  end;
  kind = 'until'; v = k; output;
  keep kind v;
run;
