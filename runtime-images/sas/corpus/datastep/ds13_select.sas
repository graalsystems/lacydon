/* graal-corpus
   exit: 0
   tables: WORK.S
*/
data s;
  input code $ amount;
  length label $ 10;
  select (code);
    when ('A', 'B') label = 'groupe1';
    when ('C') do;
      label = 'groupe2';
      amount = amount * 2;
    end;
    otherwise label = 'autre';
  end;
  select;
    when (amount > 100) size = 3;
    when (amount > 10) size = 2;
    otherwise size = 1;
  end;
  datalines;
A 5
C 60
B 200
Z 1
;
run;
