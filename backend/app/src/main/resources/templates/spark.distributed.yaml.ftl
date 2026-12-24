<#--
 #%L
 Graal Platform
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#import "_otel-env.ftl" as otelenv>
<#import "_kerberos.ftl" as krb5>
<#-- ADR 0114, lot K1, second part (2026-11-23): with a Kerberos ticket, EACH worker has its own kinit + krb5-renew
     pair (the keytab never passes from one pod to another) and the cache read-only; the worker
     writes the kerberized core-site.xml (kerberos.hadoop.sh.ftl) before starting, and its executors inherit it
     (HADOOP_CONF_DIR on their classpath, KRB5CCNAME, JDK_JAVA_OPTIONS). A standalone Spark executor runs under a
     REMOTE user (SparkHadoopUtil#createSparkUser: createRemoteUser, SIMPLE auth, only the Credentials are
     copied) and this mode has no token manager (StandaloneSchedulerBackend): the pod's ticket is therefore of no
     use to it for HDFS. The worker obtains itself, from its ticket, the HDFS delegation tokens of the listed namenodes
     (spark.distributed.tokens.sh.ftl, HADOOP_TOKEN_FILE_LOCATION, in-memory volume), which its executors load. -->
<#assign krb5Pod = (kerberos?? && runCredentialsSecret??)>
<#-- Security review of 2026-11-23: (no. 2) the standalone master talks neither to HDFS nor to the metastore — it has NO
     keytab and NO ticket; (no. 1) the workers are born SUSPENDED (Job `suspend`) and RunEventWatcher resumes them when
     the driver container starts, therefore after ITS successful kinit: a keytab with the wrong kvno only costs ONE
     request to the KDC (an AD counts each "Preauthentication failed" towards locking the customer's service account),
     not one per pod. -->
<#-- DISTRIBUTED Spark (2026-10-10, registry F4.1, ADR 0018 and 0036; record orchestrator-runs §3.3): the
     standalone master and workers of ONE run, created by graal-api AFTER the driver's Job, and owned by
     it (the GC deletes them with it; RunEventWatcher deletes them as soon as the driver ends). No object
     outside the graal-scheduler Role: a Service without IP and two Jobs. The pods carry graal.systems/run-id:
     the run's NetworkPolicy (ADR 0019), created before the driver, already isolates them. -->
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
      <#-- The end-of-run SIGTERM cancels the delegation tokens (spark.distributed.tokens.sh.ftl): 60 s to do it. -->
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
          <#-- The worker announces itself by its IP (POD_IP); its executors write stdout and stderr under
               /workspace/work/<application>/<executor>/, not to the container output: graal-api only
               reads the latter (live log, archive). Each executor file is therefore copied into it
               as soon as it appears, by a bash loop that opens the file ONCE and keeps its position:
               no reopening and no going back, hence no duplicate and no line fragment (tail -F reread the end
               of a line when the executor stopped, #228). A line not yet finished waits for its line
               break. The loop stops with the worker (the uutils tail, Ubuntu 26.04, ignored --pid with -F)
               after a last pass; a final sweep catches the files that appeared just before its end. Everything
               is read with the read builtin: the uutils cat writes through splice() and may stay blocked. -->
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
