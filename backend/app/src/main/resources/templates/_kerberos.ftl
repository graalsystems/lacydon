<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0114, lot K1 (2026-11-22): the Kerberos ticket of a run pod, as reusable fragments. A pod that carries a
 ticket receives, and nothing else:

   - two IN-MEMORY, bounded volumes: `krb5-volume` (krb5.conf rendered by graal-api + ticket cache) and
     `krb5-keytab-volume` (the keytab);
   - the ORDINARY init container `kinit`: sole reader of the keytab of the run's Secret (secretKeyRef
     GRAAL_KRB5_KEYTAB) — or, for a `password` identity (lot K2), of the password (secretKeyRef
     GRAAL_KRB5_PASSWORD) —, it puts it in `krb5-keytab-volume` and obtains the first ticket; a failure
     makes the pod fail with an EXPLICIT reason (container termination message, read back by RunEventWatcher:
     KERBEROS_KDC_UNREACHABLE, …);
   - the NATIVE sidecar `krb5-renew` (init container `restartPolicy: Always`, Kubernetes ≥ 1.29, admitted
     by PSA restricted and by the paved road's Kyverno rules): it renews the ticket from the keytab at the
     last third of its life; the main container only starts once its `startupProbe` is green (a valid TGT
     in the cache); when the main container ends the kubelet stops it (SIGTERM, keytab erased, exit 0): it
     does not prevent the Job from ending;
   - in EVERY container that speaks Kerberos: `krb5-volume` mounted READ-ONLY on /etc/graal-krb5, and
     KRB5_CONFIG, KRB5CCNAME, GRAAL_KRB5_PRINCIPAL (+ JDK_JAVA_OPTIONS for the JVM, unless the user sets it).
     Never `krb5-keytab-volume`. MIT 1.20 and 1.21 read a cache mounted read-only (kvno, gss_init_sec_context:
     measured on 2026-11-22): they simply do not store service tickets, which they request again.

 The script of both containers is FIXED (kerberos-ticket.sh, included without interpolation): principal,
 krb5.conf and keytab arrive through the environment. Model: `kerberos` = {principal, krb5Conf}
 (KerberosConnections.Resolved), `runCredentialsSecret`, `toolboxImage` (the toolbox WITH krb5, pinned by
 the chart).

 Reuse (second part of lot K1, 2026-11-23: spark.distributed.yaml.ftl, flink.*.deployment.yaml.ftl):
 <#import "_kerberos.ftl" as krb5>, then, in the pod — EVERY pod that speaks Kerberos (driver, distributed
 Spark workers, Flink JobManager and TaskManagers; not the Spark master, which talks to neither HDFS nor
 the metastore) has its own kinit + krb5-renew pair, the keytab never goes from one pod to another; these
 members are created held until the driver starts (RunEventWatcher#releaseKerberosGate: a keytab with the
 wrong kvno makes only ONE request to the KDC):
     volumes:        <@krb5.volumes pad="        "/>
     initContainers: <@krb5.initContainers pad="        " secret=runCredentialsSecret/>
     a container:    volumeMounts → <@krb5.mount pad="            "/> ; env → <@krb5.env pad="            "
     javaOptions=true/> a Job:          podFailurePolicy.rules → <@krb5.failurePolicyRule pad="      "/>
 (`pad` = the indentation of the list items). The pod's NetworkPolicy must open the KDC (Resolved#egress).

 ADR 0114, lot K3 (2026-11-25, amends ADR 0088 §4): `kerberos.clusterSecret` = {name, key} of a Secret of the
 namespace of the run's infrastructure, which graal NEVER READS (neither vault nor Kubernetes API) — the
 kubelet mounts it:
   - keytab content: volume `krb5-keytab-source` (secret, items [{key, path: keytab}], optional: true,
     defaultMode 0440: root:fsGroup, readable by UID 10002 of `kinit` through the group that fsGroup sets)
     mounted READ-ONLY in the `kinit` init container ALONE; kerberos-ticket.sh copies it (0400) into
     `krb5-keytab-volume`, from which the sidecar renews; absent: KERBEROS_KEYTAB_SECRET_NOT_FOUND, exit 3
     (the Job fails at the first attempt); no secretKeyRef of the run's Secret;
   - delegation-token content (`kerberos.delegationTokens`, K3b): no kinit, no sidecar, no KDC (krb5.conf with
     [libdefaults] only: default realm, required by Hadoop's UGI). The platform's `hadoop-tokens` init
     container (the only one to mount the Secret) checks that it is a Hadoop token file ("HDTS", `hdfs
     fetchdt`) and copies it (0440) into an IN-MEMORY volume, mounted READ-ONLY in every container that
     talks to HDFS (HADOOP_TOKEN_FILE_LOCATION). Another Secret of the namespace (service account token,
     password) therefore never reaches the user's code. Absent: KERBEROS_DELEGATION_TOKEN_NOT_FOUND; not
     tokens: KERBEROS_DELEGATION_TOKEN_INVALID (exit 3). graal does not renew the tokens. The principal
     (GRAAL_KRB5_PRINCIPAL) is only DECLARED by the identity, never verified: the tokens count for whoever
     obtained them, and the `hadoop-tokens` log says so ("DECLARED principal …, not verified", security
     review of #954, minor 4).
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- The exit code of `kinit` for a failure that rerunning does not fix (kerberos-ticket.sh). -->
<#assign definitiveExitCode = 3>
<#-- The UID of the platform's two Kerberos containers: NOT that of runs (10001, all runtime images, imposed
     on docker jobs). The keytab (0400) is its alone, even if filesystem isolation were to fail
     (shareProcessNamespace); the cache (0640) stays readable by the run through group 10001 that fsGroup
     sets. Security review of 2026-11-22, no. 1. -->
<#assign platformUid = 10002>

<#macro volumes pad>
<#if (kerberos.delegationTokens)!false>
<@clusterSecretVolume pad=pad name="hadoop-delegation-tokens-source" path="tokens"/>
${pad}- name: hadoop-delegation-tokens
${pad}  emptyDir:
${pad}    medium: Memory
${pad}    sizeLimit: 1Mi
<#else>
${pad}- name: krb5-volume
${pad}  emptyDir:
${pad}    medium: Memory
${pad}    sizeLimit: 1Mi
${pad}- name: krb5-keytab-volume
${pad}  emptyDir:
${pad}    medium: Memory
${pad}    sizeLimit: 1Mi
<#if (kerberos.clusterSecret)??>
<@clusterSecretVolume pad=pad name="krb5-keytab-source" path="keytab"/>
</#if>
</#if>
</#macro>

<#-- Lot K3: the Secret of the customer's cluster, ONE key, mounted by the kubelet. optional: an absent Secret
 does not
     block the pod in ContainerCreating until the deadline, the platform container NAMES the absence (exit 3).
     288 = 0440. -->
<#macro clusterSecretVolume pad name path>
${pad}- name: ${name}
${pad}  secret:
${pad}    secretName: "${kerberos.clusterSecret.name?json_string}"
${pad}    optional: true
${pad}    defaultMode: 288
${pad}    items:
${pad}      - key: "${kerberos.clusterSecret.key?json_string}"
${pad}        path: ${path}
</#macro>

<#-- The platform's two containers: their resources (small, explicit: a sidecar counts in the pod). -->
<#macro resources pad>
${pad}resources:
${pad}  limits:
${pad}    cpu: 100m
${pad}    memory: 32Mi
${pad}  requests:
${pad}    cpu: 10m
${pad}    memory: 16Mi
</#macro>

<#macro initContainers pad secret>
<#if (kerberos.delegationTokens)!false>
${pad}- name: hadoop-tokens
<@indent count=(pad?length + 2)><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=platformUid/></@indent>
${pad}  image: "${toolboxImage}"
${pad}  imagePullPolicy: IfNotPresent
${pad}  command:
${pad}    - "/bin/sh"
${pad}    - "-c"
${pad}    - |
<@indent count=(pad?length + 6)>
<#include "hadoop-tokens.sh" parse=false>
</@indent>
${pad}  env:
${pad}    - name: "GRAAL_KRB5_PRINCIPAL"
${pad}      value: "${kerberos.principal?json_string}"
<#-- [libdefaults] only (default realm, NO KDC): Hadoop's UGI in kerberos mode requires a default realm. -->
${pad}    - name: "GRAAL_KRB5_CONF"
${pad}      value: "${kerberos.krb5Conf?json_string}"
<@resources pad=pad + "  "/>
${pad}  volumeMounts:
${pad}    - name: hadoop-delegation-tokens-source
${pad}      mountPath: /hadoop-tokens-source
${pad}      readOnly: true
${pad}    - name: hadoop-delegation-tokens
${pad}      mountPath: /hadoop-tokens
<#else>
${pad}- name: kinit
<@indent count=(pad?length + 2)><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=platformUid/></@indent>
${pad}  image: "${toolboxImage}"
${pad}  imagePullPolicy: IfNotPresent
${pad}  command:
${pad}    - "/bin/sh"
${pad}    - "-c"
${pad}    - |
<@indent count=(pad?length + 6)>
<#include "kerberos-ticket.sh" parse=false>
</@indent>
${pad}  env:
${pad}    - name: "GRAAL_KRB5_MODE"
${pad}      value: "init"
${pad}    - name: "GRAAL_KRB5_PRINCIPAL"
${pad}      value: "${kerberos.principal?json_string}"
${pad}    - name: "GRAAL_KRB5_CONF"
${pad}      value: "${kerberos.krb5Conf?json_string}"
<#-- ADR 0114, K4: the run of a connection TEST makes fewer attempts (the caller is waiting for its answer). -->
<#if (kerberos.tries)??>
${pad}    - name: "GRAAL_KRB5_TRIES"
${pad}      value: "${kerberos.tries?c}"
</#if>
<#-- ADR 0114, K2 (PR 3): a `password` identity gives its PASSWORD to this container alone (never to the
 sidecar, which
     reads it back from the in-memory volume, nor to another container); otherwise the keytab. -->
