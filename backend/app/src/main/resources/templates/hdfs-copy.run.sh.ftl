<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- HDFS → S3 copy (ADR 0105, lot H3): one LOCAL `hadoop distcp` per directory (`hadoop` image), from the namenode of
     the `hdfs` connection to the job's bucket (keys from the run's Secret, HadoopS3Access; Kerberos: ticket of
     the kinit init container, KRB5CCNAME). Then the verification: files and bytes on each side (`hadoop fs -count`).
     The directories of the two sides differ by nature (S3 has no directories), they are not compared; neither
     are checksums (HDFS's cannot be recomputed on S3A). Source → destination pairs
     computed and validated in Java (HdfsCopy.plan); each value is an inert word (`shq`). Report: one step per
     directory (GRAAL_RUN_REPORT), totals (GRAAL_RUN_RESULTS). Code 0 if all copies (and verifications) pass. -->
<#assign jr = jvmRuntime>
<#assign hc = hdfsCopy>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#include "hadoop.env.sh.ftl">
<#if hc.user??>
export HADOOP_USER_NAME=${shq(hc.user)}
</#if>
GRAAL_STEPS=""
GRAAL_COPIED=0
GRAAL_FAILED=0
GRAAL_FILES=0
GRAAL_BYTES=0
GRAAL_T0=$SECONDS
<#-- "directories files bytes" of a path, or nothing (malformed output, absent path). -->
graal_count() {
  local out d f b rest
  out=$(/opt/hadoop/bin/hadoop fs -count "$1" 2>/dev/null) || return 1
  read -r d f b rest <<<"$out"
  [[ "$d" =~ ^[0-9]+$ && "$f" =~ ^[0-9]+$ && "$b" =~ ^[0-9]+$ ]] || return 1
  printf '%s %s %s' "$d" "$f" "$b"
}
graal_copy() {
  local index="$1" src="$2" dst="$3" t0=$SECONDS rc outcome status message sd sf sb dd df db
  echo "distcp $index : $src -> $dst"
  /opt/hadoop/bin/hadoop distcp -Dmapreduce.framework.name=local -m ${shq((hc.maps!jr.cpus)?c)} <#if hc.overwrite>-overwrite<#else>-update -skipcrccheck</#if> "$src" "$dst"
  rc=$?
  if [ "$rc" -ne 0 ]; then
    outcome=failure; status=distcp_failed; message="distcp, code $rc"
  else
    outcome=success; status=copied; message="copied"
<#if hc.verify>
    if read -r sd sf sb <<<"$(graal_count "$src")" && [ -n "$sf" ] && read -r dd df db <<<"$(graal_count "$dst")" && [ -n "$df" ]; then
      if [ "$sf" = "$df" ] && [ "$sb" = "$db" ]; then
        status=verified; message="verified: $sf files, $sb bytes"
        GRAAL_FILES=$((GRAAL_FILES + sf)); GRAAL_BYTES=$((GRAAL_BYTES + sb))
      else
        outcome=failure; status=mismatch; message="mismatch: HDFS $sf files $sb bytes, S3 $df files $db bytes"
      fi
    else
      outcome=failure; status=unverified; message="verification impossible (hadoop fs -count)"
    fi
</#if>
  fi
  if [ "$outcome" = success ]; then GRAAL_COPIED=$((GRAAL_COPIED + 1)); else GRAAL_FAILED=$((GRAAL_FAILED + 1)); fi
  echo "distcp $index : $status — $message"
  GRAAL_STEPS="${r"${GRAAL_STEPS:+$GRAAL_STEPS,}"}{\"id\":\"copy.$index\",\"name\":\"$src\",\"kind\":\"hdfs-copy\",\"status\":\"$status\",\"outcome\":\"$outcome\",\"duration_seconds\":$((SECONDS - t0)),\"rows_affected\":${r"${sf:-0}"},\"message\":\"$dst : $message\"}"
}
<#list hc.pairs as pair>
graal_copy ${shq(pair?index?c)} ${shq(pair.source)} ${shq(pair.destination)}
</#list>
EXIT_CODE=0
[ "$GRAAL_FAILED" -eq 0 ] || EXIT_CODE=1
echo "Exit with status $EXIT_CODE"
printf 'GRAAL_RUN_REPORT {"producer":"graal-hdfs-copy","invocations":[{"command":"distcp","exit_code":%d,"elapsed":%d}],"steps":[%s]}\n' "$EXIT_CODE" "$((SECONDS - GRAAL_T0))" "$GRAAL_STEPS"
printf 'GRAAL_RUN_METRICS {"metrics":[{"name":"hdfs.copy.directories","value":%d,"unit":"count","dimensions":{"outcome":"success"}},{"name":"hdfs.copy.directories","value":%d,"unit":"count","dimensions":{"outcome":"failure"}},{"name":"hdfs.copy.files","value":%d,"unit":"count"},{"name":"hdfs.copy.bytes","value":%d,"unit":"bytes"}]}\n' "$GRAAL_COPIED" "$GRAAL_FAILED" "$GRAAL_FILES" "$GRAAL_BYTES"
printf 'GRAAL_RUN_RESULTS {"exit_code":%d,"duration_s":%d,"copied":%d,"failed":%d,"files":%d,"bytes":%d,"verified":%s}\n' "$EXIT_CODE" "$((SECONDS - GRAAL_T0))" "$GRAAL_COPIED" "$GRAAL_FAILED" "$GRAAL_FILES" "$GRAAL_BYTES" <#if hc.verify>"$([ "$GRAAL_FAILED" -eq 0 ] && echo true || echo false)"<#else>false</#if>
exit $EXIT_CODE
