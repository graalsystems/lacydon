/* 03 — Indicateurs : bilan annuel par région, mensuel, mix de production, thermosensibilité. */
%log_etape(03 indicateurs)

proc summary data=jour_region nway;
  class zone libelle;
  var conso_mwh production_mwh nucleaire_mwh eolien_mwh solaire_mwh hydraulique_mwh thermique_mwh bio_mwh;
  output out=annuel(drop=_type_ _freq_) sum=;
run;

proc sql;
  create table synthese as
  select a.zone, a.libelle,
         a.conso_mwh / 1e6 as conso_twh format=8.2 label='Consommation (TWh)',
         a.production_mwh / 1e6 as production_twh format=8.2 label='Production (TWh)',
         calculated production_twh - calculated conso_twh as solde_twh format=8.2 label='Solde (TWh)',
         (a.eolien_mwh + a.solaire_mwh + a.hydraulique_mwh + a.bio_mwh) / a.production_mwh
           as part_enr format=percent8.1 label='Part renouvelable',
         p.pointe_mw format=comma10.0 label='Pointe (MW)'
  from annuel as a
  inner join (select libelle, max(pointe_mw) as pointe_mw from jour_region group by libelle) as p
    on a.libelle = p.libelle
  order by a.zone, a.libelle;
quit;

proc means data=jour_region noprint nway;
  class code_insee_region libelle mois;
  var conso_mwh tmoy part_enr;
  output out=mensuel(drop=_type_ _freq_) sum(conso_mwh)=conso_mwh mean(tmoy)=tmoy mean(part_enr)=part_enr;
run;

data mensuel;
  set mensuel;
  conso_gwh = conso_mwh / 1000;
  format conso_gwh comma10.1 tmoy 6.1 part_enr percent8.1;
  label conso_gwh = 'Consommation (GWh)' tmoy = 'Température moyenne (°C)';
run;

/* Mix national par filière (PROC TRANSPOSE des totaux). */
proc summary data=jour_region nway;
  var nucleaire_mwh hydraulique_mwh eolien_mwh solaire_mwh thermique_mwh bio_mwh;
  output out=national(drop=_type_ _freq_) sum=;
run;
proc transpose data=national out=mix(rename=(_name_=filiere col1=mwh));
run;
data mix;
  set mix;
  length libelle_filiere $ 20;
  select (filiere);
    when ('nucleaire_mwh')   libelle_filiere = 'Nucléaire';
    when ('hydraulique_mwh') libelle_filiere = 'Hydraulique';
    when ('eolien_mwh')      libelle_filiere = 'Éolien';
    when ('solaire_mwh')     libelle_filiere = 'Solaire';
    when ('thermique_mwh')   libelle_filiere = 'Thermique';
    otherwise                libelle_filiere = 'Bioénergies';
  end;
  twh = mwh / 1e6;
  format twh 8.1;
run;

/* Thermosensibilité : pente (MWh par °C) de la consommation des jours ouvrés sous 15 °C, par moindres carrés. */
proc sql;
  create table thermo as
  select libelle, zone, count(*) as jours label='Jours ouvrés < 15 °C',
         (sum(tmoy * conso_mwh) - sum(tmoy) * sum(conso_mwh) / count(*)) /
         (sum(tmoy * tmoy) - sum(tmoy) * sum(tmoy) / count(*)) as pente format=comma10.0
           label='Pente (MWh/jour par °C)',
         mean(conso_mwh) as conso_moy format=comma12.0 label='Conso. moyenne (MWh/jour)'
  from jour_region
  where tmoy is not missing and tmoy < 15 and ouvre = 1
  group by libelle, zone
  order by calculated pente;
quit;

data focus;
  set jour_region;
  where code_insee_region = &region_focus;
  conso_gwh = conso_mwh / 1000;
  label conso_gwh = 'Consommation (GWh/jour)' tmoy = 'Température moyenne (°C)';
run;
proc sql noprint;
  select libelle into :nom_focus trimmed from ref_regions where code_insee_region = &region_focus;
quit;
