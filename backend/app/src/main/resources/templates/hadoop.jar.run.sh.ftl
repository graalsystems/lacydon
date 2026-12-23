<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- apachehadoop and apachemapreduce (registry §0, lot L04; JvmRuntimeMode): `hadoop jar` LOCAL in
     the `hadoop` image. The job's .jar libraries go to HADOOP_CLASSPATH (locally, the tasks
     run in the same JVM); the properties become generic options `-D key=value`
     (ToolRunner), placed after the class. Each value is an inert word (`shq`, SEC-5). -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#include "hadoop.env.sh.ftl">
<#list (libraries![]) as library>
<#if library.name?? && library.name?ends_with(".jar")>
export HADOOP_CLASSPATH="${r"${HADOOP_CLASSPATH:+$HADOOP_CLASSPATH:}"}"${shq("/workspace/" + library.name)}
</#if>
</#list>
<#-- Run results (2026-10-19, like dbt, sqoop, sas): the `hadoop jar` log is read back ON THE FLY
     by a bash loop (builtins only; lastpipe: it runs in THIS shell), which copies it as is
     and keeps, for each MapReduce job, its identifier, its state and a FIXED list of counters. The last
     line is `GRAAL_RUN_RESULTS {json}` (RunResults, read back by RunEventWatcher): exit code, duration, jobs.
     Nothing in this JSON comes from free text: fixed counter names, values and identifiers filtered by regex. -->
GRAAL_RE_RUNNING='Running job: (job_[A-Za-z0-9_]+)'
GRAAL_RE_SUCCEEDED='Job (job_[A-Za-z0-9_]+) completed successfully'
GRAAL_RE_FAILED='Job (job_[A-Za-z0-9_]+) failed'
GRAAL_RE_COUNTERS='mapreduce\.Job: Counters: [0-9]+'
GRAAL_RE_COUNTER='^[[:space:]]+([A-Za-z0-9:() ]+)=([0-9]{1,18})[[:space:]]*$'
graal_hadoop_journal() {
  local line name value key
  GRAAL_JOBS=""
  GRAAL_JOB_ID=""
  GRAAL_JOB_STATE=""
  GRAAL_JOB_COUNTERS=""
  GRAAL_IN_COUNTERS=""
  while IFS= read -r line || [ -n "$line" ]; do
    printf '%s\n' "$line"
    <#-- The JOB's counters only ("mapreduce.Job: Counters: N", followed by indented lines): locally,
        each task also prints its own ("Final Counters for attempt_…"), which are not summed. -->
    if [[ "$line" != [[:space:]]* ]]; then
      GRAAL_IN_COUNTERS=""
    fi
    if [[ -n "$GRAAL_JOB_ID" && "$line" =~ $GRAAL_RE_COUNTERS ]]; then
      GRAAL_IN_COUNTERS=1
    elif [[ "$line" =~ $GRAAL_RE_RUNNING ]]; then
      graal_hadoop_job_end
      GRAAL_JOB_ID=${r"${BASH_REMATCH[1]}"}
      GRAAL_JOB_STATE=running
    elif [[ "$line" =~ $GRAAL_RE_SUCCEEDED ]]; then
      GRAAL_JOB_ID=${r"${BASH_REMATCH[1]}"}
      GRAAL_JOB_STATE=succeeded
    elif [[ "$line" =~ $GRAAL_RE_FAILED ]]; then
      GRAAL_JOB_ID=${r"${BASH_REMATCH[1]}"}
      GRAAL_JOB_STATE=failed
    elif [[ -n "$GRAAL_IN_COUNTERS" && "$line" =~ $GRAAL_RE_COUNTER ]]; then
      name=${r"${BASH_REMATCH[1]}"}
      value=${r"${BASH_REMATCH[2]}"}
      case "$name" in
        "Map input records") key=map_input_records ;;
        "Map output records") key=map_output_records ;;
        "Reduce input records") key=reduce_input_records ;;
        "Reduce output records") key=reduce_output_records ;;
        "Bytes Read") key=input_bytes ;;
        "Bytes Written") key=output_bytes ;;
        "S3A: Number of bytes read") key=s3a_bytes_read ;;
        "S3A: Number of bytes written") key=s3a_bytes_written ;;
        "FILE: Number of bytes read") key=file_bytes_read ;;
        "FILE: Number of bytes written") key=file_bytes_written ;;
        "CPU time spent (ms)") key=cpu_ms ;;
        *) key="" ;;
      esac
      if [ -n "$key" ] && [[ ",$GRAAL_JOB_COUNTERS" != *",\"$key\":"* ]]; then
        GRAAL_JOB_COUNTERS="${r"${GRAAL_JOB_COUNTERS:+$GRAAL_JOB_COUNTERS,}"}\"$key\":$((10#$value))"
      fi
    fi
  done
  graal_hadoop_job_end
}
graal_hadoop_job_end() {
  if [ -n "$GRAAL_JOB_ID" ]; then
    GRAAL_JOBS="${r"${GRAAL_JOBS:+$GRAAL_JOBS,}"}{\"id\":\"$GRAAL_JOB_ID\",\"state\":\"$GRAAL_JOB_STATE\",\"counters\":{$GRAAL_JOB_COUNTERS}}"
  fi
  GRAAL_JOB_ID=""
  GRAAL_JOB_STATE=""
  GRAAL_JOB_COUNTERS=""
}
shopt -s lastpipe
GRAAL_T0=$SECONDS
echo "Running (hadoop jar en local, ${jr.cpus?c} CPU, heap ${jr.heapMb?c}m)..."
/opt/hadoop/bin/hadoop jar ${shq("/workspace/" + main_file.name)} \
  <#if jr.mainClass?has_content>
  ${shq(jr.mainClass)} \
  </#if>
  <#list jr.properties as key, value>
  -D ${shq(key + "=" + value)} \
  </#list>
  <#list (job.parameters![]) + (run.parameters![]) as parameter>
  ${shq(parameter)} \
  </#list>
  2>&1 | graal_hadoop_journal
EXIT_CODE=${r"${PIPESTATUS[0]}"}
echo "Exit with status $EXIT_CODE"
printf 'GRAAL_RUN_RESULTS {"exit_code":%d,"duration_s":%d,"jobs":[%s]}\n' "$EXIT_CODE" "$((SECONDS - GRAAL_T0))" "$GRAAL_JOBS"
exit $EXIT_CODE
