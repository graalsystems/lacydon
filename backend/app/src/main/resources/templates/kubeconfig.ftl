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
- name: kubeconfig
  <@indent count=2><@securitycontext.containerSecurityContext/></@indent>
  image: "bitnami/kubectl:1.24.3-debian-11-r9"
  command:
    - /bin/sh
    - -c
    - |
      /bin/sh <<'EOF'
      NAMESPACE=$(cat /var/run/secrets/kubernetes.io/serviceaccount/namespace)
      TOKEN=$(cat /var/run/secrets/kubernetes.io/serviceaccount/token)
      CA=$(cat /var/run/secrets/kubernetes.io/serviceaccount/ca.crt | base64 -w0)
<#--              kubectl config --kubeconfig=/custom/kube/config set-cluster default-cluster --server=${kubeConfig.masterUrl} --certificate-authority=/var/run/secrets/kubernetes.io/serviceaccount/ca.crt-->
      kubectl config --kubeconfig=/custom/kube/config set-cluster default-cluster --server=https://${apiserver.ip_raw}:${apiserver.port?c}
      kubectl config --kubeconfig=/custom/kube/config set clusters.default-cluster.certificate-authority-data $CA
<#--              kubectl config --kubeconfig=/custom/kube/config set-cluster default-cluster --server=${kubeConfig.masterUrl} --insecure-skip-tls-verify=true-->
      kubectl config --kubeconfig=/custom/kube/config set-credentials system:serviceaccount:$NAMESPACE:${job.id}-sa --token $TOKEN
      kubectl config --kubeconfig=/custom/kube/config set-context default-context --cluster=default-cluster --namespace=$NAMESPACE --user=system:serviceaccount:$NAMESPACE:${job.id}-sa
      kubectl config --kubeconfig=/custom/kube/config use-context default-context
      chmod 777 /custom/kube/config
      echo "Using kubeconfig /custom/kube/config:"
      cat /custom/kube/config
<#--      kubectl --kubeconfig=/custom/kube/config -n ${namespace} get pods-->
      EOF
  volumeMounts:
    - name: kubeconfig-volume
      mountPath: /custom/kube/
