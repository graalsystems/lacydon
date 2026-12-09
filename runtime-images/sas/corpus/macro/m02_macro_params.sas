/* graal-corpus
   exit: 0
   tables: WORK.SQUARES, WORK.CUBES
   construct: %MACRO, paramètres positionnels et par mot-clé, %DO, %EVAL
*/
%macro powers(out, p, n=3);
  data &out;
    %do i = 1 %to &n;
      v&i = &i ** &p;
    %end;
    total = sum(of v1-v&n);
  run;
%mend powers;
%powers(squares, 2)
%powers(cubes, 3, n=2)
