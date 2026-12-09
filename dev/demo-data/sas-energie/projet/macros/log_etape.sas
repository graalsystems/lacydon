/* Une ligne de journal horodatée, repérable dans les journaux du run. */
%macro log_etape(message);
  %put NOTE: [bilan %sysfunc(datetime(), e8601dt19.)] &message;
%mend log_etape;
