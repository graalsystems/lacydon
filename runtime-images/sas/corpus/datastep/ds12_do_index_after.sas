/* graal-corpus
   exit: 0
   tables: WORK.IDX
*/
data idx;
  do i = 1 to 3;
  end;
  /* l'indice vaut la première valeur au-delà de la borne */
  after = i;
  do j = 1 to 10;
    if j = 4 then leave;
  end;
  left = j;
  total = 0;
  do k = 1 to 5;
    if k = 2 then continue;
    total = total + k;
  end;
  keep after left total;
run;
