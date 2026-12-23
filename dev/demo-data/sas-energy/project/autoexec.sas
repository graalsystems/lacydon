/* Run parameters. In graal, these are the job's environment variables ("Environment" tab);
   outside graal, those of the session. Each parameter has a default value. */
options nocenter mautosource sasautos=('macros' sasautos) mprint;

%macro parameter(name, default);
  %global &name;
  %if %sysfunc(envlen(%upcase(&name))) > 0 %then %let &name = %sysfunc(sysget(%upcase(&name)));
  %else %let &name = &default;
  %put NOTE: parameter %upcase(&name) = &&&name;
%mend parameter;

%parameter(year, 2024)
%parameter(datadir, data)
%parameter(region_focus, 44)
%parameter(output, local)
%parameter(quality_threshold, 0.01)

%let nb_regions = 12;
