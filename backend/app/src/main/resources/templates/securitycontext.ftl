<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 Macros de securityContext — PSA `restricted`.

 Le risque n° 1 du plan (`docs/plan-relance.md`) : « pods runtime rejetes par PSA restricted ou
 Kyverno (aucun securityContext dans les templates) ». Confirme sur piece en montant la
 plateforme sur k3d.

 Deux macros, parce que Kubernetes impose deux niveaux et qu'un seul ne suffit pas :

 - `podSecurityContext` : `runAsNonRoot` et `seccompProfile` sont HERITES par tous les conteneurs
   du pod. `fsGroup` ne concerne que les volumes — sans lui, un conteneur non-root ne peut pas
   ecrire dans un `emptyDir`, qui arrive en `root:root`.
 - `containerSecurityContext` : `allowPrivilegeEscalation` et `capabilities.drop` ne sont PAS
   heritables. Ils doivent etre poses sur CHAQUE conteneur et CHAQUE init-container, sinon
   l'admission refuse le pod entier en nommant les conteneurs fautifs.

 `runAsUser` n'est volontairement pas force : les images de `runtime-images/` declarent deja leur
 utilisateur non-root, et lui en imposer un autre casserait leurs chemins. Si une image tourne en
 root, le kubelet refuse de la demarrer — une panne visible, pas un privilege silencieux.
-->
<#macro podSecurityContext runAsUser=false>
securityContext:
  runAsNonRoot: true
<#-- `runAsUser` : seulement pour une image qui n'est PAS de runtime-images/ (job docker, l'image du
     projet) — son utilisateur est inconnu ; 10001 est celui de toutes nos images. -->
<#if runAsUser>
  runAsUser: 10001
  runAsGroup: 10001
</#if>
<#-- `?c` : sans lui, FreeMarker formate le nombre selon la locale (« 10,001 ») et l'apiserver
     refuse le Job — « cannot unmarshal string into Go struct field PodSecurityContext…fsGroup ».
     Trouvé par JobServerDryRunTest (vrai apiserver) ; le test de gabarit (SnakeYAML) l'acceptait. -->
  fsGroup: ${(podFsGroup!10001)?c}
  fsGroupChangePolicy: OnRootMismatch
  seccompProfile:
    type: RuntimeDefault
</#macro>
<#-- `readOnlyRootFilesystem` : pose pour le conteneur principal Spark (mode local, D1), qui n'écrit que
     sous /tmp (emptyDir). dbt, dask et ray (mode local, D1 v1.1) aussi, prouvés sur k3d. Pas encore pour les autres types : chacun doit d'abord prouver sur k3d
     qu'il n'écrit pas ailleurs. -->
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
