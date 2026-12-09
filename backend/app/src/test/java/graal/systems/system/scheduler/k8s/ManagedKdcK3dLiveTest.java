package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.KdcKeys;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lot KG1 on a REAL cluster (k3d, namespaces PSA restricted): the managed KDC of a tenant deployed by the real adapter under
 * the {@code graal-scheduler} Role ONLY (token of a ServiceAccount bound to it), then, from client pods (image of the KDC,
 * PSA restricted): a run of the tenant in the run namespace does {@code kinit -k -t} with the keytab of {@link KdcKeys} and
 * gets a service ticket; a run of the tenant in the KDC's namespace ({@code graal.systems/run-id}) and a member pod
 * ({@code graal.systems/kerberos-client}) too; a pod of ANOTHER tenant, and a pod of the tenant with neither label, are
 * blocked by the NetworkPolicy; adding a principal is a rollout WITHOUT outage (a TGT issued before serves the new pod);
 * a rotation refuses the old keytab and accepts the new one; teardown.
 *
 * <p>SKIPPED without {@code GRAAL_TEST_K3D_KDC_SCHEDULER_KUBECONFIG}: run by {@code dev/smoke/kdc-gere-k3d.sh}, which creates
 * the namespaces, the Role, the token, imports the image and deletes everything afterwards.</p>
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_K3D_KDC_SCHEDULER_KUBECONFIG", matches = ".+")
class ManagedKdcK3dLiveTest {

    static final String REALM = "KDC-PREUVE.GRAAL";
    static final String SERVICE = "hive/hms.preuve.svc.cluster.local";
    private static final String ADDED = "HTTP/added.preuve.svc.cluster.local";

    static String env(String name) {
        return System.getenv(name);
    }

    static String image() {
        return System.getenv().getOrDefault("GRAAL_TEST_K3D_KDC_IMAGE", "graal-rt-test/kdc:1.21.3");
    }

    static KubernetesClient client(String variable) throws Exception {
        return new KubernetesClientBuilder().withConfig(Config.fromKubeconfig(Files.readString(Path.of(env(variable)), StandardCharsets.UTF_8))).build();
    }

