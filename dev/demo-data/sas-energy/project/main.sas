/* =====================================================================================================
   Regional electricity balance: main program.
   graal SAS demo project: several programs, autocall macros, business reference data
   (Excel workbook, CSV parameter table), parameters through environment variables, HTML and Excel
   reports, output to the lake (Iceberg) or to a directory.

   Data: RTE éCO2mix regional consolidated and definitive, daily regional temperatures
   (Weathernews France), published by ODRÉ under Licence Ouverte v2.0.
   ===================================================================================================== */
%include 'autoexec.sas';

%log_step(Start of the &year balance for &nb_regions regions — focus &region_focus)
%include 'programs/01_import.sas';
%include 'programs/02_preparation.sas';
%include 'programs/03_indicators.sas';
%include 'programs/04_report.sas';
%include 'programs/05_export.sas';
%log_step(End of the &year balance)
