<#--
 #%L
 Graal Platform
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#import "_otel-env.ftl" as otelenv>
<#import "_kerberos.ftl" as krb5>
<#-- ADR 0114, lot K1, seconde partie (2026-11-23) : avec un ticket Kerberos, CHAQUE worker a sa propre paire
     kinit + krb5-renew (la keytab ne passe jamais d'un pod à l'autre) et le cache en lecture seule ; le worker
     écrit le core-site.xml kerbérisé (kerberos.hadoop.sh.ftl) avant de démarrer, et ses executors en héritent
     (HADOOP_CONF_DIR sur leur classpath, KRB5CCNAME, JDK_JAVA_OPTIONS). Un executor de Spark standalone tourne sous un
     utilisateur DISTANT (SparkHadoopUtil#createSparkUser : createRemoteUser, auth SIMPLE, seules les Credentials sont
     recopiées) et ce mode n'a pas de gestionnaire de jetons (StandaloneSchedulerBackend) : le ticket du pod ne lui sert
     donc pas pour HDFS. Le worker obtient lui-même, de son ticket, les jetons de délégation HDFS des namenodes cités
     (spark.distributed.tokens.sh.ftl, HADOOP_TOKEN_FILE_LOCATION, volume en mémoire), que ses executors chargent. -->
<#assign krb5Pod = (kerberos?? && runCredentialsSecret??)>
<#-- Revue sécurité du 2026-11-23 : (n° 2) le master standalone ne parle ni à HDFS ni au métastore — il n'a NI keytab NI
     ticket ; (n° 1) les workers naissent SUSPENDUS (Job `suspend`) et RunEventWatcher les reprend quand le conteneur du
     driver démarre, donc après SON kinit réussi : une keytab au mauvais kvno ne coûte qu'UNE demande au KDC (un AD
     compte chaque « Preauthentication failed » pour verrouiller le compte de service du client), pas une par pod. -->
<#-- Spark DISTRIBUÉ (2026-10-10, registre F4.1, ADR 0018 et 0036 ; fiche orchestrateur-runs §3.3) : le
     master et les workers standalone d'UN run, créés par graal-api APRÈS le Job du driver, et possédés par
     lui (le GC les supprime avec lui ; RunEventWatcher les supprime dès la fin du driver). Aucun objet
     hors du Role graal-scheduler : un Service sans IP et deux Jobs. Les pods portent graal.systems/run-id :
     la NetworkPolicy du run (ADR 0019), créée avant le driver, les isole déjà. -->
<#assign sd = sparkDistributed>
<#macro labels member>
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
    graal.systems/run-id: ${run.id}
    graal.systems/tenant: "${tenant.id?json_string}"
    graal.systems/project: "${job.projectId?json_string}"
    graal.systems/member: ${member}
    type: spark
</#macro>
<#macro owner>
  ownerReferences:
    - apiVersion: ${ownerApiVersion}
      kind: ${ownerKind}
      name: ${ownerName}
      uid: ${ownerUid}
</#macro>
<#macro auth>
            - name: _SPARK_AUTH_SECRET
              valueFrom:
                secretKeyRef:
                  name: ${runCredentialsSecret}
                  key: ${sd.authSecretKey}
</#macro>
<#macro podSpec member hostname="">
<#local krb5Member = krb5Pod && member == "worker">
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      restartPolicy: Never
<#if hostname?has_content>
      hostname: ${hostname}
      subdomain: ${sd.service}
</#if>
      enableServiceLinks: false
<#if runnerImagePullSecret?has_content>
      imagePullSecrets:
      - name: ${runnerImagePullSecret}
</#if>
      volumes:
        - name: tmp-volume
          emptyDir: {}
        - name: workspace-volume
          emptyDir: {}
<#if krb5Member>
<@krb5.volumes pad="        "/>
<#if !((kerberos.delegationTokens)!false) && (kerberos.namenodes![])?has_content>
        - name: hadoop-tokens-volume
          emptyDir:
            medium: Memory
            sizeLimit: 1Mi
