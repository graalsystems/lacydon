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
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Infrastructure;
import graal.systems.system.KdcKeys;
import graal.systems.system.KdcPkinit;
import graal.systems.system.KdcRateLimits;
import graal.systems.system.KerberosUserSso;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.KdcProxyMessage;
import graal.systems.system.adapter.KerberosUserDirectoryAdapter;
import graal.systems.system.adapter.ManagedKdcRelayAdapter;
import graal.systems.system.adapter.ManagedKdcSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.UserRepositoryAdapter;
import graal.systems.system.domain.InMemoryManagedKdcRepository;
import graal.systems.system.domain.ManagedKdcManager;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.LocalPortForward;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static graal.systems.system.scheduler.k8s.ManagedKdcK3dLiveTest.REALM;
import static graal.systems.system.scheduler.k8s.ManagedKdcK3dLiveTest.SERVICE;
import static graal.systems.system.scheduler.k8s.ManagedKdcK3dLiveTest.b64;
import static graal.systems.system.scheduler.k8s.ManagedKdcK3dLiveTest.env;
import static graal.systems.system.scheduler.k8s.ManagedKdcK3dLiveTest.exec;
import graal.systems.system.scheduler.k8s.ManagedKdcK3dLiveTest.Exec;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lot DK1 (ADR 0125) on a REAL cluster (k3d, PSA restricted, the {@code graal-scheduler} Role only): the REAL
 * {@link ManagedKdcManager} (its rows in memory, with the semantics of the R2DBC repository) follows the persons of a tenant
 * and patches the REAL KDC (image {@code runtime-images/kdc}) through the real adapter —
 * <ol>
 *   <li>a person created in the realm has its principal IN THE KDC before any {@code kinit} of hers and before any
 *       certificate: an AS-REQ without pre-authentication answers « pre-authentication required », not « client not found »
 *       (the principal exists, and in {@code +requires_preauth});</li>
 *   <li>the first certificate ({@code me/certificate}, the {@code graal kinit} path) makes no rollout, and its PKINIT
 *       {@code kinit} gives a TGT then a service ticket;</li>
 *   <li>two persons deactivated in the same round: ONE patch, the principal leaves the KDC, a PKINIT AS-REQ with a valid
 *       certificate is refused (client not found);</li>
 *   <li>reactivated: put back, the same name, {@code kinit} again;</li>
 *   <li>during every grouped patch, a TGS loop with a TGT of a run issued BEFORE: 0 refused;</li>
 *   <li>revue de DK1 (2026-12-06) : the {@code proxyId} of a USER — its own AS-REQ relayed to the REAL KDC (KRB-ERROR 25,
 *       the principal exists), the AS-REQ of ANOTHER name by it: the uniform 404, the KDC never asked; revoked, its
 *       {@code proxyId} (the former one and the renewed one) → 404;</li>
 *   <li>the administrator's DELETE of a principal ALREADY revoked by the directory: the person unlocked, the round does
 *       not put it back (no patch, AS-REQ PKINIT still refused);</li>
 *   <li>a patch refused, then the leader changes (a new manager on the same rows): the new leader pushes the list, the
 *       KDC no longer serves the revoked person.</li>
 * </ol>
 * SKIPPED without {@code GRAAL_TEST_K3D_KDC_SCHEDULER_KUBECONFIG}: {@code GRAAL_TEST_K3D_KDC_TESTS=ManagedKdcUserSyncK3dLiveTest
 * dev/smoke/kdc-gere-k3d.sh}.
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_K3D_KDC_SCHEDULER_KUBECONFIG", matches = ".+")
class ManagedKdcUserSyncK3dLiveTest {

    private static final String PRIVATE_KEY = "PRIVATE" + " KEY";

    private final List<User> users = new CopyOnWriteArrayList<>();
    private final List<String> patches = new CopyOnWriteArrayList<>();
    /** Revue de DK1 : the next patch of the Deployment is refused (an apiserver that fails). */
    private final java.util.concurrent.atomic.AtomicBoolean refusePatch = new java.util.concurrent.atomic.AtomicBoolean();
    /** The port-forward to the CURRENT pod of the KDC: the relay of graal-api, from this JVM. */
    private final java.util.concurrent.atomic.AtomicReference<LocalPortForward> forward = new java.util.concurrent.atomic.AtomicReference<>();

