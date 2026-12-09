/* graal-corpus
   exit: 0
   tables: WORK.A, WORK.S, WORK.DT, WORK.META
   log: MINGUO
   construct: LIBNAME (répertoire), lecture .sas7bdat, ACCESS=READONLY
*/
libname src 'data' access=readonly;
data a; set src.airline(obs=3 keep=year y); y = round(y, 0.001); run;
proc means data=src.airline noprint; var y; output out=s(drop=_type_ _freq_) n=n; run;
data dt; set src.datetime(keep=date1 date2 obs=2); run;
proc contents data=src.datetime out=meta(keep=name format) noprint; run;
