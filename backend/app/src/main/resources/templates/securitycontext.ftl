<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 securityContext macros — PSA `restricted`.

 Risk no. 1 of the plan (`docs/relaunch-plan.md`): "runtime pods rejected by PSA restricted or
 Kyverno (no securityContext in the templates)". Confirmed first-hand while bringing up the
 platform on k3d.

 Two macros, because Kubernetes imposes two levels and one alone is not enough:

 - `podSecurityContext`: `runAsNonRoot` and `seccompProfile` are INHERITED by all containers
   of the pod. `fsGroup` only concerns volumes — without it, a non-root container cannot
   write into an `emptyDir`, which arrives as `root:root`.
 - `containerSecurityContext`: `allowPrivilegeEscalation` and `capabilities.drop` are NOT
   inheritable. They must be set on EACH container and EACH init container, otherwise
   admission rejects the whole pod, naming the offending containers.

 `runAsUser` is deliberately not forced: the images of `runtime-images/` already declare their
 non-root user, and imposing another one would break their paths. If an image runs as
 root, the kubelet refuses to start it — a visible failure, not a silent privilege.
-->
<#macro podSecurityContext runAsUser=false>
securityContext:
  runAsNonRoot: true
<#-- `runAsUser`: only for an image that is NOT from runtime-images/ (docker job, the project's
     image) — its user is unknown; 10001 is that of all our images. -->
<#if runAsUser>
  runAsUser: 10001
  runAsGroup: 10001
</#if>
<#-- `?c`: without it, FreeMarker formats the number according to the locale ("10,001") and the apiserver
     rejects the Job — "cannot unmarshal string into Go struct field PodSecurityContext…fsGroup".
     Found by JobServerDryRunTest (real apiserver); the template test (SnakeYAML) accepted it. -->
  fsGroup: ${(podFsGroup!10001)?c}
  fsGroupChangePolicy: OnRootMismatch
  seccompProfile:
    type: RuntimeDefault
</#macro>
<#-- `readOnlyRootFilesystem`: set for the main Spark container (local mode, D1), which only writes
     under /tmp (emptyDir). dbt, dask and ray (local mode, D1 v1.1) too, proven on k3d. Not yet for the other
     types: each must first prove on k3d that it does not write elsewhere. -->
<#macro containerSecurityContext readOnlyRootFilesystem=false runAsUser=0>
securityContext:
  allowPrivilegeEscalation: false
  privileged: false
<#if readOnlyRootFilesystem>
  readOnlyRootFilesystem: true
</#if>
<#if (runAsUser > 0)>
  runAsUser: ${runAsUser?c}
  runAsNonRoot: true
</#if>
  capabilities:
    drop:
      - ALL
  seccompProfile:
    type: RuntimeDefault
</#macro>