    private static ManagedKdcPrincipal principal(String name, int kvno) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setName(name);
        p.setKvno(kvno);
        p.setKind(name.startsWith("run/") ? ManagedKdcPrincipal.RUN : ManagedKdcPrincipal.SERVICE);
        return p;
    }

    @Test
    @DisplayName("k3d : KDC géré sous le Role graal-scheduler — kinit d'un run, NetworkPolicy, ajout sans coupure, rotation, démontage")
    @SuppressWarnings("unchecked")
    void managedKdcOnK3d() throws Exception {
        String namespace = env("GRAAL_TEST_K3D_KDC_NAMESPACE");
        String runNamespace = env("GRAAL_TEST_K3D_KDC_RUN_NAMESPACE");
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_KDC_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_KDC_ADMIN_KUBECONFIG")) {
            KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
            Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                    Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(scheduler)));
            KubernetesTarget target = new KubernetesTarget();
            target.setNamespace(namespace);
            Infrastructure infrastructure = new Infrastructure();
            infrastructure.setId("k3d-kdc");
            infrastructure.setType("private");
            infrastructure.setTrusted(true);
            infrastructure.setTarget(target);
            InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
            Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("k3d-kdc"))).thenReturn(Mono.just(infrastructure));
            NamespaceUtils namespaces = new NamespaceUtils();
            namespaces.setRunNamespace(runNamespace);
            // Lot KG2c : la « plateforme » est le namespace des runs simulé — un pod `app: graal-api` y joue graal-api,
            // qui relaie le KKDCP en TCP vers le Service du KDC (KubernetesManagedKdcSchedulerAdapter#relayAddress).
            Mockito.when(factory.isPlatformCluster(ArgumentMatchers.any())).thenReturn(true);
            KubernetesManagedKdcSchedulerAdapter adapter = new KubernetesManagedKdcSchedulerAdapter(factory,
                    new FreemarkerRenderer(java.util.Optional.empty()), infrastructures, namespaces,
                    new RunNetworkPolicies(true, "kube-system", runNamespace, "8080", "", "app=graal-api"), image());

            Tenant tenant = new Tenant();
            tenant.setId("k3d-kdc-a");
            ManagedKdc kdc = new ManagedKdc();
            kdc.setId(UUID.randomUUID().toString());
            kdc.setTenantId(tenant.getId());
            kdc.setInfrastructureId("k3d-kdc");
            kdc.setRealm(REALM);
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String root = HexFormat.of().formatHex(random);
            String run = "run/" + UUID.randomUUID();
            List<ManagedKdcPrincipal> principals = new ArrayList<>(List.of(principal(run, 1), principal(SERVICE, 1)));

            Instant start = Instant.now();
            adapter.prepare(tenant, kdc).block(Duration.ofSeconds(30));
            adapter.create(tenant, kdc, root, principals).block(Duration.ofMinutes(1));
            String name = KubernetesManagedKdcSchedulerAdapter.resourceName(kdc.getId());
            String host = kdc.getHost();
            assertThat(host).isEqualTo(name + "." + namespace + ".svc.cluster.local");
            List<String> clients = new ArrayList<>();
            try {
                boolean ready = adapter.awaitPrincipals(tenant, kdc, principals, Duration.ofMinutes(3)).block(Duration.ofMinutes(4));
                if (!ready) {
                    log.error("k3d : KDC pas prêt : {}", diagnose(namespace, name));
                }
                assertThat(ready).isTrue();
                assertThat(adapter.describe(tenant, kdc).block(Duration.ofSeconds(30)).getState()).isEqualTo(ManagedKdc.RUNNING);
                log.info("k3d : KDC {} prêt en {} s ({})", name, Duration.between(start, Instant.now()).toSeconds(), host);

                // The keytabs, from Java (KdcKeys), handed to the client pods as environment (throw-away namespaces and root).
                Map<String, String> keytabs = Map.of(
                        "KT_RUN", b64(KdcKeys.keytab(root, REALM, run, 1)),
                        "KT_SVC1", b64(KdcKeys.keytab(root, REALM, SERVICE, 1)),
                        "KT_SVC2", b64(KdcKeys.keytab(root, REALM, SERVICE, 2)),
                        "KT_FOREIGN", b64(KdcKeys.keytab(HexFormat.of().formatHex(new byte[32]), REALM, run, 1)));

                // 1. Who reaches the KDC (the NetworkPolicy): every client tries kinit up to 8 times (kube-router admits a new pod after a few s).
                String runA = clientPod(admin, runNamespace, "kdc-run-a", Map.of("tenant_id", tenant.getId(), "graal.systems/run-id", "r1"), host, keytabs);
                String runB = clientPod(admin, runNamespace, "kdc-run-b", Map.of("tenant_id", "k3d-kdc-b", "graal.systems/run-id", "r2"), host, keytabs);
                String sameNsRun = clientPod(admin, namespace, "kdc-run-here", Map.of("tenant_id", tenant.getId(), "graal.systems/run-id", "r3"), host, keytabs);
                String member = clientPod(admin, namespace, "kdc-member", Map.of("tenant_id", tenant.getId(), KubernetesManagedKdcSchedulerAdapter.CLIENT_LABEL, name), host, keytabs);
                String bare = clientPod(admin, namespace, "kdc-bare", Map.of("tenant_id", tenant.getId()), host, keytabs);
                // Lot KG2c : graal-api (pod `app: graal-api` du namespace de la plateforme) joint le KDC en TCP — le chemin du
                // relais KKDCP ; la même étiquette dans un AUTRE namespace ne passe pas.
                String api = clientPod(admin, runNamespace, "kdc-graal-api", Map.of("app", "graal-api"), host, keytabs);
                String fakeApi = clientPod(admin, namespace, "kdc-fake-api", Map.of("app", "graal-api"), host, keytabs);
                clients.addAll(List.of(runNamespace + "/" + runA, runNamespace + "/" + runB, namespace + "/" + sameNsRun, namespace + "/" + member, namespace + "/" + bare,
                        runNamespace + "/" + api, namespace + "/" + fakeApi));
                for (String c : clients) {
                    awaitRunning(admin, c);
                }
                String kinit = "for i in 1 2 3 4 5 6 7 8; do if timeout 6 kinit -k -t /tmp/run.keytab " + run + "@" + REALM + " 2>/tmp/err; then echo KINIT_OK; exit 0; fi; sleep 3; done; echo KINIT_KO; tail -1 /tmp/err; exit 1";
                Exec a = exec(admin, runNamespace, runA, kinit + "");
                assertThat(a.output()).as("run du locataire (namespace des runs)").contains("KINIT_OK");
                Exec ticket = exec(admin, runNamespace, runA, "kvno -k /tmp/svc1.keytab " + SERVICE + "@" + REALM);
                assertThat(ticket.exit()).as(ticket.output()).isZero();
                assertThat(ticket.output()).contains("kvno = 1").contains("keytab entry valid");
                log.info("k3d : run du locataire (namespace {}) : kinit -k -t (keytab de KdcKeys) puis ticket de service vérifié par sa keytab", runNamespace);
                assertThat(exec(admin, namespace, sameNsRun, kinit).output()).as("run du locataire dans le namespace du KDC").contains("KINIT_OK");
                assertThat(exec(admin, namespace, member, kinit).output()).as("pod membre").contains("KINIT_OK");
                String blocked = kinit.replace("1 2 3 4 5 6 7 8", "1 2 3");
                Exec other = exec(admin, runNamespace, runB, blocked);
                assertThat(other.output()).as("run d'un AUTRE locataire").contains("KINIT_KO").doesNotContain("KINIT_OK");
                Exec unlabelled = exec(admin, namespace, bare, blocked);
                assertThat(unlabelled.output()).as("pod du locataire sans run-id ni label client").contains("KINIT_KO").doesNotContain("KINIT_OK");
                ManagedKdcSchedulerAdapter.KdcAddress relay = adapter.relayAddress(tenant, kdc).block(Duration.ofSeconds(30));
                assertThat(relay).isEqualTo(new ManagedKdcSchedulerAdapter.KdcAddress(host, 88));
                assertThat(exec(admin, runNamespace, api, kinit).output()).as("graal-api (namespace de la plateforme), TCP : le relais KKDCP").contains("KINIT_OK");
                Exec impostor = exec(admin, namespace, fakeApi, blocked);
                assertThat(impostor.output()).as("app: graal-api hors du namespace de la plateforme").contains("KINIT_KO").doesNotContain("KINIT_OK");
                Mockito.when(factory.isPlatformCluster(ArgumentMatchers.any())).thenReturn(false);
                assertThat(adapter.relayAddress(tenant, kdc).blockOptional(Duration.ofSeconds(30))).as("un autre cluster : pas de relais").isEmpty();
                Mockito.when(factory.isPlatformCluster(ArgumentMatchers.any())).thenReturn(true);
                log.info("k3d : relais KKDCP : adresse {}:{} ; pod graal-api → kinit TCP ok ; même étiquette hors plateforme → {}",
                        relay.host(), relay.port(), lastLine(impostor.output()));
                assertThat(exec(admin, runNamespace, runA, "timeout 6 kinit -k -t /tmp/foreign.keytab " + run + "@" + REALM).exit())
                        .as("keytab d'une autre clé racine").isNotZero();
                log.info("k3d : NetworkPolicy : run du locataire (namespace des runs, namespace du KDC), membre → kinit ; autre locataire, pod sans label → bloqués ({} / {})",
                        lastLine(other.output()), lastLine(unlabelled.output()));

                // 2. A principal added: rollout without outage, the TGT issued before is honoured by the new pod.
                assertThat(exec(admin, runNamespace, runA, "KRB5CCNAME=FILE:/tmp/tgt kinit -k -t /tmp/run.keytab " + run + "@" + REALM + " && klist -c /tmp/tgt | grep -q krbtgt && echo TGT").output()).contains("TGT");
                exec(admin, runNamespace, runA, "nohup bash -c 'for i in $(seq 120); do cp /tmp/tgt /tmp/cc-loop; "
                        + "if KRB5CCNAME=FILE:/tmp/cc-loop timeout 4 kvno -q " + SERVICE + "@" + REALM + " 2>/dev/null; then echo ok; else echo ko; fi; sleep 0.5; done > /tmp/loop.log' >/dev/null 2>&1 &");
                TimeUnit.SECONDS.sleep(3);
                principals.add(principal(ADDED, 1));
                Instant patched = Instant.now();
                adapter.updatePrincipals(tenant, kdc, principals).block(Duration.ofSeconds(30));
                assertThat(adapter.awaitPrincipals(tenant, kdc, principals, Duration.ofSeconds(60)).block(Duration.ofSeconds(90))).isTrue();
                log.info("k3d : ajout d'un principal : rollout prêt en {} s", Duration.between(patched, Instant.now()).toSeconds());
                // the old pod answers through its preStop (5 s) then stops: the loop must cover that too
                TimeUnit.SECONDS.sleep(10);
                Exec loop = exec(admin, runNamespace, runA, "sort /tmp/loop.log | uniq -c");
                log.info("k3d : TGS pendant le rollout, avec le TGT d'avant : {}", loop.output().replace('\n', ' ').trim());
                assertThat(loop.output()).contains("ok").doesNotContain("ko");
                Exec added = exec(admin, runNamespace, runA, "cp /tmp/tgt /tmp/cc-added && KRB5CCNAME=FILE:/tmp/cc-added kvno " + ADDED + "@" + REALM);
                assertThat(added.exit()).as(added.output()).isZero();
                log.info("k3d : le TGT d'avant le rollout obtient un ticket pour le principal ajouté (servi par le nouveau pod)");

                // 3. Rotation: kvno 2, the old keytab is refused, the new one accepted.
                principals.removeIf(p -> p.getName().equals(SERVICE));
                principals.add(principal(SERVICE, 2));
                adapter.updatePrincipals(tenant, kdc, principals).block(Duration.ofSeconds(30));
                assertThat(adapter.awaitPrincipals(tenant, kdc, principals, Duration.ofSeconds(60)).block(Duration.ofSeconds(90))).isTrue();
                Exec old = exec(admin, runNamespace, runA, "KRB5CCNAME=FILE:/tmp/cc-old timeout 6 kinit -k -t /tmp/svc1.keytab " + SERVICE + "@" + REALM);
                assertThat(old.exit()).as("ancienne keytab : " + old.output()).isNotZero();
                Exec fresh = exec(admin, runNamespace, runA, "KRB5CCNAME=FILE:/tmp/cc-new timeout 6 kinit -k -t /tmp/svc2.keytab " + SERVICE + "@" + REALM
                        + " && kinit -k -t /tmp/run.keytab " + run + "@" + REALM + " && kvno -k /tmp/svc2.keytab " + SERVICE + "@" + REALM);
                assertThat(fresh.exit()).as(fresh.output()).isZero();
                assertThat(fresh.output()).contains("kvno = 2").contains("keytab entry valid");
                log.info("k3d : rotation : keytab kvno 1 refusée ({}), keytab kvno 2 acceptée", lastLine(old.output()));

                // 3bis. Lot KG2b : sso_users (PKINIT dans le pod) puis un principal d'UTILISATEUR ajouté — deux rollouts, chacun
                // sans TGS refusé (même boucle qu'en 2) ; puis le certificat de 5 min de KdcPkinit et le krb5.conf rendu
                // par graal (KerberosUserSso, celui de GET /kerberos/kdc/me/client-config) donnent un TGT alice@REALM
                // depuis un pod du locataire, et ce TGT obtient un ticket de service.
                kdc.setSsoUsers(true);
                assertThat(tgsDuringRollout(admin, runNamespace, runA, run, adapter, tenant, kdc, principals, "PKINIT activé")).doesNotContain("ko");
                ManagedKdcPrincipal alice = principal("alice", 1);
                alice.setKind(ManagedKdcPrincipal.USER);
                alice.setUserSubject("sub-alice");
                principals.add(alice);
                assertThat(tgsDuringRollout(admin, runNamespace, runA, run, adapter, tenant, kdc, principals, "utilisateur ajouté")).doesNotContain("ko");
                java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("EC");
                generator.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
                java.security.KeyPair keys = generator.generateKeyPair();
                graal.systems.system.KdcPkinit pkinit = new graal.systems.system.KdcPkinit(root);
                String certificate = graal.systems.system.KdcPkinit.pem(pkinit.issueClientCertificate(keys.getPublic(), "alice", REALM,
                        graal.systems.system.KdcPkinit.MAX_CLIENT_VALIDITY));
                String keyPem = "-----BEGIN " + "PRIVATE" + " KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(keys.getPrivate().getEncoded()) + "\n-----END " + "PRIVATE" + " KEY-----\n";
                String conf = graal.systems.system.KerberosUserSso.krb5Conf(REALM, host + ":88")
                        .replace(graal.systems.system.KerberosUserSso.ANCHORS_PLACEHOLDER, "/tmp/sso-ca.pem");
                Exec sso = exec(admin, runNamespace, runA, "echo " + b64(conf.getBytes(StandardCharsets.UTF_8)) + " | base64 -d > /tmp/sso.conf"
                        + " && echo " + b64(pkinit.authorityPem(REALM).getBytes(StandardCharsets.US_ASCII)) + " | base64 -d > /tmp/sso-ca.pem"
                        + " && echo " + b64(certificate.getBytes(StandardCharsets.US_ASCII)) + " | base64 -d > /tmp/alice.crt"
                        + " && echo " + b64(keyPem.getBytes(StandardCharsets.US_ASCII)) + " | base64 -d > /tmp/alice.key && chmod 600 /tmp/alice.key"
                        + " && export KRB5_CONFIG=/tmp/sso.conf KRB5CCNAME=FILE:/tmp/cc-alice"
                        + " && timeout 10 kinit -X X509_user_identity=FILE:/tmp/alice.crt,/tmp/alice.key alice@" + REALM + " </dev/null"
                        + " && klist && kvno " + ADDED + "@" + REALM + "; rm -f /tmp/alice.key");
                assertThat(sso.exit()).as(sso.output()).isZero();
                assertThat(sso.output()).contains("Default principal: alice@" + REALM).contains("krbtgt/" + REALM + "@" + REALM)
                        .contains(ADDED + "@" + REALM + ": kvno = 1");
                log.info("k3d : KG2b : certificat PKINIT de 5 min + krb5.conf rendu par graal → TGT alice@{} puis ticket de service ({})", REALM, ADDED);

                // 4. Le VRAI gabarit de job (job.yaml.ftl, lot K1) : init-container kinit + sidecar natif krb5-renew, avec
                // le krb5.conf du KDC géré (Krb5Conf : AES seul, tickets de 60 s ici) et la keytab de KdcKeys dans le Secret
                // du run. Le conteneur principal lit le cache EN LECTURE SEULE et demande un ticket de service toutes les
                // 10 s pendant 150 s, plus de deux vies du ticket : le sidecar l'a renouvelé ; la keytab n'est pas dans
                // le conteneur du run ; le sidecar n'empêche pas la fin du pod.
                TemplatePod renewed = runPodFromTheJobTemplate(admin, runNamespace, tenant, host, run,
                        b64(KdcKeys.keytab(root, REALM, run, 1)), Duration.ofSeconds(60), 150, "kdc-run-gabarit");
                log.info("k3d : K1 : pod du gabarit {} — kinit « {} » ; sidecar : {} ; TGT distincts vus par le conteneur principal : {} ; "
                                + "kvno ok {} / ko {} ; sidecar sorti en {} ; pod terminé {} s après le conteneur principal",
                        renewed.phase(), renewed.kinit().strip(), renewed.renew().strip().replace("\n", " | "), renewed.starts(),
                        renewed.kvnoOk(), renewed.kvnoKo(), renewed.renewExit(), renewed.completionSeconds());
                log.info("k3d : K1 : keytab dans le conteneur du run (kubectl exec) : {} ; dans le sidecar : {}",
                        renewed.keytabInMain().strip().replace("\n", " | "), renewed.keytabInSidecar().strip().replace("\n", " | "));
                assertThat(renewed.phase()).as(renewed.main() + renewed.kinit() + renewed.renew()).isEqualTo("Succeeded");
                assertThat(renewed.main()).contains("Default principal: " + run + "@" + REALM).contains("ECRITURE refusee");
                assertThat(renewed.starts()).as("plus de deux vies de 60 s : au moins trois TGT distincts").hasSizeGreaterThanOrEqualTo(3);
                assertThat(renewed.kvnoKo()).as("aucun ticket de service refusé pendant les renouvellements").isZero();
                assertThat(renewed.kvnoOk()).isGreaterThanOrEqualTo(14);
                assertThat(renewed.renew()).contains("ticket renouvelé pour " + run, "fin du run, keytab effacée");
                assertThat(renewed.renewExit()).isZero();
                assertThat(renewed.keytabInMain()).contains("No such file or directory").doesNotContain("run.keytab")
                        .contains("ccache", "krb5.conf");
                assertThat(renewed.keytabInSidecar()).contains("run.keytab");

                // 5. Une erreur NOMMÉE : la keytab d'un autre kvno (clé que le KDC n'a pas) → kinit sort en 3, le pod
                // échoue avant le conteneur principal, et le message de fin porte KERBEROS_KEY_MISMATCH.
                TemplatePod refused = runPodFromTheJobTemplate(admin, runNamespace, tenant, host, run,
                        b64(KdcKeys.keytab(root, REALM, run, 7)), Duration.ofSeconds(60), 5, "kdc-run-cle-fausse");
                java.util.Optional<KerberosRunFailures.Failure> failure = KerberosRunFailures.of(List.of(refused.pod()));
                log.info("k3d : K1 : keytab au mauvais kvno → pod {}, raison nommée : {}", refused.phase(),
                        failure.map(KerberosRunFailures.Failure::eventMessage).orElse("aucune"));
                assertThat(refused.phase()).isEqualTo("Failed");
                assertThat(failure).hasValueSatisfying(f -> assertThat(f.code()).isEqualTo("KERBEROS_KEY_MISMATCH"));
                assertThat(refused.pod().getStatus().getInitContainerStatuses().getFirst().getState().getTerminated().getExitCode()).isEqualTo(3);
                assertThat(refused.main()).doesNotContain("TGT");

                Exec top = runKubectl("top", "pod", "-n", namespace, "-l", "app=" + name, "--no-headers");
                log.info("k3d : consommation du KDC (metrics-server) : {}", top.output().trim());
            } finally {
                for (String c : clients) {
                    String[] parts = c.split("/");
                    admin.pods().inNamespace(parts[0]).withName(parts[1]).delete();
                }
                adapter.delete(tenant, kdc).block(Duration.ofMinutes(1));
                awaitGone(admin, namespace, name);
                log.info("k3d : démontage : plus aucun objet {} dans {}", name, namespace);
            }
        }
    }

    /** Ce que le pod du gabarit a montré : sortie du conteneur principal, tickets vus, keytab vue ou non, arrêt. */
    record TemplatePod(String phase, String main, String kinit, String renew, java.util.Set<String> starts, int kvnoOk, int kvnoKo,
                       String keytabInMain, String keytabInSidecar, int renewExit, long completionSeconds, Pod pod) {
    }

    /**
     * Un pod tiré du rendu RÉEL de {@code job.yaml.ftl} (modèle de {@link TemplateComplianceTest#model}, lot K1) : son
     * init-container {@code kinit} et son sidecar NATIF {@code krb5-renew} tels quels (image de la boîte à outils
     * remplacée par celle du KDC, qui porte kinit, klist et busybox), ses volumes {@code krb5*} en mémoire, le contexte de
     * sécurité du pod, le montage EN LECTURE SEULE et les variables Kerberos du conteneur principal ; le Secret du run
     * porte {@code keytab} (base64). Le {@code krb5.conf} demande des tickets de {@code lifetime} : le conteneur principal
     * lit le cache et demande un ticket de service toutes les 10 s pendant {@code seconds} ; pendant ce temps, un
     * {@code kubectl exec} cherche la keytab dans le conteneur principal (absente) et dans le sidecar (présente).
     */
    @SuppressWarnings("unchecked")
    private static TemplatePod runPodFromTheJobTemplate(KubernetesClient admin, String namespace, Tenant tenant, String host, String run,
                                                        String keytab, Duration lifetime, int seconds, String podName) throws Exception {
        String secretName = podName + "-run-credentials";
        graal.systems.system.BashOptions bash = new graal.systems.system.BashOptions();
        bash.setDockerImage("registry.example.com/graal-runtime/python:3.11"); // rendu seulement : les images du pod sont remplacées
        bash.setLines(List.of("true"));
        bash.setInstanceType("Standard_General_G4_v1");
        Map<String, Object> model = TemplateComplianceTest.model(bash);
        model.put("runCredentialsSecret", secretName);
        model.put("toolboxImage", image());
        model.put(KerberosConnections.MODEL, Map.of("principal", run + "@" + REALM,
                "krb5Conf", Krb5Conf.of(REALM, List.of(host + ":88")).withTicketLifetime(lifetime).render()));
        String rendered = new FreemarkerRenderer(java.util.Optional.empty()).renderFromTemplateAsString("job.yaml.ftl", TemplateTypes.withJobType(model));
        io.fabric8.kubernetes.api.model.batch.v1.Job job = io.fabric8.kubernetes.client.utils.Serialization.unmarshal(rendered,
                io.fabric8.kubernetes.api.model.batch.v1.Job.class);
        io.fabric8.kubernetes.api.model.PodSpec spec = job.getSpec().getTemplate().getSpec();
        List<io.fabric8.kubernetes.api.model.Container> platform = spec.getInitContainers().stream()
                .filter(c -> "kinit".equals(c.getName()) || "krb5-renew".equals(c.getName())).toList();
        assertThat(platform).extracting(io.fabric8.kubernetes.api.model.Container::getName).containsExactly("kinit", "krb5-renew");
        assertThat(platform.get(1).getRestartPolicy()).isEqualTo("Always");
        platform.forEach(c -> c.setImage(image()));
        io.fabric8.kubernetes.api.model.Container driver = spec.getContainers().getFirst();
        List<io.fabric8.kubernetes.api.model.VolumeMount> mounts = driver.getVolumeMounts().stream().filter(m -> m.getName().startsWith("krb5")).toList();
        assertThat(mounts).singleElement().satisfies(m -> assertThat(m.getReadOnly()).isTrue());
        List<io.fabric8.kubernetes.api.model.EnvVar> env = driver.getEnv().stream().filter(e -> e.getName().startsWith("KRB5")).toList();
        List<io.fabric8.kubernetes.api.model.Volume> volumes = spec.getVolumes().stream().filter(v -> v.getName().startsWith("krb5")).toList();
        admin.secrets().inNamespace(namespace).resource(new io.fabric8.kubernetes.api.model.SecretBuilder()
                .withNewMetadata().withName(secretName).withNamespace(namespace).endMetadata()
                .withData(Map.of(KerberosConnections.KEYTAB_KEY, b64(keytab.getBytes(StandardCharsets.US_ASCII))))
                .build()).create();
        String loop = "end=$(( $(date +%s) + " + seconds + " )); while [ $(date +%s) -lt $end ]; do "
                + "echo \"TGT $(klist 2>&1 | grep -m1 ' krbtgt/')\"; "
                + "if kvno -q " + SERVICE + "@" + REALM + " >/dev/null 2>&1; then echo KVNO ok; else echo KVNO ko; fi; sleep 10; done; "
                + "klist | head -2; if touch /etc/graal-krb5/x 2>/dev/null; then echo ECRITURE possible; else echo ECRITURE refusee; fi";
        Pod pod = new PodBuilder()
                .withNewMetadata().withName(podName).withNamespace(namespace)
                .withLabels(Map.of("tenant_id", tenant.getId(), "graal.systems/run-id", "r-" + podName)).endMetadata()
                .withNewSpec()
                .withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false)
                .withSecurityContext(spec.getSecurityContext())
                .withInitContainers(platform)
                .addNewContainer().withName("main").withImage(image()).withImagePullPolicy("IfNotPresent")
                .withCommand("sh", "-c", loop)
                .withEnv(env).withVolumeMounts(mounts)
                .withNewSecurityContext().withAllowPrivilegeEscalation(false).withReadOnlyRootFilesystem(true)
                .withNewCapabilities().withDrop("ALL").endCapabilities().endSecurityContext()
                .endContainer()
                .withVolumes(volumes)
                .endSpec().build();
        admin.pods().inNamespace(namespace).resource(pod).create();
        String keytabInMain = "";
        String keytabInSidecar = "";
        try {
            Instant deadline = Instant.now().plus(Duration.ofSeconds(seconds + 180L));
            Instant mainEnded = null;
            while (Instant.now().isBefore(deadline)) {
                Pod p = admin.pods().inNamespace(namespace).withName(podName).get();
                String phase = p == null || p.getStatus() == null ? null : p.getStatus().getPhase();
                boolean mainRunning = p != null && p.getStatus() != null && p.getStatus().getContainerStatuses() != null
                        && p.getStatus().getContainerStatuses().stream().anyMatch(s -> s.getState() != null && s.getState().getRunning() != null);
                if (mainRunning && keytabInMain.isEmpty()) {
                    // La keytab : jamais dans le conteneur du run, ni par son volume ni par son chemin ; présente dans le sidecar.
                    keytabInMain = runKubectl("-n", namespace, "exec", podName, "-c", "main", "--", "sh", "-c",
                            "ls -la /etc/graal-krb5; ls -la /krb5-keytab 2>&1; grep -c krb5-keytab /proc/mounts").output();
                    keytabInSidecar = runKubectl("-n", namespace, "exec", podName, "-c", "krb5-renew", "--", "sh", "-c",
                            "ls -la /krb5-keytab").output();
                }
                boolean mainDone = p != null && p.getStatus() != null && p.getStatus().getContainerStatuses() != null
                        && p.getStatus().getContainerStatuses().stream().anyMatch(s -> s.getState() != null && s.getState().getTerminated() != null);
                if (mainDone && mainEnded == null) {
                    mainEnded = Instant.now();
                }
                if ("Succeeded".equals(phase) || "Failed".equals(phase)) {
                    String kinit = runKubectl("-n", namespace, "logs", podName, "-c", "kinit").output();
                    String renew = runKubectl("-n", namespace, "logs", podName, "-c", "krb5-renew").output();
                    String main = runKubectl("-n", namespace, "logs", podName, "-c", "main").output();
                    java.util.Set<String> starts = new java.util.TreeSet<>();
                    main.lines().filter(l -> l.startsWith("TGT ") && l.contains("krbtgt/"))
                            .forEach(l -> starts.add(l.substring(4, 4 + 17).strip()));
                    int ok = (int) main.lines().filter("KVNO ok"::equals).count();
                    int ko = (int) main.lines().filter("KVNO ko"::equals).count();
                    int renewExit = p.getStatus().getInitContainerStatuses().stream().filter(s -> "krb5-renew".equals(s.getName()))
                            .map(s -> s.getState() == null || s.getState().getTerminated() == null ? -1 : s.getState().getTerminated().getExitCode())
                            .findFirst().orElse(-1);
                    long completion = mainEnded == null ? -1 : Duration.between(mainEnded, Instant.now()).toSeconds();
                    return new TemplatePod(phase, main, kinit, renew, starts, ok, ko, keytabInMain, keytabInSidecar, renewExit, completion, p);
                }
                TimeUnit.SECONDS.sleep(2);
            }
            throw new AssertionError("pod " + podName + " did not finish: " + runKubectl("-n", namespace, "describe", "pod", podName).output());
        } finally {
            admin.pods().inNamespace(namespace).withName(podName).delete();
            admin.secrets().inNamespace(namespace).withName(secretName).delete();
        }
    }

    /**
     * A TGS loop (a TGT of the run issued BEFORE, 0.5 s between tries) while {@code principals} are patched and rolled out;
     * the loop also covers the preStop of the old pod. Returns {@code uniq -c} of ok/ko.
     */
    private static String tgsDuringRollout(KubernetesClient admin, String namespace, String pod, String run,
                                           KubernetesManagedKdcSchedulerAdapter adapter, Tenant tenant, ManagedKdc kdc,
                                           List<ManagedKdcPrincipal> principals, String what) throws Exception {
        String logFile = "/tmp/loop-" + UUID.randomUUID().toString().substring(0, 8) + ".log";
        assertThat(exec(admin, namespace, pod, "KRB5CCNAME=FILE:/tmp/tgt kinit -k -t /tmp/run.keytab " + run + "@" + REALM + " && echo TGT").output()).contains("TGT");
        exec(admin, namespace, pod, "nohup bash -c 'for i in $(seq 120); do cp /tmp/tgt /tmp/cc-loop2; "
                + "if KRB5CCNAME=FILE:/tmp/cc-loop2 timeout 4 kvno -q " + SERVICE + "@" + REALM + " 2>/dev/null; then echo ok; else echo ko; fi; sleep 0.5; done > " + logFile + "' >/dev/null 2>&1 &");
        TimeUnit.SECONDS.sleep(3);
        Instant patched = Instant.now();
        adapter.updatePrincipals(tenant, kdc, principals).block(Duration.ofSeconds(30));
        assertThat(adapter.awaitPrincipals(tenant, kdc, principals, Duration.ofSeconds(90)).block(Duration.ofSeconds(120))).as(what).isTrue();
        long seconds = Duration.between(patched, Instant.now()).toSeconds();
        TimeUnit.SECONDS.sleep(10);
        String counts = exec(admin, namespace, pod, "sort " + logFile + " | uniq -c").output().replace('\n', ' ').trim();
        log.info("k3d : {} : rollout prêt en {} s, TGS pendant le rollout avec le TGT d'avant : {}", what, seconds, counts);
        assertThat(counts).as(what).contains("ok");
        return counts;
    }

    static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    static String lastLine(String output) {
        String trimmed = output.trim();
        return trimmed.isEmpty() ? "" : trimmed.lines().reduce((x, y) -> y).orElse("");
    }

    /** A long-lived client pod, PSA restricted, image of the KDC (kinit, kvno), krb5.conf of the managed KDC, keytabs in /tmp. */
    static String clientPod(KubernetesClient admin, String namespace, String podName, Map<String, String> labels, String host,
                                    Map<String, String> keytabs) {
        String krb5 = "[libdefaults]\n  default_realm = " + REALM + "\n  udp_preference_limit = 1\n  dns_lookup_kdc = false\n"
                + "  dns_lookup_realm = false\n  rdns = false\n  permitted_enctypes = aes256-cts-hmac-sha1-96 aes128-cts-hmac-sha1-96\n"
                + "[realms]\n  " + REALM + " = {\n    kdc = " + host + ":88\n  }\n";
        String setup = "printf '%s' \"$KRB5\" > /tmp/krb5.conf"
                + " && echo \"$KT_RUN\" | base64 -d > /tmp/run.keytab && echo \"$KT_SVC1\" | base64 -d > /tmp/svc1.keytab"
                + " && echo \"$KT_SVC2\" | base64 -d > /tmp/svc2.keytab && echo \"$KT_FOREIGN\" | base64 -d > /tmp/foreign.keytab"
                + " && echo ready && exec sleep 900";
        PodBuilder builder = new PodBuilder()
                .withNewMetadata().withName(podName).withNamespace(namespace).withLabels(labels).endMetadata()
                .withNewSpec()
                .withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false)
                .withTerminationGracePeriodSeconds(1L)
                .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(10001L).withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewContainer().withName("client").withImage(image()).withImagePullPolicy("IfNotPresent")
                .withCommand("bash", "-c", setup)
                .addNewEnv().withName("KRB5").withValue(krb5).endEnv()
                .addNewEnv().withName("KRB5_CONFIG").withValue("/tmp/krb5.conf").endEnv()
                .addNewEnv().withName("KRB5CCNAME").withValue("FILE:/tmp/cc").endEnv()
                .withNewSecurityContext().withAllowPrivilegeEscalation(false).withNewCapabilities().withDrop("ALL").endCapabilities().endSecurityContext()
                .withNewResources().addToLimits("cpu", new Quantity("100m")).addToLimits("memory", new Quantity("64Mi")).endResources()
                .endContainer()
                .endSpec();
        keytabs.forEach((k, v) -> builder.editSpec().editFirstContainer().addNewEnv().withName(k).withValue(v).endEnv().endContainer().endSpec());
        Pod pod = builder.build();
        admin.pods().inNamespace(namespace).resource(pod).create();
        return podName;
    }

    static void awaitRunning(KubernetesClient admin, String qualified) throws InterruptedException {
        String[] parts = qualified.split("/");
        Instant deadline = Instant.now().plus(Duration.ofMinutes(2));
        while (Instant.now().isBefore(deadline)) {
            Pod p = admin.pods().inNamespace(parts[0]).withName(parts[1]).get();
            if (p != null && p.getStatus() != null && "Running".equals(p.getStatus().getPhase())) {
                return;
            }
            TimeUnit.SECONDS.sleep(1);
        }
        throw new AssertionError("client pod " + qualified + " not running");
    }

    record Exec(int exit, String output) {
    }

    static Exec runKubectl(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("kubectl", "--kubeconfig", env("GRAAL_TEST_K3D_KDC_ADMIN_KUBECONFIG")));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return new Exec(-1, out);
        }
        return new Exec(process.exitValue(), out);
    }

    /** Pods, events and logs of the KDC when it does not become ready (never a secret: the root is in a Secret, not in the logs). */
    static String diagnose(String namespace, String name) throws Exception {
        return runKubectl("-n", namespace, "get", "deploy,rs,pods", "-o", "wide").output()
                + runKubectl("-n", namespace, "describe", "pods", "-l", "app=" + name).output().lines()
                        .filter(l -> !l.contains("GRAAL_KDC_PRINCIPALS")).reduce("", (a, b) -> a + "\n" + b)
                + runKubectl("-n", namespace, "logs", "-l", "app=" + name, "--tail=30", "--all-containers").output();
    }

    static Exec exec(KubernetesClient admin, String namespace, String pod, String script) throws Exception {
        return runKubectl("-n", namespace, "exec", pod, "--", "bash", "-c", script);
    }

    static void awaitGone(KubernetesClient admin, String namespace, String name) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofMinutes(2));
        while (Instant.now().isBefore(deadline)) {
            boolean gone = admin.apps().deployments().inNamespace(namespace).withName(name).get() == null
                    && admin.services().inNamespace(namespace).withName(name).get() == null
                    && admin.network().v1().networkPolicies().inNamespace(namespace).withName(name).get() == null
                    && admin.secrets().inNamespace(namespace).withName(name + "-root").get() == null
                    && admin.pods().inNamespace(namespace).withLabel("app", name).list().getItems().isEmpty();
            if (gone) {
                return;
            }
            TimeUnit.SECONDS.sleep(2);
        }
        throw new AssertionError("objects of " + name + " still present");
    }
}
