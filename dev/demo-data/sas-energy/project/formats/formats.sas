/* Project formats. The temperature classes come from a parameter table (CNTLIN=); the
   regions, from the Excel reference data. The business evolves the files, not the code. */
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
  value $saison 'Hiver' = '1 Winter' 'Printemps' = '2 Spring' 'Été' = '3 Summer' 'Automne' = '4 Autumn';
  value ouvref 1 = 'Working day' 0 = 'Weekend';
run;
