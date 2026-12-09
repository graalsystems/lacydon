/* Paramètres du run. Dans graal, ce sont les variables d'environnement du job (onglet « Environnement ») ;
   hors graal, celles de la session. Chaque paramètre a une valeur par défaut. */
options nocenter mautosource sasautos=('macros' sasautos) mprint;

%macro parametre(nom, defaut);
  %global &nom;
  %if %sysfunc(envlen(%upcase(&nom))) > 0 %then %let &nom = %sysfunc(sysget(%upcase(&nom)));
  %else %let &nom = &defaut;
  %put NOTE: paramètre %upcase(&nom) = &&&nom;
%mend parametre;

%parametre(annee, 2024)
%parametre(donnees, donnees)
%parametre(region_focus, 44)
%parametre(sortie, local)
%parametre(seuil_qualite, 0.01)

%let nb_regions = 12;