</#if>
      <#-- Le SIGTERM de fin de run annule les jetons de délégation (spark.distributed.tokens.sh.ftl) : 60 s pour le faire. -->
      terminationGracePeriodSeconds: 60
      initContainers:
<@krb5.initContainers pad="        " secret=runCredentialsSecret/>
</#if>
</#macro>
---
apiVersion: v1
kind: Service
metadata:
  name: ${sd.service}
  namespace: ${namespace}
  labels:
<@labels member="service"/>
<@owner/>
spec:
  clusterIP: None
  publishNotReadyAddresses: true
  selector:
    graal.systems/run-id: ${run.id}
    graal.systems/member: master
  ports:
    - name: master
      port: ${sd.masterPort?c}
      targetPort: ${sd.masterPort?c}
    - name: master-ui
      port: ${sd.masterUiPort?c}
      targetPort: ${sd.masterUiPort?c}
---
apiVersion: batch/v1
kind: Job
metadata:
  name: ${key}-master
  namespace: ${namespace}
  labels:
<@labels member="master"/>
<@owner/>
spec:
  backoffLimit: 0
  activeDeadlineSeconds: ${job.timeoutSeconds?c}
  template:
    metadata:
      labels:
        pod_type: spark-master
<@indent count=4><@labels member="master"/></@indent>
    spec:
<@podSpec member="master" hostname="master"/>
      containers:
        - name: master
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          image: ${image}
          imagePullPolicy: IfNotPresent
          command: ["/opt/spark/bin/spark-class", "org.apache.spark.deploy.master.Master",
                    "--host", "${sd.masterHost}", "--port", "${sd.masterPort?c}", "--webui-port", "${sd.masterUiPort?c}"]
          env:
          <@otelenv.env pad="            "/>
            - name: SPARK_NO_DAEMONIZE
              value: "true"
            - name: SPARK_DAEMON_MEMORY
              value: 512m
            - name: SPARK_LOG_DIR
              value: /tmp
            - name: SPARK_MASTER_OPTS
              value: "-Dspark.authenticate=true -Dspark.network.crypto.enabled=true -Djava.io.tmpdir=/tmp"
<@auth/>
          ports:
            - name: master
              containerPort: ${sd.masterPort?c}
            - name: master-ui
              containerPort: ${sd.masterUiPort?c}
          resources:
            limits:
              cpu: "1"
              memory: 1024M
            requests:
              cpu: 250m
              memory: 1024M
          volumeMounts:
            - name: tmp-volume
              mountPath: /tmp
            - name: workspace-volume
              mountPath: /workspace
---
apiVersion: batch/v1
kind: Job
metadata:
  name: ${key}-worker
  namespace: ${namespace}
  labels:
<@labels member="worker"/>
<#if krb5Pod>
    graal.systems/kerberos-gate: driver
</#if>
<@owner/>
spec:
<#if krb5Pod>
  suspend: true
</#if>
  completionMode: Indexed
  completions: ${sd.workers?c}
  parallelism: ${sd.workers?c}
  backoffLimit: 0
  activeDeadlineSeconds: ${job.timeoutSeconds?c}
  template:
    metadata:
      labels:
        pod_type: spark-worker
<@indent count=4><@labels member="worker"/></@indent>
    spec:
