/* Formats du projet. Les classes de température viennent d'une table de paramétrage (CNTLIN=) ; les
   régions, du référentiel Excel. Le métier fait évoluer les fichiers, pas le code. */
data ctl_regions;
  set ref_regions(rename=(code_insee_region=c libelle=label));
  length fmtname $ 8 start $ 8 type $ 1;
  fmtname = 'REGION'; type = 'N';
  start = strip(put(c, 8.));
  keep fmtname type start label;
run;
proc format cntlin=ctl_regions; run;
proc format cntlin=ctl_temp; run;
proc format;
  value $saison 'Hiver' = '1 Hiver' 'Printemps' = '2 Printemps' 'Été' = '3 Été' 'Automne' = '4 Automne';
  value ouvref 1 = 'Jour ouvré' 0 = 'Week-end';
run;
