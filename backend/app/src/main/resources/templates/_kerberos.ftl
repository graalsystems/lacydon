<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0114, lot K1 (2026-11-22) : le ticket Kerberos d'un pod de run, en fragments réutilisables. Un pod qui porte un
 ticket reçoit, et rien d'autre :

   - deux volumes EN MÉMOIRE, bornés : `krb5-volume` (krb5.conf rendu par graal-api + cache des tickets) et
     `krb5-keytab-volume` (la keytab) ;
   - l'init-container ORDINAIRE `kinit` : seul lecteur de la keytab du Secret du run (secretKeyRef GRAAL_KRB5_KEYTAB) —
     ou, pour une identité `password` (lot K2), du mot de passe (secretKeyRef GRAAL_KRB5_PASSWORD) —, il la pose dans
     `krb5-keytab-volume` et obtient le premier ticket ; un échec fait échouer le pod avec une raison
     NOMMÉE (message de fin du conteneur, relu par RunEventWatcher : KERBEROS_KDC_UNREACHABLE, …) ;
   - le sidecar NATIF `krb5-renew` (init-container `restartPolicy: Always`, Kubernetes ≥ 1.29, admis par PSA restricted
     et par les règles Kyverno du paved road) : il renouvelle le ticket depuis la keytab au tiers restant de sa vie ; le
     conteneur principal ne démarre qu'une fois sa `startupProbe` verte (un TGT valide dans le cache) ; à la fin du
     conteneur principal le kubelet l'arrête (SIGTERM, keytab effacée, sortie 0) : il n'empêche pas la fin du Job ;
   - dans CHAQUE conteneur qui parle Kerberos : `krb5-volume` monté en LECTURE SEULE sur /etc/graal-krb5, et
     KRB5_CONFIG, KRB5CCNAME, GRAAL_KRB5_PRINCIPAL (+ JDK_JAVA_OPTIONS pour la JVM, sauf si l'utilisateur la pose).
     Jamais `krb5-keytab-volume`. MIT 1.20 et 1.21 lisent un cache monté en lecture seule (kvno, gss_init_sec_context :
     mesuré le 2026-11-22) : ils ne rangent simplement pas les tickets de service, qu'ils redemandent.

 Le script des deux conteneurs est FIXE (kerberos-ticket.sh, inclus sans interpolation) : principal, krb5.conf et
 keytab arrivent par l'environnement. Modèle : `kerberos` = {principal, krb5Conf} (KerberosConnections.Resolved),
 `runCredentialsSecret`, `toolboxImage` (la toolbox AVEC krb5, épinglée par le chart).

 Réutilisation (seconde partie du lot K1, 2026-11-23 : spark.distributed.yaml.ftl, flink.*.deployment.yaml.ftl) :
 <#import "_kerberos.ftl" as krb5>, puis, dans le pod — CHAQUE pod qui parle Kerberos (driver, workers de Spark réparti,
 JobManager et TaskManagers de Flink ; pas le master Spark, qui ne parle ni à HDFS ni au métastore) a sa propre paire
 kinit + krb5-renew, la keytab ne passe jamais d'un pod à l'autre ; ces membres naissent retenus jusqu'au démarrage du
 driver (RunEventWatcher#releaseKerberosGate : une keytab au mauvais kvno ne fait qu'UNE demande au KDC) :
     volumes:        <@krb5.volumes pad="        "/>
     initContainers: <@krb5.initContainers pad="        " secret=runCredentialsSecret/>
     un conteneur :  volumeMounts → <@krb5.mount pad="            "/> ; env → <@krb5.env pad="            " javaOptions=true/>
     un Job :        podFailurePolicy.rules → <@krb5.failurePolicyRule pad="      "/>
 (`pad` = l'indentation des éléments de la liste). La NetworkPolicy du pod doit ouvrir le KDC (Resolved#egress).

 ADR 0114, lot K3 (2026-11-25, amende l'ADR 0088 §4) : `kerberos.clusterSecret` = {name, key} d'un Secret du namespace de
 l'infrastructure du run, que graal ne LIT JAMAIS (ni coffre, ni API Kubernetes) — le kubelet le monte :
   - contenu keytab : volume `krb5-keytab-source` (secret, items [{key, path: keytab}], optional: true, defaultMode 0440 :
     racine:fsGroup, lisible par l'UID 10002 de `kinit` par le groupe que pose fsGroup) monté en LECTURE SEULE dans
     l'init-container `kinit` SEUL ; kerberos-ticket.sh le recopie (0400) dans `krb5-keytab-volume`, d'où le sidecar
     renouvelle ; absent : KERBEROS_KEYTAB_SECRET_NOT_FOUND, sortie 3 (le Job échoue au premier essai) ; aucune
     secretKeyRef du Secret du run ;
   - contenu delegation-token (`kerberos.delegationTokens`, K3b) : ni kinit, ni sidecar, ni KDC (krb5.conf de [libdefaults] seul : realm par défaut, exigé par l'UGI de Hadoop). L'init-container
     `hadoop-tokens` de la plateforme (seul à monter le Secret) vérifie que c'est un fichier de jetons de Hadoop (« HDTS »,
     `hdfs fetchdt`) et le recopie (0440) dans un volume EN MÉMOIRE, monté en LECTURE SEULE dans chaque conteneur qui parle
     à HDFS (HADOOP_TOKEN_FILE_LOCATION). Un autre Secret du namespace (jeton de compte de service, mot de passe) n'atteint
     donc jamais le code de l'utilisateur. Absent : KERBEROS_DELEGATION_TOKEN_NOT_FOUND ; pas des jetons :
     KERBEROS_DELEGATION_TOKEN_INVALID (sortie 3). graal ne renouvelle pas les jetons. Le principal (GRAAL_KRB5_PRINCIPAL)
     n'est que DÉCLARÉ par l'identité, jamais vérifié : les jetons valent pour celui qui les a obtenus, et le journal de
     `hadoop-tokens` le dit (« principal DÉCLARÉ …, non vérifié », revue sécurité de #954, mineur 4).
-->
<#import "securitycontext.ftl" as securitycontext>
<#-- Le code de sortie de `kinit` pour une panne qui ne se corrige pas en relançant (kerberos-ticket.sh). -->
<#assign definitiveExitCode = 3>
<#-- L'UID des deux conteneurs Kerberos de la plateforme : PAS celui des runs (10001, toutes les images de runtime, imposé
     aux jobs docker). La keytab (0400) est à lui seul, même si une isolation des systèmes de fichiers venait à manquer
     (shareProcessNamespace) ; le cache (0640) reste lisible par le run par le groupe 10001 que pose fsGroup. Revue
     sécurité du 2026-11-22, n° 1. -->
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

<#-- Lot K3 : le Secret du cluster du client, UNE clé, monté par le kubelet. optional : un Secret absent ne bloque pas le
     pod en ContainerCreating jusqu'à l'échéance, le conteneur de la plateforme NOMME l'absence (sortie 3). 288 = 0440. -->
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

<#-- Les deux conteneurs de la plateforme : leurs ressources (petites, explicites : un sidecar compte dans le pod). -->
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
<#-- [libdefaults] seul (realm par défaut, AUCUN KDC) : l'UGI de Hadoop en mode kerberos exige un realm par défaut. -->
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
<#-- ADR 0114, K4 : le run d'un TEST de connexion fait moins d'essais (l'appelant attend sa réponse). -->
<#if (kerberos.tries)??>
${pad}    - name: "GRAAL_KRB5_TRIES"
${pad}      value: "${kerberos.tries?c}"
</#if>
<#-- ADR 0114, K2 (PR 3) : une identité `password` donne son MOT DE PASSE à ce seul conteneur (jamais au sidecar, qui le
     relit du volume en mémoire, ni à un autre conteneur) ; sinon la keytab. -->
<#if (kerberos.clusterSecret)??>
<#-- Lot K3 : la keytab du Secret du cluster du client, montée en lecture seule dans CE conteneur seul. -->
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
<#-- Le conteneur principal (et les init-containers qui suivent) ne démarrent qu'une fois un TGT valide dans le cache. -->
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

<#-- Les outils MIT lisent KRB5_CONFIG, la JVM java.security.krb5.conf (JDK_JAVA_OPTIONS : lanceur `java` seul) ; le
     cache par KRB5CCNAME (MIT, Python ; Hadoop le lit par la même variable). -->
<#macro env pad javaOptions>
<#if (kerberos.delegationTokens)!false>
<#-- Lot K3b : l'UGI de Hadoop charge les jetons de ce fichier à sa connexion (YARN fait de même) ; aucun ticket. -->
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

<#-- Principal inconnu, clé ou kvno faux, horloge, type de chiffrement, keytab illisible : le Job échoue au premier essai. -->
<#macro failurePolicyRule pad>
${pad}- action: FailJob
${pad}  onExitCodes:
${pad}    containerName: <#if (kerberos.delegationTokens)!false>hadoop-tokens<#else>kinit</#if>
${pad}    operator: In
${pad}    values: [${definitiveExitCode?c}]
</#macro>