<#if (kerberos.clusterSecret)??>
<#-- Lot K3: the keytab of the Secret of the customer's cluster, mounted read-only in THIS container alone. -->
${pad}    - name: "GRAAL_KRB5_KEYTAB_SOURCE"
${pad}      value: "/krb5-keytab-source/keytab"
<#elseif (kerberos.password)!false>
${pad}    - name: "GRAAL_KRB5_PASSWORD"
${pad}      valueFrom:
${pad}        secretKeyRef:
${pad}          name: "${secret}"
${pad}          key: "GRAAL_KRB5_PASSWORD"
<#else>
${pad}    - name: "GRAAL_KRB5_KEYTAB"
${pad}      valueFrom:
${pad}        secretKeyRef:
${pad}          name: "${secret}"
${pad}          key: "GRAAL_KRB5_KEYTAB"
</#if>
<@resources pad=pad + "  "/>
${pad}  volumeMounts:
${pad}    - name: krb5-volume
${pad}      mountPath: /krb5
${pad}    - name: krb5-keytab-volume
${pad}      mountPath: /krb5-keytab
<#if (kerberos.clusterSecret)??>
${pad}    - name: krb5-keytab-source
${pad}      mountPath: /krb5-keytab-source
${pad}      readOnly: true
</#if>
${pad}- name: krb5-renew
${pad}  restartPolicy: Always
<@indent count=(pad?length + 2)><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true runAsUser=platformUid/></@indent>
${pad}  image: "${toolboxImage}"
${pad}  imagePullPolicy: IfNotPresent
${pad}  command:
${pad}    - "/bin/sh"
${pad}    - "-c"
${pad}    - |
<@indent count=(pad?length + 6)>
<#include "kerberos-ticket.sh" parse=false>
</@indent>
${pad}  env:
${pad}    - name: "GRAAL_KRB5_MODE"
${pad}      value: "renew"
${pad}    - name: "GRAAL_KRB5_PRINCIPAL"
${pad}      value: "${kerberos.principal?json_string}"
${pad}    - name: "KRB5_CONFIG"
${pad}      value: "/krb5/krb5.conf"
<#-- The main container (and the init containers that follow) only start once there is a valid TGT in the cache. -->
${pad}  startupProbe:
${pad}    exec:
${pad}      command: ["klist", "-s", "-c", "FILE:/krb5/ccache"]
${pad}    periodSeconds: 2
${pad}    failureThreshold: 30
${pad}    timeoutSeconds: 5
<@resources pad=pad + "  "/>
${pad}  volumeMounts:
${pad}    - name: krb5-volume
${pad}      mountPath: /krb5
${pad}    - name: krb5-keytab-volume
${pad}      mountPath: /krb5-keytab
</#if>
</#macro>