<@podSpec member="worker"/>
      containers:
        - name: worker
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          image: ${image}
          imagePullPolicy: IfNotPresent
          command: ["/bin/bash", "-c"]
          <#-- Le worker s'annonce par son IP (POD_IP) ; ses exécuteurs écrivent stdout et stderr sous
               /workspace/work/<application>/<exécuteur>/, pas sur la sortie du conteneur : graal-api ne
               lit que celle-ci (journal en direct, archive). Chaque fichier d'exécuteur y est donc recopié
               dès qu'il apparaît, par une boucle bash qui ouvre le fichier UNE fois et garde sa position :
               ni réouverture ni retour en arrière, donc ni doublon ni fragment de ligne (tail -F relisait la fin
               d'une ligne à l'arrêt de l'exécuteur, #228). Une ligne pas encore terminée attend son saut de
               ligne. La boucle s'arrête avec le worker (le tail de uutils, Ubuntu 26.04, ignorait --pid avec -F)
               après un dernier tour ; un dernier balayage rattrape les fichiers apparus juste avant sa fin. Tout
               est lu par le builtin read : le cat de uutils écrit par splice() et peut rester bloqué. -->
          args:
            - |
<#if krb5Pod>
<@indent count=14>
<#include "kerberos.hadoop.sh.ftl">
<#include "spark.distributed.tokens.sh.ftl">
</@indent>
</#if>
              /opt/spark/bin/spark-class org.apache.spark.deploy.worker.Worker --cores ${sd.workerCores?c} --memory ${sd.workerOfferedMemoryMb?c}m --host "$POD_IP" --work-dir /workspace/work ${sd.masterUrl} &
              worker=$!
              trap 'kill -TERM $worker 2>/dev/null' TERM INT
              (
                seen=" "
                while :; do
                  alive=0
                  kill -0 $worker 2>/dev/null && alive=1
                  for f in /workspace/work/*/*/stdout /workspace/work/*/*/stderr; do
                    [ -f "$f" ] || continue
                    case "$seen" in *" $f "*) continue ;; esac
                    seen="$seen$f "
                    if [ $alive = 1 ]; then
                      (
                        exec 3< "$f"
                        part=""
                        last=0
                        while :; do
                          kill -0 $worker 2>/dev/null || last=1
                          while IFS= read -r l <&3; do printf '%s\n' "$part$l"; part=""; done
                          part="$part$l"
                          [ $last = 1 ] && break
                          sleep 0.5
                        done
                        [ -z "$part" ] || printf '%s\n' "$part"
                      ) &
                    else
                      while IFS= read -r l || [ -n "$l" ]; do printf '%s\n' "$l"; done < "$f"
                    fi
                  done
                  [ $alive = 1 ] || break
                  sleep 1
                done
                wait
              ) &
              copy=$!
              wait $worker
              code=$?
              if kill -0 $worker 2>/dev/null; then wait $worker; code=$?; fi
              wait $copy
<#if krb5Pod && !((kerberos.delegationTokens)!false) && (kerberos.namenodes![])?has_content>
              graal_cancel_hadoop_tokens
</#if>
              exit $code
          env:
          <@otelenv.env pad="            "/>
            - name: POD_IP
              valueFrom:
                fieldRef:
                  fieldPath: status.podIP
            - name: SPARK_NO_DAEMONIZE
              value: "true"
            - name: SPARK_DAEMON_MEMORY
              value: ${sd.workerDaemonMb?c}m
            - name: SPARK_LOG_DIR
              value: /tmp
            - name: SPARK_LOCAL_DIRS
              value: /tmp
            - name: SPARK_WORKER_OPTS
              value: "-Dspark.authenticate=true -Dspark.network.crypto.enabled=true -Djava.io.tmpdir=/tmp"
<@auth/>
<#if krb5Pod>
<@krb5.env pad="            " javaOptions=true/>
</#if>
          resources:
            limits:
              cpu: ${sd.workerCores?c}
              memory: ${sd.workerMemoryMb?c}M
            requests:
              cpu: ${sd.workerCores?c}
              memory: ${sd.workerMemoryMb?c}M
          volumeMounts:
            - name: tmp-volume
              mountPath: /tmp
            - name: workspace-volume
              mountPath: /workspace
<#if krb5Pod>
<@krb5.mount pad="            "/>
<#if !((kerberos.delegationTokens)!false) && (kerberos.namenodes![])?has_content>
            - name: hadoop-tokens-volume
              mountPath: /var/run/graal-hadoop-tokens
</#if>
</#if>
