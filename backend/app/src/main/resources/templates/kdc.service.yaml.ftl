<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The managed KDC of a tenant (lot KG1): ClusterIP only, Kerberos on 88 (TCP and UDP) towards the unprivileged port
     ${kdcPort?c} of the pod. Who reaches it is said by its NetworkPolicy (kdc.network-policy.yaml.ftl). -->
apiVersion: v1
kind: Service
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    kerberos_kdc_id: "${kdc.id?json_string}"
    app: ${name}
spec:
  type: ClusterIP
  selector:
    app: ${name}
  ports:
    - name: kerberos-tcp
      protocol: TCP
      port: ${servicePort?c}
      targetPort: ${kdcPort?c}
    - name: kerberos-udp
      protocol: UDP
      port: ${servicePort?c}
      targetPort: ${kdcPort?c}
