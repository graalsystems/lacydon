## Spark
docker run --rm -it graalsystems/spark:3.3.1-release-1 /bin/bash

runtime="apachespark3.3.1"
RES=$(ls -l /opt/spark/jars/ | grep jar | awk '{print $9}')
for i in $RES; do
    id=$(echo $i | sed 's/\.[^.]*$//')
    version=$(echo $id | sed -nre 's/^[^0-9]*(([0-9]+\.)*[0-9]+.*)/\1/p')
    reference=${id%-$version*}
    echo "$runtime;$id;$reference;$version"
done 

## Tensorflow
docker run --rm -it graalsystems/graalsystems/tensorflow:2.7.1-release-1 /bin/bash

runtime="tensorflow2.7.1"
RES=$(pip freeze)
for i in $RES; do
    id=$(echo $i | sed 's/==/-/')
    version=$(echo $id | sed -nre 's/^[^0-9]*(([0-9]+\.)*[0-9]+.*)/\1/p')
    reference=${id%-$version*}
    echo "$runtime;$id;$reference;$version"
done

## Flink
docker run --rm -it graalsystems/flink:1.14.0-release-1 /bin/bash

runtime="apacheflink1.14.0"
RES=$(ls -l /opt/flink/lib/ | grep jar | awk '{print $9}')
for i in $RES; do
    id=$(echo $i | sed 's/\.[^.]*$//')
    version=$(echo $id | sed -nre 's/^[^0-9]*(([0-9]+\.)*[0-9]+.*)/\1/p')
    reference=${id%-$version*}
    echo "$runtime;$id;$reference;$version"
done
RES=$(ls -l /opt/flink/opt/ | grep jar | awk '{print $9}')
for i in $RES; do
    id=$(echo $i | sed 's/\.[^.]*$//')
    version=$(echo $id | sed -nre 's/^[^0-9]*(([0-9]+\.)*[0-9]+.*)/\1/p')
    reference=${id%-$version*}
    echo "$runtime;$id;$reference;$version"
done 
