/* graal-corpus
   exit: 0
   tables: WORK.IN, WORK.BACK
   construct: INFILE, FILE, PUT, FILENAME
*/
filename src 'notes.csv';
data in;
  infile src dsd firstobs=2;
  input eleve :$10. note;
run;
data _null_;
  set in;
  file 'copie.csv' dsd;
  put eleve note;
run;
data back;
  infile 'copie.csv' dsd;
  input eleve :$10. note;
  double = note * 2;
run;
