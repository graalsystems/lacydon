/* A timestamped log line, easy to spot in the run logs. */
%macro log_step(message);
  %put NOTE: [balance %sysfunc(datetime(), e8601dt19.)] &message;
%mend log_step;
