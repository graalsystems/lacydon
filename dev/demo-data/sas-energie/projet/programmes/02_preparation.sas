/* 02 — Préparation : bilan journalier par région (énergie = puissance demi-horaire × 0,5 h), jointure des
   températures et du référentiel, saison, classe de température, part renouvelable. */
%log_etape(02 préparation - agrégation journalière)

proc sort data=eco_brut;
  by code_insee_region date heure;
run;

data journalier;
  set eco_brut;
  by code_insee_region date;
  where year(date) = &annee;  /* l'extrait ODRÉ est filtré en UTC : il déborde sur le 1er janvier suivant */
  array mw  {7} consommation thermique nucleaire eolien solaire hydraulique bioenergies;
  array mwh {7} conso_mwh thermique_mwh nucleaire_mwh eolien_mwh solaire_mwh hydraulique_mwh bio_mwh;
  retain conso_mwh thermique_mwh nucleaire_mwh eolien_mwh solaire_mwh hydraulique_mwh bio_mwh pointe_mw pas;
  if first.date then do;
    do i = 1 to dim(mwh);
      mwh{i} = 0;
    end;
    pointe_mw = .;
    pas = 0;
  end;
  do i = 1 to dim(mw);
    mwh{i} = mwh{i} + sum(mw{i}, 0) * 0.5;
  end;
  pointe_mw = max(pointe_mw, consommation);
  pas + 1;
  if last.date then output;
  keep code_insee_region libelle_region date conso_mwh thermique_mwh nucleaire_mwh eolien_mwh solaire_mwh
       hydraulique_mwh bio_mwh pointe_mw pas;
run;

proc sort data=temperatures(rename=(jour=date)) out=temp_tri;
  by code_insee_region date;
run;

data jour_temp;
  merge journalier(in=a) temp_tri(in=b keep=code_insee_region date tmin tmax tmoy) end=fin;
  by code_insee_region date;
  if a and not b then sans_temp + 1;
  if fin then call symputx('sans_temp', sans_temp);
  if a;
  length saison $ 9 classe_temp $ 24;
  mois = month(date);
  select;
    when (mois in (12, 1, 2)) saison = 'Hiver';
    when (mois in (3, 4, 5))  saison = 'Printemps';
    when (mois in (6, 7, 8))  saison = 'Été';
    otherwise                 saison = 'Automne';
  end;
  conso_gwh = conso_mwh / 1000;
  production_mwh = sum(thermique_mwh, nucleaire_mwh, eolien_mwh, solaire_mwh, hydraulique_mwh, bio_mwh);
  if production_mwh > 0 then
    part_enr = sum(eolien_mwh, solaire_mwh, hydraulique_mwh, bio_mwh) / production_mwh;
  classe_temp = put(tmoy, clastemp.);
  ouvre = (weekday(date) not in (1, 7));
  drop sans_temp;
  format part_enr percent8.1 conso_mwh production_mwh comma12.0 conso_gwh comma10.1 ouvre ouvref.;
run;

%if &sans_temp > 0 %then
  %put WARNING: &sans_temp jour(s)-région(s) sans température publiée (source ODRÉ) : classe « Inconnue », exclus de la thermosensibilité.;

proc sql;
  create table jour_region as
  select j.*, r.libelle, r.zone, r.chef_lieu
  from jour_temp as j inner join ref_regions as r
    on j.code_insee_region = r.code_insee_region
  order by j.code_insee_region, j.date;
quit;
