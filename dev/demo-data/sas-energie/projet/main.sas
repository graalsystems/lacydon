/* =====================================================================================================
   Bilan électrique régional — programme principal.
   Projet SAS de démonstration graal : plusieurs programmes, macros d'autocall, référentiels métier
   (classeur Excel, table de paramétrage CSV), paramètres par variables d'environnement, rapports
   HTML et Excel, sortie vers le lac (Iceberg) ou un répertoire.

   Données : RTE éCO2mix régional consolidé et définitif, températures quotidiennes régionales
   (Weathernews France), publiées par ODRÉ sous Licence Ouverte v2.0.
   ===================================================================================================== */
%include 'autoexec.sas';

%log_etape(Début du bilan &annee pour &nb_regions régions — focus &region_focus)
%include 'programmes/01_import.sas';
%include 'programmes/02_preparation.sas';
%include 'programmes/03_indicateurs.sas';
%include 'programmes/04_rapport.sas';
%include 'programmes/05_export.sas';
%log_etape(Fin du bilan &annee)
