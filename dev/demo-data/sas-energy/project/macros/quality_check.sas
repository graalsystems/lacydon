/* Quality check of an imported table: duplicate key, missing values per variable.
   Writes WORK.QUALITE_<table>. A duplicate key stops the program (ERROR); a variable that exceeds the
   missing-value rate &quality_threshold gives a WARNING. */
%macro quality_check(table=, key=, vars=);
  %local nb nbcle i v nmiss taux cles;
  %let cles =;
  %let i = 1;
  %do %while (%scan(&key, &i, %str( )) ne );
    %if &i > 1 %then %let cles = &cles,;
    %let cles = &cles %scan(&key, &i, %str( ));
    %let i = %eval(&i + 1);
  %end;
  proc sql noprint;
    select count(*) into :nb trimmed from &table;
    select count(*) into :nbcle trimmed from (select distinct &cles from &table);
  quit;
  %if &nb ne &nbcle %then %do;
    %put ERROR: &table : %eval(&nb - &nbcle) duplicate key(s) (&key) out of &nb rows.;
    %abort;
  %end;
  data qualite_&table;
    length table $ 32 variable $ 32;
    lignes = .; manquants = .; taux = .;
    format taux percent8.2;
    stop;
  run;
  %let i = 1;
  %do %while (%scan(&vars, &i) ne );
    %let v = %scan(&vars, &i);
    proc sql noprint;
      select nmiss(&v) into :nmiss trimmed from &table;
    quit;
    %let taux = %sysevalf(&nmiss / &nb);
    proc sql;
      insert into qualite_&table
        set table = "&table", variable = "&v", lignes = &nb, manquants = &nmiss, taux = &taux;
    quit;
    %if %sysevalf(&taux > &quality_threshold) %then
      %put WARNING: &table: &v missing on &nmiss rows (rate &taux, threshold &quality_threshold).;
    %let i = %eval(&i + 1);
  %end;
  %log_step(Quality check &table : &nb rows - key (&key) unique - %eval(&i - 1) variable(s) checked)
%mend quality_check;
