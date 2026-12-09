/* Contrôle qualité d'une table importée : clé en double, valeurs manquantes par variable.
   Écrit WORK.QUALITE_<table>. Une clé en double arrête le programme (ERROR) ; une variable qui dépasse le
   taux de manquants &seuil_qualite donne un WARNING. */
%macro controle_qualite(table=, cle=, vars=);
  %local nb nbcle i v nmiss taux cles;
  %let cles =;
  %let i = 1;
  %do %while (%scan(&cle, &i, %str( )) ne );
    %if &i > 1 %then %let cles = &cles,;
    %let cles = &cles %scan(&cle, &i, %str( ));
    %let i = %eval(&i + 1);
  %end;
  proc sql noprint;
    select count(*) into :nb trimmed from &table;
    select count(*) into :nbcle trimmed from (select distinct &cles from &table);
  quit;
  %if &nb ne &nbcle %then %do;
    %put ERROR: &table : %eval(&nb - &nbcle) clé(s) (&cle) en double sur &nb lignes.;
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
    %if %sysevalf(&taux > &seuil_qualite) %then
      %put WARNING: &table : &v manquante sur &nmiss lignes (taux &taux, seuil &seuil_qualite).;
    %let i = %eval(&i + 1);
  %end;
  %log_etape(Contrôle qualité &table : &nb lignes - clé (&cle) unique - %eval(&i - 1) variable(s) contrôlée(s))
%mend controle_qualite;
