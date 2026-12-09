<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
- name: reaper
  <@indent count=2><@securitycontext.containerSecurityContext/></@indent>
  image: "bitnami/kubectl:1.24.3-debian-11-r9"
  command:
    - /bin/sh
    - -c
    - |
      /bin/sh <<'EOF'
      echo "Starting the reaper"

      while true; do
        containers=$(kubectl --kubeconfig=/custom/kube/config -n $POD_NAMESPACE get pod $POD_NAME -o=jsonpath="{.status.containerStatuses}")
        echo $containers | jq -c -r '.[] | select(.state.terminated != null) | .name' | while read -r container ; do
            echo "Container $container is terminated, adding to graveyard"
            if [ "$container" = "$MAIN_CONTAINER_NAME" ]; then
                touch /graveyard/main
                echo "Killing reaper because the main container ($MAIN_CONTAINER_NAME) terminated."
                exit 0;
            else
                touch /graveyard/$container
            fi
        done
        if [ -f "/graveyard/main" ]; then exit 0; fi
        sleep 5;
      done

      EOF
  volumeMounts:
    - name: kubeconfig-volume
      mountPath: /custom/kube/
      readOnly: true
    - mountPath: /graveyard
      name: graveyard-volume
  env:
    - name: POD_NAME
      valueFrom:
        fieldRef:
          fieldPath: metadata.name
    - name: POD_NAMESPACE
      valueFrom:
        fieldRef:
          fieldPath: metadata.namespace