<#macro mount pad>
<#if (kerberos.delegationTokens)!false>
${pad}- name: hadoop-delegation-tokens
${pad}  mountPath: /etc/graal-hadoop-tokens
${pad}  readOnly: true
<#else>
${pad}- name: krb5-volume
${pad}  mountPath: /etc/graal-krb5
${pad}  readOnly: true
</#if>
</#macro>

<#-- MIT tools read KRB5_CONFIG, the JVM java.security.krb5.conf (JDK_JAVA_OPTIONS: `java` launcher only); the
     cache through KRB5CCNAME (MIT, Python; Hadoop reads it through the same variable). -->
<#macro env pad javaOptions>
<#if (kerberos.delegationTokens)!false>
<#-- Lot K3b: Hadoop's UGI loads the tokens of this file at login (YARN does the same); no ticket. -->
${pad}- name: HADOOP_TOKEN_FILE_LOCATION
${pad}  value: /etc/graal-hadoop-tokens/tokens
${pad}- name: KRB5_CONFIG
${pad}  value: /etc/graal-hadoop-tokens/krb5.conf
${pad}- name: GRAAL_KRB5_PRINCIPAL
${pad}  value: "${kerberos.principal?json_string}"
<#if javaOptions>
${pad}- name: JDK_JAVA_OPTIONS
${pad}  value: "-Djava.security.krb5.conf=/etc/graal-hadoop-tokens/krb5.conf"
</#if>
<#else>
${pad}- name: KRB5_CONFIG
${pad}  value: /etc/graal-krb5/krb5.conf
${pad}- name: KRB5CCNAME
${pad}  value: FILE:/etc/graal-krb5/ccache
${pad}- name: GRAAL_KRB5_PRINCIPAL
${pad}  value: "${kerberos.principal?json_string}"
<#if javaOptions>
${pad}- name: JDK_JAVA_OPTIONS
${pad}  value: "-Djava.security.krb5.conf=/etc/graal-krb5/krb5.conf"
</#if>
</#if>
</#macro>

<#-- Unknown principal, wrong key or kvno, clock, encryption type, unreadable keytab: the Job fails at the first
     attempt. -->
<#macro failurePolicyRule pad>
${pad}- action: FailJob
${pad}  onExitCodes:
${pad}    containerName: <#if (kerberos.delegationTokens)!false>hadoop-tokens<#else>kinit</#if>
${pad}    operator: In
${pad}    values: [${definitiveExitCode?c}]
</#macro>