    private User user(String subject, String username) {
        User u = new User();
        u.setId("u-" + subject);
        u.setRemoteUserId(subject);
        u.setUsername(username);
        u.setCreated(Instant.now());
        this.users.add(u);
        return u;
    }

    @Test
    @DisplayName("k3d DK1 : principal présent AVANT tout kinit, premier certificat sans rollout, désactivation → retiré et AS-REQ refusé, réactivation → rétabli, un patch par tour, 0 TGS refusé")
    @SuppressWarnings("unchecked")
    void principalsFollowThePersonsOnK3d() throws Exception {
        String namespace = env("GRAAL_TEST_K3D_KDC_NAMESPACE");
        String runNamespace = env("GRAAL_TEST_K3D_KDC_RUN_NAMESPACE");
        try (KubernetesClient scheduler = ManagedKdcK3dLiveTest.client("GRAAL_TEST_K3D_KDC_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = ManagedKdcK3dLiveTest.client("GRAAL_TEST_K3D_KDC_ADMIN_KUBECONFIG")) {
            KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
            Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                    Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(scheduler)));
            Mockito.when(factory.isPlatformCluster(ArgumentMatchers.any())).thenReturn(true);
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
            KubernetesManagedKdcSchedulerAdapter real = new KubernetesManagedKdcSchedulerAdapter(factory,
                    new FreemarkerRenderer(java.util.Optional.empty()), infrastructures, namespaces,
                    new RunNetworkPolicies(true, "kube-system", runNamespace, "8080", "", "app=graal-api"), ManagedKdcK3dLiveTest.image());
            // The real adapter, every patch of the Deployment noted.
            KubernetesManagedKdcSchedulerAdapter adapter = Mockito.spy(real);
            Mockito.doAnswer(inv -> {
                if (this.refusePatch.getAndSet(false)) {
                    log.info("k3d DK1 : patch du Deployment REFUSÉ (simulé)");
                    return Mono.error(new IllegalStateException("apiserver muet (simulé)"));
                }
                List<ManagedKdcPrincipal> list = inv.getArgument(2);
                this.patches.add(KubernetesManagedKdcSchedulerAdapter.principals(inv.getArgument(1), list));
                return inv.callRealMethod();
            }).when(adapter).updatePrincipals(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyList());

            Tenant tenant = new Tenant();
            tenant.setId("k3d-kdc-a");
            tenant.setRealm("k3d-dk1");
            ManagedKdc kdc = new ManagedKdc();
            kdc.setId(UUID.randomUUID().toString());
            kdc.setTenantId(tenant.getId());
            kdc.setInfrastructureId("k3d-kdc");
            kdc.setRealm(REALM);
            kdc.setRootSecretId("root-dk1");
            kdc.setSsoUsers(true);
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String root = HexFormat.of().formatHex(random);
            String run = "run/" + UUID.randomUUID();

            InMemoryManagedKdcRepository repository = new InMemoryManagedKdcRepository();
            ManagedKdcPrincipal runPrincipal = principal(kdc, run, ManagedKdcPrincipal.RUN);
            ManagedKdcPrincipal servicePrincipal = principal(kdc, SERVICE, ManagedKdcPrincipal.SERVICE);
            repository.put(runPrincipal);
            repository.put(servicePrincipal);
            SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
            Secret sealed = new Secret();
            sealed.setData(Base64.getEncoder().encodeToString(root.getBytes(StandardCharsets.US_ASCII)));
            Mockito.when(secrets.internalOpenHeldSecret(ArgumentMatchers.any(), ArgumentMatchers.eq("root-dk1"))).thenReturn(Mono.just(sealed));
            RbacService rbac = Mockito.mock(RbacService.class);
            Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.any(Scope.class), ArgumentMatchers.any(Mono.class)))
                    .thenAnswer(inv -> inv.getArgument(2));
            TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
            Mockito.when(tenants.findTenantById(tenant.getId())).thenReturn(Mono.just(tenant));
            UserRepositoryAdapter directory = Mockito.mock(UserRepositoryAdapter.class);
            Mockito.when(directory.findUsers(ArgumentMatchers.any())).thenAnswer(inv -> Flux.fromIterable(new ArrayList<>(this.users)));
            // Revue de DK1 : the names come from the Keycloak accounts (here: the same user names as the records).
            KerberosUserDirectoryAdapter accounts = new KerberosUserDirectoryAdapter() {
                @Override
                public Mono<java.util.Set<String>> missingUsers(Tenant t, java.util.Collection<String> subjects) {
                    return Mono.just(java.util.Set.of());
                }

                @Override
                public Mono<Map<String, Account>> accounts(Tenant t, java.util.Collection<String> subjects) {
                    Map<String, Account> found = new java.util.LinkedHashMap<>();
                    users.stream().filter(u -> subjects.contains(u.getRemoteUserId()))
                            .forEach(u -> found.put(u.getRemoteUserId(), new Account(u.getUsername(), true, false)));
                    return Mono.just(found);
                }
            };
            // The relay of graal-api (TCP, the real adapter) to the CURRENT pod of the KDC through a port-forward: the address
            // graal computes is that of the Service in the cluster, unreachable from this JVM.
            TcpManagedKdcRelayAdapter tcp = new TcpManagedKdcRelayAdapter(Duration.ofSeconds(3), Duration.ofSeconds(10), 8);
            ManagedKdcRelayAdapter relay = (relayHost, relayPort, framed) -> tcp.exchange("127.0.0.1", this.forward.get().getLocalPort(), framed);
            Mockito.doAnswer(inv -> Mono.just(new ManagedKdcSchedulerAdapter.KdcAddress("kdc-dk1", 88)))
                    .when(adapter).relayAddress(ArgumentMatchers.any(), ArgumentMatchers.any());
            java.util.function.Supplier<ManagedKdcManager> leader = () -> {
                ManagedKdcManager m = new ManagedKdcManager(repository, adapter, secrets, rbac, Instant::now, "", tenants, relay, accounts,
                        "https://app.k3d.test", KdcRateLimits.defaults());
                m.setUsers(directory);
                m.setCliClientId("graal-cli");
                return m;
            };
            ManagedKdcManager manager = leader.get();

            Instant start = Instant.now();
            adapter.prepare(tenant, kdc).block(Duration.ofSeconds(30));
            adapter.create(tenant, kdc, root, List.of(runPrincipal, servicePrincipal)).block(Duration.ofMinutes(1));
            repository.put(kdc);
            String name = KubernetesManagedKdcSchedulerAdapter.resourceName(kdc.getId());
            String host = kdc.getHost();
            String client = null;
            try {
                boolean ready = adapter.awaitPrincipals(tenant, kdc, List.of(runPrincipal, servicePrincipal), Duration.ofMinutes(3))
                        .block(Duration.ofMinutes(4));
                if (!ready) {
                    log.error("k3d DK1 : KDC pas prêt : {}", ManagedKdcK3dLiveTest.diagnose(namespace, name));
                }
                assertThat(ready).isTrue();
                log.info("k3d DK1 : KDC {} prêt (PKINIT) en {} s", name, Duration.between(start, Instant.now()).toSeconds());
                client = ManagedKdcK3dLiveTest.clientPod(admin, runNamespace, "kdc-dk1-run", Map.of("tenant_id", tenant.getId(), "graal.systems/run-id", "dk1"),
                        host, Map.of("KT_RUN", b64(KdcKeys.keytab(root, REALM, run, 1)), "KT_SVC1", b64(KdcKeys.keytab(root, REALM, SERVICE, 1)),
                                "KT_SVC2", b64(KdcKeys.keytab(root, REALM, SERVICE, 2)), "KT_FOREIGN", b64(KdcKeys.keytab(root, REALM, SERVICE, 3))));
                ManagedKdcK3dLiveTest.awaitRunning(admin, runNamespace + "/" + client);
                String kinit = "for i in 1 2 3 4 5 6 7 8; do if timeout 6 kinit -k -t /tmp/run.keytab " + run + "@" + REALM
                        + " 2>/tmp/err; then echo KINIT_OK; exit 0; fi; sleep 3; done; echo KINIT_KO; tail -1 /tmp/err; exit 1";
                assertThat(exec(admin, runNamespace, client, kinit).output()).contains("KINIT_OK");
                String sso = writeSsoFiles(admin, runNamespace, client, host, new KdcPkinit(root));

                // Les personnes « créées dans le realm » : alice, bob, Éloïse — aucune n'a encore de principal.
                User alice = user("sub-alice", "alice");
                User bob = user("sub-bob", "Bob.Martin");
                user("sub-eloise", "Éloïse.Roux");
                for (String principal : List.of("alice", "bob.martin", "eloise.roux")) {
                    assertThat(asReq(admin, runNamespace, client, principal)).as(principal + " avant le tour").contains("not found in Kerberos database");
                }

                // 1. Le tour : trois créations, UN patch, 0 TGS refusé pendant le rollout.
                String counts = tgsWhile(admin, runNamespace, client, run, () -> manager.syncDirectoryUsers().block(Duration.ofSeconds(60)),
                        () -> served(adapter, repository, tenant, kdc), "tour DK1 : 3 personnes créées d'avance");
                assertThat(counts).doesNotContain("ko");
                assertThat(this.patches).as("un seul patch pour le tour").hasSize(1);
                assertThat(this.patches.getFirst()).contains("alice:1:sso").contains("bob.martin:1:sso").contains("eloise.roux:1:sso");
                for (String principal : List.of("alice", "bob.martin", "eloise.roux")) {
                    String answer = asReq(admin, runNamespace, client, principal);
                    log.info("k3d DK1 : AS-REQ sans pré-authentification pour {} AVANT tout kinit : {}", principal, lastLines(answer));
                    assertThat(answer).as(principal + " : présent dans le KDC avant tout kinit").doesNotContain("not found in Kerberos database");
                }

                // 2. Le premier certificat (chemin de graal kinit) : aucun rollout, puis TGT et ticket de service.
                String certificate = certificate(manager, tenant, alice, KEYS);
                assertThat(this.patches).as("le premier graal kinit ne fait plus de rollout").hasSize(1);
                Exec first = pkinit(admin, runNamespace, client, sso, "alice", certificate, KEYS);
                assertThat(first.exit()).as(first.output()).isZero();
                assertThat(first.output()).contains("Default principal: alice@" + REALM).contains(SERVICE + "@" + REALM + ": kvno = 1");
                log.info("k3d DK1 : premier certificat sans rollout → TGT alice@{} puis ticket de service", REALM);

                // 3. Deux désactivations dans le même tour : UN patch, retirés du KDC, AS-REQ PKINIT refusé.
                alice.setLocked(true);
                bob.setLocked(true);
                counts = tgsWhile(admin, runNamespace, client, run, () -> manager.syncDirectoryUsers().block(Duration.ofSeconds(60)),
                        () -> served(adapter, repository, tenant, kdc), "tour DK1 : 2 personnes désactivées");
                assertThat(counts).doesNotContain("ko");
                assertThat(this.patches).hasSize(2);
                assertThat(this.patches.getLast()).doesNotContain("alice:").doesNotContain("bob.martin:").contains("eloise.roux:1:sso");
                String forged = issueDirectly(new KdcPkinit(root), "alice", KEYS);
                Exec refused = pkinit(admin, runNamespace, client, sso, "alice", forged, KEYS);
                log.info("k3d DK1 : alice désactivée, AS-REQ PKINIT avec un certificat VALIDE : {}", lastLines(refused.output()));
                assertThat(refused.exit()).isNotZero();
                assertThat(refused.output()).contains("not found in Kerberos database");
                Exec oldTgt = exec(admin, runNamespace, client, "KRB5_CONFIG=" + sso + " KRB5CCNAME=FILE:/tmp/cc-alice timeout 10 kvno "
                        + SERVICE + "@" + REALM + " 2>&1; echo exit=$?");
                log.info("k3d DK1 : TGT d'alice émis AVANT la désactivation, nouveau ticket de service demandé après : {}", lastLines(oldTgt.output()));
                // Revue de DK1, MESURE (point 7) : a service ticket that is NOT in alice's cache (the run principal, never asked by
                // her), so a real TGS-REQ reaches the NEW pod (rollout over), whose database no longer has alice. The KDC log says
                // whether it issued.
                Exec cache = exec(admin, runNamespace, client, "KRB5_CONFIG=" + sso + " KRB5CCNAME=FILE:/tmp/cc-alice klist 2>&1");
                Exec fresh = exec(admin, runNamespace, client, "KRB5_CONFIG=" + sso + " KRB5CCNAME=FILE:/tmp/cc-alice timeout 10 kvno "
                        + run + "@" + REALM + " 2>&1; echo exit=$?");
                String kdcLog = ManagedKdcK3dLiveTest.diagnose(namespace, name);
                String tgsLine = kdcLog.lines().filter(l -> l.contains("TGS_REQ") && l.contains("alice@") && l.contains(run))
                        .reduce((a, b) -> b).orElse("(aucune ligne TGS_REQ d'alice pour " + run + " au journal lu)");
                log.info("k3d revue DK1 : MESURE MIT 1.21 — TGT d'alice émis AVANT sa révocation, après le rollout (nouveau pod, alice absente "
                        + "de sa base), TGS-REQ d'un service JAMAIS demandé ({}) : {} ; cache : {} ; journal du KDC : {}", run,
                        lastLines(fresh.output()), lastLines(cache.output()), tgsLine);

                // 4. Réactivation : rétablie, même nom, certificat puis TGT.
                alice.setLocked(false);
                bob.setLocked(false);
                counts = tgsWhile(admin, runNamespace, client, run, () -> manager.syncDirectoryUsers().block(Duration.ofSeconds(60)),
                        () -> served(adapter, repository, tenant, kdc), "tour DK1 : 2 personnes réactivées");
                assertThat(counts).doesNotContain("ko");
                assertThat(this.patches).hasSize(3);
                assertThat(this.patches.getLast()).contains("alice:1:sso").contains("bob.martin:1:sso");
                String again = certificate(manager, tenant, alice, KEYS);
                assertThat(this.patches).as("rétablie par le tour : le certificat ne patche pas").hasSize(3);
                Exec back = pkinit(admin, runNamespace, client, sso, "alice", again, KEYS);
                assertThat(back.exit()).as(back.output()).isZero();
                assertThat(back.output()).contains("Default principal: alice@" + REALM);
                log.info("k3d DK1 : réactivée → TGT alice@{} de nouveau ; patchs du Deployment : {}", REALM, this.patches.size());

                // 5. Revue de DK1 : le proxyId PAR UTILISATEUR, contre le VRAI KDC (relais de graal-api, TCP).
                openForward(admin, namespace, name);
                String aliceProxy = repository.bySubject("sub-alice").getProxyId();
                assertThat(aliceProxy).matches("^[0-9a-f]{32}$");
                int own = krbError(relayed(manager, aliceProxy, "alice"));
                log.info("k3d revue DK1 : proxyId d'alice + AS-REQ d'alice → relayé, KRB-ERROR {} du KDC (25 = PREAUTH_REQUIRED)", own);
                assertThat(own).isEqualTo(25);
                for (String other : List.of("bob.martin", "eloise.roux", "personne-" + UUID.randomUUID().toString().substring(0, 6))) {
                    assertThat(relayCode(manager, aliceProxy, other)).as("AS-REQ de " + other + " par le proxyId d'alice").isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
                }
                // The same AS-REQs straight to the KDC (no relay): it would have told them apart.
                int bobDirect = krbError(KdcProxyMessage.decodeReply(KdcProxyMessage.encodeReply(tcp.exchange("127.0.0.1",
                        this.forward.get().getLocalPort(), KdcProxyMessage.encodeAsReq("bob.martin", REALM)).block(Duration.ofSeconds(15)))));
                int unknownDirect = krbError(KdcProxyMessage.decodeReply(KdcProxyMessage.encodeReply(tcp.exchange("127.0.0.1",
                        this.forward.get().getLocalPort(), KdcProxyMessage.encodeAsReq("personne-x", REALM)).block(Duration.ofSeconds(15)))));
                log.info("k3d revue DK1 : sans relais, le KDC distingue bob.martin (KRB-ERROR {}) d'un inconnu (KRB-ERROR {}) : l'oracle que le relais ferme",
                        bobDirect, unknownDirect);
                assertThat(bobDirect).isEqualTo(25);
                assertThat(unknownDirect).isEqualTo(6);

                // 6. Revue de DK1 (bloquant) : DELETE de l'administrateur d'un principal déjà révoqué par l'annuaire.
                alice.setLocked(true);
                counts = tgsWhile(admin, runNamespace, client, run, () -> manager.syncDirectoryUsers().block(Duration.ofSeconds(60)),
                        () -> served(adapter, repository, tenant, kdc), "revue DK1 : alice désactivée");
                assertThat(counts).doesNotContain("ko");
                String revokedProxy = repository.bySubject("sub-alice").getProxyId();
                assertThat(revokedProxy).isNotEqualTo(aliceProxy);
                assertThat(relayCode(manager, aliceProxy, "alice")).as("ANCIEN proxyId d'alice après révocation").isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
                assertThat(relayCode(manager, revokedProxy, "alice")).as("proxyId renouvelé, principal révoqué").isEqualTo("KERBEROS_KDC_PROXY_NOT_FOUND");
                String aliceId = repository.bySubject("sub-alice").getId();
                assertThat(manager.deletePrincipal(tenant, aliceId).block(Duration.ofSeconds(30))).isTrue();
                assertThat(repository.bySubject("sub-alice").getRetiredReason()).isEqualTo(ManagedKdcPrincipal.REVOKED_BY_ADMIN);
                int before = this.patches.size();
                alice.setLocked(false);
                manager.syncDirectoryUsers().block(Duration.ofSeconds(60));
                assertThat(this.patches).as("déverrouillée : aucun rétablissement, aucun patch").hasSize(before);
                Exec stillRefused = pkinit(admin, runNamespace, client, sso, "alice", issueDirectly(new KdcPkinit(root), "alice", KEYS), KEYS);
                log.info("k3d revue DK1 : révoquée par l'administrateur puis déverrouillée, AS-REQ PKINIT : {}", lastLines(stillRefused.output()));
                assertThat(stillRefused.exit()).isNotZero();
                assertThat(stillRefused.output()).contains("not found in Kerberos database");

                // 7. Revue de DK1 : patch raté, puis changement de leader → la liste est repoussée.
                bob.setLocked(true);
                this.refusePatch.set(true);
                int beforeRefused = this.patches.size();
                manager.syncDirectoryUsers().block(Duration.ofSeconds(60));
                assertThat(this.patches).as("patch refusé").hasSize(beforeRefused);
                assertThat(repository.kdc(tenant.getId()).getPrincipalsPendingSince()).as("liste à pousser, en base").isNotNull();
                String bobServed = asReq(admin, runNamespace, client, "bob.martin");
                log.info("k3d revue DK1 : bob révoqué en base, patch refusé : le KDC le sert ENCORE (AS-REQ : {})", lastLines(bobServed));
                assertThat(bobServed).doesNotContain("not found in Kerberos database");
                ManagedKdcManager next = leader.get();
                counts = tgsWhile(admin, runNamespace, client, run, () -> next.syncDirectoryUsers().block(Duration.ofSeconds(60)),
                        () -> served(adapter, repository, tenant, kdc), "revue DK1 : nouveau leader, liste repoussée");
                assertThat(counts).doesNotContain("ko");
                assertThat(this.patches).hasSize(beforeRefused + 1);
                assertThat(this.patches.getLast()).doesNotContain("bob.martin:");
                assertThat(repository.kdc(tenant.getId()).getPrincipalsPendingSince()).isNull();
                String bobGone = asReq(admin, runNamespace, client, "bob.martin");
                log.info("k3d revue DK1 : nouveau leader : bob retiré du KDC (AS-REQ : {})", lastLines(bobGone));
                assertThat(bobGone).contains("not found in Kerberos database");
                log.info("k3d DK1 + revue : patchs du Deployment sur tout le banc : {}", this.patches.size());
            } finally {
                LocalPortForward open = this.forward.getAndSet(null);
                if (open != null) {
                    open.close();
                }
                if (client != null) {
                    admin.pods().inNamespace(runNamespace).withName(client).delete();
                }
                adapter.delete(tenant, kdc).block(Duration.ofMinutes(1));
                ManagedKdcK3dLiveTest.awaitGone(admin, namespace, name);
                log.info("k3d DK1 : démontage : plus aucun objet {} dans {}", name, namespace);
            }
        }
    }

    /** A port-forward to a READY, non-terminating pod of the KDC (the pod changes at each rollout). */
    private void openForward(KubernetesClient admin, String namespace, String name) throws Exception {
        LocalPortForward former = this.forward.getAndSet(null);
        if (former != null) {
            former.close();
        }
        String pod = admin.pods().inNamespace(namespace).withLabel("app", name).list().getItems().stream()
                .filter(p -> p.getMetadata().getDeletionTimestamp() == null && p.getStatus() != null && p.getStatus().getConditions() != null
                        && p.getStatus().getConditions().stream().anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus())))
                .map(p -> p.getMetadata().getName()).findFirst().orElseThrow();
        this.forward.set(admin.pods().inNamespace(namespace).withName(pod).portForward(8888));
        log.info("k3d revue DK1 : port-forward vers {} ({})", pod, this.forward.get().getLocalPort());
    }

    /** The relay of the manager (anonymous), an AS-REQ for {@code name}; the Kerberos reply. */
    private static byte[] relayed(ManagedKdcManager manager, String proxyId, String name) {
        byte[] reply = manager.relay(proxyId, "198.51.100." + (1 + (int) (Math.random() * 200)),
                KdcProxyMessage.encodeRequest(KdcProxyMessage.encodeAsReq(name, REALM), REALM)).block(Duration.ofSeconds(20));
        return KdcProxyMessage.decodeReply(reply);
    }

    /** The code of the relay's refusal for an AS-REQ of {@code name} by {@code proxyId}, or « relayed ». */
    private static String relayCode(ManagedKdcManager manager, String proxyId, String name) {
        try {
            relayed(manager, proxyId, name);
            return "relayed";
        } catch (graal.systems.core.InternalException e) {
            return e.getError().getCode();
        }
    }

    /** The error-code of a KRB-ERROR ({@code [APPLICATION 30]}, field {@code error-code [6] Int32}), framed for TCP; -1 otherwise. */
    static int krbError(byte[] framed) {
        if (framed.length < 6 || (framed[4] & 0xFF) != 0x7E) {
            return -1;
        }
        for (int i = 4; i + 4 < framed.length; i++) {
            if ((framed[i] & 0xFF) == 0xA6 && (framed[i + 2] & 0xFF) == 0x02) {
                int length = framed[i + 3] & 0xFF;
                int value = 0;
                for (int j = 0; j < length; j++) {
                    value = (value << 8) | (framed[i + 4 + j] & 0xFF);
                }
                return value;
            }
        }
        return -1;
    }

    private static final KeyPair KEYS = keys();

    private static KeyPair keys() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static ManagedKdcPrincipal principal(ManagedKdc kdc, String name, String kind) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setId(UUID.randomUUID().toString());
        p.setKdcId(kdc.getId());
        p.setTenantId(kdc.getTenantId());
        p.setName(name);
        p.setKind(kind);
        p.setKvno(1);
        p.setCreated(Instant.now());
        return p;
    }

    /** The KDC serves the list of the rows (the rollout of the round is over). */
    private static boolean served(KubernetesManagedKdcSchedulerAdapter adapter, InMemoryManagedKdcRepository repository, Tenant tenant, ManagedKdc kdc) {
        List<ManagedKdcPrincipal> list = repository.findPrincipals(tenant.getId(), kdc.getId()).collectList().block();
        return Boolean.TRUE.equals(adapter.awaitPrincipals(tenant, kdc, list, Duration.ofSeconds(90)).block(Duration.ofSeconds(120)));
    }

    /** The krb5.conf of {@code me/client-config} (KerberosUserSso) and the authority, in the client pod; the conf path. */
    private static String writeSsoFiles(KubernetesClient admin, String namespace, String pod, String host, KdcPkinit pkinit) throws Exception {
        String conf = KerberosUserSso.krb5Conf(REALM, host + ":88").replace(KerberosUserSso.ANCHORS_PLACEHOLDER, "/tmp/dk1-ca.pem");
        Exec written = exec(admin, namespace, pod, "echo " + b64(conf.getBytes(StandardCharsets.UTF_8)) + " | base64 -d > /tmp/dk1.conf"
                + " && echo " + b64(pkinit.authorityPem(REALM).getBytes(StandardCharsets.US_ASCII)) + " | base64 -d > /tmp/dk1-ca.pem && echo ok");
        assertThat(written.output()).contains("ok");
        return "/tmp/dk1.conf";
    }

    /**
     * An AS-REQ WITHOUT pre-authentication for {@code principal} (kinit with no password on its input): « not found in
     * Kerberos database » when the KDC has no such principal; otherwise the KDC asks for pre-authentication (the principal
     * exists, {@code +requires_preauth}) and kinit fails on the missing password or method.
     */
    private static String asReq(KubernetesClient admin, String namespace, String pod, String principal) throws Exception {
        return exec(admin, namespace, pod, "KRB5CCNAME=FILE:/tmp/dk1-probe timeout 10 kinit " + principal + "@" + REALM + " </dev/null 2>&1; echo exit=$?").output();
    }

    /** {@code me/certificate} of the REAL manager, as the person (a CLI token of the realm of the tenant). */
    private static String certificate(ManagedKdcManager manager, Tenant tenant, User user, KeyPair keys) {
        String key = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(keys.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256").issuer("http://keycloak.graal.test/realms/" + tenant.getRealm())
                .subject(user.getRemoteUserId()).claim("azp", "graal-cli").claim("preferred_username", user.getUsername())
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build();
        InternalAuthentication auth = new InternalAuthentication(tenant.getId(), AuthenticationType.USER, user, jwt, null, false, null);
        ManagedKdcManagerInputPort.UserCertificate certificate = manager.issueCertificate(tenant, Mono.just(Map.<String, Object>of("public_key", key)))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth)).block(Duration.ofSeconds(90));
        return certificate.certificatePem();
    }

    /** A valid certificate for {@code name}, signed by the authority itself (what graal-api would no longer issue). */
    private static String issueDirectly(KdcPkinit pkinit, String name, KeyPair keys) {
        return KdcPkinit.pem(pkinit.issueClientCertificate(keys.getPublic(), name, REALM, KdcPkinit.MAX_CLIENT_VALIDITY));
    }

    /** {@code kinit -X} (PKINIT) with {@code certificate} in the client pod, then a service ticket. */
    private static Exec pkinit(KubernetesClient admin, String namespace, String pod, String conf, String name, String certificate,
                               KeyPair keys) throws Exception {
        String keyPem = "-----BEGIN " + PRIVATE_KEY + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(keys.getPrivate().getEncoded()) + "\n-----END " + PRIVATE_KEY + "-----\n";
        return exec(admin, namespace, pod, "echo " + b64(certificate.getBytes(StandardCharsets.US_ASCII)) + " | base64 -d > /tmp/dk1.crt"
                + " && echo " + b64(keyPem.getBytes(StandardCharsets.US_ASCII)) + " | base64 -d > /tmp/dk1.key && chmod 600 /tmp/dk1.key"
                + " && export KRB5_CONFIG=" + conf + " KRB5CCNAME=FILE:/tmp/cc-" + name
                + " && timeout 10 kinit -X X509_user_identity=FILE:/tmp/dk1.crt,/tmp/dk1.key " + name + "@" + REALM + " </dev/null 2>&1"
                + " && klist && kvno " + SERVICE + "@" + REALM + "; status=$?; rm -f /tmp/dk1.key; exit $status");
    }

    /**
     * A TGS loop (a TGT of the run issued BEFORE, 0.5 s between tries) while {@code action} runs and until {@code served};
     * the loop also covers the preStop of the old pod. Returns {@code uniq -c} of ok/ko.
     */
    private static String tgsWhile(KubernetesClient admin, String namespace, String pod, String run, Callable<?> action,
                                   Callable<Boolean> served, String what) throws Exception {
        String logFile = "/tmp/dk1-loop-" + UUID.randomUUID().toString().substring(0, 8) + ".log";
        assertThat(exec(admin, namespace, pod, "KRB5CCNAME=FILE:/tmp/tgt kinit -k -t /tmp/run.keytab " + run + "@" + REALM + " && echo TGT").output()).contains("TGT");
        exec(admin, namespace, pod, "nohup bash -c 'for i in $(seq 120); do cp /tmp/tgt /tmp/cc-loop2; "
                + "if KRB5CCNAME=FILE:/tmp/cc-loop2 timeout 4 kvno -q " + SERVICE + "@" + REALM + " 2>/dev/null; then echo ok; else echo ko; fi; sleep 0.5; done > " + logFile + "' >/dev/null 2>&1 &");
        TimeUnit.SECONDS.sleep(3);
        Instant patched = Instant.now();
        Object result = action.call();
        assertThat(served.call()).as(what).isTrue();
        long seconds = Duration.between(patched, Instant.now()).toSeconds();
        TimeUnit.SECONDS.sleep(10);
        String counts = exec(admin, namespace, pod, "sort " + logFile + " | uniq -c").output().replace('\n', ' ').trim();
        log.info("k3d DK1 : {} : tour {} ; rollout prêt en {} s ; TGS pendant le rollout avec le TGT d'avant : {}", what, result, seconds, counts);
        assertThat(counts).as(what).contains("ok");
        return counts;
    }

    private static String lastLines(String output) {
        return String.join(" | ", output.strip().lines().toList().subList(Math.max(0, (int) output.strip().lines().count() - 3),
                (int) output.strip().lines().count()));
    }
}
